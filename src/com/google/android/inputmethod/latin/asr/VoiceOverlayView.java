package com.google.android.inputmethod.latin.asr;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.LinearInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * DeepSeek 风格的 ggboard 语音输入面板（按住说话，松手发送，上滑取消）：
 * - 顶部状态提示：“松手发送，上滑取消” / 红色“松手取消” / “正在识别…”；
 * - 中部圆形取消指示：待命时克制柔和，手指上滑进入取消区时瞬间变红放大；
 * - 底部弧形收音区：承载 11 根随麦克风真实音量实时跃动的对称圆角声波；
 * - 整体按当前键盘区域（竖屏/横屏/悬浮/小窗）实时等比适配。
 */
public final class VoiceOverlayView extends FrameLayout {
    public static final int ACTION_NONE = -1;
    public static final int ACTION_UNDO = 0;
    public static final int ACTION_SEND = 1;

    public interface Listener {
        void onUndo();
        void onSend();
    }

    // 融合 Gboard 浅紫背景与 DeepSeek 蓝紫/警示红语义色
    private static final int BG = 0xFFF6F3FC;
    private static final int BG_CANCEL = 0xFFFDF2F2;
    private static final int INK = 0xFF1D1B20;
    private static final int SUB = 0xFF6B687A;
    private static final int PRIMARY = 0xFF4D6BFE;
    private static final int PRIMARY_ARC = 0xFFE8EDFF;
    private static final int PRIMARY_ARC_BORDER = 0xFFD2DCFF;
    private static final int NEUTRAL_ARC = 0xFFECE9F2;
    private static final int NEUTRAL_ARC_BORDER = 0xFFDDD8E6;
    private static final int CANCEL_RED = 0xFFE53935;
    private static final int CANCEL_RED_SOFT = 0xFFFDE0DF;
    private static final int OUTLINE = 0xFFD9D4E8;

    private final TextView titleView;
    private final CancelZoneView cancelButton;
    private final FrameLayout bottomZone;
    private final BottomArcView bottomArcView;
    private final WaveformView waveformView;
    private final FrameLayout topRowView;
    private final float density;

    private LinearLayout.LayoutParams topRowLp;
    private LinearLayout.LayoutParams bottomZoneLp;
    private FrameLayout.LayoutParams waveLp;
    private int baseCancelSize;
    private int focusedAction = ACTION_SEND;
    private boolean cancelPending;
    private boolean processing;
    private boolean roundedShape;
    private Listener listener;

    public VoiceOverlayView(Context context) {
        super(context);
        density = getResources().getDisplayMetrics().density;
        setBackgroundColor(BG);
        setClickable(true);

        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.TRANSPARENT);
        addView(root, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        // 顶部提示行
        topRowView = new FrameLayout(context);
        titleView = new TextView(context);
        titleView.setText("松手发送，上滑取消");
        titleView.setTextSize(14.5f);
        titleView.setTextColor(SUB);
        titleView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        titleView.setIncludeFontPadding(false);
        titleView.setGravity(Gravity.CENTER);
        topRowView.addView(titleView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        topRowLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42));
        topRowLp.topMargin = dp(6);
        root.addView(topRowView, topRowLp);

