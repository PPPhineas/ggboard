package com.google.android.inputmethod.latin.asr;

import android.Manifest;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.FileObserver;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Log;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewParent;
import android.widget.HorizontalScrollView;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Enhances Gboard's native clipboard/screenshot UX:
 * 1) Keeps persistent MediaStore + FileObserver watchers for the IME lifetime and runs a
 *    fast catch-up query on keyboard open / input start, bypassing Android/MagicOS's ~10s
 *    MediaProvider observer batching delay and ClipboardExtension idle unloads.
 * 2) Attaches swipe-to-dismiss (left / right / up) onto suggestion-bar clipboard &
 *    screenshot chips (disallowing HorizontalScrollView intercept on ACTION_DOWN) so users
 *    can clear the suggestion bar back to the toolbar with one swipe.
 */
public final class ClipboardEnhancer {
    private static final String TAG = "YGClipboard";
    private static final long RECENT_WINDOW_SEC = 120L;
    private static final int DISMISS_REASON_SWIPE = 9;
    private static final long MAX_LOG_BYTES = 16384L;

    private static volatile Context sAppContext;
    private static volatile boolean sWindowShown;
    private static volatile String sLastDeliveredPath;
    private static Handler sMain;
    private static ExecutorService sExecutor;
    private static ContentObserver sMediaObserver;
    private static final List<FileObserver> sFileObservers = new ArrayList<>();
    private static Runnable sPendingCatchUp;
    private static Runnable sRetryCatchUp;

    private ClipboardEnhancer() {}

    private static void dbg(String msg) {
        Log.i(TAG, msg);
        Context ctx = sAppContext;
        if (ctx == null) return;
        try {
            File dir = ctx.getExternalFilesDir(null);
            if (dir == null) return;
            if (!dir.exists()) dir.mkdirs();
            File f = new File(dir, "ggboard_clip.log");
            boolean append = !f.exists() || f.length() < MAX_LOG_BYTES;
            String line = System.currentTimeMillis() + " " + msg + "\n";
            synchronized (ClipboardEnhancer.class) {
                FileOutputStream out = new FileOutputStream(f, append);
                try {
                    out.write(line.getBytes(StandardCharsets.UTF_8));
                } finally {
                    out.close();
                }
            }
        } catch (Throwable ignored) {}
    }

    private static Handler mainHandler() {
        if (sMain == null) sMain = new Handler(Looper.getMainLooper());
        return sMain;
    }

    private static ExecutorService executor() {
        if (sExecutor == null) {
            synchronized (ClipboardEnhancer.class) {
                if (sExecutor == null) sExecutor = Executors.newSingleThreadExecutor();
            }
        }
        return sExecutor;
    }

    public static void attach(Context appContext) {
        if (appContext == null) return;
        sAppContext = appContext.getApplicationContext();
        mainHandler();
        registerPersistentObserver(sAppContext);
        registerFileObservers(sAppContext);
        dbg("attach mediaObs=" + (sMediaObserver != null) + " fileObs=" + sFileObservers.size());
    }

    public static void detach() {
        sWindowShown = false;
        cancelPendingCatchUp();
        Context ctx = sAppContext;
        ContentObserver obs = sMediaObserver;
        sMediaObserver = null;
        if (ctx != null && obs != null) {
            try {
                ctx.getContentResolver().unregisterContentObserver(obs);
            } catch (Throwable ignored) {}
        }
        synchronized (sFileObservers) {
            for (FileObserver fo : sFileObservers) {
                try { fo.stopWatching(); } catch (Throwable ignored) {}
            }
            sFileObservers.clear();
        }
    }

    public static void onWindowShown() {
        sWindowShown = true;
        Context ctx = sAppContext;
        if (ctx != null) {
            if (sMediaObserver == null) registerPersistentObserver(ctx);
            if (sFileObservers.isEmpty()) registerFileObservers(ctx);
        }
        dbg("windowShown");
        scheduleCatchUp(60L, 0);
    }

    public static void onWindowHidden() {
        sWindowShown = false;
        cancelPendingCatchUp();
    }

