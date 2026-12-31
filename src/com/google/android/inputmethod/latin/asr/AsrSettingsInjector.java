package com.google.android.inputmethod.latin.asr;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.util.AttributeSet;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * 在 Gboard 自带设置首页动态插入“ASR 语音识别”入口。
 *
 * Gboard 的 androidx.preference 被 R8 混淆过，所以这里通过反射操作
 * PreferenceHeaderFragment / HeaderPreference / PreferenceGroup；新增行复用
 * Gboard 原生 HeaderPreference 与“语音输入”同款图标，因此外观与原生行一致。
 */
public final class AsrSettingsInjector {
    private static final String TAG = "YGAsr";
    private static final String KEY = "ggboard_asr_settings";
    private static final String VOICE_FRAGMENT =
            "com.google.android.apps.inputmethod.latin.preference.VoiceSettingsFragment";
    private static final Map<Activity, Boolean> WATCHING = new WeakHashMap<>();

    private AsrSettingsInjector() {}

    /**
     * 由 classes.dex 中 SettingsActivity.onCreate() 调用。
     * 等原生 PreferenceHeaderFragment 及偏好树就绪后，在其设置首页注入入口。
     */
    public static void injectFromActivity(final Activity activity) {
        if (activity == null) return;
        if (!activity.getClass().getName().equals(
                "com.google.android.apps.inputmethod.latin.preference.SettingsActivity")) return;
        synchronized (WATCHING) {
            if (WATCHING.containsKey(activity)) return;
            WATCHING.put(activity, Boolean.TRUE);
        }
        final Handler handler = new Handler(Looper.getMainLooper());
        handler.post(new Runnable() {
            @Override public void run() {
                if (activity.isFinishing() || activity.isDestroyed()) {
                    synchronized (WATCHING) { WATCHING.remove(activity); }
                    return;
                }
                try {
                    injectFromActivityOnce(activity);
                } catch (Throwable t) {
                    Log.e(TAG, "waiting to inject ASR preference failed", t);
                }
                // 只要 ggboard 设置页还活着就持续观察：进入原生“语音输入”等子页面
                // 再返回时，Gboard 可能替换/重建 PreferenceHeaderFragment，这里会在
                // 下一次 tick 自动把 ASR 入口补回新的 Fragment。
                handler.postDelayed(this, 200);
            }
        });
    }

    private static boolean injectFromActivityOnce(Activity activity) throws Exception {
        try {
            activity.setTitle("ggboard 设置");
            View decor = activity.getWindow() == null ? null : activity.getWindow().getDecorView();
            if (decor != null) retitle(decor);
        } catch (Throwable ignored) {}
        Object fm = activity.getClass().getMethod("fl").invoke(activity);
        if (fm == null) return false;
        Object listObj = fm.getClass().getMethod("j").invoke(fm);
        if (!(listObj instanceof List)) return false;
        List<?> fragments = (List<?>) listObj;
        boolean found = false;
        for (Object f : new ArrayList<Object>(fragments)) {
            if (f == null) continue;
            if (f.getClass().getName().endsWith(".PreferenceHeaderFragment")) {
                found = true;
                boolean ok = inject(f);
                AsrPatch.dbg("inject watcher: fragment=" + System.identityHashCode(f) + " ok=" + ok + " frags=" + fragments.size());
            }
        }
        if (!found) AsrPatch.dbg("inject watcher: no PreferenceHeaderFragment frags=" + fragments.size());
        return found;
    }

