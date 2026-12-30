package com.yinetsu.testtarget;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.content.res.ColorStateList;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Demo game used as the patch target.
 *
 * The score values live in static fields so the injected Yinetsu scanner can
 * find them in this app's own memory and write new values back.
 */
public class MainActivity extends Activity {
    public static volatile int coins = 100;
    public static volatile int lives = 3;
    public static volatile int level = 1;

    private final Handler ticker = new Handler(Looper.getMainLooper());
    private TextView coinValue;
    private TextView lifeValue;
    private TextView levelValue;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        build();
    }

    @Override protected void onResume() {
        super.onResume();
        ticker.post(refresh);
    }

    @Override protected void onPause() {
        ticker.removeCallbacks(refresh);
        super.onPause();
    }

    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            if (coinValue != null) coinValue.setText(String.valueOf(coins));
            if (lifeValue != null) lifeValue.setText(String.valueOf(lives));
            if (levelValue != null) levelValue.setText(String.valueOf(level));
            ticker.postDelayed(this, 400);
        }
    };

    private int dp(float value) {
        return (int) (value * getResources().getDisplayMetrics().density + .5f);
    }

    private void build() {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setGravity(Gravity.CENTER_HORIZONTAL);
        page.setPadding(dp(22), dp(28), dp(22), dp(22));
        page.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xFF10131C, 0xFF1A1024, 0xFF0A0C12}));

        TextView title = label("RETRO WORLD DEMO", 20, 0xFFFFD337, true);
        title.setGravity(Gravity.CENTER);
        page.addView(title, new LinearLayout.LayoutParams(-1, dp(40)));

        TextView subtitle = label("YINETSU PATCH TEST TARGET", 9, 0xFF9AA3B4, true);
        subtitle.setGravity(Gravity.CENTER);
        subtitle.setLetterSpacing(.18f);
        LinearLayout.LayoutParams subP = new LinearLayout.LayoutParams(-1, dp(28));
        page.addView(subtitle, subP);

        LinearLayout stats = new LinearLayout(this);
        stats.setOrientation(LinearLayout.HORIZONTAL);
        stats.setGravity(Gravity.CENTER);
        coinValue = stat(stats, "COINS", coins);
        lifeValue = stat(stats, "LIVES", lives);
        levelValue = stat(stats, "LEVEL", level);
        LinearLayout.LayoutParams statsP = new LinearLayout.LayoutParams(-1, dp(96));
        statsP.topMargin = dp(18);
        page.addView(stats, statsP);

        Button add = button("+10 COINS", 0xFFFFD337, 0xFF14161B);
        add.setOnClickListener(v -> coins += 10);
        LinearLayout.LayoutParams addP = new LinearLayout.LayoutParams(-1, dp(52));
        addP.topMargin = dp(20);
        page.addView(add, addP);

        Button hurt = button("LOSE A LIFE", 0x00000000, 0xFFF57378);
        GradientDrawable hurtBg = new GradientDrawable();
        hurtBg.setColor(0x00000000);
        hurtBg.setCornerRadius(dp(14));
        hurtBg.setStroke(dp(1), 0x66F57378);
        hurt.setBackground(new RippleDrawable(ColorStateList.valueOf(0x22F57378), hurtBg, null));
        LinearLayout.LayoutParams hurtP = new LinearLayout.LayoutParams(-1, dp(50));
        hurtP.topMargin = dp(10);
        page.addView(hurt, hurtP);
        hurt.setOnClickListener(v -> lives = Math.max(0, lives - 1));

        TextView note = label("Values above are plain static fields. Patch this app with Yinetsu, then scan and edit them from the injected menu.",
                9, 0xFF7C8698, false);
        note.setGravity(Gravity.CENTER);
        note.setPadding(0, dp(18), 0, 0);
        page.addView(note, new LinearLayout.LayoutParams(-1, -2));

        setContentView(page);
    }

    private TextView label(String value, float size, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        if (bold) view.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        return view;
    }

    private TextView stat(LinearLayout parent, String caption, int value) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setPadding(dp(10), dp(12), dp(10), dp(12));
        GradientDrawable background = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xFF1E2331, 0xFF12151E});
        background.setCornerRadius(dp(16));
        background.setStroke(dp(1), 0x33FFFFFF);
        box.setBackground(background);
        TextView captionView = label(caption, 8, 0xFF8D96A8, true);
        captionView.setLetterSpacing(.14f);
        box.addView(captionView);
        TextView valueView = label(String.valueOf(value), 26, 0xFFFFFFFF, true);
        box.addView(valueView);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, -2, 1);
        params.setMargins(dp(5), 0, dp(5), 0);
        parent.addView(box, params);
        return valueView;
    }

    private Button button(String value, int fill, int textColor) {
        Button view = new Button(this);
        view.setText(value);
        view.setAllCaps(false);
        view.setTextSize(12);
        view.setLetterSpacing(.08f);
        view.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        view.setTextColor(textColor);
        GradientDrawable background = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{0xFFFFE58A, 0xFFFFD337, 0xFFECB220});
        background.setCornerRadius(dp(14));
        view.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), background, null));
        return view;
    }
}
