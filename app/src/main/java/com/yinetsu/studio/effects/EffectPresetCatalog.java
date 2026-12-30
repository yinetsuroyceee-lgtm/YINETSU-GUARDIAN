package com.yinetsu.studio.effects;

import android.graphics.Color;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Curated original Yinetsu looks. The catalog is data, not a collection of fake toggles. */
public final class EffectPresetCatalog {
    private static final List<EffectPreset> ALL;
    static {
        ArrayList<EffectPreset> p = new ArrayList<>();
        int dark=Color.rgb(8,10,16), deep=Color.rgb(12,16,27);
        p.add(new EffectPreset("solar-core","Solar Core",Color.rgb(255,211,55),dark,1f,1f,true,true,true,true,true,false,false,true));
        p.add(new EffectPreset("blue-hour","Blue Hour",Color.rgb(70,160,255),deep,.86f,.72f,true,true,true,false,true,true,false,true));
        p.add(new EffectPreset("redline","Redline",Color.rgb(255,83,95),dark,1.12f,1.3f,true,false,true,true,false,true,true,true));
        p.add(new EffectPreset("polar-white","Polar White",Color.rgb(235,245,255),Color.rgb(15,18,25),.72f,.55f,true,false,true,false,true,false,false,true));
        p.add(new EffectPreset("quiet-grid","Quiet Grid",Color.rgb(255,211,55),dark,.42f,.25f,false,false,true,false,false,false,false,false));
        p.add(new EffectPreset("particle-storm","Particle Storm",Color.rgb(100,190,255),dark,1.35f,1.55f,true,true,false,false,false,true,false,true));
        p.add(new EffectPreset("aurora-field","Aurora Field",Color.rgb(93,225,190),deep,.92f,.42f,true,false,false,false,true,false,false,true));
        p.add(new EffectPreset("orbital","Orbital",Color.rgb(190,145,255),dark,.9f,.82f,true,true,false,false,false,true,false,true));
        p.add(new EffectPreset("spectrum","Spectrum Floor",Color.rgb(255,211,55),dark,.95f,.9f,false,false,false,false,false,false,true,false));
        p.add(new EffectPreset("scan-room","Scan Room",Color.rgb(70,160,255),dark,.65f,.7f,false,false,true,true,false,false,false,true));
        ALL=Collections.unmodifiableList(p);
    }
    private EffectPresetCatalog() {}
    public static List<EffectPreset> all() { return ALL; }
    public static EffectPreset find(String id) {
        if (id == null) return ALL.get(0);
        for (EffectPreset preset:ALL) if (preset.id.equals(id)) return preset;
        return ALL.get(0);
    }
}