    /** 把 Gboard 自带设置页工具栏标题同步显示为 ggboard 设置。 */
    private static boolean retitle(View v) {
        boolean changed = false;
        try {
            CharSequence desc = v.getContentDescription();
            if (desc != null) {
                String d = desc.toString();
                if (d.equals("Gboard 设置") || d.equals("Gboard settings")) {
                    v.setContentDescription(d.replace("Gboard", "ggboard"));
                    changed = true;
                }
            }
            if (v instanceof TextView) {
                CharSequence t = ((TextView) v).getText();
                if (t != null) {
                    String s = t.toString();
                    if (s.equals("Gboard 设置") || s.equals("Gboard settings")) {
                        ((TextView) v).setText(s.replace("Gboard", "ggboard"));
                        changed = true;
                    }
                }
            }
            try {
                java.lang.reflect.Method setTitle = v.getClass().getMethod("setTitle", CharSequence.class);
                setTitle.invoke(v, "ggboard 设置");
                changed = true;
            } catch (Throwable ignored) {}
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                for (int i = 0; i < g.getChildCount(); i++) {
                    if (retitle(g.getChildAt(i))) changed = true;
                }
            }
        } catch (Throwable ignored) {}
        return changed;
    }

    /** 在 PreferenceHeaderFragment 的原生偏好树中插入一行 HeaderPreference。 */
    public static boolean inject(Object fragment) {
        try {
            if (fragment == null) return false;
            Method nMethod = fragment.getClass().getMethod("n");
            Object root = nMethod.invoke(fragment);
            if (root == null) return false;

            Class<?> prefClass = Class.forName("androidx.preference.Preference");
            Class<?> groupClass = Class.forName("androidx.preference.PreferenceGroup");
            Method find = groupClass.getMethod("l", CharSequence.class);

            List<Object> all = new ArrayList<>();
            collect(root, groupClass, all);

            Object voice = null;
            for (Object p : all) {
                Object frag = getField(p, "t");
                if (VOICE_FRAGMENT.equals(frag)) {
                    voice = p;
                    break;
                }
            }
            Object existing = find.invoke(root, KEY);
            if (existing != null) {
                // 已注入过：刷新当前服务摘要，并顺手删除 Gboard 原生“语音输入”入口。
                try {
                    Context ctx = (Context) getField(existing, "j");
                    if (ctx == null) {
                        Method getContext = fragment.getClass().getMethod("getContext");
                        ctx = (Context) getContext.invoke(fragment);
                    }
                    if (ctx != null) {
                        Method setSummary = prefClass.getMethod("n", CharSequence.class);
                        setSummary.invoke(existing, buildSummary(ctx));
                    }
                } catch (Throwable ignored) {}
                if (voice != null) removeVoicePreference(voice, groupClass, prefClass);
                return true;
            }

            Object group = null;
            if (voice != null) group = getField(voice, "G");
            if (group == null) {
                for (Object p : all) {
                    if (groupClass.isInstance(p) && p != root) {
                        group = p;
                        break;
                    }
                }
            }
            if (group == null) group = root;

            Context context = null;
            if (!all.isEmpty()) context = (Context) getField(all.get(0), "j");
            if (context == null) {
                try {
                    Method getContext = fragment.getClass().getMethod("getContext");
                    context = (Context) getContext.invoke(fragment);
                } catch (Throwable ignored) {}
            }
            if (context == null) return false;

            Class<?> headerClass = Class.forName(
                    "com.google.android.libraries.inputmethod.settings.widget.HeaderPreference");
            Object pref = headerClass.getConstructor(Context.class, AttributeSet.class)
                    .newInstance(context, null);

            setField(pref, "q", "ASR 语音识别");
            setField(pref, "r", KEY);
            Method setSummary = prefClass.getMethod("n", CharSequence.class);
            setSummary.invoke(pref, buildSummary(context));

            Intent intent = new Intent();
            intent.setClassName(context.getPackageName(),
                    "com.google.android.inputmethod.latin.asr.AsrSettingsActivity");
            setField(pref, "s", intent);

            // 复用“语音输入”一行的图标，保持原生视觉一致。
            if (voice != null) {
                try {
                    Method getIcon = prefClass.getMethod("r");
                    Object icon = getIcon.invoke(voice);
                    if (icon instanceof Drawable) {
                        Method setIcon = prefClass.getMethod("N", Drawable.class);
                        setIcon.invoke(pref, icon);
                    }
                } catch (Throwable ignored) {}
            }

            // 紧跟在“语音输入”之后，并把同一卡片中后续项的顺序后移。
            Method getCount = groupClass.getMethod("k");
            Method getPref = groupClass.getMethod("o", int.class);
            Method setOrder = prefClass.getMethod("Q", int.class);
            int count = (Integer) getCount.invoke(group);
            int insertAt = 0;
            int voiceOrder = Integer.MAX_VALUE;
            if (voice != null) {
                voiceOrder = (Integer) getField(voice, "p");
                if (voiceOrder == Integer.MAX_VALUE) {
                    // 极端回退：直接放到最前，保证入口一定可见。
                    setOrder.invoke(pref, Integer.MAX_VALUE);
                } else {
                    for (int i = 0; i < count; i++) {
                        Object c = getPref.invoke(group, i);
                        if (c == voice) {
                            insertAt = i + 1;
                            continue;
                        }
                        int o = (Integer) getField(c, "p");
                        if (o > voiceOrder && o < Integer.MAX_VALUE) {
                            setOrder.invoke(c, o + 1);
                        }
                    }
                    setOrder.invoke(pref, voiceOrder + 1);
                }
            }

            Method add = groupClass.getMethod("an", prefClass);
            add.invoke(group, pref);

            // 删除 Gboard 原生“语音输入”设置行，只保留 ggboard 的 DeepSeek ASR 入口。
            if (voice != null) removeVoicePreference(voice, groupClass, prefClass);

            // 如果由于排序未落在目标位置，再检查一次顺序即可（正常无需额外操作）。
            Log.i(TAG, "ASR settings preference injected after=" + insertAt + " order=" + getField(pref, "p"));
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "inject ASR settings preference failed", t);
            AsrPatch.dbg("inject failed: " + t);
            return false;
        }
    }

    private static void collect(Object group, Class<?> groupClass, List<Object> out) {
        out.add(group);
        try {
            Method getCount = groupClass.getMethod("k");
            Method getPref = groupClass.getMethod("o", int.class);
            int count = (Integer) getCount.invoke(group);
            for (int i = 0; i < count; i++) {
                Object p = getPref.invoke(group, i);
                if (p == null) continue;
                if (groupClass.isInstance(p)) {
                    collect(p, groupClass, out);
                } else {
                    out.add(p);
                }
            }
        } catch (Throwable ignored) {}
    }

    private static boolean removeVoicePreference(Object voice, Class<?> groupClass, Class<?> prefClass) {
        try {
            Object parent = getField(voice, "G");
            if (parent != null && groupClass.isInstance(parent)) {
                Method remove = groupClass.getMethod("ao", prefClass);
                remove.invoke(parent, voice);
                Log.i(TAG, "removed stock voice input preference");
                return true;
            }
        } catch (Throwable t) {
            Log.e(TAG, "remove stock voice input preference failed", t);
        }
        return false;
    }

    private static String buildSummary(Context context) {
        try {
            AsrConfig cfg = AsrConfig.load(context);
            return AsrConfig.displayName(cfg.protocol) + " · 长按空格说话";
        } catch (Throwable ignored) {
            return "ASR · 长按空格说话";
        }
    }

    private static Object getField(Object o, String name) throws Exception {
        Field f = o.getClass().getField(name);
        return f.get(o);
    }

    private static void setField(Object o, String name, Object value) throws Exception {
        Field f = o.getClass().getField(name);
        f.set(o, value);
    }
}
