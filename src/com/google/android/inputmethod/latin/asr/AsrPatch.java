package com.google.android.inputmethod.latin.asr;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Rect;
import android.inputmethodservice.InputMethodService;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.Log;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.view.inputmethod.InputConnection;
import android.widget.FrameLayout;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Runtime half of the Gboard ASR patch.
 *
 * Entry point: long-press the widest key in the bottom keyboard row (Space).
 * A new short tap on Space stops recording and sends the WAV to the configured ASR.
 * The original Gboard voice handlers are disabled separately in smali.
 */
public final class AsrPatch {
    private static final String TAG = "YGAsr";
    private static final int SAMPLE_RATE = 16000;
    private static final boolean DEBUG_FILE = false;

    private static volatile InputMethodService sService;
    private static volatile Context sAppContext;
    private static Handler sMain;
    private static ExecutorService sExecutor;

    private static volatile boolean sRecording;
    private static volatile boolean sProcessing;
    private static volatile boolean sStarting;
    private static volatile int sStartToken;
    private static volatile boolean sVoiceUiShown;
    private static volatile Object sVoiceUiController;
    private static View sStopOverlay;
    private static View sOverlayDecor;
    private static ViewTreeObserver.OnGlobalLayoutListener sOverlayLayoutListener;
    private static boolean sLongPressArmed;
    private static boolean sLongPressTriggered;
    private static boolean sSpaceDown;
    private static boolean sStopArmed;
    private static boolean sCancelInject;
    private static int sSwipeFocus = VoiceOverlayView.ACTION_SEND;

    private static long sDownTime;
    private static float sDownX;
    private static float sDownY;
    private static int sTouchSlop;
    private static LongPressTask sLongPressTask;

    private static volatile AudioRecord sRecord;
    private static volatile Thread sRecordThread;
    private static volatile ByteArrayOutputStream sPcm;
    private static volatile boolean sSpeechDetected;
    private static volatile long sRecordStart;
    private static volatile long sSpeechStart;
    private static volatile long sLastVoice;
    private static final Object RECORD_LOCK = new Object();

    private AsrPatch() {}

    static void dbg(String msg) {
        if (!DEBUG_FILE || sAppContext == null) return;
        try {
            File dir = sAppContext.getExternalFilesDir(null);
            if (dir == null) return;
            if (!dir.exists()) dir.mkdirs();
            File f = new File(dir, "ggboard_debug.log");
            String line = System.currentTimeMillis() + " " + msg + "\n";
            synchronized (AsrPatch.class) {
                FileOutputStream out = new FileOutputStream(f, true);
                try {
                    out.write(line.getBytes(StandardCharsets.UTF_8));
                } finally {
                    out.close();
                }
            }
        } catch (Throwable ignored) {}
    }

    private static Handler handler() {
        if (sMain == null) sMain = new Handler(Looper.getMainLooper());
        return sMain;
    }

    private static ExecutorService executor() {
        if (sExecutor == null) {
            synchronized (AsrPatch.class) {
                if (sExecutor == null) sExecutor = Executors.newSingleThreadExecutor();
            }
        }
        return sExecutor;
    }

    // ---------------------------------------------------------------------
    // Hooks called from the patched Gboard classes
    // ---------------------------------------------------------------------

    /** Called at the start of GoogleInputMethodService.onCreate(). */
    public static void attach(Context context) {
        if (context == null) return;
        sAppContext = context.getApplicationContext();
        if (context instanceof InputMethodService) sService = (InputMethodService) context;
        handler();
        Log.i(TAG, "attached to " + context.getClass().getName());
        dbg("attach ctx=" + System.identityHashCode(context) + " service=" + System.identityHashCode(sService));
    }

    /** Called at the start of onDestroy(). */
    public static void detach() {
        dbg("detach serviceBefore=" + System.identityHashCode(sService));
        sStartToken++;
        sStarting = false;
        sProcessing = false;
        hideGboardVoiceUi();
        detachStopOverlay();
        handler().removeCallbacksAndMessages(null);
        clearLongPress();
        sLongPressTriggered = false;
        sStopArmed = false;
        cancelRecording();
        sService = null;
        Log.i(TAG, "detached");
    }

    /** Called when the IME window is hidden. */
    public static void onWindowHidden() {
        dbg("windowHidden recording=" + sRecording + " processing=" + sProcessing + " triggered=" + sLongPressTriggered + " armed=" + sLongPressArmed);
        sStartToken++;
        sStarting = false;
        sProcessing = false;
        hideGboardVoiceUi();
        detachStopOverlay();
        clearLongPress();
        sLongPressTriggered = false;
        sStopArmed = false;
        sSpaceDown = false;
        if (sRecording) cancelRecording();
    }

