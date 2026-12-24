package cn.paperfly.workbench;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Optional compact floating pill showing live battery power and temperature inside StageActivity.
 * Supports free dragging within safe bounds and tapping to open the Memory & Power detail dialog.
 */
@SuppressLint("ViewConstructor")
final class PowerOverlayView extends LinearLayout {
    static final int COLOR_CHARGING = 0xff7ab8ff;
    static final int COLOR_WARM = 0xffffca64;
    static final int COLOR_HOT = WorkbenchUi.DANGER;

    private final View dot;
    private final TextView label;
    private final GradientDrawable dotDrawable;
    private final Runnable onTap;
    private final Runnable onLongPress;
    private boolean longPressed;
    private boolean dragging;
    private final android.os.Handler longPressHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable longPressAction;
    private int touchSlop;
    private float appliedDensity = -1f;
    private int appliedHeightDp = -1;
    private final RectF safeBounds = new RectF();
    private static final float BASE_HEIGHT_DP = 26f;
    private static final float BASE_WIDTH_DP = 101.3f;

    // Normalized position within safeBounds (default top-right corner).
    private float normX = 1f;
    private float normY = 0f;
    private float downRawX, downRawY, startTx, startTy;
    private String lastText = "";
    private int lastTextColor;
    private int lastDotColor;