        // 中部上滑取消指示区（圆形 ×）
        FrameLayout middle = new FrameLayout(context);
        root.addView(middle, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        baseCancelSize = dp(52);
        cancelButton = new CancelZoneView(context);
        cancelButton.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) {
                if (listener != null) listener.onUndo();
            }
        });
        middle.addView(cancelButton, new FrameLayout.LayoutParams(baseCancelSize, baseCancelSize, Gravity.CENTER));

        // 底部弧形收音区 + 居中 11 根实时音量声波
        bottomZone = new FrameLayout(context);
        bottomZone.setClickable(true);
        bottomZone.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) {
                if (listener != null) listener.onSend();
            }
        });
        bottomArcView = new BottomArcView(context);
        bottomZone.addView(bottomArcView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        waveformView = new WaveformView(context);
        waveLp = new FrameLayout.LayoutParams(dp(156), dp(36), Gravity.CENTER);
        waveLp.topMargin = dp(8);
        bottomZone.addView(waveformView, waveLp);

        bottomZoneLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(92));
        root.addView(bottomZone, bottomZoneLp);

        setListening();
    }

    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (h <= 0 || w <= 0) return;
        float hDp = h / density;
        float wDp = w / density;
        float hScale = Math.max(0.68f, Math.min(1.12f, hDp / 250f));
        float wScale = Math.max(0.72f, Math.min(1.12f, wDp / 330f));
        float scale = Math.min(hScale, wScale);

        if (topRowLp != null) {
            topRowLp.height = (int) dp(42f * scale);
            topRowLp.topMargin = (int) dp(6f * scale);
            topRowView.setLayoutParams(topRowLp);
        }
        baseCancelSize = (int) dp(52f * scale);
        ViewGroup.LayoutParams clp = cancelButton.getLayoutParams();
        if (clp != null) {
            clp.width = baseCancelSize;
            clp.height = baseCancelSize;
            cancelButton.setLayoutParams(clp);
        }
        if (bottomZoneLp != null) {
            bottomZoneLp.height = (int) dp(94f * scale);
            bottomZone.setLayoutParams(bottomZoneLp);
        }
        if (waveLp != null) {
            waveLp.width = (int) dp(156f * scale);
            waveLp.height = (int) dp(36f * scale);
            waveLp.topMargin = (int) dp(10f * scale);
            waveformView.setLayoutParams(waveLp);
        }
    }

    @Override protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        waveformView.setAnimating(false);
    }

    public void setListener(Listener l) {
        listener = l;
    }

    /** 悬浮/小窗键盘：面板只覆盖悬浮键盘自己的矩形区域，并使用圆角外轮廓。 */
    public void setAdaptiveShape(boolean rounded) {
        if (roundedShape == rounded) return;
        roundedShape = rounded;
        applyBackgroundColor(cancelPending ? BG_CANCEL : BG);
    }

    private void applyBackgroundColor(int color) {
        if (roundedShape) {
            GradientDrawable gd = new GradientDrawable();
            gd.setColor(color);
            gd.setCornerRadius(dp(18));
            setBackground(gd);
            setClipToOutline(true);
        } else {
            setBackgroundColor(color);
            setClipToOutline(false);
        }
    }

    public void setListening() {
        processing = false;
        cancelPending = false;
        focusedAction = ACTION_SEND;
        applyBackgroundColor(BG);
        titleView.setText("松手发送，上滑取消");
        titleView.setTextColor(SUB);
        titleView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        cancelButton.setVisibility(View.VISIBLE);
        cancelButton.setEnabled(true);
        cancelButton.setAlpha(1f);
        cancelButton.setCancelActive(false);
        cancelButton.animate().cancel();
        cancelButton.setScaleX(1f);
        cancelButton.setScaleY(1f);
        bottomZone.setEnabled(true);
        bottomArcView.setCancelActive(false);
        waveformView.setMode(WaveformView.MODE_LISTENING);
        waveformView.setAnimating(true);
    }

    public void setProcessing() {
        processing = true;
        cancelPending = false;
        applyBackgroundColor(BG);
        titleView.setText("正在识别…");
        titleView.setTextColor(PRIMARY);
        titleView.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        cancelButton.setVisibility(View.INVISIBLE);
        cancelButton.setEnabled(false);
        bottomZone.setEnabled(false);
        bottomArcView.setCancelActive(false);
        waveformView.setMode(WaveformView.MODE_PROCESSING);
        waveformView.setAnimating(true);
    }

    /** 切换“松手发送”与“上滑取消”视觉状态。 */
    public void setCancelPending(boolean cancel) {
        if (processing) return;
        cancelPending = cancel;
        focusedAction = cancel ? ACTION_UNDO : ACTION_SEND;
        applyBackgroundColor(cancel ? BG_CANCEL : BG);
        if (cancel) {
            titleView.setText("松手取消");
            titleView.setTextColor(CANCEL_RED);
            titleView.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            cancelButton.setCancelActive(true);
            cancelButton.animate().scaleX(1.16f).scaleY(1.16f).setDuration(120).start();
            bottomArcView.setCancelActive(true);
            waveformView.setMode(WaveformView.MODE_CANCEL);
        } else {
            titleView.setText("松手发送，上滑取消");
            titleView.setTextColor(SUB);
            titleView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            cancelButton.setCancelActive(false);
            cancelButton.animate().scaleX(1f).scaleY(1f).setDuration(120).start();
            bottomArcView.setCancelActive(false);
            waveformView.setMode(WaveformView.MODE_LISTENING);
        }
    }

    public void setFocus(int action) {
        setCancelPending(action == ACTION_UNDO);
    }

    public int getFocusedAction() {
        return focusedAction;
    }

    /** 实时更新麦克风归一化音量（0f ~ 1f），驱动居中声波跳动。 */
    public void setAudioLevel(float level) {
        waveformView.setTargetLevel(level);
    }

    private int dp(int v) {
        return (int) (v * density + 0.5f);
    }

    private float dp(float v) {
        return v * density;
    }

    /** 中部圆形取消指示按钮：默认浅灰白柔和待命，上滑进入取消区时变为醒目红底白叉。 */
    private final class CancelZoneView extends View {
        private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint iconPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private boolean active;

        CancelZoneView(Context context) {
            super(context);
            setClickable(true);
            setElevation(dp(2));
            bgPaint.setStyle(Paint.Style.FILL);
            ringPaint.setStyle(Paint.Style.STROKE);
            iconPaint.setStyle(Paint.Style.STROKE);
            iconPaint.setStrokeCap(Paint.Cap.ROUND);
        }

        void setCancelActive(boolean on) {
            if (active == on) return;
            active = on;
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            float cx = w / 2f;
            float cy = h / 2f;
            float radius = Math.min(w, h) / 2f - dp(2f);

            if (active) {
                bgPaint.setColor(CANCEL_RED);
                canvas.drawCircle(cx, cy, radius, bgPaint);
                ringPaint.setColor(CANCEL_RED_SOFT);
                ringPaint.setStrokeWidth(dp(2.5f));
                canvas.drawCircle(cx, cy, radius - dp(1.2f), ringPaint);
                iconPaint.setColor(Color.WHITE);
                iconPaint.setStrokeWidth(dp(2.8f));
            } else {
                bgPaint.setColor(Color.WHITE);
                canvas.drawCircle(cx, cy, radius, bgPaint);
                ringPaint.setColor(OUTLINE);
                ringPaint.setStrokeWidth(dp(1.2f));
                canvas.drawCircle(cx, cy, radius - dp(0.6f), ringPaint);
                iconPaint.setColor(SUB);
                iconPaint.setStrokeWidth(dp(2.2f));
            }

            float arm = radius * 0.34f;
            canvas.drawLine(cx - arm, cy - arm, cx + arm, cy + arm, iconPaint);
            canvas.drawLine(cx + arm, cy - arm, cx - arm, cy + arm, iconPaint);
        }
    }

    /** 底部流畅大弧形收音区：收音态呈现柔和 DeepSeek 蓝紫弧面，取消态退为浅灰。 */
    private final class BottomArcView extends View {
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path arcPath = new Path();
        private final Path rimPath = new Path();
        private boolean cancelActive;

        BottomArcView(Context context) {
            super(context);
            fillPaint.setStyle(Paint.Style.FILL);
            strokePaint.setStyle(Paint.Style.STROKE);
            strokePaint.setStrokeWidth(dp(1.2f));
        }

        void setCancelActive(boolean on) {
            if (cancelActive == on) return;
            cancelActive = on;
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;

            float sideY = h * 0.30f;
            float ctrlY = -h * 0.16f;

            arcPath.reset();
            arcPath.moveTo(0, h);
            arcPath.lineTo(0, sideY);
            arcPath.quadTo(w / 2f, ctrlY, w, sideY);
            arcPath.lineTo(w, h);
            arcPath.close();

            fillPaint.setColor(cancelActive ? NEUTRAL_ARC : PRIMARY_ARC);
            canvas.drawPath(arcPath, fillPaint);

            rimPath.reset();
            rimPath.moveTo(0, sideY);
            rimPath.quadTo(w / 2f, ctrlY, w, sideY);
            strokePaint.setColor(cancelActive ? NEUTRAL_ARC_BORDER : PRIMARY_ARC_BORDER);
            canvas.drawPath(rimPath, strokePaint);
        }
    }

    /** 居中 11 根圆角声波柱：随真实麦克风音量平滑起伏（静音时柔和呼吸，识别态流动波浪）。 */
    private final class WaveformView extends View {
        static final int MODE_LISTENING = 0;
        static final int MODE_CANCEL = 1;
        static final int MODE_PROCESSING = 2;

        private static final int BAR_COUNT = 11;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private ValueAnimator animator;
        private float phase = 0f;
        private float targetLevel = 0f;
        private float smoothLevel = 0f;
        private int mode = MODE_LISTENING;
        private boolean animating = false;

        WaveformView(Context context) {
            super(context);
            paint.setStrokeCap(Paint.Cap.ROUND);
        }

        void setMode(int m) {
            if (mode == m) return;
            mode = m;
            invalidate();
        }

        void setTargetLevel(float lvl) {
            if (lvl < 0f) lvl = 0f;
            if (lvl > 1f) lvl = 1f;
            targetLevel = lvl;
        }

        void setAnimating(boolean on) {
            animating = on;
            if (on) {
                if (animator == null) {
                    animator = ValueAnimator.ofFloat(0f, (float) (Math.PI * 2));
                    animator.setDuration(1100);
                    animator.setRepeatCount(ValueAnimator.INFINITE);
                    animator.setInterpolator(new LinearInterpolator());
                    animator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                        @Override public void onAnimationUpdate(ValueAnimator a) {
                            phase = (Float) a.getAnimatedValue();
                            // 快速上升、平滑回落，接近真实电平表手感
                            float alpha = targetLevel > smoothLevel ? 0.36f : 0.16f;
                            smoothLevel += (targetLevel - smoothLevel) * alpha;
                            invalidate();
                        }
                    });
                    animator.start();
                } else if (!animator.isStarted()) {
                    animator.start();
                }
            } else if (animator != null) {
                animator.cancel();
            }
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;

            float stroke = dp(3.4f);
            paint.setStrokeWidth(stroke);
            if (mode == MODE_CANCEL) {
                paint.setColor(0xFFB8B3C4);
            } else {
                paint.setColor(PRIMARY);
            }

            float step = w / BAR_COUNT;
            float cx = step / 2f;
            float minH = dp(5f);
            float maxH = Math.max(minH + dp(4f), h - dp(4f));
            float center = (BAR_COUNT - 1) / 2f;

            for (int i = 0; i < BAR_COUNT; i++) {
                float dist = Math.abs(i - center) / center; // 0 at center, 1 at edges
                float envelope = 1f - 0.58f * dist * dist;  // 中间高、两侧渐低
                float wave;
                if (mode == MODE_CANCEL) {
                    wave = 0.12f;
                } else if (mode == MODE_PROCESSING) {
                    wave = 0.28f + 0.44f * (0.5f + 0.5f * (float) Math.sin(phase * 1.4f - i * 0.55f));
                } else {
                    float idle = 0.14f + 0.12f * (0.5f + 0.5f * (float) Math.sin(phase + i * 0.72f));
                    float ripple = 0.65f + 0.35f * (float) Math.sin(phase * 1.8f + i * 0.95f);
                    wave = idle + smoothLevel * 0.86f * ripple;
                }
                if (wave < 0f) wave = 0f;
                if (wave > 1f) wave = 1f;
                float bh = minH + (maxH - minH) * wave * envelope;
                canvas.drawLine(cx, (h - bh) / 2f, cx, (h + bh) / 2f, paint);
                cx += step;
            }
        }
    }
}