    /**
     * Called before SoftKeyboardView.dispatchTouchEvent().
     * Returning true consumes the event so Gboard never sees the rest of a long-press.
     */
    public static boolean onKeyboardTouch(View keyboard, MotionEvent ev) {
        if (sCancelInject || keyboard == null || ev == null) return false;
        int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            dbg("touch action=" + action + " service=" + (sService != null) + " rec=" + sRecording
                    + " proc=" + sProcessing + " armed=" + sLongPressArmed + " trig=" + sLongPressTriggered
                    + " stopArmed=" + sStopArmed + " ptr=" + ev.getPointerCount()
                    + " xy=" + (int) ev.getX() + "," + (int) ev.getY());
        }
        if (sService == null) return false;
        try {
            boolean mainKb = isMainKeyboard(keyboard);
            if (!mainKb) return false;
            if (sRecording) {
                // The finger that started the long-press is still down.
                if (sLongPressTriggered) {
                    if (action == MotionEvent.ACTION_MOVE) {
                        // 按住空格时左右滑动：左侧聚焦“撤回”，右侧聚焦“发送”。
                        updateSwipeFocus(keyboard, ev.getX());
                    } else if (action == MotionEvent.ACTION_UP) {
                        updateSwipeFocus(keyboard, ev.getX());
                        sLongPressTriggered = false;
                        sStopArmed = false;
                        sSpaceDown = false;
                        if (sSwipeFocus == VoiceOverlayView.ACTION_UNDO) {
                            cancelCurrentSession();
                            toast("已撤回本次语音输入");
                        } else {
                            // “松手结束”：松开空格立即结束录音并进入识别确认面板。
                            if (sStopOverlay instanceof VoiceOverlayView) {
                                ((VoiceOverlayView) sStopOverlay).setProcessing();
                            }
                            stopAndTranscribe();
                        }
                    } else if (action == MotionEvent.ACTION_CANCEL) {
                        sLongPressTriggered = false;
                        sStopArmed = false;
                        sSpaceDown = false;
                        cancelCurrentSession();
                    }
                    return true;
                }
                // A new tap while recording: only a tap on Space stops the recording.
                if (action == MotionEvent.ACTION_DOWN) {
                    boolean onSpace = isOnSpace(keyboard, ev.getX(), ev.getY());
                    dbg("recording tap onSpace=" + onSpace);
                    sStopArmed = onSpace;
                    return onSpace;
                }
                if (sStopArmed) {
                    if (action == MotionEvent.ACTION_UP) {
                        sStopArmed = false;
                        stopAndTranscribe();
                    } else if (action == MotionEvent.ACTION_CANCEL) {
                        sStopArmed = false;
                    }
                    return true;
                }
                return false;
            }

            switch (action) {
                case MotionEvent.ACTION_DOWN:
                    clearLongPress();
                    sLongPressTriggered = false;
                    sStopArmed = false;
                    sSpaceDown = false;
                    boolean onSpace = ev.getPointerCount() == 1 && isOnSpace(keyboard, ev.getX(), ev.getY());
                    dbg("down onSpace=" + onSpace);
                    if (onSpace) {
                        // 关键：空格 DOWN 由 ggboard 完全接管，不再交给 Gboard。
                        // Gboard 从未收到 DOWN，就不可能启动它自带的长按切换语言/光标手势；
                        // 快速轻点时在 UP 再补发一对合成的 DOWN/UP，让 Gboard 正常输入空格/选词。
                        sSpaceDown = true;
                        sDownTime = SystemClock.uptimeMillis();
                        sDownX = ev.getX();
                        sDownY = ev.getY();
                        sTouchSlop = ViewConfiguration.get(keyboard.getContext()).getScaledTouchSlop();
                        if (sTouchSlop < 8) sTouchSlop = 8;
                        AsrConfig c = AsrConfig.load(keyboard.getContext());
                        sLongPressTask = new LongPressTask(keyboard);
                        sLongPressArmed = true;
                        handler().postDelayed(sLongPressTask, c.longPressMs);
                        return true;
                    }
                    return false;
                case MotionEvent.ACTION_MOVE:
                    if (!sSpaceDown) return false;
                    if (sLongPressArmed) {
                        if (ev.getPointerCount() > 1) {
                            clearLongPress();
                        } else {
                            float dx = ev.getX() - sDownX;
                            float dy = ev.getY() - sDownY;
                            if (dx * dx + dy * dy > (float) (sTouchSlop * 2) * (sTouchSlop * 2)) {
                                clearLongPress();
                            }
                        }
                    }
                    // 手指仍属于空格手势：MOVE 全部吞掉，不能漏给 Gboard 的原生手势识别器。
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    boolean tap = sSpaceDown && action == MotionEvent.ACTION_UP
                            && sLongPressArmed && !sLongPressTriggered;
                    boolean ownedSpace = sSpaceDown;
                    sSpaceDown = false;
                    clearLongPress();
                    if (sLongPressTriggered) {
                        sLongPressTriggered = false;
                        sStopArmed = false;
                        if (sStarting) {
                            // 提示音尚未播完就松手：取消本次启动，提示需要按住说话。
                            sStartToken++;
                            sStarting = false;
                            hideGboardVoiceUi();
                            detachStopOverlay();
                            toast("按住空格说话，松手结束");
                        } else if (action == MotionEvent.ACTION_CANCEL) {
                            cancelRecording();
                        }
                        return true;
                    }
                    if (tap) {
                        replaySpaceTap(keyboard, ev);
                        return true;
                    }
                    return ownedSpace;
                default:
                    return sSpaceDown;
            }
        } catch (Throwable t) {
            Log.e(TAG, "touch hook failed", t);
            return false;
        }
    }

    private static void updateSwipeFocus(View keyboard, float x) {
        int focus = x < keyboard.getWidth() / 2f ? VoiceOverlayView.ACTION_UNDO : VoiceOverlayView.ACTION_SEND;
        sSwipeFocus = focus;
        if (sStopOverlay instanceof VoiceOverlayView) {
            ((VoiceOverlayView) sStopOverlay).setFocus(focus);
        }
    }

    /** 轻点空格：向 Gboard 补发一组很短的合成 DOWN/UP，使用原有的空格/候选词处理。 */
    private static void replaySpaceTap(View keyboard, MotionEvent up) {
        if (keyboard == null || up == null) return;
        MotionEvent down = null, upEvent = null;
        try {
            long now = SystemClock.uptimeMillis();
            int meta = up.getMetaState();
            down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, up.getX(), up.getY(), meta);
            upEvent = MotionEvent.obtain(now, now + 24, MotionEvent.ACTION_UP, up.getX(), up.getY(), meta);
            sCancelInject = true;
            try {
                keyboard.dispatchTouchEvent(down);
                keyboard.dispatchTouchEvent(upEvent);
            } finally {
                sCancelInject = false;
            }
            dbg("replay space tap");
        } catch (Throwable t) {
            sCancelInject = false;
            Log.w(TAG, "replay space tap failed", t);
        } finally {
            if (down != null) down.recycle();
            if (upEvent != null) upEvent.recycle();
        }
    }

    // ---------------------------------------------------------------------
    // Long-press timer + Spacebar hit testing
    // ---------------------------------------------------------------------

    private static final class LongPressTask implements Runnable {
        private final WeakReference<View> ref;
        LongPressTask(View v) {
            ref = new WeakReference<>(v);
        }
        @Override
        public void run() {
            if (!sLongPressArmed) return;
            View kb = ref.get();
            if (kb == null) {
                sLongPressArmed = false;
                return;
            }
            View current = null;
            if (sService != null && sService.getWindow() != null && sService.getWindow().getWindow() != null) {
                current = sService.getWindow().getWindow().getDecorView();
            }
            if (current != null && !isDescendant(kb, current)) {
                sLongPressArmed = false;
                return;
            }
            onLongPressTimeout(kb);
        }
    }

    private static boolean isDescendant(View candidate, View ancestor) {
        if (candidate == null || ancestor == null) return false;
        if (candidate == ancestor) return true;
        if (!(ancestor instanceof ViewGroup)) return false;
        ViewGroup g = (ViewGroup) ancestor;
        for (int i = 0; i < g.getChildCount(); i++) {
            View c = g.getChildAt(i);
            if (c == candidate || isDescendant(candidate, c)) return true;
        }
        return false;
    }

    private static void clearLongPress() {
        sLongPressArmed = false;
        if (sLongPressTask != null) {
            handler().removeCallbacks(sLongPressTask);
            sLongPressTask = null;
        }
    }

    private static void onLongPressTimeout(View kb) {
        dbg("longPressTimeout processing=" + sProcessing + " recording=" + sRecording);
        sLongPressArmed = false;
        sLongPressTask = null;
        sLongPressTriggered = true;

        if (sProcessing || sStarting) {
            sLongPressTriggered = false;
            toast(sStarting ? "正在启动语音输入，请稍候" : "正在识别，请稍候");
            return;
        }
        if (!startRecording()) {
            sLongPressTriggered = false;
        }
    }

    private static Rect computeSpaceRect(View kb) {
        View space = findSpaceKeyView(kb);
        if (space == null) return null;
        // 用主键盘自身的布局坐标系累加 left/top（含滚动补偿），得到与
        // SoftKeyboardView.dispatchTouchEvent() 里 MotionEvent.getX/Y() 一致的命中矩形。
        // 不能使用 getLocationInWindow 相减：悬浮键盘窗口存在缩放/内边距偏移时，
        // 窗口坐标与事件本地坐标会错位，导致只能按到空格上半部、长按大概率无反应。
        int left = 0, top = 0;
        View cur = space;
        while (cur != null && cur != kb) {
            left += cur.getLeft();
            top += cur.getTop();
            ViewParent parent = cur.getParent();
            if (parent instanceof View) {
                View pv = (View) parent;
                left -= pv.getScrollX();
                top -= pv.getScrollY();
            }
            if (!(parent instanceof View)) return null;
            cur = (View) parent;
        }
        if (cur != kb) return null;
        return new Rect(left, top, left + space.getWidth(), top + space.getHeight());
    }

    /**
     * 区分真正的主键盘与候选建议栏/工具栏：两者都可能是 SoftKeyboardView，
     * 不能按高度判断（横屏主键盘比竖屏矮很多，曾被 180dp 阈值误伤）。
     * 主键盘至少有 12 个可见 SoftKeyView；建议栏通常只有 5~7 个。
     */
    private static boolean isMainKeyboard(View kb) {
        if (!(kb instanceof ViewGroup) || kb.getWidth() <= 0 || kb.getHeight() <= 0) return false;
        final List<View> keys = new ArrayList<>();
        collectSoftKeys(kb, keys);
        int minSize = dp(kb.getContext(), 18);
        int count = 0;
        for (View v : keys) {
            if (v.getVisibility() == View.VISIBLE && v.getWidth() >= minSize && v.getHeight() >= minSize) count++;
        }
        return count >= 12;
    }

    /** 找到主键盘最底一行中最宽的键（空格键）。 */
    private static View findSpaceKeyView(View kb) {
        if (!(kb instanceof ViewGroup) || kb.getWidth() <= 0 || kb.getHeight() <= 0) return null;
        final List<View> keys = new ArrayList<>();
        collectSoftKeys(kb, keys);
        int minSize0 = dp(kb.getContext(), 18);
        int visibleKeys = 0;
        for (View v : keys) {
            if (v.getVisibility() == View.VISIBLE && v.getWidth() >= minSize0 && v.getHeight() >= minSize0) visibleKeys++;
        }
        // 忽略候选建议栏/工具栏里的少量 SoftKeyView，避免误判空格或吞掉建议栏触摸。
        if (visibleKeys < 12) return null;
        int w = kb.getWidth();
        int h = kb.getHeight();
        int minSize = dp(kb.getContext(), 18);
        int edge = dp(kb.getContext(), 4);
        int tolerance = dp(kb.getContext(), 14);
        int maxTop = Integer.MIN_VALUE;
        int[] kbLoc = new int[2];
        int[] loc = new int[2];
        kb.getLocationInWindow(kbLoc);
        for (View v : keys) {
            if (v.getVisibility() != View.VISIBLE || v.getWidth() < minSize || v.getHeight() < minSize) continue;
            v.getLocationInWindow(loc);
            int left = loc[0] - kbLoc[0];
            int top = loc[1] - kbLoc[1];
            int right = left + v.getWidth();
            int bottom = top + v.getHeight();
            if (bottom <= edge || top >= h - edge || right <= edge || left >= w - edge) continue;
            if (top > maxTop) maxTop = top;
        }
        if (maxTop == Integer.MIN_VALUE) return null;
        View result = null;
        int bestWidth = -1;
        for (View v : keys) {
            if (v.getVisibility() != View.VISIBLE || v.getWidth() < minSize || v.getHeight() < minSize) continue;
            v.getLocationInWindow(loc);
            int left = loc[0] - kbLoc[0];
            int top = loc[1] - kbLoc[1];
            int right = left + v.getWidth();
            int bottom = top + v.getHeight();
            if (bottom <= edge || top >= h - edge || right <= edge || left >= w - edge) continue;
            if (Math.abs(top - maxTop) <= tolerance && v.getWidth() > bestWidth) {
                bestWidth = v.getWidth();
                result = v;
            }
        }
        return result;
    }

    private static void collectSoftKeys(View v, List<View> out) {
        if (isSoftKeyView(v)) {
            out.add(v);
            return;
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View c = g.getChildAt(i);
                if (c != null) collectSoftKeys(c, out);
            }
        }
    }

    private static boolean isSoftKeyView(View v) {
        Class<?> c = v.getClass();
        while (c != null) {
            String name = c.getName();
            if (name.equals("com.google.android.libraries.inputmethod.widgets.SoftKeyView")) return true;
            c = c.getSuperclass();
        }
        return false;
    }

    private static boolean isOnSpace(View kb, float x, float y) {
        Rect r = computeSpaceRect(kb);
        if (r == null) return false;
        return x >= r.left && x <= r.right && y >= r.top && y <= r.bottom;
    }

    private static int dp(Context c, int value) {
        return (int) (value * c.getResources().getDisplayMetrics().density + 0.5f);
    }

    // ---------------------------------------------------------------------
    // Recording
    // ---------------------------------------------------------------------

    private static boolean startRecording() {
        InputMethodService svc = sService;
        final Context ctx = sAppContext;
        dbg("startRecording enter svc=" + (svc != null) + " ctx=" + (ctx != null) + " rec=" + sRecording + " proc=" + sProcessing + " starting=" + sStarting);
        if (svc == null || ctx == null) {
            toast("ggboard 尚未就绪");
            return false;
        }
        if (sRecording) return true;
        if (sProcessing) {
            toast("正在识别，请稍候");
            return false;
        }
        if (sStarting) {
            toast("正在启动语音输入，请稍候");
            return false;
        }
        sSwipeFocus = VoiceOverlayView.ACTION_SEND;
        final AsrConfig cfg = AsrConfig.load(ctx);
        if (cfg.url.trim().isEmpty()) {
            dbg("startRecording empty url");
            toast("请先在 ggboard 设置中填写服务地址");
            openSettings(ctx);
            return false;
        }
        if (AsrConfig.PROTO_DEEPSEEK.equals(cfg.protocol) && cfg.apiKey.trim().isEmpty()) {
            dbg("startRecording empty key");
            toast("请先在 ggboard 设置中填写 DeepSeek API Key");
            openSettings(ctx);
            return false;
        }
        if (ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            dbg("startRecording no permission");
            toast("需要麦克风权限，请在设置页点“授予录音权限”");
            openSettings(ctx);
            return false;
        }
        // 先播放 Gboard 原生“开始聆听”提示音，播完后再打开麦克风，避免把提示音录进去。
        attachStopOverlay();
        final int token = ++sStartToken;
        sStarting = true;
        executor().execute(new Runnable() {
            @Override public void run() {
                long begin = SystemClock.elapsedRealtime();
                boolean gboardSound = playGboardStartSound(ctx);
                if (!gboardSound) playStartSoundFallback(ctx);
                dbg("start prompt finished method=" + (gboardSound ? "gboard" : "fallback")
                        + " ms=" + (SystemClock.elapsedRealtime() - begin));
                handler().post(new Runnable() {
                    @Override public void run() {
                        if (token != sStartToken || sService != svc) {
                            dbg("start cancelled after prompt token=" + token);
                            return;
                        }
                        sStarting = false;
                        if (!startRecordingNow(ctx, cfg)) {
                            sLongPressTriggered = false;
                        }
                    }
                });
            }
        });
        return true;
    }

    /** 调用 Gboard 自带的 VoiceSoundManager.b()：播放“开始聆听”提示音。 */
    private static boolean playGboardStartSound(Context ctx) {
        try {
            // R8 把无包名的类写成 defpackage.xxx 只是 jadx 的展示方式，真实描述符是 Lsbh;。
            Class<?> cls = Class.forName("sbh");
            Object manager = cls.getConstructor(Context.class).newInstance(ctx);
            cls.getMethod("b").invoke(manager);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "Gboard VoiceSoundManager unavailable; using bundled PCM fallback", t);
            return false;
        }
    }

    /** 与 Gboard 一致的兜底播放：res/raw/0x7f13006c（16 kHz 单声道 PCM16，约 270 ms）。 */
    private static void playStartSoundFallback(Context ctx) {
        AudioTrack track = null;
        InputStream in = null;
        try {
            in = ctx.getResources().openRawResource(0x7f13006c);
            ByteArrayOutputStream out = new ByteArrayOutputStream(8626);
            byte[] buf = new byte[2048];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            final byte[] pcm = out.toByteArray();
            if (pcm.length < 2) return;
            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                    .build();
            AudioFormat format = new AudioFormat.Builder()
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build();
            track = new AudioTrack(attrs, format, pcm.length, AudioTrack.MODE_STATIC, 0);
            if (track.getState() != AudioTrack.STATE_INITIALIZED) return;
            track.write(pcm, 0, pcm.length);
            track.setNotificationMarkerPosition(pcm.length / 2);
            final CountDownLatch done = new CountDownLatch(1);
            track.setPlaybackPositionUpdateListener(new AudioTrack.OnPlaybackPositionUpdateListener() {
                @Override public void onMarkerReached(AudioTrack t) { done.countDown(); }
                @Override public void onPeriodicNotification(AudioTrack t) {}
            }, handler());
            track.play();
            done.await(900, TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            Log.w(TAG, "start sound fallback failed", t);
            dbg("start sound fallback failed: " + t);
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) {}
            if (track != null) {
                try { track.stop(); } catch (Throwable ignored) {}
                try { track.release(); } catch (Throwable ignored) {}
            }
        }
    }

    /**
     * 复用 Gboard 原生语音输入界面：对当前 LatinIme 调用 sap.f(ypb{c=2})，
     * 与 Gboard 自己进入普通语音输入时使用的是同一个 IME 状态和布局。
     */
    private static Object currentGboardIme() {
        InputMethodService svc = sService;
        if (svc == null) return null;
        try {
            Object controller = svc.getClass().getMethod("ah").invoke(svc);
            if (controller == null) return null;
            return controller.getClass().getField("p").get(controller);
        } catch (Throwable t) {
            Log.w(TAG, "get current LatinIme failed", t);
            dbg("get current LatinIme failed: " + t);
            return null;
        }
    }

    private static boolean showGboardVoiceUi() {
        // 首选：通过 Gboard 的模块系统拿到原生 UniversalDictation / AgenticDictation
        // 语音 UI 控制器，调用它与 VoiceInputManager 相同的 sau.v(true) 显示原生界面。
        try {
            Context ctx = sAppContext;
            if (ctx == null) return false;
            Class<?> mmClass = Class.forName("com.google.android.libraries.inputmethod.module.ModuleManager");
            Object mm = mmClass.getMethod("getInstance", Context.class).invoke(null, ctx);
            java.lang.reflect.Method existing = mmClass.getMethod("a", Class.class);
            java.lang.reflect.Method load = mmClass.getMethod("b", Class.class);
            String[] moduleNames = new String[]{"kip", "fiy", "kkk"};
            for (String name : moduleNames) {
                try {
                    Class<?> moduleClass = Class.forName(name);
                    Object module = existing.invoke(mm, moduleClass);
                    if (module == null) module = load.invoke(mm, moduleClass);
                    if (module == null) continue;
                    Object controller = module.getClass()
                            .getMethod("hl", Context.class, boolean.class)
                            .invoke(module, ctx, true);
                    if (controller == null) continue;
                    controller.getClass().getMethod("v", boolean.class).invoke(controller, true);
                    sVoiceUiController = controller;
                    sVoiceUiShown = true;
                    dbg("Gboard native voice UI shown via module " + name);
                    return true;
                } catch (Throwable t) {
                    dbg("voice UI module " + name + " failed: " + t);
                }
            }
        } catch (Throwable t) {
            dbg("voice UI module lookup failed: " + t);
        }
        // 兜底：LatinIme 的 sap.f(ypb c=2) 状态（主要适用于英文/Latin 输入法）。
        try {
            Object ime = currentGboardIme();
            if (ime == null) return false;
            Class<?> ypb = Class.forName("ypb");
            java.lang.reflect.Constructor<?> ctor = ypb.getDeclaredConstructor();
            ctor.setAccessible(true);
            Object state = ctor.newInstance();
            ypb.getField("c").setInt(state, 2); // REGULAR_DICTATION，与 Gboard 原生进入语音时一致
            ypb.getField("b").setInt(state, 1);
            ime.getClass().getMethod("f", ypb).invoke(ime, state);
            sVoiceUiShown = true;
            dbg("Gboard voice UI shown");
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "show Gboard voice UI failed", t);
            dbg("show Gboard voice UI failed: " + t);
            sVoiceUiShown = false;
            return false;
        }
    }

    /** 调用 sap.fL()：关闭 Gboard 原生语音输入状态并回到键盘。 */
    private static void hideGboardVoiceUi() {
        if (!sVoiceUiShown) return;
        sVoiceUiShown = false;
        Object controller = sVoiceUiController;
        sVoiceUiController = null;
        if (controller != null) {
            try {
                controller.getClass().getMethod("l").invoke(controller);
                dbg("Gboard native voice UI hidden via controller");
                return;
            } catch (Throwable t) {
                dbg("hide Gboard voice UI controller failed: " + t);
            }
        }
        try {
            Object ime = currentGboardIme();
            if (ime != null) ime.getClass().getMethod("fL").invoke(ime);
            dbg("Gboard voice UI hidden");
        } catch (Throwable t) {
            Log.w(TAG, "hide Gboard voice UI failed", t);
            dbg("hide Gboard voice UI failed: " + t);
        }
    }

    /** 原生语音界面上的透明点击层：点屏幕任意位置结束录音（识别中则提示等待）。 */
    private static void attachStopOverlay() {
        if (sStopOverlay != null) return;
        try {
            InputMethodService svc = sService;
            if (svc == null || svc.getWindow() == null || svc.getWindow().getWindow() == null) return;
            View decor = svc.getWindow().getWindow().getDecorView();
            if (!(decor instanceof ViewGroup)) return;
            VoiceOverlayView overlay = new VoiceOverlayView(svc);
            overlay.setListener(new VoiceOverlayView.Listener() {
                @Override public void onUndo() { onVoiceUndo(); }
                @Override public void onSend() { onVoiceSend(); }
            });
            Rect bounds = computeKeyboardBounds(decor, svc);
            if (bounds == null) {
                // 键盘尚未测量时的临时兜底；一旦布局完成，OnGlobalLayout 会用真实键盘区域更新。
                int dh = decor.getHeight() > 0 ? decor.getHeight() : dp(svc, 300);
                int h = Math.min(dh, Math.max(dp(svc, 120), dh * 2 / 5));
                bounds = new Rect(0, Math.max(0, dh - h), decor.getWidth(), dh);
            }
            FrameLayout.LayoutParams olp = new FrameLayout.LayoutParams(
                    bounds.width(), bounds.height(), Gravity.TOP | Gravity.LEFT);
            olp.leftMargin = bounds.left;
            olp.topMargin = bounds.top;
            ((ViewGroup) decor).addView(overlay, olp);
            sStopOverlay = overlay;
            overlay.setAdaptiveShape(bounds.width() < decor.getWidth() - dp(svc, 24));
            sOverlayDecor = decor;
            sOverlayLayoutListener = new ViewTreeObserver.OnGlobalLayoutListener() {
                @Override public void onGlobalLayout() {
                    try { applyOverlayBounds(decor, overlay); }
                    catch (Throwable t) { Log.w(TAG, "update overlay bounds failed", t); }
                }
            };
            ViewTreeObserver vto = decor.getViewTreeObserver();
            if (vto.isAlive()) vto.addOnGlobalLayoutListener(sOverlayLayoutListener);
            dbg("stop overlay attached top=" + bounds.top + " height=" + bounds.height());
        } catch (Throwable t) {
            Log.w(TAG, "attach stop overlay failed", t);
        }
    }

    /**
     * 以当前 Gboard 主键盘及其父容器（含工具栏/候选条）的实际位置为准，
     * 动态计算语音面板应覆盖的区域（decor 坐标系），不依赖固定 dp 高度或横竖屏假设。
     */
    private static Rect computeKeyboardBounds(View decor, Context ctx) {
        if (decor == null || ctx == null) return null;
        View keyboard = findSoftKeyboardView(decor);
        if (keyboard == null || keyboard.getWidth() <= 0 || keyboard.getHeight() <= 0) return null;
        int[] kloc = new int[2];
        int[] dloc = new int[2];
        keyboard.getLocationInWindow(kloc);
        decor.getLocationInWindow(dloc);
        View container = keyboard;
        ViewParent parent = keyboard.getParent();
        int decorW = decor.getWidth();
        int decorH = decor.getHeight();
        // 悬浮/小窗键盘：从主键盘向上找到最高的“紧凑祖先”（宽度明显小于全屏、
        // 高度不超过屏幕 3/4），它包含悬浮键盘的候选栏、按键区与底部拖拽区。
        // 再往上的父容器已经是全屏宿主（宽度回到 decor 宽度），到此停止。
        View compact = null;
        if (decorW > 0 && decorH > 0) {
            int compactLimit = decorW - dp(ctx, 12);
            ViewParent cp = keyboard.getParent();
            while (cp instanceof View && cp != decor) {
                View pv = (View) cp;
                if (pv.getWidth() <= 0 || pv.getHeight() <= 0) break;
                boolean isCompact = pv.getWidth() <= compactLimit
                        && pv.getWidth() >= dp(ctx, 180)
                        && pv.getHeight() <= decorH * 3 / 4;
                if (isCompact) {
                    compact = pv;
                    cp = pv.getParent();
                } else {
                    break;
                }
            }
        }
        if (compact != null) {
            container = compact;
        } else {
        // 允许比按键区高出键盘高度的一半或 120dp（横屏/矮键盘也适用），
        // 直到遇到明显包含上方应用内容的更大容器为止。
        int maxExtra = Math.max(dp(ctx, 120), keyboard.getHeight() / 2);
        int bottomTolerance = dp(ctx, 24);
        while (parent instanceof View && parent != decor) {
            View pv = (View) parent;
            if (pv.getHeight() <= 0 || pv.getWidth() <= 0) break;
            int[] ploc = new int[2];
            pv.getLocationInWindow(ploc);
            int extraTop = kloc[1] - ploc[1];
            int bottomDiff = (ploc[1] + pv.getHeight()) - (kloc[1] + keyboard.getHeight());
            if (extraTop >= 0 && extraTop <= maxExtra && Math.abs(bottomDiff) <= bottomTolerance) {
                container = pv;
                parent = pv.getParent();
            } else {
                break;
            }
        }
        }
        int[] cloc = new int[2];
        container.getLocationInWindow(cloc);
        int left = cloc[0] - dloc[0];
        int top = cloc[1] - dloc[1];
        int width = container.getWidth();
        int height = container.getHeight();
        if (left < 0) { width += left; left = 0; }
        if (top < 0) { height += top; top = 0; }
        if (decorW > 0) {
            if (left >= decorW) return null;
            if (left + width > decorW) width = decorW - left;
        }
        if (decorH > 0) {
            if (top >= decorH) return null;
            if (top + height > decorH) height = decorH - top;
        }
        if (width <= 0 || height <= 0) return null;
        return new Rect(left, top, left + width, top + height);
    }

    private static void applyOverlayBounds(View decor, View overlay) {
        if (decor == null || overlay == null || overlay.getParent() == null) return;
        Rect bounds = computeKeyboardBounds(decor, overlay.getContext());
        if (bounds == null) return;
        ViewGroup.LayoutParams raw = overlay.getLayoutParams();
        if (!(raw instanceof FrameLayout.LayoutParams)) return;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) raw;
        int newTop = bounds.top;
        int newLeft = bounds.left;
        int newWidth = bounds.width();
        int newHeight = bounds.height();
        int wantedGravity = Gravity.TOP | Gravity.LEFT;
        if (lp.topMargin != newTop || lp.leftMargin != newLeft || lp.width != newWidth
                || lp.height != newHeight || lp.gravity != wantedGravity) {
            lp.gravity = wantedGravity;
            lp.leftMargin = newLeft;
            lp.topMargin = newTop;
            lp.width = newWidth;
            lp.height = newHeight;
            overlay.setLayoutParams(lp);
            dbg("overlay bounds updated left=" + newLeft + " top=" + newTop + " width=" + newWidth + " height=" + newHeight);
        }
        if (overlay instanceof VoiceOverlayView) {
            ((VoiceOverlayView) overlay).setAdaptiveShape(newWidth < decor.getWidth() - dp(overlay.getContext(), 24));
        }
    }

    private static View findSoftKeyboardView(View v) {
        if (v == null) return null;
        Class<?> c = v.getClass();
        while (c != null) {
            if (c.getName().equals("com.google.android.libraries.inputmethod.widgets.SoftKeyboardView")) return v;
            c = c.getSuperclass();
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = g.getChildCount() - 1; i >= 0; i--) {
                View r = findSoftKeyboardView(g.getChildAt(i));
                if (r != null) return r;
            }
        }
        return null;
    }

    private static void detachStopOverlay() {
        try {
            if (sOverlayDecor != null && sOverlayLayoutListener != null) {
                ViewTreeObserver vto = sOverlayDecor.getViewTreeObserver();
                if (vto.isAlive()) vto.removeOnGlobalLayoutListener(sOverlayLayoutListener);
            }
        } catch (Throwable ignored) {}
        sOverlayDecor = null;
        sOverlayLayoutListener = null;
        View overlay = sStopOverlay;
        sStopOverlay = null;
        if (overlay == null) return;
        try {
            if (overlay.getParent() instanceof ViewGroup) {
                ((ViewGroup) overlay.getParent()).removeView(overlay);
            }
        } catch (Throwable t) {
            Log.w(TAG, "detach stop overlay failed", t);
        }
    }

    private static void cancelCurrentSession() {
        sStartToken++;
        sStarting = false;
        sProcessing = false;
        sLongPressTriggered = false;
        sStopArmed = false;
        sSpaceDown = false;
        clearLongPress();
        if (sRecording) {
            cancelRecording();
        } else {
            hideGboardVoiceUi();
            detachStopOverlay();
        }
    }

    private static void onVoiceUndo() {
        dbg("voice undo");
        cancelCurrentSession();
        toast("已撤回本次语音输入");
    }

    private static void onVoiceSend() {
        dbg("voice send recording=" + sRecording);
        if (sRecording) {
            if (sStopOverlay instanceof VoiceOverlayView) {
                ((VoiceOverlayView) sStopOverlay).setProcessing();
            }
            stopAndTranscribe();
        } else if (sProcessing) {
            toast("正在识别，请稍候");
        }
    }

    private static boolean startRecordingNow(Context ctx, AsrConfig cfg) {
        sStarting = false;
        AudioRecord rec = createAudioRecord();
        if (rec == null) {
            dbg("startRecording AudioRecord null");
            hideGboardVoiceUi();
            detachStopOverlay();
            toast("无法初始化麦克风（设备不支持 16 kHz 单声道录音）");
            return false;
        }
        try {
            rec.startRecording();
            if (rec.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                rec.release();
                hideGboardVoiceUi();
                detachStopOverlay();
                toast("麦克风启动失败");
                return false;
            }
        } catch (Throwable t) {
            Log.e(TAG, "startRecording failed", t);
            try { rec.release(); } catch (Throwable ignored) {}
            hideGboardVoiceUi();
            detachStopOverlay();
            toast("麦克风启动失败：" + AsrHttp.shorten(t.getMessage(), 80));
            return false;
        }
        synchronized (RECORD_LOCK) {
            sPcm = new ByteArrayOutputStream(64000);
        }
        sRecord = rec;
        sRecordStart = SystemClock.elapsedRealtime();
        sSpeechStart = 0;
        sLastVoice = 0;
        sSpeechDetected = false;
        sRecording = true;
        Thread t = new Thread(new Recorder(rec, cfg), "YGAsr-Recorder");
        t.setPriority(Thread.MAX_PRIORITY - 1);
        sRecordThread = t;
        t.start();
        vibrate(25);
        toast("按住空格说话，松手结束");
        Log.i(TAG, "recording started");
        dbg("startRecording success");
        return true;
    }

    private static AudioRecord createAudioRecord() {
        int[] sources = new int[] {MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC};
        for (int source : sources) {
            try {
                int min = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
                if (min <= 0) continue;
                AudioRecord r = new AudioRecord(source, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT, Math.max(min * 2, 6400));
                if (r.getState() == AudioRecord.STATE_INITIALIZED) return r;
                r.release();
            } catch (Throwable t) {
                Log.w(TAG, "AudioRecord init failed for source " + source, t);
            }
        }
        return null;
    }

    private static final class Recorder implements Runnable {
        private final AudioRecord rec;
        private final AsrConfig cfg;

        Recorder(AudioRecord rec, AsrConfig cfg) {
            this.rec = rec;
            this.cfg = cfg;
        }

        @Override
        public void run() {
            short[] buf = new short[1600]; // 100 ms at 16 kHz
            try {
                while (sRecording) {
                    int n = rec.read(buf, 0, buf.length);
                    if (n <= 0) {
                        if (n == AudioRecord.ERROR_INVALID_OPERATION || n == AudioRecord.ERROR_BAD_VALUE || n == AudioRecord.ERROR_DEAD_OBJECT) {
                            break;
                        }
                        sleepQuietly(10);
                        continue;
                    }
                    synchronized (RECORD_LOCK) {
                        if (sRecording && sPcm != null) {
                            for (int i = 0; i < n; i++) {
                                short s = buf[i];
                                sPcm.write(s & 0xff);
                                sPcm.write((s >>> 8) & 0xff);
                            }
                        }
                    }
                    double sum = 0;
                    for (int i = 0; i < n; i++) {
                        double v = buf[i];
                        sum += v * v;
                    }
                    int rms = (int) Math.sqrt(sum / Math.max(1, n));
                    long now = SystemClock.elapsedRealtime();
                    if (rms >= cfg.vadRms) {
                        if (!sSpeechDetected) {
                            sSpeechDetected = true;
                            sSpeechStart = now;
                            Log.d(TAG, "speech detected at " + (now - sRecordStart) + " ms, rms=" + rms);
                        }
                        sLastVoice = now;
                    }
                    long duration = now - sRecordStart;
                    if (duration >= cfg.maxRecordSec * 1000L) {
                        Log.i(TAG, "auto stop: max duration");
                        postStop();
                        break;
                    }
                    if (cfg.silenceMs > 0 && sSpeechDetected && now - sLastVoice >= cfg.silenceMs) {
                        Log.i(TAG, "auto stop: silence after speech");
                        postStop();
                        break;
                    }
                }
            } catch (Throwable t) {
                Log.e(TAG, "recorder failed", t);
                if (sRecording) {
                    toast("录音出错：" + AsrHttp.shorten(t.getMessage(), 80));
                    postCancel();
                }
            }
        }
    }

    private static void sleepQuietly(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
    }

    private static void postStop() {
        handler().post(new Runnable() {
            @Override public void run() {
                if (sStopOverlay instanceof VoiceOverlayView) {
                    ((VoiceOverlayView) sStopOverlay).setProcessing();
                }
                stopAndTranscribe();
            }
        });
    }

    private static void postCancel() {
        handler().post(new Runnable() {
            @Override public void run() { cancelRecording(); }
        });
    }

    private static void stopAndTranscribe() {
        dbg("stopAndTranscribe enter rec=" + sRecording + " proc=" + sProcessing);
        if (!sRecording) return;
        final AudioRecord rec = sRecord;
        final Thread rt = sRecordThread;
        final ByteArrayOutputStream pcm;
        synchronized (RECORD_LOCK) {
            sRecording = false;
            pcm = sPcm;
            sPcm = null;
        }
        sRecord = null;
        sRecordThread = null;
        sStopArmed = false;
        final Context ctx = sAppContext;
        if (ctx == null) {
            cleanupRecorder(rec, rt, false);
            return;
        }
        final AsrConfig cfg = AsrConfig.load(ctx);
        sProcessing = true;
        final int token = sStartToken;
        executor().execute(new Runnable() {
            @Override public void run() {
                try {
                    if (rt != null) {
                        try { rt.join(1300); } catch (InterruptedException ignored) {}
                    }
                    cleanupRecorder(rec, rt, true);
                    byte[] raw;
                    synchronized (RECORD_LOCK) {
                        raw = pcm != null ? pcm.toByteArray() : new byte[0];
                    }
                    if (raw.length < SAMPLE_RATE) { // under ~0.5 s of PCM16
                        finishError("录音太短", token);
                        return;
                    }
                    byte[] wav = AsrHttp.buildWav(raw, SAMPLE_RATE);
                    dbg("ASR request start bytes=" + wav.length + " proto=" + cfg.protocol + " host=" + hostOf(cfg.url));
                    String text = AsrHttp.transcribe(cfg, wav);
                    dbg("ASR request done chars=" + (text == null ? 0 : text.length()));
                    text = text == null ? "" : text.trim();
                    if (text.isEmpty()) {
                        finishError("没有识别到文字", token);
                        return;
                    }
                    if (cfg.appendSpace) text = text + " ";
                    final String result = text;
                    handler().post(new Runnable() {
                        @Override public void run() {
                            if (token != sStartToken || sService == null) {
                                dbg("discard ASR result for cancelled session");
                                return;
                            }
                            sProcessing = false;
                            // 不展示预览：识别成功后直接写入当前输入框并收起面板。
                            commitText(result);
                        }
                    });
                } catch (Throwable t) {
                    Log.e(TAG, "ASR request failed", t);
                    dbg("ASR request failed: " + t);
                    finishError(AsrHttp.shorten(t.getMessage(), 180), token);
                }
            }
        });
    }

    private static String hostOf(String url) {
        try {
            return new java.net.URL(url).getHost();
        } catch (Throwable t) {
            return "?";
        }
    }

    private static void cleanupRecorder(final AudioRecord rec, Thread rt, boolean stopFirst) {
        if (rec == null) return;
        if (stopFirst) {
            try { rec.stop(); } catch (Throwable ignored) {}
        }
        try { rec.release(); } catch (Throwable ignored) {}
    }

    private static void cancelRecording() {
        dbg("cancelRecording enter rec=" + sRecording + " proc=" + sProcessing);
        hideGboardVoiceUi();
        detachStopOverlay();
        if (!sRecording) return;
        final AudioRecord rec = sRecord;
        final Thread rt = sRecordThread;
        synchronized (RECORD_LOCK) {
            sRecording = false;
            sPcm = null;
        }
        sRecord = null;
        sRecordThread = null;
        sStopArmed = false;
        executor().execute(new Runnable() {
            @Override public void run() {
                if (rt != null) {
                    try { rt.join(1200); } catch (InterruptedException ignored) {}
                }
                try { if (rec != null) rec.stop(); } catch (Throwable ignored) {}
                try { if (rec != null) rec.release(); } catch (Throwable ignored) {}
            }
        });
        Log.i(TAG, "recording cancelled");
    }

    private static void finishError(final String msg, final int token) {
        handler().post(new Runnable() {
            @Override public void run() {
                if (token != sStartToken) return;
                hideGboardVoiceUi();
                detachStopOverlay();
                        sProcessing = false;
                dbg("finishError: " + msg);
                toast("识别失败：" + msg);
            }
        });
    }

    private static void commitText(String text) {
        dbg("commitText chars=" + text.length());
        hideGboardVoiceUi();
        detachStopOverlay();
        InputMethodService svc = sService;
        if (svc == null) {
            toast("ggboard 已断开，识别结果：" + AsrHttp.shorten(text, 60));
            return;
        }
        InputConnection ic = svc.getCurrentInputConnection();
        if (ic == null) {
            toast("当前没有可输入的输入框");
            return;
        }
        boolean ok = ic.commitText(text, 1);
        if (ok) {
            Log.i(TAG, "committed " + text.length() + " chars");
            toast("已输入：" + AsrHttp.shorten(text, 24));
        } else {
            toast("文字写入输入框失败");
        }
    }

    private static void openSettings(Context ctx) {
        try {
            Intent i = new Intent();
            i.setClassName(ctx.getPackageName(), "com.google.android.inputmethod.latin.asr.AsrSettingsActivity");
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            ctx.startActivity(i);
        } catch (Throwable t) {
            Log.e(TAG, "cannot open settings", t);
            toast("请从桌面打开“ggboard 设置”");
        }
    }

    private static void vibrate(int ms) {
        Context ctx = sAppContext;
        if (ctx == null) return;
        try {
            Vibrator v = (Vibrator) ctx.getSystemService(Context.VIBRATOR_SERVICE);
            if (v != null && v.hasVibrator()) {
                if (Build.VERSION.SDK_INT >= 26) {
                    v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE));
                } else {
                    v.vibrate(ms);
                }
            }
        } catch (Throwable ignored) {}
    }

    public static void toast(final String msg) {
        final Context ctx = sAppContext;
        if (ctx == null) return;
        Runnable r = new Runnable() {
            @Override public void run() {
                try { Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show(); } catch (Throwable ignored) {}
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) r.run();
        else handler().post(r);
    }
}
