package com.yinetsu.studio.ui;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.util.AttributeSet;
import android.view.View;
import android.view.animation.LinearInterpolator;

import com.yinetsu.studio.UiTheme;

/**
 * Custom loading ring.
 *
 * Three layers: a soft radial glow, a rotating gradient arc and a satellite dot
 * that orbits on its own radius. Everything is drawn, so there is no stock
 * ProgressBar anywhere in the patch flow.
 */
public class OrbitLoader extends View {
    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arcPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF arcBounds = new RectF();

    private float rotation;
    private float pulse;
    private int accent = UiTheme.accentFill(UiTheme.selectedAccent(getContext()));
    private int track = UiTheme.trackOff();

    private ValueAnimator spin;
    private ValueAnimator breathe;

    public OrbitLoader(Context context) {
        super(context);
        init();
    }

    public OrbitLoader(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    private void init() {
        trackPaint.setStyle(Paint.Style.STROKE);
        trackPaint.setStrokeCap(Paint.Cap.ROUND);
        dotPaint.setStyle(Paint.Style.FILL);
        glowPaint.setStyle(Paint.Style.FILL);
        applyPalette();
    }

    /** Repaints the loader when the theme flips. */
    public void applyPalette() {
        accent = UiTheme.accentFill(UiTheme.selectedAccent(getContext()));
        track = UiTheme.trackOff();
        trackPaint.setColor(track);
        dotPaint.setColor(accent);
        arcPaint.setShader(new SweepGradient(getWidth() / 2f, getHeight() / 2f,
                new int[]{UiTheme.tint(accent, 40), accent, UiTheme.tint(accent, 120), accent},
                new float[]{0f, .28f, .62f, 1f}));
        invalidate();
    }

    public void setAccent(int color) {
        accent = color;
        dotPaint.setColor(accent);
        arcPaint.setShader(new SweepGradient(getWidth() / 2f, getHeight() / 2f,
                new int[]{UiTheme.tint(accent, 40), accent, UiTheme.tint(accent, 120), accent},
                new float[]{0f, .28f, .62f, 1f}));
        invalidate();
    }

    @Override protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        arcPaint.setShader(new SweepGradient(width / 2f, height / 2f,
                new int[]{UiTheme.tint(accent, 40), accent, UiTheme.tint(accent, 120), accent},
                new float[]{0f, .28f, .62f, 1f}));
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        start();
    }

    @Override protected void onDetachedFromWindow() {
        stop();
        super.onDetachedFromWindow();
    }

    /** Starts the endless rotation and the breathing glow. */
    public void start() {
        if (spin == null) {
            spin = ValueAnimator.ofFloat(0f, 360f);
            spin.setDuration(1500);
            spin.setRepeatCount(ValueAnimator.INFINITE);
            spin.setInterpolator(new LinearInterpolator());
            spin.addUpdateListener(animation -> {
                rotation = (Float) animation.getAnimatedValue();
                invalidate();
            });
        }
        if (breathe == null) {
            breathe = ValueAnimator.ofFloat(0f, 1f);
            breathe.setDuration(1400);
            breathe.setRepeatCount(ValueAnimator.INFINITE);
            breathe.setRepeatMode(ValueAnimator.REVERSE);
            breathe.addUpdateListener(animation -> {
                pulse = (Float) animation.getAnimatedValue();
                invalidate();
            });
        }
        if (!spin.isStarted()) spin.start();
        if (!breathe.isStarted()) breathe.start();
    }

    /** Freezes the animation, used when the dialog closes. */
    public void stop() {
        if (spin != null) spin.cancel();
        if (breathe != null) breathe.cancel();
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float centerX = getWidth() / 2f;
        float centerY = getHeight() / 2f;
        float radius = Math.min(getWidth(), getHeight()) / 2f - dp(10);
        if (radius <= 0) return;

        glowPaint.setShader(new RadialGradient(centerX, centerY, radius * 1.5f,
                new int[]{UiTheme.tint(accent, (int) (70 * pulse)), UiTheme.tint(accent, 0)},
                new float[]{.35f, 1f}, Shader.TileMode.CLAMP));
        canvas.drawCircle(centerX, centerY, radius * 1.5f, glowPaint);

        trackPaint.setStrokeWidth(dp(4));
        canvas.drawCircle(centerX, centerY, radius, trackPaint);

        arcPaint.setStrokeWidth(dp(5));
        arcPaint.setShader(new SweepGradient(centerX, centerY,
                new int[]{UiTheme.tint(accent, 30), accent, UiTheme.tint(accent, 150), accent},
                new float[]{0f, .3f, .62f, 1f}));
        arcBounds.set(centerX - radius, centerY - radius, centerX + radius, centerY + radius);
        canvas.save();
        canvas.rotate(rotation, centerX, centerY);
        canvas.drawArc(arcBounds, -40f, 115f, false, arcPaint);
        canvas.restore();

        double angle = Math.toRadians(rotation + 190d);
        float satelliteX = centerX + (float) (Math.cos(angle) * radius);
        float satelliteY = centerY + (float) (Math.sin(angle) * radius);
        dotPaint.setColor(accent);
        canvas.drawCircle(satelliteX, satelliteY, dp(3.5f) + pulse * dp(1.2f), dotPaint);
        dotPaint.setColor(UiTheme.tint(accent, 60));
        canvas.drawCircle(satelliteX, satelliteY, dp(7f) + pulse * dp(2f), dotPaint);
    }

    private float dp(float value) {
        return value * getResources().getDisplayMetrics().density;
    }
}
