package com.google.android.inputmethod.latin.asr;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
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
 * ggboard 语音输入面板（Gboard 配色）：
 * 顶部“倾听中，松手结束”+ 两侧动态声波；中部“撤回 / 发送”圆按钮；
 * 底部白色弧形；整体按当前键盘区域（竖屏/横屏/悬浮/小窗）实时适配位置与尺寸。
 */
public final class VoiceOverlayView extends FrameLayout {
    public static final int ACTION_UNDO = 0;
    public static final int ACTION_SEND = 1;

    public interface Listener {
        void onUndo();
        void onSend();
    }

    // Gboard 18.x 设置页/键盘配色
    private static final int BG = 0xFFF6F3FC;
    private static final int INK = 0xFF1D1B20;
    private static final int SUB = 0xFF5C596B;
    private static final int PRIMARY = 0xFF43528C;
    private static final int PRIMARY_CONTAINER = 0xFFDDE2FF;
    private static final int ON_PRIMARY_CONTAINER = 0xFF1E2A5A;
    private static final int OUTLINE = 0xFFD9D4E8;
    private static final int ARC = 0xFFFFFFFF;

    private final TextView titleView;
    private final BarsView barsLeft;
    private final BarsView barsRight;
    private final CircleIconButton undoButton;
    private final CircleIconButton sendButton;
    private final LinearLayout actionRow;
    private final TextView undoLabel;
    private final TextView sendLabel;
    private final FrameLayout topRowView;
    private final View bottomView;
    private final float density;
    private LinearLayout.LayoutParams topRowLp;
    private LinearLayout.LayoutParams bottomLp;
    private int focusedAction = ACTION_SEND;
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

        // 顶部状态行：左侧声波 + “倾听中，松手结束” + 右侧声波（无更多/设置按钮）
        FrameLayout topRow = new FrameLayout(context);
        topRowView = topRow;
        LinearLayout waveformRow = new LinearLayout(context);
        waveformRow.setOrientation(LinearLayout.HORIZONTAL);
        waveformRow.setGravity(Gravity.CENTER_VERTICAL);
        barsLeft = new BarsView(context);
        barsRight = new BarsView(context);
        titleView = new TextView(context);
        titleView.setText("倾听中，松手结束");
        titleView.setTextSize(15);
        titleView.setTextColor(INK);
        titleView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        titleView.setIncludeFontPadding(false);
        titleView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(dp(22), dp(20));
        waveformRow.addView(barsLeft, blp);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.leftMargin = dp(6);
        tlp.rightMargin = dp(6);
        waveformRow.addView(titleView, tlp);
        LinearLayout.LayoutParams brp = new LinearLayout.LayoutParams(dp(22), dp(20));
        waveformRow.addView(barsRight, brp);
        FrameLayout.LayoutParams wlp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        topRow.addView(waveformRow, wlp);

        topRowLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56));
        topRowLp.topMargin = dp(4);
        root.addView(topRow, topRowLp);

        // 中部区域：两个大圆按钮
        FrameLayout middle = new FrameLayout(context);
        LinearLayout.LayoutParams midLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        root.addView(middle, midLp);

        actionRow = new LinearLayout(context);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        actionRow.setGravity(Gravity.CENTER);

        LinearLayout undoCol = new LinearLayout(context);
        undoCol.setOrientation(LinearLayout.VERTICAL);
        undoCol.setGravity(Gravity.CENTER_HORIZONTAL);
        undoButton = new CircleIconButton(context, CircleIconButton.UNDO);
        undoButton.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) {
                if (listener != null) listener.onUndo();
            }
        });
        undoCol.addView(undoButton, new LinearLayout.LayoutParams(dp(58), dp(58)));
        undoLabel = label("撤回");
        undoCol.addView(undoLabel, labelLp());
        actionRow.addView(undoCol, new LinearLayout.LayoutParams(dp(104), ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout sendCol = new LinearLayout(context);
        sendCol.setOrientation(LinearLayout.VERTICAL);
        sendCol.setGravity(Gravity.CENTER_HORIZONTAL);
        sendButton = new CircleIconButton(context, CircleIconButton.SEND);
        sendButton.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) {
                if (listener != null) listener.onSend();
            }
        });
        sendCol.addView(sendButton, new LinearLayout.LayoutParams(dp(58), dp(58)));
        sendLabel = label("发送");
        sendCol.addView(sendLabel, labelLp());
        actionRow.addView(sendCol, new LinearLayout.LayoutParams(dp(104), ViewGroup.LayoutParams.WRAP_CONTENT));

        FrameLayout.LayoutParams alp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        middle.addView(actionRow, alp);

        BottomDecorView bottom = new BottomDecorView(context);
        bottomView = bottom;
        bottomLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46));
        root.addView(bottom, bottomLp);

        setListening();
    }

    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (h <= 0 || w <= 0) return;
        // 同时考虑实际键盘区域的高度与宽度：横屏/矮键盘/窄悬浮键盘收缩，
        // 大屏键盘适度放大，保证内容始终落在当前键盘区域内，不使用固定尺寸。
        float hDp = h / density;
        float wDp = w / density;
        float hScale = Math.max(0.72f, Math.min(1.12f, hDp / 262f));
        float wScale = Math.max(0.72f, Math.min(1.12f, wDp / 330f));
        float scale = Math.min(hScale, wScale);
        if (topRowLp != null) {
            topRowLp.height = (int) dp(56f * scale);
            topRowLp.topMargin = (int) dp(4f * scale);
            topRowView.setLayoutParams(topRowLp);
        }
        if (bottomLp != null) {
            bottomLp.height = (int) dp(46f * scale);
            bottomView.setLayoutParams(bottomLp);
        }
        int buttonSize = (int) dp(58f * scale);
        ViewGroup.LayoutParams ulp = undoButton.getLayoutParams();
        if (ulp != null) { ulp.width = buttonSize; ulp.height = buttonSize; undoButton.setLayoutParams(ulp); }
        ViewGroup.LayoutParams slp = sendButton.getLayoutParams();
        if (slp != null) { slp.width = buttonSize; slp.height = buttonSize; sendButton.setLayoutParams(slp); }
        int labelGap = (int) dp(5f * scale);
        ViewGroup.LayoutParams ullp = undoLabel.getLayoutParams();
        if (ullp instanceof LinearLayout.LayoutParams) { ((LinearLayout.LayoutParams) ullp).topMargin = labelGap; undoLabel.setLayoutParams(ullp); }
        ViewGroup.LayoutParams sllp = sendLabel.getLayoutParams();
        if (sllp instanceof LinearLayout.LayoutParams) { ((LinearLayout.LayoutParams) sllp).topMargin = labelGap; sendLabel.setLayoutParams(sllp); }
    }

    public void setListener(Listener l) {
        listener = l;
    }

    /** 悬浮/小窗键盘：面板只覆盖悬浮键盘自己的矩形区域，并使用圆角外轮廓。 */
    public void setAdaptiveShape(boolean rounded) {
        if (roundedShape == rounded) return;
        roundedShape = rounded;
        if (rounded) {
            GradientDrawable gd = new GradientDrawable();
            gd.setColor(BG);
            gd.setCornerRadius(dp(18));
            setBackground(gd);
            setClipToOutline(true);
        } else {
            setBackgroundColor(BG);
            setClipToOutline(false);
        }
    }

    public void setListening() {
        titleView.setText("倾听中，松手结束");
        barsLeft.setAnimating(true);
        barsRight.setAnimating(true);
        setFocus(ACTION_SEND);
        setActionsEnabled(true);
    }

    public void setProcessing() {
        titleView.setText("正在识别…");
        barsLeft.setAnimating(true);
        barsRight.setAnimating(true);
        setActionsEnabled(false);
    }

    /** 设置当前聚焦项：“撤回”或“发送”。 */
    public void setFocus(int action) {
        focusedAction = action == ACTION_UNDO ? ACTION_UNDO : ACTION_SEND;
        boolean undoFocused = focusedAction == ACTION_UNDO;
        undoButton.setSelected(undoFocused);
        sendButton.setSelected(!undoFocused);
        undoLabel.setTextColor(undoFocused ? PRIMARY : SUB);
        sendLabel.setTextColor(undoFocused ? SUB : PRIMARY);
        undoLabel.setTypeface(Typeface.create("sans-serif-medium", undoFocused ? Typeface.BOLD : Typeface.NORMAL));
        sendLabel.setTypeface(Typeface.create("sans-serif-medium", undoFocused ? Typeface.NORMAL : Typeface.BOLD));
    }

    public int getFocusedAction() {
        return focusedAction;
    }

    private void setActionsEnabled(boolean enabled) {
        undoButton.setEnabled(enabled);
        sendButton.setEnabled(enabled);
        undoButton.setAlpha(enabled ? 1f : 0.32f);
        sendButton.setAlpha(enabled ? 1f : 0.32f);
    }

    private TextView label(String s) {
        TextView tv = new TextView(getContext());
        tv.setText(s);
        tv.setTextSize(12);
        tv.setTextColor(SUB);
        tv.setIncludeFontPadding(false);
        tv.setGravity(Gravity.CENTER);
        return tv;
    }

    private LinearLayout.LayoutParams labelLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(5);
        return lp;
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    /** 3 根紫色圆角声波柱，左右两组镜像错峰动画。 */
    private final class BarsView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private ValueAnimator animator;
        private float phase = 0f;
        private boolean animating = false;

        BarsView(Context context) {
            super(context);
            paint.setColor(PRIMARY);
            paint.setStrokeCap(Paint.Cap.ROUND);
        }

        void setAnimating(boolean on) {
            animating = on;
            if (on) {
                if (animator == null) {
                    animator = ValueAnimator.ofFloat(0f, (float) (Math.PI * 2));
                    animator.setDuration(900);
                    animator.setRepeatCount(ValueAnimator.INFINITE);
                    animator.setInterpolator(new LinearInterpolator());
                    animator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                        @Override public void onAnimationUpdate(ValueAnimator a) {
                            phase = (Float) a.getAnimatedValue();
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
            float gap = w / 3f;
            float cx = gap / 2f;
            float minH = dp(5f), maxH = dp(16f);
            for (int i = 0; i < 3; i++) {
                float level;
                if (animating) {
                    level = 0.5f + 0.5f * (float) Math.sin(phase + i * 1.15f + (this == barsRight ? 1.6f : 0f));
                } else {
                    level = 0.45f + 0.15f * i;
                }
                float bh = minH + (maxH - minH) * level;
                canvas.drawLine(cx, (h - bh) / 2f, cx, (h + bh) / 2f, paint);
                cx += gap;
            }
        }
    }

    /** 白色圆形大按钮：撤回（弯曲返回箭头）/ 发送（向上箭头）。 */
    private final class CircleIconButton extends View {
        static final int UNDO = 0;
        static final int SEND = 1;
        private final int mode;
        private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint iconPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

        CircleIconButton(Context context, int mode) {
            super(context);
            this.mode = mode;
            setClickable(true);
            setFocusable(true);
            setElevation(dp(2));
            bgPaint.setColor(Color.WHITE);
            bgPaint.setStyle(Paint.Style.FILL);
            ringPaint.setStyle(Paint.Style.STROKE);
            iconPaint.setColor(INK);
            iconPaint.setStyle(Paint.Style.STROKE);
            iconPaint.setStrokeWidth(dp(2.8f));
            iconPaint.setStrokeCap(Paint.Cap.ROUND);
            iconPaint.setStrokeJoin(Paint.Join.ROUND);
        }

        @Override public void setEnabled(boolean enabled) {
            super.setEnabled(enabled);
            setClickable(enabled);
        }

        @Override public void setSelected(boolean selected) {
            super.setSelected(selected);
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            boolean focused = isSelected();
            float radius = Math.min(w, h) / 2f - dp(1.5f);
            bgPaint.setColor(focused ? PRIMARY_CONTAINER : Color.WHITE);
            canvas.drawCircle(w / 2f, h / 2f, radius, bgPaint);
            ringPaint.setColor(focused ? PRIMARY : OUTLINE);
            ringPaint.setStrokeWidth(dp(focused ? 2.4f : 1f));
            canvas.drawCircle(w / 2f, h / 2f, radius - ringPaint.getStrokeWidth() / 2f, ringPaint);
            iconPaint.setColor(focused ? ON_PRIMARY_CONTAINER : INK);
            if (mode == UNDO) {
                Path p = new Path();
                float left = w * 0.30f, right = w * 0.68f, midY = h * 0.43f, topY = h * 0.31f, botY = h * 0.66f;
                p.moveTo(left + w * 0.14f, topY);
                p.lineTo(left, midY);
                p.lineTo(left + w * 0.14f, midY + (midY - topY));
                canvas.drawPath(p, iconPaint);
                Path shaft = new Path();
                shaft.moveTo(left + dp(1), midY);
                shaft.lineTo(right - w * 0.08f, midY);
                shaft.cubicTo(right + w * 0.04f, midY, right + w * 0.04f, botY, right - w * 0.10f, botY);
                shaft.lineTo(w * 0.42f, botY);
                canvas.drawPath(shaft, iconPaint);
            } else {
                Path p = new Path();
                float cx = w * 0.50f, top = h * 0.29f, bottom = h * 0.71f;
                p.moveTo(cx, bottom);
                p.lineTo(cx, top);
                p.moveTo(cx - w * 0.17f, top + h * 0.17f);
                p.lineTo(cx, top);
                p.lineTo(cx + w * 0.17f, top + h * 0.17f);
                canvas.drawPath(p, iconPaint);
            }
        }
    }

    /** 底部白色弧形装饰；不再绘制地球与麦克风图标。 */
    private final class BottomDecorView extends View {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        BottomDecorView(Context context) {
            super(context);
            fill.setColor(ARC);
            fill.setStyle(Paint.Style.FILL);
        }
        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth(), h = getHeight();
            Path arc = new Path();
            arc.moveTo(0, h);
            // 弧顶高度随底部区域高度等比变化（峰值约 0.68 * h）。
            arc.quadTo(w / 2f, -0.36f * h, w, h);
            arc.lineTo(w, h);
            arc.lineTo(0, h);
            arc.close();
            canvas.drawPath(arc, fill);
        }
    }
}