    private static boolean hasReadImagesPermission(Context ctx) {
        if (ctx == null) return false;
        String perm = Build.VERSION.SDK_INT >= 33
                ? Manifest.permission.READ_MEDIA_IMAGES
                : Manifest.permission.READ_EXTERNAL_STORAGE;
        try {
            return ctx.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    private static void registerPersistentObserver(Context ctx) {
        if (ctx == null || sMediaObserver != null || !hasReadImagesPermission(ctx)) return;
        try {
            ContentObserver obs = new ContentObserver(mainHandler()) {
                @Override
                public void onChange(boolean selfChange, Uri uri) {
                    if (sWindowShown) {
                        scheduleCatchUp(60L, 0);
                    }
                }
            };
            ctx.getContentResolver().registerContentObserver(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, obs);
            sMediaObserver = obs;
        } catch (Throwable t) {
            dbg("register mediaObs err=" + t.getClass().getSimpleName());
        }
    }

    @SuppressWarnings("deprecation")
    private static void registerFileObservers(Context ctx) {
        if (ctx == null || !hasReadImagesPermission(ctx)) return;
        synchronized (sFileObservers) {
            if (!sFileObservers.isEmpty()) return;
            File ext = Environment.getExternalStorageDirectory();
            File[] dirs = new File[]{
                    new File(ext, "Pictures/Screenshots"),
                    new File(ext, "DCIM/Screenshots")
            };
            int mask = FileObserver.CREATE | FileObserver.CLOSE_WRITE | FileObserver.MOVED_TO;
            for (File dir : dirs) {
                if (!dir.isDirectory()) continue;
                try {
                    FileObserver fo = new FileObserver(dir.getAbsolutePath(), mask) {
                        @Override
                        public void onEvent(int event, String path) {
                            if (path == null || !isScreenshotPath(path)) return;
                            if (sWindowShown) {
                                dbg("fileObs event=" + event + " file=" + path);
                                scheduleCatchUp(100L, 0);
                                scheduleFollowUp(400L);
                            }
                        }
                    };
                    fo.startWatching();
                    sFileObservers.add(fo);
                } catch (Throwable t) {
                    dbg("fileObs err=" + t.getClass().getSimpleName() + " dir=" + dir.getName());
                }
            }
        }
    }

    private static void cancelPendingCatchUp() {
        if (sMain != null) {
            if (sPendingCatchUp != null) sMain.removeCallbacks(sPendingCatchUp);
            if (sRetryCatchUp != null) sMain.removeCallbacks(sRetryCatchUp);
        }
        sPendingCatchUp = null;
        sRetryCatchUp = null;
    }

    private static void scheduleFollowUp(long delayMs) {
        final Context ctx = sAppContext;
        if (ctx == null || !hasReadImagesPermission(ctx)) return;
        if (sRetryCatchUp != null && sMain != null) sMain.removeCallbacks(sRetryCatchUp);
        Runnable task = new Runnable() {
            @Override
            public void run() {
                if (sRetryCatchUp == this) sRetryCatchUp = null;
                if (!sWindowShown) return;
                executor().execute(new Runnable() {
                    @Override
                    public void run() {
                        queryAndDeliverLatestScreenshot(ctx, 1);
                    }
                });
            }
        };
        sRetryCatchUp = task;
        mainHandler().postDelayed(task, delayMs);
    }

    private static void scheduleCatchUp(long delayMs, final int retry) {
        if (sPendingCatchUp != null && sMain != null) sMain.removeCallbacks(sPendingCatchUp);
        sPendingCatchUp = null;
        final Context ctx = sAppContext;
        if (ctx == null || !hasReadImagesPermission(ctx)) return;
        Runnable task = new Runnable() {
            @Override
            public void run() {
                if (sPendingCatchUp == this) sPendingCatchUp = null;
                if (!sWindowShown) return;
                executor().execute(new Runnable() {
                    @Override
                    public void run() {
                        queryAndDeliverLatestScreenshot(ctx, retry);
                    }
                });
            }
        };
        sPendingCatchUp = task;
        mainHandler().postDelayed(task, delayMs);
    }

    private static void queryAndDeliverLatestScreenshot(final Context ctx, final int retry) {
        if (!sWindowShown || !hasReadImagesPermission(ctx)) return;
        long nowSec = System.currentTimeMillis() / 1000L;
        long cutoffSec = nowSec - RECENT_WINDOW_SEC;
        String[] projection = Build.VERSION.SDK_INT >= 29
                ? new String[]{
                        MediaStore.Images.Media._ID,
                        MediaStore.Images.Media.DATA,
                        MediaStore.Images.Media.DATE_ADDED,
                        MediaStore.MediaColumns.IS_PENDING
                }
                : new String[]{
                        MediaStore.Images.Media._ID,
                        MediaStore.Images.Media.DATA,
                        MediaStore.Images.Media.DATE_ADDED
                };
        Cursor cursor = null;
        long foundId = -1L;
        String foundPath = null;
        try {
            ContentResolver cr = ctx.getContentResolver();
            cursor = cr.query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    projection,
                    MediaStore.Images.Media.DATE_ADDED + " >= ?",
                    new String[]{String.valueOf(cutoffSec)},
                    MediaStore.Images.Media.DATE_ADDED + " DESC");
            if (cursor != null) {
                int idCol = cursor.getColumnIndex(MediaStore.Images.Media._ID);
                int dataCol = cursor.getColumnIndex(MediaStore.Images.Media.DATA);
                int pendingCol = Build.VERSION.SDK_INT >= 29
                        ? cursor.getColumnIndex(MediaStore.MediaColumns.IS_PENDING) : -1;
                int checked = 0;
                while (cursor.moveToNext() && checked < 5) {
                    checked++;
                    if (pendingCol >= 0 && cursor.getInt(pendingCol) != 0) continue;
                    String path = dataCol >= 0 ? cursor.getString(dataCol) : null;
                    if (!isScreenshotPath(path)) continue;
                    foundId = idCol >= 0 ? cursor.getLong(idCol) : -1L;
                    foundPath = path;
                    break;
                }
            }
        } catch (Throwable t) {
            dbg("query err=" + t.getClass().getSimpleName() + ":" + t.getMessage());
            return;
        } finally {
            if (cursor != null) {
                try { cursor.close(); } catch (Throwable ignored) {}
            }
        }

        if (foundId < 0 || foundPath == null) return;
        if (foundPath.equals(sLastDeliveredPath)) return;

        final long itemId = foundId;
        final String itemPath = foundPath;
        final Uri itemUri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, itemId);
        mainHandler().post(new Runnable() {
            @Override
            public void run() {
                if (!sWindowShown) return;
                deliverToClipboardDataHandler(ctx, itemUri, itemPath, itemId, retry);
            }
        });
    }

