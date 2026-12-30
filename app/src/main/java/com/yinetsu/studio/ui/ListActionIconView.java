package com.yinetsu.studio.ui;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.MotionEvent;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

import com.yinetsu.studio.UiTheme;

/**
 * Icon-only action button used by the saved-list surface.
 *
 * <p>The icon is painted instead of using a font glyph, so the control stays
 * readable at every overlay density and exposes no visible text. Every button
 * keeps a content description for accessibility.
 */
public final class ListActionIconView extends View {

    /** Stacked sheets: the active saved list and its switch action. */
    public static final int ACTIVE_LIST = 0;
    /** Plus sign: create a new saved list. */
    public static final int NEW_LIST = 1;
    /** Down chevron: expand a collapsed group. */
    public static final int EXPAND = 2;
    /** Up chevron: collapse an expanded group. */
    public static final int COLLAPSE = 3;
    /** Vertical ellipsis: open the group action menu. */
    public static final int GROUP_ACTIONS = 4;

    private static final int[] WHITE_ICONS = {NEW_LIST};

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final float density;
    private final int kind;
    private final boolean yellow;

    public ListActionIconView(Context context, int kind) {
        super(context);
        this.density = context.getResources().getDisplayMetrics().density;
        this.kind = kind;
        this.yellow = !contains(WHITE_ICONS, kind);
        setClickable(true);
        setFocusable(true);
        setLayerType(View.LAYER_TYPE_HARDWARE, null);
        applySurface();
        setOnTouchListener(new OnTouchListener() {
            public boolean onTouch(View v, MotionEvent event) {
                int action = event.getAction();
                if (action == MotionEvent.ACTION_DOWN) {
                    v.animate().scaleX(.96f).scaleY(.96f).setDuration(90).start();
                } else if (action == MotionEvent.ACTION_UP
                        || action == MotionEvent.ACTION_CANCEL) {
                    v.animate().scaleX(1f).scaleY(1f).setDuration(120)
                            .setInterpolator(new DecelerateInterpolator(1.6f)).start();
                }
                return false;
            }
        });
    }

    private void applySurface() {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(fillColor());
        shape.setCornerRadius(dp(6));
        shape.setStroke(dp(1), strokeColor());
        setBackground(new RippleDrawable(
                ColorStateList.valueOf(UiTheme.rippleSoft()), shape, null));
    }

    private int fillColor() {
        return yellow ? UiTheme.accentFill(UiTheme.selectedAccent(getContext()))
                : Color.WHITE;
    }

    private int strokeColor() {
        return yellow ? UiTheme.accentInk(UiTheme.selectedAccent(getContext()))
                : UiTheme.chipStroke();
    }

    private int iconColor() {
        return yellow ? UiTheme.onAccent()
                : (UiTheme.isDark() ? 0xFF111726 : UiTheme.textPrimary());
    }

    private int dp(float value) {
        return (int) (value * density + .5f);
    }

    private static boolean contains(int[] values, int value) {
        for (int i = 0; i < values.length; i++) {
            if (values[i] == value) return true;
        }
        return false;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        final float cx = getWidth() / 2f;
        final float cy = getHeight() / 2f;
        paint.setColor(iconColor());
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(dp(1.9f));
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);

        switch (kind) {
            case ACTIVE_LIST:
                drawListStack(canvas, cx, cy);
                break;
            case NEW_LIST:
                canvas.drawLine(cx - dp(8), cy, cx + dp(8), cy, paint);
                canvas.drawLine(cx, cy - dp(8), cx, cy + dp(8), paint);
                break;
            case EXPAND:
                drawChevron(canvas, cx, cy, false);
                break;
            case COLLAPSE:
                drawChevron(canvas, cx, cy, true);
                break;
            case GROUP_ACTIONS:
                drawEllipsis(canvas, cx, cy);
                break;
            default:
                break;
        }
    }

    /** Three offset sheets communicate a saved-list switcher without a caption. */
    private void drawListStack(Canvas canvas, float cx, float cy) {
        drawSheet(canvas, cx - dp(8), cy - dp(7), cx + dp(5), cy - dp(2));
        drawSheet(canvas, cx - dp(6), cy - dp(1), cx + dp(7), cy + dp(4));
        drawSheet(canvas, cx - dp(4), cy + dp(5), cx + dp(9), cy + dp(10));
    }

    private void drawSheet(Canvas canvas, float left, float top, float right, float bottom) {
        rect.set(left, top, right, bottom);
        canvas.drawRoundRect(rect, dp(1.7f), dp(1.7f), paint);
    }

    /** Down points to the content; up points back to the closed group. */
    private void drawChevron(Canvas canvas, float cx, float cy, boolean pointsUp) {
        float direction = pointsUp ? -1f : 1f;
        canvas.drawLine(cx - dp(6), cy - dp(3) * direction,
                cx, cy + dp(3) * direction, paint);
        canvas.drawLine(cx, cy + dp(3) * direction,
                cx + dp(6), cy - dp(3) * direction, paint);
    }

    private void drawEllipsis(Canvas canvas, float cx, float cy) {
        paint.setStyle(Paint.Style.FILL);
        canvas.drawCircle(cx, cy - dp(6), dp(1.8f), paint);
        canvas.drawCircle(cx, cy, dp(1.8f), paint);
        canvas.drawCircle(cx, cy + dp(6), dp(1.8f), paint);
    }
}