    PowerOverlayView(Context context, Runnable onTap, Runnable onLongPress) {
        super(context);
        this.onTap = onTap;
        this.onLongPress = onLongPress;
        this.longPressAction = () -> {
            if (dragging || longPressed) return;
            longPressed = true;
            performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
            if (this.onLongPress != null) this.onLongPress.run();
        };
        syncPositionFromPrefs();
        this.touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        setOrientation(HORIZONTAL);
        setGravity(Gravity.CENTER);
        setFocusable(true);
        setClickable(true);
        int padH = WorkbenchUi.dp(context, 9);
        int padV = WorkbenchUi.dp(context, 5);
        setPadding(padH, padV, padH, padV);
        setMinimumHeight(WorkbenchUi.dp(context, 26));
        GradientDrawable bg = WorkbenchUi.shape(context, 0xb814171c, 999);
        bg.setStroke(Math.max(1, WorkbenchUi.dp(context, 0.75f)), 0x2cffffff);
        setBackground(bg);

        dot = new View(context);
        dotDrawable = WorkbenchUi.shape(context, WorkbenchUi.SUCCESS, 999);
        dot.setBackground(dotDrawable);
        int dotSize = WorkbenchUi.dp(context, 6);
        LayoutParams dotLp = new LayoutParams(dotSize, dotSize);
        dotLp.rightMargin = WorkbenchUi.dp(context, 6);
        addView(dot, dotLp);

        label = WorkbenchUi.text(context, "采样中", 11, 0xf2f5f6f8);
        label.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        label.setFontFeatureSettings("tnum");
        label.setMaxLines(1);
        addView(label);

        lastText = "采样中";
        lastTextColor = 0xf2f5f6f8;
        lastDotColor = WorkbenchUi.SUCCESS;
        setContentDescription("实时功耗与温度浮标，点击查看详情，长按清理内存，拖动可调整位置");
        setTooltipText("点击查看详情，长按清理内存");

        applyDensityMetrics();
        addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if ((r - l) != (or - ol) || (b - t) != (ob - ot)) applyPosition();
        });
    }

    /** 从共享偏好重新读位置，应用内外切换时继承上一次拖到的位置。 */
    void syncPositionFromPrefs() {
        normX = NfScreenStrategy.overlayNormX(getContext());
        normY = NfScreenStrategy.overlayNormY(getContext());
        applyPosition();
    }

    /** Rebuilds all dp/sp-based sizes after the Activity's density or configured height changes. */
    void refreshForConfiguration() {
        float density = getResources().getDisplayMetrics().density;
        int heightDp = NfScreenStrategy.overlayHeightDp(getContext());
        if (appliedDensity > 0f && Math.abs(density - appliedDensity) < 0.001f && heightDp == appliedHeightDp) return;
        applyDensityMetrics();
    }

    private void applyDensityMetrics() {
        Context context = getContext();
        appliedDensity = context.getResources().getDisplayMetrics().density;
        int heightDp = NfScreenStrategy.overlayHeightDp(context);
        appliedHeightDp = heightDp;
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        float scale = heightDp / BASE_HEIGHT_DP;
        int padH = WorkbenchUi.dp(context, 9f * scale);
        int padV = WorkbenchUi.dp(context, 5f * scale);
        setPadding(padH, padV, padH, padV);
        setMinimumHeight(WorkbenchUi.dp(context, heightDp));
        setMinimumWidth(WorkbenchUi.dp(context, heightDp * BASE_WIDTH_DP / BASE_HEIGHT_DP));
        GradientDrawable bg = WorkbenchUi.shape(context, 0xb814171c, 999);
        bg.setStroke(Math.max(1, WorkbenchUi.dp(context, 0.75f)), 0x2cffffff);
        setBackground(bg);
        int dotSize = Math.max(1, WorkbenchUi.dp(context, 6f * scale));
        LayoutParams dotLp = (LayoutParams) dot.getLayoutParams();
        if (dotLp == null) dotLp = new LayoutParams(dotSize, dotSize);
        dotLp.width = dotSize;
        dotLp.height = dotSize;
        dotLp.rightMargin = WorkbenchUi.dp(context, 6f * scale);
        dot.setLayoutParams(dotLp);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f * scale);
        requestLayout();
    }

    static int dotColorFor(PowerMonitorPolicy.Snapshot snapshot) {
        if (snapshot == null || !snapshot.hasAnyMetric()) return WorkbenchUi.MUTED;
        if (snapshot.thermalLevel == PowerMonitorPolicy.ThermalLevel.HOT) return COLOR_HOT;
        if (snapshot.thermalLevel == PowerMonitorPolicy.ThermalLevel.WARM) return COLOR_WARM;
        if (snapshot.powerState == PowerMonitorPolicy.PowerState.CHARGING) return COLOR_CHARGING;
        return WorkbenchUi.SUCCESS;
    }

    static int textColorFor(PowerMonitorPolicy.Snapshot snapshot) {
        if (snapshot == null || !snapshot.hasAnyMetric()) return 0xe6eef2f7;
        if (snapshot.thermalLevel == PowerMonitorPolicy.ThermalLevel.HOT) return COLOR_HOT;
        if (snapshot.thermalLevel == PowerMonitorPolicy.ThermalLevel.WARM) return COLOR_WARM;
        return 0xf2f5f6f8;
    }

    void render(PowerMonitorPolicy.Snapshot snapshot) {
        String text = PowerMonitorPolicy.overlayLabel(snapshot);
        int textColor = textColorFor(snapshot);
        int dotColor = dotColorFor(snapshot);
        if (!text.equals(lastText)) {
            lastText = text;
            label.setText(text);
            setContentDescription("实时功耗与温度，" + text + "，点击查看详情，长按清理内存，拖动可调整位置");
        }
        if (textColor != lastTextColor) {
            lastTextColor = textColor;
            label.setTextColor(textColor);
        }
        if (dotColor != lastDotColor) {
            lastDotColor = dotColor;
            dotDrawable.setColor(dotColor);
        }
    }

    void setSafeBounds(float left, float top, float right, float bottom) {
        if (right <= left || bottom <= top) return;
        if (Math.abs(safeBounds.left - left) < 0.5f
                && Math.abs(safeBounds.top - top) < 0.5f
                && Math.abs(safeBounds.right - right) < 0.5f
                && Math.abs(safeBounds.bottom - bottom) < 0.5f) {
            return;
        }
        safeBounds.set(left, top, right, bottom);
        applyPosition();
    }

    private void applyPosition() {
        if (safeBounds.isEmpty() || getWidth() <= 0 || getHeight() <= 0) return;
        float maxX = Math.max(safeBounds.left, safeBounds.right - getWidth());
        float maxY = Math.max(safeBounds.top, safeBounds.bottom - getHeight());
        float tx = safeBounds.left + (maxX - safeBounds.left) * normX;
        float ty = safeBounds.top + (maxY - safeBounds.top) * normY;
        setTranslationX(Math.max(safeBounds.left, Math.min(maxX, tx)));
        setTranslationY(Math.max(safeBounds.top, Math.min(maxY, ty)));
    }

    private void cancelLongPressCheck() {
        longPressHandler.removeCallbacks(longPressAction);
    }

    @Override protected void onDetachedFromWindow() {
        cancelLongPressCheck();
        super.onDetachedFromWindow();
    }

    @SuppressLint("ClickableViewAccessibility")
    @Override
    public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                dragging = false;
                longPressed = false;
                downRawX = event.getRawX();
                downRawY = event.getRawY();
                startTx = getTranslationX();
                startTy = getTranslationY();
                cancelLongPressCheck();
                longPressHandler.postDelayed(longPressAction, ViewConfiguration.getLongPressTimeout());
                return true;
            case MotionEvent.ACTION_MOVE: {
                if (longPressed) return true;
                float dx = event.getRawX() - downRawX;
                float dy = event.getRawY() - downRawY;
                if (!dragging && Math.hypot(dx, dy) >= touchSlop) {
                    dragging = true;
                    cancelLongPressCheck();
                }
                if (dragging) {
                    float maxX = Math.max(safeBounds.left, safeBounds.right - getWidth());
                    float maxY = Math.max(safeBounds.top, safeBounds.bottom - getHeight());
                    float nx = Math.max(safeBounds.left, Math.min(maxX, startTx + dx));
                    float ny = Math.max(safeBounds.top, Math.min(maxY, startTy + dy));
                    setTranslationX(nx);
                    setTranslationY(ny);
                    float spanX = maxX - safeBounds.left;
                    float spanY = maxY - safeBounds.top;
                    normX = spanX > 1f ? (nx - safeBounds.left) / spanX : 1f;
                    normY = spanY > 1f ? (ny - safeBounds.top) / spanY : 0f;
                }
                return true;
            }
            case MotionEvent.ACTION_UP:
                cancelLongPressCheck();
                if (longPressed) {
                    longPressed = false;
                    dragging = false;
                    return true;
                }
                if (!dragging && onTap != null) {
                    onTap.run();
                } else if (dragging) {
                    NfScreenStrategy.setOverlayNormPosition(getContext(), normX, normY);
                }
                dragging = false;
                return true;
            case MotionEvent.ACTION_CANCEL:
                cancelLongPressCheck();
                longPressed = false;
                if (dragging) NfScreenStrategy.setOverlayNormPosition(getContext(), normX, normY);
                dragging = false;
                return true;
            default:
                return super.onTouchEvent(event);
        }
    }
}
