package com.yinetsu.studio.ui;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.util.AttributeSet;
import android.view.View;
import android.view.animation.LinearInterpolator;

import com.yinetsu.studio.UiTheme;

/**
 * Custom progress bar with a travelling shimmer.
 *
 * The fill width follows the real progress, while a bright band keeps sweeping
 * across it so long running steps never look frozen.
 */
public class ShimmerBar extends View {
    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();

    private float progress;
    private float sweep;
    private int accent = UiTheme.accentFill(UiTheme.selectedAccent(getContext()));
    private ValueAnimator shimmer;
    /** True when the real progress is unknown, the bar only sweeps. */
    private boolean indeterminate;

    public ShimmerBar(Context context) {
        super(context);
        init();
    }

    public ShimmerBar(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    private void init() {
        trackPaint.setColor(UiTheme.trackOff());
        fillPaint.setStyle(Paint.Style.FILL);
        glowPaint.setStyle(Paint.Style.FILL);
    }

    public void applyPalette() {
        accent = UiTheme.accentFill(UiTheme.selectedAccent(getContext()));
        trackPaint.setColor(UiTheme.trackOff());
        invalidate();
    }

    public void setAccent(int color) {
        accent = color;
        invalidate();
    }

    /** Sets the progress in percent, 0 to 100. */
    public void setProgress(int percent) {
        progress = Math.max(0f, Math.min(100f, percent)) / 100f;
        invalidate();
    }

    public float getProgress() {
        return progress;
    }

    /**
     * Runs the bar without a known progress.
     *
     * The fill disappears and only the travelling band remains, so the bar
     * says "working" without lying about a percentage.
     */
    public void setIndeterminate(boolean on) {
        if (indeterminate == on) return;
        indeterminate = on;
        invalidate();
    }

    public boolean isIndeterminate() {
        return indeterminate;
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (shimmer == null) {
            shimmer = ValueAnimator.ofFloat(-1f, 2f);
            shimmer.setDuration(1500);
            shimmer.setRepeatCount(ValueAnimator.INFINITE);
            shimmer.setInterpolator(new LinearInterpolator());
            shimmer.addUpdateListener(animation -> {
                sweep = (Float) animation.getAnimatedValue();
                invalidate();
            });
        }
        if (!shimmer.isStarted()) shimmer.start();
    }

    @Override protected void onDetachedFromWindow() {
        if (shimmer != null) shimmer.cancel();
        super.onDetachedFromWindow();
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float height = getHeight();
        float radius = height / 2f;

        rect.set(0, 0, getWidth(), height);
        canvas.drawRoundRect(rect, radius, radius, trackPaint);

        float band = getWidth() * .45f;
        float start = sweep * (getWidth() + band) - band;

        if (indeterminate) {
            // No known progress: only the travelling band runs over the track.
            glowPaint.setShader(new LinearGradient(start, 0, start + band, 0,
                    new int[]{UiTheme.tint(Color.WHITE, 0), UiTheme.tint(Color.WHITE, 120), UiTheme.tint(Color.WHITE, 0)},
                    new float[]{0f, .5f, 1f}, Shader.TileMode.CLAMP));
            rect.set(0, 0, getWidth(), height);
            canvas.save();
            canvas.clipRect(0, 0, getWidth(), height);
            canvas.drawRoundRect(rect, radius, radius, glowPaint);
            canvas.restore();
            return;
        }

        float filled = getWidth() * progress;
        if (filled <= 0) return;

        rect.set(0, 0, filled, height);
        fillPaint.setShader(new LinearGradient(0, 0, Math.max(filled, 1), 0,
                new int[]{UiTheme.tint(accent, 110), accent},
                new float[]{0f, 1f}, Shader.TileMode.CLAMP));
        canvas.drawRoundRect(rect, radius, radius, fillPaint);

        // travelling highlight
        glowPaint.setShader(new LinearGradient(start, 0, start + band, 0,
                new int[]{UiTheme.tint(Color.WHITE, 0), UiTheme.tint(Color.WHITE, 120), UiTheme.tint(Color.WHITE, 0)},
                new float[]{0f, .5f, 1f}, Shader.TileMode.CLAMP));
        rect.set(0, 0, filled, height);
        canvas.save();
        canvas.clipRect(0, 0, filled, height);
        canvas.drawRoundRect(rect, radius, radius, glowPaint);
        canvas.restore();
    }
}
