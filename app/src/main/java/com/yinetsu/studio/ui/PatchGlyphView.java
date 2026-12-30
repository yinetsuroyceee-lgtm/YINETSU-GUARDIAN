package com.yinetsu.studio.ui;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.util.AttributeSet;
import android.view.View;
import android.view.animation.AccelerateDecelerateInterpolator;

import com.yinetsu.studio.UiTheme;

/**
 * YINETSU patch mark: a faceted core with a breathing light and three data
 * pulses.  It deliberately does not rotate or orbit like a conventional
 * circular spinner.
 */
public final class PatchGlyphView extends View {
    private final Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint shell = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint core = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glyph = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint rails = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint nodes = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path outer = new Path();
    private final Path inner = new Path();
    private final Path yMark = new Path();
    private ValueAnimator animator;
    private float phase;
    private float breath = .5f;
    private int accent;
    private int ink;

    public PatchGlyphView(Context context) { super(context); init(); }
    public PatchGlyphView(Context context, AttributeSet attrs) { super(context, attrs); init(); }

    private void init() {
        accent = UiTheme.accentFill(UiTheme.selectedAccent(getContext()));
        ink = UiTheme.accentInk(UiTheme.selectedAccent(getContext()));
        shell.setStyle(Paint.Style.STROKE);
        shell.setStrokeJoin(Paint.Join.ROUND);
        shell.setStrokeCap(Paint.Cap.ROUND);
        core.setStyle(Paint.Style.FILL);
        glyph.setStyle(Paint.Style.STROKE);
        glyph.setStrokeCap(Paint.Cap.ROUND);
        glyph.setStrokeJoin(Paint.Join.ROUND);
        rails.setStyle(Paint.Style.STROKE);
        rails.setStrokeCap(Paint.Cap.ROUND);
        nodes.setStyle(Paint.Style.FILL);
        setLayerType(View.LAYER_TYPE_SOFTWARE, null);
    }

    public void applyPalette() {
        accent = UiTheme.accentFill(UiTheme.selectedAccent(getContext()));
        ink = UiTheme.accentInk(UiTheme.selectedAccent(getContext()));
        invalidate();
    }

    public void setAccent(int color) {
        accent = color;
        ink = color;
        invalidate();
    }

    public void start() {
        if (animator == null) {
            animator = ValueAnimator.ofFloat(0f, 1f);
            animator.setDuration(1450L);
            animator.setRepeatCount(ValueAnimator.INFINITE);
            animator.setInterpolator(new AccelerateDecelerateInterpolator());
            animator.addUpdateListener(a -> {
                phase = (Float) a.getAnimatedValue();
                breath = .5f + .5f * (float) Math.sin(phase * Math.PI * 2d);
                invalidate();
            });
        }
        if (!animator.isStarted()) animator.start();
    }

    public void stop() {
        if (animator != null) animator.cancel();
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        start();
    }

    @Override protected void onDetachedFromWindow() {
        stop();
        super.onDetachedFromWindow();
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float w = getWidth();
        float h = getHeight();
        float size = Math.min(w, h);
        if (size <= 0f) return;
        float cx = w * .5f;
        float cy = h * .48f;
        float unit = size / 40f;
        float radius = size * (.405f + breath * .012f);

        glow.setShader(new RadialGradient(cx, cy, radius * 1.65f,
                new int[]{UiTheme.tint(accent, (int) (54 + breath * 35)),
                        UiTheme.tint(accent, 0)}, new float[]{0f, 1f}, Shader.TileMode.CLAMP));
        canvas.drawCircle(cx, cy, radius * 1.65f, glow);
        glow.setShader(null);

        buildHex(outer, cx, cy, radius, 6);
        shell.setColor(UiTheme.tint(accent, 105 + (int) (breath * 55)));
        shell.setStrokeWidth(Math.max(1f, unit * 1.55f));
        shell.setShadowLayer(unit * 2.2f, 0f, 0f, UiTheme.tint(accent, 115));
        canvas.drawPath(outer, shell);
        shell.clearShadowLayer();

        buildHex(inner, cx, cy, radius * .70f, 6);
        core.setColor(UiTheme.tint(accent, 25 + (int) (breath * 22)));
        canvas.drawPath(inner, core);
        shell.setColor(UiTheme.tint(ink, 150));
        shell.setStrokeWidth(Math.max(1f, unit * .65f));
        canvas.drawPath(inner, shell);

        // Angular Y mark in the centre.
        yMark.reset();
        yMark.moveTo(cx - radius * .31f, cy - radius * .22f);
        yMark.lineTo(cx, cy + radius * .02f);
        yMark.lineTo(cx + radius * .31f, cy - radius * .22f);
        yMark.moveTo(cx, cy + radius * .02f);
        yMark.lineTo(cx, cy + radius * .35f);
        glyph.setColor(ink);
        glyph.setStrokeWidth(Math.max(unit * 2.2f, 1.5f));
        glyph.setShadowLayer(unit * 1.7f, 0f, 0f, UiTheme.tint(accent, 135));
        canvas.drawPath(yMark, glyph);
        glyph.clearShadowLayer();

        // Three telemetry rails brighten one after another; no circular motion.
        float railWidth = radius * .70f;
        float left = cx - railWidth * .5f;
        float railY = cy + radius * .53f;
        float railGap = unit * 2.35f;
        rails.setStrokeWidth(Math.max(1f, unit * .72f));
        for (int i = 0; i < 3; i++) {
            float local = (phase * 3f + i * .333f) % 1f;
            int alpha = 38 + (int) (local * 150f);
            rails.setColor(UiTheme.tint(accent, Math.min(220, alpha)));
            float len = railWidth * (.28f + .58f * local);
            float y = railY + i * railGap;
            canvas.drawLine(left, y, left + len, y, rails);
            nodes.setColor(accent);
            canvas.drawCircle(left + len, y, Math.max(unit * .8f, 1f), nodes);
        }
    }

    private static void buildHex(Path path, float cx, float cy, float radius, int points) {
        path.reset();
        for (int i = 0; i < points; i++) {
            double angle = Math.toRadians(-90d + i * (360d / points));
            float x = cx + (float) Math.cos(angle) * radius;
            float y = cy + (float) Math.sin(angle) * radius;
            if (i == 0) path.moveTo(x, y); else path.lineTo(x, y);
        }
        path.close();
    }
}
