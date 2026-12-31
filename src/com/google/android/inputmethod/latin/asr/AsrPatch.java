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
    private static int sSpacePointerId = MotionEvent.INVALID_POINTER_ID;
    private static boolean sIgnoreUntilFinalUp;
    private static boolean sStopArmed;
    private static boolean sCancelInject;
    private static int sSwipeFocus = VoiceOverlayView.ACTION_SEND;
    private static java.lang.reflect.Field sSoftKeyExtraTouchField;
    private static boolean sSoftKeyExtraTouchFieldResolved;
    private static int sSpaceKeyId;
    private static boolean sSpaceKeyIdResolved;
    private static WeakReference<View> sLastMainKeyboard;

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
        ClipboardEnhancer.attach(sAppContext);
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
        sSpaceDown = false;
        sSpacePointerId = MotionEvent.INVALID_POINTER_ID;
        sIgnoreUntilFinalUp = false;
        cancelRecording();
        ClipboardEnhancer.detach();
        sService = null;
        Log.i(TAG, "detached");
    }

    /** Called when the IME window is shown. */
    public static void onWindowShown() {
        ClipboardEnhancer.onWindowShown();
    }

    /** Called when the IME window is hidden. */
    public static void onWindowHidden() {
        dbg("windowHidden recording=" + sRecording + " processing=" + sProcessing + " triggered=" + sLongPressTriggered + " armed=" + sLongPressArmed);
        ClipboardEnhancer.onWindowHidden();
        sStartToken++;
        sStarting = false;
        sProcessing = false;
        hideGboardVoiceUi();
        detachStopOverlay();
        clearLongPress();
        sLongPressTriggered = false;
        sStopArmed = false;
        sSpaceDown = false;
        sSpacePointerId = MotionEvent.INVALID_POINTER_ID;
        sIgnoreUntilFinalUp = false;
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
                    int pIdx = sSpacePointerId != MotionEvent.INVALID_POINTER_ID
                            ? ev.findPointerIndex(sSpacePointerId) : 0;
                    if (action == MotionEvent.ACTION_MOVE) {
                        // DeepSeek 风格：按住空格向上滑动进入取消区，回滑恢复发送。
                        if (pIdx >= 0) updateSwipeCancel(keyboard, ev.getY(pIdx));
                    } else if (action == MotionEvent.ACTION_POINTER_UP) {
                        int upIdx = ev.getActionIndex();
                        if (ev.getPointerId(upIdx) == sSpacePointerId) {
                            boolean hasOtherPointer = ev.getPointerCount() > 1;
                            updateSwipeCancel(keyboard, ev.getY(upIdx));
                            sLongPressTriggered = false;
                            sStopArmed = false;
                            sSpaceDown = false;
                            sSpacePointerId = MotionEvent.INVALID_POINTER_ID;
                            if (sSwipeFocus == VoiceOverlayView.ACTION_UNDO) {
                                cancelCurrentSession();
                                toast("已取消本次语音输入");
                            } else {
                                if (sStopOverlay instanceof VoiceOverlayView) {
                                    ((VoiceOverlayView) sStopOverlay).setProcessing();
                                }
                                stopAndTranscribe();
                            }
                            sIgnoreUntilFinalUp = hasOtherPointer;
                        }
                    } else if (action == MotionEvent.ACTION_UP) {
                        updateSwipeCancel(keyboard, pIdx >= 0 ? ev.getY(pIdx) : ev.getY());
                        sLongPressTriggered = false;
                        sStopArmed = false;
                        sSpaceDown = false;
                        sSpacePointerId = MotionEvent.INVALID_POINTER_ID;
                        sIgnoreUntilFinalUp = false;
                        if (sSwipeFocus == VoiceOverlayView.ACTION_UNDO) {
                            cancelCurrentSession();
                            toast("已取消本次语音输入");
                        } else {
                            // “松手发送”：松开空格立即结束录音并进入识别。
                            if (sStopOverlay instanceof VoiceOverlayView) {
                                ((VoiceOverlayView) sStopOverlay).setProcessing();
                            }
                            stopAndTranscribe();
                        }
                    } else if (action == MotionEvent.ACTION_CANCEL) {
                        sLongPressTriggered = false;
                        sStopArmed = false;
                        sSpaceDown = false;
                        sSpacePointerId = MotionEvent.INVALID_POINTER_ID;
                        sIgnoreUntilFinalUp = false;
                        cancelCurrentSession();
                    }
                    return true;
                }
                // A new tap while recording: only a tap on Space stops the recording.
                if (action == MotionEvent.ACTION_DOWN) {
                    sIgnoreUntilFinalUp = false;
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

            if (sIgnoreUntilFinalUp) {
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    sIgnoreUntilFinalUp = false;
                }
                if (action != MotionEvent.ACTION_DOWN) {
                    return true;
                }
                sIgnoreUntilFinalUp = false;
            }

            switch (action) {
                case MotionEvent.ACTION_DOWN:
                    clearLongPress();
                    sLongPressTriggered = false;
                    sStopArmed = false;
                    sSpaceDown = false;
                    sSpacePointerId = MotionEvent.INVALID_POINTER_ID;
                    sIgnoreUntilFinalUp = false;
                    boolean onSpace = ev.getPointerCount() == 1 && isOnSpace(keyboard, ev.getX(), ev.getY());
                    dbg("down onSpace=" + onSpace);
                    if (onSpace) {
                        // 关键：空格 DOWN 由 ggboard 完全接管，不再交给 Gboard。
                        // Gboard 从未收到 DOWN，就不可能启动它自带的长按切换语言/光标手势；
                        // 快速轻点时在 UP 再补发一对合成的 DOWN/UP，让 Gboard 正常输入空格/选词。
                        armSpaceGesture(keyboard, ev.getPointerId(0), ev.getX(), ev.getY());
                        return true;
                    }
                    return false;
                case MotionEvent.ACTION_POINTER_DOWN: {
                    int idx = ev.getActionIndex();
                    if (!sSpaceDown) {
                        float px = ev.getX(idx);
                        float py = ev.getY(idx);
                        if (isOnSpace(keyboard, px, py)) {
                            // 双指快打交叠：前一根手指尚未抬起时另一根手指已按到空格。
                            // 先帮 Gboard 正常收尾前指（让前一个字母上屏），再由 ggboard 接管空格手势，
                            // 绝不把空格的 POINTER_DOWN 透传给 Gboard。
                            finishOtherPointersForGboard(keyboard, ev, idx);
                            armSpaceGesture(keyboard, ev.getPointerId(idx), px, py);
                            dbg("pointer_down onSpace intercepted");
                            return true;
                        }
                        return false;
                    }
                    // 已经按住空格时又按下另一根手指：取消长按定时，避免误触录音，事件继续吞掉。
                    if (sLongPressArmed) {
                        clearLongPress();
                    }
                    return true;
                }
                case MotionEvent.ACTION_MOVE:
                    if (!sSpaceDown) return false;
                    if (sLongPressArmed) {
                        int pIdx = sSpacePointerId != MotionEvent.INVALID_POINTER_ID
                                ? ev.findPointerIndex(sSpacePointerId) : 0;
                        if (pIdx < 0) {
                            clearLongPress();
                        } else {
                            float dx = ev.getX(pIdx) - sDownX;
                            float dy = ev.getY(pIdx) - sDownY;
                            if (dx * dx + dy * dy > (float) (sTouchSlop * 2) * (sTouchSlop * 2)) {
                                clearLongPress();
                            }
                        }
                    }
                    // 手指仍属于空格手势：MOVE 全部吞掉，不能漏给 Gboard 的原生手势识别器。
                    return true;
                case MotionEvent.ACTION_POINTER_UP: {
                    if (!sSpaceDown) return false;
                    int upIdx = ev.getActionIndex();
                    int upPid = ev.getPointerId(upIdx);
                    if (upPid != sSpacePointerId) {
                        // 抬起的是已由 finishOtherPointersForGboard 收尾过的非空格手指，直接忽略。
                        return true;
                    }
                    boolean tap = sLongPressArmed && !sLongPressTriggered;
                    sSpaceDown = false;
                    sSpacePointerId = MotionEvent.INVALID_POINTER_ID;
                    // 若此时仍有旧手指未离屏，吞掉其剩余事件直到最终 UP/CANCEL，避免重复上屏。
                    sIgnoreUntilFinalUp = ev.getPointerCount() > 1;
                    clearLongPress();
                    if (sLongPressTriggered) {
                        sLongPressTriggered = false;
                        sStopArmed = false;
                        if (sStarting) {
                            sStartToken++;
                            sStarting = false;
                            hideGboardVoiceUi();
                            detachStopOverlay();
                            toast("按住空格说话，松手结束");
                        }
                        return true;
                    }
                    if (tap) {
                        replaySpaceTap(keyboard, sDownX, sDownY, ev.getMetaState());
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    boolean tap = sSpaceDown && action == MotionEvent.ACTION_UP
                            && sLongPressArmed && !sLongPressTriggered;
                    boolean ownedSpace = sSpaceDown;
                    sSpaceDown = false;
                    sSpacePointerId = MotionEvent.INVALID_POINTER_ID;
                    sIgnoreUntilFinalUp = false;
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
                        replaySpaceTap(keyboard, sDownX, sDownY, ev.getMetaState());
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

    /**
     * DeepSeek 风格上滑取消检测（带滞回防抖）：
     * - 默认在底部区域为“松手发送”，左右晃动完全不受影响；
     * - 手指相对按下起点 sDownY 向上滑动超过 enterUp（约 28% 键盘高，48~80dp）进入红色“松手取消”态；
     * - 向下滑回 exitUp（enterUp * 0.55）以内恢复“松手发送”态，避免临界点抖动。
     */
    private static void updateSwipeCancel(View keyboard, float y) {
        if (keyboard == null) return;
        int kbHeight = keyboard.getHeight();
        if (kbHeight <= 0) return;
        float enterUp = Math.max(dp(keyboard.getContext(), 48),
                Math.min(dp(keyboard.getContext(), 80), kbHeight * 0.28f));
        float exitUp = enterUp * 0.55f;
        float upDist = sDownY - y;

        int nextFocus = sSwipeFocus;
        if (sSwipeFocus != VoiceOverlayView.ACTION_UNDO) {
            if (upDist >= enterUp) {
                nextFocus = VoiceOverlayView.ACTION_UNDO;
            }
        } else {
            if (upDist <= exitUp) {
                nextFocus = VoiceOverlayView.ACTION_SEND;
            }
        }

        if (nextFocus != sSwipeFocus) {
            sSwipeFocus = nextFocus;
            vibrate(nextFocus == VoiceOverlayView.ACTION_UNDO ? 16 : 10);
            if (sStopOverlay instanceof VoiceOverlayView) {
                ((VoiceOverlayView) sStopOverlay).setCancelPending(nextFocus == VoiceOverlayView.ACTION_UNDO);
            }
        }
    }

    private static void postAudioLevel(final float level) {
        handler().post(new Runnable() {
            @Override public void run() {
                if (sRecording && sStopOverlay instanceof VoiceOverlayView) {
                    ((VoiceOverlayView) sStopOverlay).setAudioLevel(level);
                }
            }
        });
    }

    private static void armSpaceGesture(View keyboard, int pointerId, float x, float y) {
        clearLongPress();
        sLongPressTriggered = false;
        sStopArmed = false;
        sSpaceDown = true;
        sSpacePointerId = pointerId;
        sDownTime = SystemClock.uptimeMillis();
        sDownX = x;
        sDownY = y;
        sTouchSlop = ViewConfiguration.get(keyboard.getContext()).getScaledTouchSlop();
        if (sTouchSlop < 8) sTouchSlop = 8;
        AsrConfig c = AsrConfig.load(keyboard.getContext());
        sLongPressTask = new LongPressTask(keyboard);
        sLongPressArmed = true;
        handler().postDelayed(sLongPressTask, c.longPressMs);
    }

    /** 双指交叠按到空格时，把 Gboard 中已按下的前指正常收尾，防止卡键或吞字母。 */
    private static void finishOtherPointersForGboard(View keyboard, MotionEvent ev, int spaceIdx) {
        if (keyboard == null || ev == null) return;
        MotionEvent synth = null;
        try {
            long now = SystemClock.uptimeMillis();
            if (ev.getPointerCount() == 2) {
                int otherIdx = spaceIdx == 0 ? 1 : 0;
                synth = MotionEvent.obtain(ev.getDownTime(), now, MotionEvent.ACTION_UP,
                        ev.getX(otherIdx), ev.getY(otherIdx), ev.getMetaState());
            } else {
                synth = MotionEvent.obtain(ev.getDownTime(), now, MotionEvent.ACTION_CANCEL,
                        ev.getX(), ev.getY(), ev.getMetaState());
            }
            sCancelInject = true;
            try {
                keyboard.dispatchTouchEvent(synth);
            } finally {
                sCancelInject = false;
            }
        } catch (Throwable t) {
            sCancelInject = false;
            Log.w(TAG, "finish other pointers failed", t);
        } finally {
            if (synth != null) synth.recycle();
        }
    }

    /** 轻点空格：向 Gboard 补发一组很短的合成 DOWN/UP，使用原有的空格/候选词处理。 */
    private static void replaySpaceTap(View keyboard, float x, float y, int meta) {
        if (keyboard == null) return;
        MotionEvent down = null, upEvent = null;
        try {
            long now = SystemClock.uptimeMillis();
            down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, meta);
            upEvent = MotionEvent.obtain(now, now + 24, MotionEvent.ACTION_UP, x, y, meta);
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
            if (kb == null || !kb.isAttachedToWindow() || !kb.isShown()) {
                sLongPressArmed = false;
                return;
            }
            onLongPressTimeout(kb);
        }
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
        if (kb != null) {
            sLastMainKeyboard = new WeakReference<>(kb);
        }

        if (sProcessing || sStarting) {
            sLongPressTriggered = false;
            toast(sStarting ? "正在启动语音输入，请稍候" : "正在识别，请稍候");
            return;
        }
        if (!startRecording()) {
            sLongPressTriggered = false;
        }
    }

    /** 用主键盘自身的本地坐标系累加 left/top（含 translation 与滚动补偿），避免窗口缩放错位。 */
    private static Rect computeRectInKeyboard(View view, View kb) {
        if (view == null || kb == null) return null;
        int left = 0, top = 0;
        View cur = view;
        while (cur != null && cur != kb) {
            left += cur.getLeft() + Math.round(cur.getTranslationX());
            top += cur.getTop() + Math.round(cur.getTranslationY());
            ViewParent parent = cur.getParent();
            if (!(parent instanceof View)) return null;
            View pv = (View) parent;
            left -= pv.getScrollX();
            top -= pv.getScrollY();
            cur = pv;
        }
        if (cur != kb) return null;
        return new Rect(left, top, left + view.getWidth(), top + view.getHeight());
    }

    private static int getSoftKeyExtraTouch(View softKeyView) {
        if (softKeyView == null) return 0;
        try {
            if (!sSoftKeyExtraTouchFieldResolved) {
                sSoftKeyExtraTouchFieldResolved = true;
                Class<?> c = softKeyView.getClass();
                while (c != null) {
                    if (c.getName().equals("com.google.android.libraries.inputmethod.widgets.SoftKeyView")) {
                        java.lang.reflect.Field f = c.getField("j");
                        f.setAccessible(true);
                        sSoftKeyExtraTouchField = f;
                        break;
                    }
                    c = c.getSuperclass();
                }
            }
            if (sSoftKeyExtraTouchField != null) {
                int v = sSoftKeyExtraTouchField.getInt(softKeyView);
                return v > 0 ? v : 0;
            }
        } catch (Throwable ignored) {}
        return 0;
    }

    private static int resolveSpaceKeyId(Context ctx) {
        if (!sSpaceKeyIdResolved && ctx != null) {
            sSpaceKeyIdResolved = true;
            try {
                sSpaceKeyId = ctx.getResources().getIdentifier("key_pos_space", "id", ctx.getPackageName());
            } catch (Throwable ignored) {}
        }
        return sSpaceKeyId;
    }

    /**
     * 仅在真正可见的子树中按 @id/key_pos_space 查找空格键：
     * 避免中文键盘内嵌的隐藏候选词覆盖层（more_candidates_area / PageableCandidatesHolderView）
     * 或处于 GONE 分支中的幽灵 SoftKeyView 干扰空格定位。
     */
    private static View findVisibleSpaceKeyById(View kb) {
        if (kb == null || kb.getVisibility() != View.VISIBLE) return null;
        int spaceId = resolveSpaceKeyId(kb.getContext());
        if (spaceId == 0) return null;
        int minSize = dp(kb.getContext(), 18);
        return findVisibleViewById(kb, spaceId, minSize);
    }

    private static View findVisibleViewById(View v, int targetId, int minSize) {
        if (v == null || v.getVisibility() != View.VISIBLE) return null;
        if (v.getId() == targetId && isSoftKeyView(v) && v.isShown()
                && v.getWidth() >= minSize && v.getHeight() >= minSize) {
            return v;
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View found = findVisibleViewById(g.getChildAt(i), targetId, minSize);
                if (found != null) return found;
            }
        }
        return null;
    }

    /**
     * 计算空格键在主键盘本地坐标系下的命中矩形，与 Gboard SoftKeyboardView.A() 的行为对齐：
     * 1) 优先通过官方 @id/key_pos_space 在可见子树中直接定位，免疫中文隐藏候选词层干扰；
     * 2) 仅遍历可见子树下的 SoftKeyView（严格剪枝 GONE/INVISIBLE 容器），杜绝幽灵按键污染；
     * 3) 向下延伸至主键盘底边（覆盖 Gboard clamp 底部 padding/留白命中的区域）；
     * 4) 向左右与上方按 SoftKeyView.j 及缝隙容差外扩，但严格不侵入相邻按键本体。
     */
    private static Rect computeSpaceRect(View kb) {
        if (!(kb instanceof ViewGroup) || kb.getWidth() <= 0 || kb.getHeight() <= 0) return null;
        int w = kb.getWidth();
        int h = kb.getHeight();
        int minSize = dp(kb.getContext(), 18);
        int edge = dp(kb.getContext(), 4);
        int tolerance = dp(kb.getContext(), 14);

        final List<View> keys = new ArrayList<>();
        collectSoftKeys(kb, keys);

        final List<View> validViews = new ArrayList<>();
        final List<Rect> validRects = new ArrayList<>();
        int maxTop = Integer.MIN_VALUE;
        for (View v : keys) {
            if (!v.isShown() || v.getWidth() < minSize || v.getHeight() < minSize) continue;
            Rect r = computeRectInKeyboard(v, kb);
            if (r == null) continue;
            if (r.bottom <= edge || r.top >= h - edge || r.right <= edge || r.left >= w - edge) continue;
            validViews.add(v);
            validRects.add(r);
            if (r.top > maxTop) maxTop = r.top;
        }

        View spaceView = findVisibleSpaceKeyById(kb);
        Rect sr = null;
        int spaceIdx = -1;
        if (spaceView != null) {
            sr = computeRectInKeyboard(spaceView, kb);
            if (sr != null) {
                for (int i = 0; i < validViews.size(); i++) {
                    if (validViews.get(i) == spaceView) {
                        spaceIdx = i;
                        break;
                    }
                }
            } else {
                spaceView = null;
            }
        }

        if (spaceView == null) {
            // 兜底启发式：忽略候选建议栏/工具栏里的少量 SoftKeyView。
            if (validViews.size() < 12 || maxTop == Integer.MIN_VALUE) return null;
            int bestWidth = -1;
            for (int i = 0; i < validViews.size(); i++) {
                Rect r = validRects.get(i);
                if (Math.abs(r.top - maxTop) <= tolerance && r.width() > bestWidth) {
                    bestWidth = r.width();
                    spaceIdx = i;
                }
            }
            if (spaceIdx < 0) return null;
            spaceView = validViews.get(spaceIdx);
            sr = validRects.get(spaceIdx);
        }

        int extra = getSoftKeyExtraTouch(spaceView);
        int padX = Math.max(extra, dp(kb.getContext(), 4));

        // 找相邻按键边界，避免扩展热区覆盖左右或上方的邻键本体。
        int leftLimit = 0;
        int rightLimit = w;
        int topLimit = 0;
        for (int i = 0; i < validRects.size(); i++) {
            if (i == spaceIdx || validViews.get(i) == spaceView) continue;
            Rect nr = validRects.get(i);
            if (Math.abs(nr.top - sr.top) <= tolerance) {
                if (nr.right <= sr.left && nr.right > leftLimit) leftLimit = nr.right;
                if (nr.left >= sr.right && nr.left < rightLimit) rightLimit = nr.left;
            } else if (nr.bottom <= sr.top && nr.right > sr.left && nr.left < sr.right) {
                if (nr.bottom > topLimit) topLimit = nr.bottom;
            }
        }

        int leftBound = leftLimit > 0 ? Math.max(leftLimit, (leftLimit + sr.left) / 2) : 0;
        int rightBound = rightLimit < w ? Math.min(rightLimit, (sr.right + rightLimit) / 2) : w;
        int hitLeft = Math.max(leftBound, sr.left - padX);
        int hitRight = Math.min(rightBound, sr.right + padX);
        int hitTop = Math.max(topLimit, sr.top - extra);
        // 空格下方的底部留白/padding 区全部归属空格，与 Gboard SoftKeyboardView.A() 的 y-clamp 保持一致。
        int hitBottom = Math.max(sr.bottom + extra, h);
        if (hitLeft >= hitRight) {
            hitLeft = sr.left;
            hitRight = sr.right;
        }
        if (hitTop >= hitBottom) {
            hitTop = sr.top;
            hitBottom = Math.max(sr.bottom, h);
        }
        return new Rect(hitLeft, hitTop, hitRight, hitBottom);
    }

    /**
     * 区分真正的主键盘与候选建议栏/工具栏/展开的更多候选词页：
     * 优先确认是否存在可见的 @id/key_pos_space；找不到时再按可见 SoftKeyView >= 12 兜底。
     */
    private static boolean isMainKeyboard(View kb) {
        if (!(kb instanceof ViewGroup) || kb.getVisibility() != View.VISIBLE
                || kb.getWidth() <= 0 || kb.getHeight() <= 0) return false;
        if (findVisibleSpaceKeyById(kb) != null) return true;
        final List<View> keys = new ArrayList<>();
        collectSoftKeys(kb, keys);
        int minSize = dp(kb.getContext(), 18);
        int count = 0;
        for (View v : keys) {
            if (v.isShown() && v.getWidth() >= minSize && v.getHeight() >= minSize) count++;
        }
        return count >= 12;
    }

    private static void collectSoftKeys(View v, List<View> out) {
        // 关键：必须剪枝 GONE/INVISIBLE 容器（例如中文 26 键内嵌的隐藏更多候选词面板），
        // 否则其内部 SoftKeyView 仍保持自身 VISIBLE 状态，会严重干扰空格定位。
        if (v == null || v.getVisibility() != View.VISIBLE) return;
        if (isSoftKeyView(v)) {
            if (v.isShown()) out.add(v);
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
        if (r == null) {
            if (kb != null && y >= kb.getHeight() * 0.65f) {
                Log.w(TAG, "space rect null on bottom touch kb=" + kb.getWidth() + "x" + kb.getHeight()
                        + " xy=" + (int) x + "," + (int) y);
            }
            return false;
        }
        boolean hit = x >= r.left && x <= r.right && y >= r.top && y <= r.bottom;
        if (!hit && kb != null && y >= kb.getHeight() * 0.72f) {
            Log.d(TAG, "bottom touch miss space xy=" + (int) x + "," + (int) y + " rect=" + r);
        }
        return hit;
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
        if (AsrConfig.PROTO_TINYASR.equals(cfg.protocol)) {
            if (!TinyAsrNative.hasRequiredModels(ctx, cfg)) {
                File dir = TinyAsrNative.resolveModelsDir(ctx, cfg.url);
                dbg("startRecording tinyasr models missing dir=" + dir.getAbsolutePath());
                toast("缺少 TinyASR 模型文件（zh.tzf / silero_vad.onnx）：" + dir.getAbsolutePath());
                openSettings(ctx);
                return false;
            }
        } else {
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
        View keyboard = sLastMainKeyboard != null ? sLastMainKeyboard.get() : null;
        if (keyboard == null || !keyboard.isAttachedToWindow() || !keyboard.isShown()
                || keyboard.getWidth() <= 0 || keyboard.getHeight() <= 0) {
            keyboard = findSoftKeyboardView(decor);
        }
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
        if (v == null || v.getVisibility() != View.VISIBLE) return null;
        Class<?> c = v.getClass();
        while (c != null) {
            if (c.getName().equals("com.google.android.libraries.inputmethod.widgets.SoftKeyboardView")) {
                return (v.isShown() && isMainKeyboard(v)) ? v : null;
            }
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
        sSpacePointerId = MotionEvent.INVALID_POINTER_ID;
        sIgnoreUntilFinalUp = false;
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
        toast("已取消本次语音输入");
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
            short[] buf = new short[800]; // 50 ms at 16 kHz for responsive waveform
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
                    float level = (rms - 120f) / 2200f;
                    if (level < 0f) level = 0f;
                    if (level > 1f) level = 1f;
                    postAudioLevel(level);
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
                    String text;
                    if (AsrConfig.PROTO_TINYASR.equals(cfg.protocol)) {
                        dbg("TinyASR native transcribe start pcmBytes=" + raw.length);
                        text = TinyAsrNative.transcribePcm16(ctx, cfg, raw);
                    } else {
                        byte[] wav = AsrHttp.buildWav(raw, SAMPLE_RATE);
                        dbg("ASR request start bytes=" + wav.length + " proto=" + cfg.protocol + " host=" + hostOf(cfg.url));
                        text = AsrHttp.transcribe(cfg, wav);
                    }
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
