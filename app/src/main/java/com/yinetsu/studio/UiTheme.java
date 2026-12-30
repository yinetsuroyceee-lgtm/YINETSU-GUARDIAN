package com.yinetsu.studio;

import android.content.Context;
import android.graphics.Color;
import zenx.yinetsu.guardian.R;

/**
 * Single source of truth for every Yinetsu Guardian color.
 *
 * The launcher initializes the Tactical HUD in dark mode once; light mode
 * remains available from the main screen or overlay SETTINGS and is persisted.
 */
public final class UiTheme {
    public static final String PREFS = "yinetsu_preferences";
    public static final String KEY_MODE = "theme_mode";
    public static final int MODE_LIGHT = 0;
    public static final int MODE_DARK = 1;

    public static final String ACTION_THEME_CHANGED = "zenx.yinetsu.guardian.action.THEME_CHANGED";

    public static final int DEFAULT_ACCENT = 0xFFFFD337;
    private static final int BLUE = 0xFF46A0FF;
    private static final int RED = 0xFFFF535F;
    private static final int WHITE = 0xFFFFFFFF;

    private static int mode = MODE_LIGHT;
    private static int currentAccent = DEFAULT_ACCENT;

    private UiTheme() {}

    public static void load(Context context) {
        if (context == null) return;
        android.content.SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        mode = prefs.getInt(KEY_MODE, MODE_LIGHT);
        if (mode != MODE_DARK) mode = MODE_LIGHT;
        currentAccent = prefs.getInt("accent", DEFAULT_ACCENT);
    }

    /** Selected accent shared by the floating service and all extracted tab panels. */
    public static int selectedAccent(Context context) {
        if (context != null) {
            currentAccent = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getInt("accent", DEFAULT_ACCENT);
        }
        return currentAccent;
    }