    private static Object getFieldValue(Object target, String fieldName) throws Exception {
        Class<?> c = target.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(fieldName);
                f.setAccessible(true);
                return f.get(target);
            } catch (NoSuchFieldException ignored) {
                c = c.getSuperclass();
            }
        }
        throw new NoSuchFieldException(fieldName + " on " + target.getClass().getName());
    }

    private static void deliverToClipboardDataHandler(
            Context ctx, Uri itemUri, String itemPath, long itemId, int retry) {
        try {
            Class<?> mmClass = Class.forName("com.google.android.libraries.inputmethod.module.ModuleManager");
            Object mm = mmClass.getMethod("getInstance", Context.class).invoke(null, ctx);
            if (mm == null) return;
            Class<?> fpeClass = Class.forName("fpe");
            Object ext = mmClass.getMethod("a", Class.class).invoke(mm, fpeClass);
            if (ext == null) {
                ext = mmClass.getMethod("b", Class.class).invoke(mm, fpeClass);
            }
            if (ext == null) {
                dbg("deliver ext=null retry=" + retry);
                if (retry == 0 && sWindowShown) scheduleCatchUp(250L, 1);
                return;
            }
            Object fok = getFieldValue(ext, "f");
            if (fok == null) {
                dbg("deliver fok=null");
                return;
            }
            Object lastHandled = getFieldValue(fok, "q");
            if (itemPath.equals(lastHandled)) {
                sLastDeliveredPath = itemPath;
                return;
            }
            Object observer = getFieldValue(fok, "p");
            if (observer instanceof ContentObserver) {
                sLastDeliveredPath = itemPath;
                ((ContentObserver) observer).onChange(false, itemUri);
                dbg("deliver ok id=" + itemId);
            } else {
                dbg("deliver observer=null retry=" + retry);
                if (retry == 0 && sWindowShown) scheduleCatchUp(250L, 1);
            }
        } catch (Throwable t) {
            dbg("deliver err=" + t.getClass().getSimpleName() + ":" + t.getMessage());
        }
    }

    static boolean isScreenshotPath(String path) {
        if (path == null || path.isEmpty()) return false;
        String lower = path.toLowerCase(Locale.US);
        return lower.contains("screenshot")
                && !lower.contains("pending")
                && !lower.contains("trashed");
    }

    // ---------------------------------------------------------------------
    // Swipe-to-dismiss for suggestion-bar clipboard & screenshot chips
    // ---------------------------------------------------------------------

    /**
     * Hooked from Lfmw;->b(...) (AutoPasteSuggestionHelper.createProactiveSuggestions)
     * right before the chip list is handed to the suggestion strip builder.
     */
    public static void attachSwipeToDismiss(final Object helper, List<?> views) {
        if (helper == null || views == null || views.isEmpty()) return;
        int attached = 0;
        for (int i = 0; i < views.size(); i++) {
            Object item = views.get(i);
            if (!(item instanceof View)) continue;
            final View chip = (View) item;
            chip.animate().cancel();
            chip.setTranslationX(0f);
            chip.setTranslationY(0f);
            chip.setAlpha(1f);
            final SwipeDismissTouchListener listener =
                    new SwipeDismissTouchListener(helper, chip, chip.getContext());
            chip.setOnTouchListener(listener);
            // Also intercept touches on the suggestion bar's LinearLayout/HorizontalScrollView
            // once attached, so swiping slightly outside the chip or inside HorizontalScrollView works.
            chip.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                private View boundStrip;
                @Override
                public void onViewAttachedToWindow(View v) {
                    ViewParent p = v.getParent();
                    while (p instanceof View) {
                        View pv = (View) p;
                        if (pv instanceof HorizontalScrollView) {
                            pv.setOnTouchListener(listener);
                            boundStrip = pv;
                            break;
                        }
                        p = pv.getParent();
                    }
                }
                @Override
                public void onViewDetachedFromWindow(View v) {
                    if (boundStrip != null) {
                        boundStrip.setOnTouchListener(null);
                        boundStrip = null;
                    }
                }
            });
            attached++;
        }
        dbg("attachSwipe count=" + attached);
    }

    static boolean shouldDismissSwipe(float dx, float dy, int axis, float threshX, float threshY) {
        if (axis == 1) {
            return Math.abs(dx) >= threshX;
        }
        if (axis == 2) {
            return dy <= -threshY;
        }
        return false;
    }

    private static float dp(Context ctx, float value) {
        float density = ctx != null ? ctx.getResources().getDisplayMetrics().density : 3f;
        return value * density;
    }

    private static void requestParentsDisallowIntercept(View v, boolean disallow) {
        if (v == null) return;
        ViewParent p = v.getParent();
        int depth = 0;
        while (p != null && depth < 6) {
            p.requestDisallowInterceptTouchEvent(disallow);
            p = p.getParent();
            depth++;
        }
    }

    private static void dismissHelper(Object helper) {
        if (helper == null) return;
        try {
            helper.getClass().getMethod("d", int.class).invoke(helper, DISMISS_REASON_SWIPE);
            dbg("dismiss ok");
        } catch (Throwable t) {
            dbg("dismiss err=" + t.getClass().getSimpleName() + ":" + t.getMessage());
        }
    }

    private static final class SwipeDismissTouchListener implements View.OnTouchListener {
        private final Object helper;
        private final View targetChip;
        private final int touchSlop;
        private float downX;
        private float downY;
        private boolean dragging;
        private int axis; // 0=none, 1=horizontal, 2=upward
        private boolean dismissed;

        SwipeDismissTouchListener(Object helper, View targetChip, Context ctx) {
            this.helper = helper;
            this.targetChip = targetChip;
            int slop = ctx != null ? ViewConfiguration.get(ctx).getScaledTouchSlop() : 24;
            this.touchSlop = Math.max(slop / 2, 10);
        }

        @Override
        public boolean onTouch(final View v, MotionEvent ev) {
            if (dismissed || targetChip == null || ev == null) return false;
            int action = ev.getActionMasked();
            switch (action) {
                case MotionEvent.ACTION_DOWN:
                    downX = ev.getRawX();
                    downY = ev.getRawY();
                    dragging = false;
                    axis = 0;
                    // Disallow HorizontalScrollView interception immediately on DOWN so
                    // horizontal swipes reach our MOVE handler instead of getting stolen.
                    requestParentsDisallowIntercept(targetChip, true);
                    return v != targetChip;
                case MotionEvent.ACTION_MOVE: {
                    float dx = ev.getRawX() - downX;
                    float dy = ev.getRawY() - downY;
                    if (!dragging) {
                        if (Math.abs(dx) > touchSlop || dy < -touchSlop) {
                            dragging = true;
                            axis = (dy < -touchSlop && Math.abs(dy) > Math.abs(dx) * 1.1f) ? 2 : 1;
                            requestParentsDisallowIntercept(targetChip, true);
                            targetChip.setPressed(false);
                            targetChip.cancelLongPress();
                        } else {
                            return v != targetChip;
                        }
                    }
                    Context ctx = targetChip.getContext();
                    float threshX = Math.max(dp(ctx, 32f),
                            Math.min(dp(ctx, 64f), targetChip.getWidth() > 0 ? targetChip.getWidth() * 0.24f : dp(ctx, 48f)));
                    float threshY = dp(ctx, 18f);
                    if (axis == 1) {
                        targetChip.setTranslationX(dx);
                        targetChip.setTranslationY(0f);
                        float alpha = Math.max(0.15f, 1f - Math.abs(dx) / (threshX * 1.5f));
                        targetChip.setAlpha(alpha);
                    } else {
                        float clampedY = Math.min(0f, dy);
                        targetChip.setTranslationX(0f);
                        targetChip.setTranslationY(clampedY);
                        float alpha = Math.max(0.15f, 1f - Math.abs(clampedY) / (threshY * 1.6f));
                        targetChip.setAlpha(alpha);
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    requestParentsDisallowIntercept(targetChip, false);
                    if (!dragging) return v != targetChip;
                    targetChip.setPressed(false);
                    float dx = ev.getRawX() - downX;
                    float dy = ev.getRawY() - downY;
                    Context ctx = targetChip.getContext();
                    float threshX = Math.max(dp(ctx, 32f),
                            Math.min(dp(ctx, 64f), targetChip.getWidth() > 0 ? targetChip.getWidth() * 0.24f : dp(ctx, 48f)));
                    float threshY = dp(ctx, 18f);
                    boolean shouldDismiss = action == MotionEvent.ACTION_UP
                            && shouldDismissSwipe(dx, dy, axis, threshX, threshY);
                    dragging = false;
                    if (shouldDismiss) {
                        dismissed = true;
                        dbg("swipe dismiss axis=" + axis + " dx=" + (int) dx + " dy=" + (int) dy);
                        try {
                            targetChip.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                        } catch (Throwable ignored) {}
                        float targetX = axis == 1 ? (dx >= 0f ? dp(ctx, 180f) : -dp(ctx, 180f)) : 0f;
                        float targetY = axis == 2 ? -dp(ctx, 64f) : 0f;
                        targetChip.animate()
                                .translationX(targetX)
                                .translationY(targetY)
                                .alpha(0f)
                                .setDuration(80L)
                                .start();
                        // Guaranteed dismissal on main thread even if view animation is interrupted.
                        mainHandler().postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                dismissHelper(helper);
                            }
                        }, 85L);
                    } else {
                        targetChip.animate()
                                .translationX(0f)
                                .translationY(0f)
                                .alpha(1f)
                                .setDuration(110L)
                                .start();
                    }
                    return true;
                }
                default:
                    return dragging;
            }
        }
    }
}
