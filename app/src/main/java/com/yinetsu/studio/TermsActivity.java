package com.yinetsu.studio;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** First-launch Terms gate. Acceptance is explicit and versioned. */
public final class TermsActivity extends Activity {
    private static final String PREFS = "yg_legal_acceptance";
    private static final String KEY_VERSION = "accepted_terms_version";
    private static final int TERMS_VERSION = 1;

    private int dp(float value) {
        return (int) (value * getResources().getDisplayMetrics().density + .5f);
    }

    public static boolean hasAcceptedCurrentTerms(Activity activity) {
        return activity.getSharedPreferences(PREFS, MODE_PRIVATE)
                .getInt(KEY_VERSION, 0) >= TERMS_VERSION;
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        UiTheme.load(this);
        getWindow().setStatusBarColor(UiTheme.statusBar());
        getWindow().setNavigationBarColor(UiTheme.navBar());
        buildTermsScreen();
    }

    private void buildTermsScreen() {
        final int accent = UiTheme.accentFill(UiTheme.selectedAccent(this));
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(18), dp(20), dp(16));
        root.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{UiTheme.pageTop(), UiTheme.pageMid(), UiTheme.pageBottom()}));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setGravity(Gravity.CENTER);
        TextView brand = text("YINETSU GUARDIAN", 11, UiTheme.textMuted(), true);
        brand.setLetterSpacing(.22f);
        header.addView(brand);
        TextView title = text("TERMS OF SERVICE", 23, UiTheme.textPrimary(), true);
        title.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(-1, -2);
        titleParams.topMargin = dp(8);
        header.addView(title, titleParams);
        TextView subtitle = text("PLEASE READ CAREFULLY BEFORE CONTINUING", 9,
                UiTheme.textFaint(), true);
        subtitle.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams subParams = new LinearLayout.LayoutParams(-1, -2);
        subParams.topMargin = dp(5);
        header.addView(subtitle, subParams);
        LinearLayout.LayoutParams headerParams = new LinearLayout.LayoutParams(-1, -2);
        headerParams.bottomMargin = dp(15);
        root.addView(header, headerParams);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(false);
        scroll.setClipToPadding(false);
        LinearLayout.LayoutParams scrollParams = new LinearLayout.LayoutParams(-1, 0, 1f);
        root.addView(scroll, scrollParams);

        LinearLayout document = new LinearLayout(this);
        document.setOrientation(LinearLayout.VERTICAL);
        document.setPadding(dp(16), dp(17), dp(16), dp(20));
        GradientDrawable docBg = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{UiTheme.pageCardTop(), UiTheme.pageCardBottom()});
        docBg.setCornerRadius(dp(17));
        docBg.setStroke(dp(1), UiTheme.pageStroke());
        document.setBackground(docBg);
        scroll.addView(document, new ScrollView.LayoutParams(-1, -2));

        addParagraph(document, "Please read these Terms of Service carefully before using Yinetsu Guardian.", 13, true);
        addParagraph(document, "By accessing or using this application, you acknowledge that you have read, understood, and agreed to the following terms and conditions.", 12, false);

        addSection(document, "01. USE AT YOUR OWN RISK",
                "Yinetsu Guardian is provided for educational, experimental, and authorized software testing purposes.\n\nYou acknowledge that using this application may involve risks, including application instability, unexpected behavior, crashes, or other unintended consequences.\n\nYou assume responsibility for your use of the application.");
        addSection(document, "02. ACCOUNT BAN DISCLAIMER",
                "Using third-party modification or memory manipulation tools may violate certain games' Terms of Service.\n\nYour game account may be suspended, restricted, or permanently banned.\n\nYinetsu Guardian does not guarantee protection against account bans, detection systems, or other enforcement actions.");
        addSection(document, "03. GAME COMPATIBILITY",
                "Not every game or application is supported.\n\nCertain features may not function correctly depending on the game version, device architecture, Android version, security restrictions, or other technical limitations.\n\nCompatibility is not guaranteed.");
        addSection(document, "04. STRICTLY PROHIBITED APPLICATIONS",
                "Using Yinetsu Guardian with banking applications, financial management applications, payment processing applications, digital wallets, cryptocurrency wallets, or applications containing sensitive financial information is strictly prohibited.\n\nYinetsu Guardian must never be used to manipulate, access, or interfere with financial transactions or sensitive financial data.");
        addSection(document, "05. NO GUARANTEE OF PERFORMANCE",
                "All features are provided on an \"AS IS\" and \"AS AVAILABLE\" basis.\n\nWe do not guarantee that every feature will work correctly, continuously, or without errors.");
        addSection(document, "06. GAME UPDATES AND CHANGES",
                "Game developers may introduce updates, security changes, or compatibility restrictions that affect Yinetsu Guardian's functionality.\n\nWe are not responsible for features becoming unavailable due to third-party updates.");
        addSection(document, "07. USER RESPONSIBILITY",
                "You are solely responsible for how you use the application, the games and applications you choose to interact with, following applicable laws and third-party Terms of Service, and any consequences resulting from unauthorized usage.");
        addSection(document, "08. PROHIBITED ACTIVITIES",
                "You may not use Yinetsu Guardian for fraudulent activities, unauthorized access to applications or systems, financial manipulation or theft, malicious activities, or activities that violate applicable laws.");
        addSection(document, "09. THIRD-PARTY DISCLAIMER",
                "Yinetsu Guardian is an independent application. It is not affiliated with, endorsed by, or officially associated with any third-party game developer, publisher, or application provider unless explicitly stated.\n\nAll third-party trademarks and properties belong to their respective owners.");
        addSection(document, "10. APPLICATION STABILITY",
                "Certain operations may cause unexpected application behavior, performance issues, or crashes. You acknowledge these technical limitations when using the application.");
        addSection(document, "11. UPDATES AND MODIFICATIONS",
                "We reserve the right to modify, update, suspend, or discontinue application features at any time.");
        addSection(document, "12. LIMITATION OF LIABILITY",
                "To the extent permitted by applicable law, the developers of Yinetsu Guardian shall not be liable for damages, account restrictions, data loss, or other consequences arising from the use or inability to use the application.\n\nNothing in these terms excludes liability that cannot legally be excluded.");
        addSection(document, "13. ACCEPTANCE OF TERMS",
                "By selecting the AGREE button, you confirm that you have read and understood these Terms of Service, understand the potential risks of using Yinetsu Guardian, accept responsibility for your use of the application, and agree to comply with these Terms of Service.\n\nIf you do not agree, please exit the application.");

        TextView footer = text("YINETSU GUARDIAN\nIndependent Software Project\n\nThank you for using Yinetsu Guardian.\n\nZen-X Team\nAll Rights Reserved 2025 - 2026", 10,
                UiTheme.textMuted(), true);
        footer.setGravity(Gravity.CENTER);
        footer.setPadding(0, dp(22), 0, dp(5));
        document.addView(footer, new LinearLayout.LayoutParams(-1, -2));

        TextView scrollHint = text("SCROLL TO THE BOTTOM TO ENABLE AGREE", 9,
                UiTheme.textMuted(), true);
        scrollHint.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams hintParams = new LinearLayout.LayoutParams(-1, dp(30));
        hintParams.topMargin = dp(8);
        root.addView(scrollHint, hintParams);

        Button agree = new Button(this);
        agree.setText("AGREE");
        agree.setAllCaps(false);
        agree.setTextSize(13);
        agree.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        agree.setLetterSpacing(.12f);
        agree.setTextColor(UiTheme.onAccent());
        GradientDrawable agreeBg = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{accent, UiTheme.accentInk(UiTheme.selectedAccent(this))});
        agreeBg.setCornerRadius(dp(14));
        agree.setBackground(agreeBg);
        agree.setEnabled(false);
        agree.setAlpha(.38f);
        LinearLayout.LayoutParams agreeParams = new LinearLayout.LayoutParams(-1, dp(52));
        agreeParams.topMargin = dp(5);
        root.addView(agree, agreeParams);

        scroll.setOnScrollChangeListener((View v, int x, int y, int oldX, int oldY) -> {
            View child = scroll.getChildAt(0);
            if (child == null) return;
            int bottom = child.getBottom();
            int viewport = scroll.getHeight() + y;
            boolean reachedBottom = viewport >= bottom - dp(12);
            if (reachedBottom && !agree.isEnabled()) {
                agree.setEnabled(true);
                agree.setAlpha(1f);
                scrollHint.setText("YOU HAVE REACHED THE END — YOU MAY AGREE");
                scrollHint.setTextColor(UiTheme.positive());
            }
        });
        // Short documents or unusually tall screens should still require a real scroll/read pass.
        scroll.post(() -> {
            View child = scroll.getChildAt(0);
            if (child != null && child.getHeight() <= scroll.getHeight()) {
                scrollHint.setText("READ THE TERMS ABOVE, THEN TAP AGREE");
                agree.setEnabled(true);
                agree.setAlpha(1f);
            }
        });

        agree.setOnClickListener(v -> {
            if (!agree.isEnabled()) return;
            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .putInt(KEY_VERSION, TERMS_VERSION).apply();
            Intent main = new Intent(this, MainActivity.class);
            main.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
            startActivity(main);
            finish();
        });
        setContentView(root);
    }

    private void addSection(LinearLayout parent, String heading, String body) {
        TextView h = text(heading, 12, UiTheme.accentInk(UiTheme.selectedAccent(this)), true);
        h.setLetterSpacing(.035f);
        LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(-1, -2);
        hp.topMargin = dp(19);
        hp.bottomMargin = dp(7);
        parent.addView(h, hp);
        addParagraph(parent, body, 11.5f, false);
    }

    private void addParagraph(LinearLayout parent, String value, float size, boolean strong) {
        TextView paragraph = text(value, size, UiTheme.textSecondary(), strong);
        paragraph.setLineSpacing(dp(3), 1f);
        parent.addView(paragraph, new LinearLayout.LayoutParams(-1, -2));
    }

    private TextView text(String value, float size, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        if (bold) view.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        return view;
    }
}