    /** Updates the in-memory palette immediately, before the next view rebuild. */
    public static void setAccent(Context context, int accent) {
        currentAccent = accent;
        if (context != null) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putInt("accent", accent).apply();
        }
    }


    /** Applies the currently selected accent to the insertion cursor on Android 10+. */
    public static void applyEditTextAccent(android.widget.EditText field, Context context) {
        if (field == null || android.os.Build.VERSION.SDK_INT < 29) return;
        try {
            android.graphics.drawable.Drawable cursor = field.getTextCursorDrawable();
            if (cursor != null) {
                cursor = cursor.mutate();
                cursor.setTint(selectedAccent(context));
                field.setTextCursorDrawable(cursor);
            }
        } catch (Throwable ignored) {}
    }

    /** Full-color YG emblem variants preserve the metallic black-and-accent artwork. */
    public static int logoDrawableForAccent(int accent) {
        if (accent == BLUE) return R.drawable.yg_logo_blue;
        if (accent == RED) return R.drawable.yg_logo_red;
        if (accent == WHITE) return R.drawable.yg_logo_white;
        return R.drawable.yg_logo;
    }

    /** Current logo resource from the selected global accent preference. */
    public static int logoDrawable(Context context) {
        return logoDrawableForAccent(selectedAccent(context));
    }

    /** Legacy tint helper retained for compatibility; full-color logos should not use it. */
    public static int logoTint(Context context) {
        int accent = selectedAccent(context);
        return isDark() ? accent : accentInk(accent);
    }

    public static int currentAccent() { return currentAccent; }
    public static int mode() { return mode; }
    public static boolean isDark() { return mode == MODE_DARK; }
    public static boolean isLight() { return mode == MODE_LIGHT; }
    public static String modeName() { return isDark() ? "DARK" : "LIGHT"; }

    public static void setMode(Context context, int next) {
        mode = (next == MODE_DARK) ? MODE_DARK : MODE_LIGHT;
        if (context != null) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(KEY_MODE, mode).apply();
        }
    }

    public static void toggle(Context context) {
        setMode(context, isDark() ? MODE_LIGHT : MODE_DARK);
    }

    public static int tint(int color, int alpha) {
        return (color & 0x00ffffff) | (alpha << 24);
    }

    /* ---------------------------------------------------------------- accent */

    /** Fill color for accent chips. Light mode uses deeper tones so they stay readable. */
    public static int accentFill(int accent) {
        if (isDark()) return accent;
        if (accent == BLUE) return 0xFF2F86DB;
        if (accent == RED) return 0xFFE23B47;
        if (accent == WHITE) return 0xFFFFFFFF;
        return 0xFFD9A310;
    }

    /** Ink color for accent text. Light mode darkens the accent so text stays legible. */
    public static int accentInk(int accent) {
        if (isDark()) return accent;
        if (accent == BLUE) return 0xFF1B5FAE;
        if (accent == RED) return 0xFFC3283A;
        if (accent == WHITE) return 0xFF667085;
        return 0xFF96690A;
    }

    /* ------------------------------------------------------------------ text */

    public static int textPrimary() { return isDark() ? 0xFFFFFFFF : 0xFF111726; }
    public static int textSecondary() { return isDark() ? 0xFFB4BCCA : 0xFF4A566D; }
    public static int textMuted() { return isDark() ? 0xFF97A2B3 : 0xFF6D798F; }
    public static int textFaint() { return isDark() ? 0xFF8B93A4 : 0xFF7C879B; }
    public static int textDim() { return isDark() ? 0xFF9BA5B5 : 0xFF5D697F; }
    public static int onAccent() { return isDark() ? 0xFF0C0E12 : 0xFF14161B; }
    public static int positive() { return isDark() ? 0xFF78DCA0 : 0xFF1E9E5A; }
    public static int warning() { return accentInk(currentAccent); }

    /* --------------------------------------------------------------- surfaces */

    public static int panelTop() { return isDark() ? 0xFF191D27 : 0xFFFFFFFF; }
    public static int panelBottom() { return isDark() ? 0xFF090B10 : 0xFFEDF2F9; }
    public static int cardTop() { return isDark() ? 0xFF1E232E : 0xFFFFFFFF; }
    public static int cardBottom() { return isDark() ? 0xFF13171F : 0xFFF4F7FC; }
    public static int metricTop() { return isDark() ? 0xFF11141C : 0xFFF8FAFE; }
    public static int metricBottom() { return isDark() ? 0xFF0C0E14 : 0xFFEEF2F8; }
    public static int chipBg() { return isDark() ? 0xFF161A23 : 0xFFFFFFFF; }
    public static int chipStroke() { return isDark() ? tint(Color.WHITE, 34) : tint(Color.BLACK, 26); }
    public static int hairline() { return isDark() ? tint(Color.WHITE, 22) : tint(Color.BLACK, 22); }
    public static int rippleSoft() { return isDark() ? tint(Color.WHITE, 46) : tint(Color.BLACK, 30); }
    public static int presetTileBg() { return isDark() ? 0xFF141822 : 0xFFF7F9FD; }
    public static int tabBarBg() { return isDark() ? 0xFF0B0D13 : 0xFFF1F5FB; }
    public static int tabIdleBg() { return isDark() ? tint(Color.WHITE, 10) : tint(Color.BLACK, 8); }
    public static int tabIdleStroke() { return isDark() ? tint(Color.WHITE, 16) : tint(Color.BLACK, 22); }
    public static int tabIdleText() { return isDark() ? 0xFFC4CCD8 : 0xFF3E4A60; }

    /* -------------------------------------------------------------- controls */

    public static int trackOff() { return isDark() ? 0xFF262C39 : 0xFFD3DAE6; }
    public static int trackOffStroke() { return isDark() ? 0xFF4A5365 : 0xFFB4BDCC; }
    public static int knobOff() { return isDark() ? 0xFF8590A2 : 0xFF8A94A6; }
    public static int railTrack() { return isDark() ? 0xFF303745 : 0xFFD5DCE8; }
    public static int railMarker() { return isDark() ? Color.WHITE : 0xFF1B2434; }
    public static int handle() { return isDark() ? tint(Color.WHITE, 54) : tint(Color.BLACK, 40); }
    public static int closeFill() { return isDark() ? tint(Color.WHITE, 18) : tint(Color.BLACK, 12); }
    public static int sheenTop() { return isDark() ? tint(Color.WHITE, 24) : tint(Color.BLACK, 12); }
    public static int sheenBottom() { return tint(Color.WHITE, 0); }
    public static int fadeTop() { return isDark() ? 0x00090B10 : 0x00EDF2F9; }
    public static int fadeBottom() { return isDark() ? 0xFF090B10 : 0xFFEDF2F9; }

    /* ------------------------------------------------------------ main screen */

    public static int pageTop() { return isDark() ? 0xFF080A0F : 0xFFFFFFFF; }
    public static int pageMid() { return isDark() ? 0xFF0E1119 : 0xFFF3F6FB; }
    public static int pageBottom() { return isDark() ? 0xFF080A0F : 0xFFE7EDF7; }
    public static int pageCardTop() { return isDark() ? 0xFF181C26 : 0xFFFFFFFF; }
    public static int pageCardBottom() { return isDark() ? 0xFF0F1219 : 0xFFF6F8FC; }
    public static int pageStroke() { return isDark() ? tint(Color.WHITE, 30) : tint(Color.BLACK, 22); }
    public static int statusBar() { return isDark() ? 0xFF080A0F : 0xFFF3F6FB; }
    public static int navBar() { return isDark() ? 0xFF080A0F : 0xFFF3F6FB; }
    public static int pageGlow() { return tint(currentAccent, isDark() ? 64 : 85); }
}
