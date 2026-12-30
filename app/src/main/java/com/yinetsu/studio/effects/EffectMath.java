package com.yinetsu.studio.effects;

import android.graphics.Color;

/** Small, allocation-conscious math helpers shared by Yinetsu visual effects. */
public final class EffectMath {
    private EffectMath() {}

    public static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }

    public static float lerp(float a, float b, float t) {
        return a + (b - a) * clamp(t, 0f, 1f);
    }

    public static float smoothStep(float edge0, float edge1, float x) {
        if (edge0 == edge1) return x < edge0 ? 0f : 1f;
        float t = clamp((x - edge0) / (edge1 - edge0), 0f, 1f);
        return t * t * (3f - 2f * t);
    }

    public static float fract(float value) {
        return value - (float)Math.floor(value);
    }

    public static float triangle(float phase) {
        float p = fract(phase);
        return 1f - Math.abs(2f * p - 1f);
    }

    public static float pulse(float time, float frequency, float phase) {
        return .5f + .5f * (float)Math.sin(time * frequency + phase);
    }

    public static float distanceSquared(float x1, float y1, float x2, float y2) {
        float dx = x2 - x1, dy = y2 - y1;
        return dx * dx + dy * dy;
    }

    public static float map(float value, float inMin, float inMax, float outMin, float outMax) {
        if (inMax == inMin) return outMin;
        return lerp(outMin, outMax, (value - inMin) / (inMax - inMin));
    }

    public static int withAlpha(int color, int alpha) {
        return (color & 0x00ffffff) | ((int) clamp(alpha, 0, 255) << 24);
    }

    public static int blend(int from, int to, float amount) {
        float t = clamp(amount, 0f, 1f);
        return Color.argb(
            Math.round(lerp(Color.alpha(from), Color.alpha(to), t)),
            Math.round(lerp(Color.red(from), Color.red(to), t)),
            Math.round(lerp(Color.green(from), Color.green(to), t)),
            Math.round(lerp(Color.blue(from), Color.blue(to), t))
        );
    }

    public static float wrap(float value, float min, float max) {
        float range = max - min;
        if (range <= 0f) return min;
        return min + fract((value - min) / range) * range;
    }

    public static float damp(float current, float target, float smoothing, float deltaSeconds) {
        float factor = 1f - (float)Math.exp(-Math.max(.001f, smoothing) * Math.max(0f, deltaSeconds));
        return lerp(current, target, factor);
    }
}
