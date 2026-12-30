package com.yinetsu.studio.effects;

/** Immutable visual preset. Values describe presentation only, never other apps. */
public final class EffectPreset {
    public final String id;
    public final String name;
    public final int accent;
    public final int background;
    public final float intensity;
    public final float motion;
    public final boolean particles, mesh, grid, scanline, aurora, orbit, spectrum, glow;

    public EffectPreset(String id, String name, int accent, int background,
            float intensity, float motion, boolean particles, boolean mesh,
            boolean grid, boolean scanline, boolean aurora, boolean orbit,
            boolean spectrum, boolean glow) {
        this.id=id; this.name=name; this.accent=accent; this.background=background;
        this.intensity=EffectMath.clamp(intensity,0f,1.5f);
        this.motion=EffectMath.clamp(motion,0f,2f);
        this.particles=particles; this.mesh=mesh; this.grid=grid;
        this.scanline=scanline; this.aurora=aurora; this.orbit=orbit;
        this.spectrum=spectrum; this.glow=glow;
    }

    public EffectPreset withIntensity(float value) {
        return new EffectPreset(id,name,accent,background,value,motion,particles,mesh,
            grid,scanline,aurora,orbit,spectrum,glow);
    }

    public EffectPreset withMotion(float value) {
        return new EffectPreset(id,name,accent,background,intensity,value,particles,mesh,
            grid,scanline,aurora,orbit,spectrum,glow);
    }
}
