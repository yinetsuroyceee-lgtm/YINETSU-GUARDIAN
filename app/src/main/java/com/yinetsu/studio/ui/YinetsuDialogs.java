package com.yinetsu.studio.ui;

import android.app.Dialog;
import android.content.Context;
import android.content.DialogInterface;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.content.res.ColorStateList;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.yinetsu.studio.UiTheme;

/**
 * The Yinetsu dialog kit.
 *
 * No stock AlertDialog is used anywhere in the patch flow. Every dialog is a
 * custom view: rounded glass card, neon accent, spring entrance and a real
 * animated loader while the engine works.
 */
public final class YinetsuDialogs {

    private YinetsuDialogs() {
    }

    /* ----------------------------------------------------------------- shell */

    private static Dialog shell(Context context, View content) {
        Dialog dialog = new Dialog(context);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setContentView(content);
        dialog.setCanceledOnTouchOutside(false);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
            window.setDimAmount(.72f);
            WindowManager.LayoutParams params = window.getAttributes();
            params.width = ViewGroup.LayoutParams.MATCH_PARENT;
            params.height = ViewGroup.LayoutParams.WRAP_CONTENT;
            window.setAttributes(params);
        }
        return dialog;
    }

    /** Springs the card into place when the dialog opens. */
    private static void animateIn(final View card) {
        card.setAlpha(0f);
        card.setScaleX(.86f);
        card.setScaleY(.86f);
        card.setTranslationY(dp(card, 18));
        card.animate().alpha(1f).scaleX(1f).scaleY(1f).translationY(0f)
                .setDuration(280).setInterpolator(new DecelerateInterpolator(1.6f)).start();
    }

    /** Fades the card out and closes the dialog afterwards. */
    public static void animateOut(final Dialog dialog) {
        if (dialog == null || !dialog.isShowing()) return;
        View card = dialog.findViewById(android.R.id.content);
        if (card == null) {
            dialog.dismiss();
            return;
        }
        card.animate().alpha(0f).scaleX(.92f).scaleY(.92f).setDuration(160)
                .withEndAction(dialog::dismiss).start();
    }

    /* --------------------------------------------------------------- pieces */

    private static LinearLayout card(Context context) {
        LinearLayout box = new LinearLayout(context);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(box, 20), dp(box, 20), dp(box, 20), dp(box, 16));
        GradientDrawable background = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{UiTheme.cardTop(), UiTheme.cardBottom()});
        background.setCornerRadius(dp(box, 24));
        background.setStroke(dp(box, 1), UiTheme.hairline());
        box.setBackground(background);
        return box;
    }

    private static TextView text(Context context, String value, float size, int color, boolean bold) {
        TextView view = new TextView(context);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        if (bold) view.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        return view;
    }

    /** Small pill used as the dialog action button. */
    private static TextView action(Context context, String label, boolean primary) {
        TextView button = text(context, label, 12, primary ? UiTheme.onAccent() : UiTheme.textSecondary(), true);
        button.setGravity(Gravity.CENTER);
        button.setLetterSpacing(.08f);
        button.setPadding(dp(button, 18), dp(button, 13), dp(button, 18), dp(button, 13));
        GradientDrawable shape = new GradientDrawable();
        if (primary) {
            shape.setOrientation(GradientDrawable.Orientation.TL_BR);
            shape.setColors(new int[]{UiTheme.tint(UiTheme.accentFill(UiTheme.selectedAccent(context)), 235),
                    UiTheme.accentFill(UiTheme.selectedAccent(context))});
            shape.setStroke(dp(button, 1), UiTheme.tint(UiTheme.accentFill(UiTheme.selectedAccent(context)), 140));
        } else {
            shape.setColor(UiTheme.chipBg());
            shape.setStroke(dp(button, 1), UiTheme.chipStroke());
        }
        shape.setCornerRadius(dp(button, 14));
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(UiTheme.rippleSoft()), shape, null));
        button.setClickable(true);
        button.setFocusable(true);
        return button;
    }

    private static LinearLayout row(Context context) {
        LinearLayout line = new LinearLayout(context);
        line.setOrientation(LinearLayout.HORIZONTAL);
        line.setGravity(Gravity.CENTER_VERTICAL);
        return line;
    }

    private static void spacer(LinearLayout parent, int height) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(1, dp(parent, height));
        parent.addView(new View(parent.getContext()), params);
    }

    /* -------------------------------------------------------------- confirm */

    /**
     * The ANTI SPLIT switch of the patch dialog.
     *
     * The option lives in the inject dialog and not in the header of the
     * patcher: it belongs to the patch that is about to run, not to the
     * screen behind it.
     */
    public interface AntiSplit {
        /** True when the result is ONE apk, even for a split package. */
        boolean enabled();

        /** Turns the mode on or off. */
        void setEnabled(boolean value);
    }

    /**
     * The REMOVE ADS switch of the patch dialog.
     *
     * <p>It sits right under the ANTI SPLIT card: both options belong to the
     * patch that is about to run, not to the screen behind it.</p>
     */
    public interface RemoveAds {
        /** True when the ads of the target have to be taken out. */
        boolean enabled();

        /** Turns the ad removal on or off. */
        void setEnabled(boolean value);
    }

    /** The line that tells what the ANTI SPLIT mode does. */
    private static final String ANTI_SPLIT_ONE_APK =
            "One APK: the split requirement is removed and the split libraries are merged in.";
    private static final String ANTI_SPLIT_SET =
            "One APK as well (it always installs on its own) and the container with the splits "
                    + "is written next to it.";

    /** The lines that tell what the REMOVE ADS mode does. */
    private static final String REMOVE_ADS_ON =
            "No ads: the ad entry points of the app are taken out and the ad views are hidden "
                    + "while it runs.";
    private static final String REMOVE_ADS_OFF =
            "Ads stay: the app is patched, but its ad slots are left alone.";

    /**
     * One option card of the patch dialog: a title, a line of text and an
     * ON/OFF chip that can be tapped.
     *
     * @param on the live state of the option
     * @param persist what is called when the state changes
     */
    private static LinearLayout optionCard(final Context context, LinearLayout box, String title,
                                           final String onNote, final String offNote,
                                           final boolean[] on, final Runnable persist) {
        final TextView state = text(context, on[0] ? "ON" : "OFF", 9,
                on[0] ? UiTheme.accentInk(UiTheme.selectedAccent(context))
                        : UiTheme.textSecondary(), true);
        state.setGravity(Gravity.CENTER);
        state.setPadding(dp(box, 14), dp(box, 8), dp(box, 14), dp(box, 8));
        GradientDrawable stateBg = new GradientDrawable();
        stateBg.setColor(UiTheme.chipBg());
        stateBg.setStroke(dp(box, 1), UiTheme.chipStroke());
        stateBg.setCornerRadius(dp(box, 12));
        state.setBackground(new RippleDrawable(ColorStateList.valueOf(UiTheme.rippleSoft()),
                stateBg, null));

        final TextView note = text(context, on[0] ? onNote : offNote, 9, UiTheme.textMuted(), false);
        note.setPadding(0, dp(box, 3), 0, 0);

        LinearLayout option = row(context);
        option.setPadding(dp(box, 12), dp(box, 10), dp(box, 12), dp(box, 10));
        GradientDrawable optionBg = new GradientDrawable();
        optionBg.setColor(UiTheme.metricTop());
        optionBg.setCornerRadius(dp(box, 13));
        optionBg.setStroke(dp(box, 1), UiTheme.hairline());
        option.setBackground(new RippleDrawable(ColorStateList.valueOf(UiTheme.rippleSoft()),
                optionBg, null));
        option.setContentDescription(title);

        LinearLayout optionTitles = new LinearLayout(context);
        optionTitles.setOrientation(LinearLayout.VERTICAL);
        optionTitles.addView(text(context, title, 11.5f, UiTheme.textPrimary(), true));
        optionTitles.addView(note);
        option.addView(optionTitles, new LinearLayout.LayoutParams(0, -2, 1));
        LinearLayout.LayoutParams stateParams = new LinearLayout.LayoutParams(-2, -2);
        stateParams.leftMargin = dp(box, 10);
        option.addView(state, stateParams);
        box.addView(option);

        final Runnable toggle = new Runnable() {
            @Override public void run() {
                on[0] = !on[0];
                if (persist != null) {
                    try {
                        persist.run();
                    } catch (Throwable ignored) {
                    }
                }
                state.setText(on[0] ? "ON" : "OFF");
                state.setTextColor(on[0]
                        ? UiTheme.accentInk(UiTheme.selectedAccent(context))
                        : UiTheme.textSecondary());
                note.setText(on[0] ? onNote : offNote);
            }
        };
        option.setOnClickListener(v -> toggle.run());
        state.setOnClickListener(v -> toggle.run());
        return option;
    }

    /**
     * Patch confirmation. Shows the real target icon, the target name, what the
     * patch does and where the result is written.
     */
    public static Dialog confirmPatch(Context context, android.graphics.drawable.Drawable icon,
                                      String appName, String packageName, String detail,
                                      String outputPath, final AntiSplit antiSplit,
                                      final RemoveAds removeAds,
                                      final Runnable onConfirm) {
        LinearLayout box = card(context);

        LinearLayout head = row(context);
        if (icon != null) {
            ImageView image = new ImageView(context);
            image.setImageDrawable(icon);
            FrameLayout frame = new FrameLayout(context);
            frame.addView(image, new FrameLayout.LayoutParams(dp(box, 48), dp(box, 48)));
            GradientDrawable plate = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                    new int[]{UiTheme.metricTop(), UiTheme.metricBottom()});
            plate.setCornerRadius(dp(box, 14));
            plate.setStroke(dp(box, 1), UiTheme.hairline());
            frame.setBackground(plate);
            frame.setPadding(dp(box, 5), dp(box, 5), dp(box, 5), dp(box, 5));
            head.addView(frame, new LinearLayout.LayoutParams(dp(box, 56), dp(box, 56)));
        }

        LinearLayout titles = new LinearLayout(context);
        titles.setOrientation(LinearLayout.VERTICAL);
        TextView eyebrow = text(context, "Y I N E T S U   P A T C H E R", 8.5f,
                UiTheme.accentInk(UiTheme.selectedAccent(context)), true);
        titles.addView(eyebrow);
        TextView title = text(context, appName, 17, UiTheme.textPrimary(), true);
        title.setPadding(0, dp(box, 3), 0, 0);
        title.setMaxLines(2);
        titles.addView(title);
        TextView sub = text(context, packageName, 9.5f, UiTheme.textMuted(), false);
        sub.setPadding(0, dp(box, 2), 0, 0);
        titles.addView(sub);
        LinearLayout.LayoutParams titlesParams = new LinearLayout.LayoutParams(0, -2, 1);
        titlesParams.leftMargin = dp(box, 12);
        head.addView(titles, titlesParams);
        box.addView(head);

        spacer(box, 14);

        TextView body = text(context, detail, 11.5f, UiTheme.textSecondary(), false);
        body.setLineSpacing(dp(box, 3), 1f);
        box.addView(body);

        spacer(box, 12);

        LinearLayout pathBox = new LinearLayout(context);
        pathBox.setOrientation(LinearLayout.VERTICAL);
        pathBox.setPadding(dp(box, 12), dp(box, 10), dp(box, 12), dp(box, 10));
        GradientDrawable pathBg = new GradientDrawable();
        pathBg.setColor(UiTheme.metricTop());
        pathBg.setCornerRadius(dp(box, 13));
        pathBg.setStroke(dp(box, 1), UiTheme.hairline());
        pathBox.setBackground(pathBg);
        pathBox.addView(text(context, "OUTPUT", 8, UiTheme.textFaint(), true));
        TextView path = text(context, outputPath, 9.5f, UiTheme.accentInk(UiTheme.selectedAccent(context)), false);
        path.setPadding(0, dp(box, 4), 0, 0);
        pathBox.addView(path);
        box.addView(pathBox);

        spacer(box, 12);

        // The ANTI SPLIT option: it belongs to the patch that is about to run,
        // so it lives in this dialog and not in the header of the patcher.
        if (antiSplit != null) {
            final boolean[] on = {antiSplit.enabled()};
            optionCard(context, box, "ANTI SPLIT", ANTI_SPLIT_ONE_APK, ANTI_SPLIT_SET, on,
                    new Runnable() {
                        @Override public void run() {
                            try {
                                antiSplit.setEnabled(on[0]);
                            } catch (Throwable ignored) {
                            }
                        }
                    });
        }

        // The REMOVE ADS option sits directly under the ANTI SPLIT card.
        if (removeAds != null) {
            spacer(box, 8);
            final boolean[] on = {removeAds.enabled()};
            optionCard(context, box, "REMOVE ADS", REMOVE_ADS_ON, REMOVE_ADS_OFF, on,
                    new Runnable() {
                        @Override public void run() {
                            try {
                                removeAds.setEnabled(on[0]);
                            } catch (Throwable ignored) {
                            }
                        }
                    });
        }

        spacer(box, 16);

        LinearLayout actions = row(context);
        TextView cancel = action(context, "CANCEL", false);
        TextView confirm = action(context, "INJECT AGENT", true);
        LinearLayout.LayoutParams confirmParams = new LinearLayout.LayoutParams(0, -2, 1);
        confirmParams.leftMargin = dp(box, 10);
        actions.addView(cancel, new LinearLayout.LayoutParams(-2, -2));
        actions.addView(confirm, confirmParams);
        box.addView(actions);

        final Dialog dialog = shell(context, box);
        cancel.setOnClickListener(v -> animateOut(dialog));
        confirm.setOnClickListener(v -> {
            animateOut(dialog);
            if (onConfirm != null) onConfirm.run();
        });
        dialog.setOnShowListener(ignored -> animateIn(box));
        dialog.show();
        return dialog;
    }

    /* -------------------------------------------------------------- patching */

    /**
     * Non-blocking live patch interface. It is attached to the Activity decor
     * view instead of opening a dimmed modal dialog, so the app list remains
     * visible and usable while the patch engine runs.
     */
    public static final class PatchProgress {
        public final Dialog dialog = null; // Kept for source compatibility with older callers.
        private final ViewGroup host;
        private final View overlay;
        private final LinearLayout dock;
        private final LinearLayout details;
        private final TextView packageView;
        private final TextView sourceView;
        private final TextView stage;
        private final TextView operationView;
        private final TextView filesView;
        private final TextView bytesView;
        private final TextView percent;
        private final TextView log;
        private final TextView hudLabel;
        private final TextView timer;
        private final TextView expandLabel;
        private final TextView cancelChip;
        private final ShimmerBar bar;
        private final PatchGlyphView loader;
        private final PatchGlyphView hudLoader;
        private final TextView[] stepLabels;
        private final TextView[] stepMarks;
        private final String[] stepKeys;
        private final long startedAt;
        private boolean expanded;
        private boolean finished;
        /** Stage of the last measured fact, reused by the failure mark. */
        private String lastStageKey;
        private final android.os.Handler clock = new android.os.Handler(android.os.Looper.getMainLooper());
        private final Runnable clockTick = new Runnable() {
            @Override public void run() {
                if (overlay.getParent() == null || finished) return;
                long seconds = Math.max(0, (System.currentTimeMillis() - startedAt) / 1000L);
                timer.setText(String.format(java.util.Locale.US, "%02d:%02d", seconds / 60, seconds % 60));
                clock.postDelayed(this, 1000);
            }
        };

        PatchProgress(ViewGroup host, View overlay, LinearLayout dock, LinearLayout details,
                     TextView packageView, TextView sourceView, TextView stage,
                     TextView operationView, TextView filesView, TextView bytesView,
                     TextView percent, TextView log, TextView hudLabel,
                     TextView timer, TextView expandLabel, TextView cancelChip,
                     ShimmerBar bar, PatchGlyphView loader,
                     TextView[] stepLabels, TextView[] stepMarks, String[] stepKeys,
                     long startedAtWall, PatchGlyphView hudLoader) {
            this.host = host;
            this.overlay = overlay;
            this.dock = dock;
            this.details = details;
            this.packageView = packageView;
            this.sourceView = sourceView;
            this.stage = stage;
            this.operationView = operationView;
            this.filesView = filesView;
            this.bytesView = bytesView;
            this.percent = percent;
            this.log = log;
            this.hudLabel = hudLabel;
            this.timer = timer;
            this.expandLabel = expandLabel;
            this.cancelChip = cancelChip;
            this.bar = bar;
            this.loader = loader;
            this.hudLoader = hudLoader;
            this.stepLabels = stepLabels;
            this.stepMarks = stepMarks;
            this.stepKeys = stepKeys;
            this.startedAt = startedAtWall > 0L ? startedAtWall : System.currentTimeMillis();
            clock.post(clockTick);
        }

        /** Expand/collapse the lower dock without blocking the rest of the screen. */
        public void setExpanded(boolean value) {
            if (finished && !value) return;
            if (expanded == value) return;
            expanded = value;
            expandLabel.setText(value ? "COLLAPSE  ˅" : "DETAILS  ˄");
            if (value) {
                details.setAlpha(0f);
                details.setTranslationY(dp(details, 8));
                details.setVisibility(View.VISIBLE);
                details.animate().alpha(1f).translationY(0f).setDuration(220)
                        .setInterpolator(new DecelerateInterpolator(1.4f)).start();
            } else {
                details.animate().alpha(0f).translationY(dp(details, 6)).setDuration(150)
                        .withEndAction(() -> {
                            details.setVisibility(View.GONE);
                            details.setAlpha(1f);
                            details.setTranslationY(0f);
                        }).start();
            }
        }

        /**
         * Applies one measured progress fact.
         *
         * The bar runs indeterminate whenever the current stage cannot
         * measure itself; the number shown is the accumulated measured
         * percent, never an invented one.
         */
        public void update(final com.yinetsu.studio.patch.PatchProgressReporter.Snap snap) {
            if (finished) return;
            if (snap == null) return;
            final int safe = Math.max(0, Math.min(100, snap.percent));
            stage.setText(snap.stageLabel == null ? "Working…" : snap.stageLabel);
            if (operationView != null) {
                operationView.setText(snap.operation == null || snap.operation.length() == 0
                        ? snap.stageLabel : snap.operation);
            }
            percent.setText(safe + "%");
            bar.setIndeterminate(!snap.measurable);
            bar.setProgress(safe);
            log.setText((snap.operation == null ? "" : snap.operation)
                    .toUpperCase(java.util.Locale.US));
            hudLabel.setText("PATCHING  •  " + safe + "%");

            renderFilesLine(snap);
            lastStageKey = snap.stageKey;
            renderTimeline(snap.stageKey, false);
        }

        /** The files / data counters: hidden when the stage cannot measure. */
        private void renderFilesLine(com.yinetsu.studio.patch.PatchProgressReporter.Snap snap) {
            if (filesView != null) {
                if (snap.measurable && snap.unitsTotal > 0) {
                    filesView.setText("FILES  " + snap.unitsDone + " / " + snap.unitsTotal);
                    filesView.setVisibility(View.VISIBLE);
                } else {
                    filesView.setVisibility(View.GONE);
                }
            }
            if (bytesView != null) {
                if (snap.measurable && snap.bytesTotal > 0L) {
                    bytesView.setText("DATA  " + humanBytes(snap.bytesDone)
                            + " / " + humanBytes(snap.bytesTotal));
                    bytesView.setVisibility(View.VISIBLE);
                } else {
                    bytesView.setVisibility(View.GONE);
                }
            }
        }

        /**
         * The canonical timeline. A stage is only ✓ when a LATER stage has
         * started or the job finished successfully — never while its own
         * work is still running.
         */
        private void renderTimeline(String stageKey, boolean allDone) {
            int current = stageKey == null ? 0 : indexOfKey(stageKey);
            if (current < 0) current = 0;
            for (int i = 0; i < stepMarks.length; i++) {
                boolean done = allDone || i < current;
                boolean active = !done && i == current;
                stepMarks[i].setText(done ? "✓" : active ? "●" : "○");
                stepMarks[i].setTextColor(done ? UiTheme.positive()
                        : active ? UiTheme.accentFill(UiTheme.selectedAccent(host.getContext()))
                        : UiTheme.textFaint());
                stepLabels[i].setTextColor(done ? UiTheme.positive()
                        : active ? UiTheme.textPrimary() : UiTheme.textFaint());
            }
        }

        private int indexOfKey(String key) {
            if (key == null || stepKeys == null) return -1;
            for (int i = 0; i < stepKeys.length; i++) {
                if (stepKeys[i].equals(key)) return i;
            }
            return -1;
        }

        /** Shows a concise terminal state; the caller decides when to dismiss. */
        public void finish(String title, String message, boolean success) {
            finished = true;
            clock.removeCallbacks(clockTick);
            loader.stop();
            hudLoader.stop();
            loader.setAccent(success ? UiTheme.positive() : UiTheme.accentFill(UiTheme.currentAccent()));
            hudLoader.setAccent(success ? UiTheme.positive() : UiTheme.accentFill(UiTheme.currentAccent()));
            stage.setText(title);
            percent.setText(success ? "100%" : "FAILED");
            percent.setTextColor(success ? UiTheme.positive() : UiTheme.accentFill(UiTheme.currentAccent()));
            hudLabel.setText(success ? "PATCH COMPLETE" : "PATCH FAILED");
            hudLabel.setTextColor(success ? UiTheme.positive() : UiTheme.accentFill(UiTheme.currentAccent()));
            log.setText(message);
            setExpanded(true);
            if (success) {
                renderTimeline(null, true);
                bar.setProgress(100);
                bar.setIndeterminate(false);
            } else {
                // The failing stage keeps its ● so the user sees WHERE it died.
                renderTimeline(lastStageKey, false);
            }
            if (cancelChip != null) cancelChip.setVisibility(View.GONE);
        }

        /** Fills the static target facts of the patching details. */
        public void target(String packageName, String apkFileName) {
            if (packageView != null) {
                packageView.setText("PACKAGE  " + (packageName == null || packageName.length() == 0
                        ? "— resolved by the engine" : packageName));
            }
            if (sourceView != null) {
                sourceView.setText("SOURCE  " + (apkFileName == null || apkFileName.length() == 0
                        ? "—" : apkFileName));
            }
        }

        /** Removes the overlay and stops all animations/timers. */
        public void dismiss() {
            clock.removeCallbacks(clockTick);
            loader.stop();
            hudLoader.stop();
            overlay.animate().alpha(0f).translationY(dp(overlay, 10)).setDuration(180)
                    .withEndAction(() -> {
                        if (overlay.getParent() == host) host.removeView(overlay);
                    }).start();
        }
    }

    /** Creates the compact top HUD + expandable bottom progress dock. */
    public static PatchProgress showPatching(Context context, String appName) {
        return showPatching(context, appName, System.currentTimeMillis(), null, null);
    }

    /** Legacy three-argument entry, kept for every older caller. */
    public static PatchProgress showPatching(Context context, String appName, long startedAtWall) {
        return showPatching(context, appName, startedAtWall, null, null);
    }

    /**
     * The patching details interface.
     *
     * @param appName    target application name
     * @param packageName target package name (may be null before the engine reads it)
     * @param apkFileName the APK file the patch started from
     */
    public static PatchProgress showPatching(Context context, String appName, long startedAtWall,
                                             String packageName, String apkFileName) {
        if (!(context instanceof android.app.Activity)) {
            throw new IllegalArgumentException("Patching HUD requires an Activity context");
        }
        android.app.Activity activity = (android.app.Activity) context;
        View decor = activity.getWindow().getDecorView();
        if (!(decor instanceof ViewGroup)) throw new IllegalStateException("Activity root unavailable");
        ViewGroup host = (ViewGroup) decor;

        FrameLayout overlay = new FrameLayout(context);
        overlay.setClipChildren(false);
        overlay.setClipToPadding(false);
        overlay.setClickable(false);
        overlay.setFocusable(false);

        // Small always-visible HUD, tucked into the upper-right safe area.
        LinearLayout hud = row(context);
        hud.setGravity(Gravity.CENTER_VERTICAL);
        hud.setPadding(dp(hud, 11), dp(hud, 7), dp(hud, 12), dp(hud, 7));
        GradientDrawable hudBg = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{UiTheme.cardTop(), UiTheme.cardBottom()});
        hudBg.setCornerRadius(dp(hud, 18));
        hudBg.setStroke(dp(hud, 1), UiTheme.hairline());
        hud.setBackground(hudBg);
        PatchGlyphView hudLoader = new PatchGlyphView(context);
        hud.addView(hudLoader, new LinearLayout.LayoutParams(dp(hud, 20), dp(hud, 20)));
        TextView hudLabel = text(context, "PATCHING  •  0%", 8.5f,
                UiTheme.accentInk(UiTheme.selectedAccent(context)), true);
        hudLabel.setPadding(dp(hud, 8), 0, 0, 0);
        hud.addView(hudLabel);
        FrameLayout.LayoutParams hudParams = new FrameLayout.LayoutParams(-2, -2,
                Gravity.TOP | Gravity.END);
        hudParams.setMargins(0, dp(hud, 10), dp(hud, 12), 0);
        overlay.addView(hud, hudParams);

        // Bottom dock: collapsed by default, leaving the installed-app list visible.
        LinearLayout dock = new LinearLayout(context);
        dock.setOrientation(LinearLayout.VERTICAL);
        dock.setPadding(dp(dock, 16), dp(dock, 13), dp(dock, 16), dp(dock, 13));
        GradientDrawable dockBg = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{UiTheme.cardTop(), UiTheme.cardBottom()});
        dockBg.setCornerRadius(dp(dock, 23));
        dockBg.setStroke(dp(dock, 1), UiTheme.hairline());
        dock.setBackground(dockBg);
        if (android.os.Build.VERSION.SDK_INT >= 21) {
            dock.setElevation(dp(dock, 12));
            hud.setElevation(dp(hud, 14));
        }

        LinearLayout top = row(context);
        top.setGravity(Gravity.CENTER_VERTICAL);
        PatchGlyphView loader = new PatchGlyphView(context);
        top.addView(loader, new LinearLayout.LayoutParams(dp(dock, 34), dp(dock, 34)));

        LinearLayout titleStack = new LinearLayout(context);
        titleStack.setOrientation(LinearLayout.VERTICAL);
        titleStack.setPadding(dp(dock, 10), 0, 0, 0);
        TextView eyebrow = text(context, "P A T C H I N G", 8,
                UiTheme.accentInk(UiTheme.selectedAccent(context)), true);
        titleStack.addView(eyebrow);
        TextView target = text(context, appName, 12, UiTheme.textPrimary(), true);
        target.setMaxLines(1);
        target.setEllipsize(android.text.TextUtils.TruncateAt.END);
        titleStack.addView(target);
        top.addView(titleStack, new LinearLayout.LayoutParams(0, -2, 1));

        TextView percent = text(context, "0%", 17, UiTheme.textPrimary(), true);
        percent.setGravity(Gravity.CENTER);
        top.addView(percent);
        dock.addView(top);

        ShimmerBar bar = new ShimmerBar(context);
        LinearLayout.LayoutParams barParams = new LinearLayout.LayoutParams(-1, dp(dock, 6));
        barParams.topMargin = dp(dock, 10);
        dock.addView(bar, barParams);

        LinearLayout stageRow = row(context);
        stageRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView stage = text(context, "Preparing patch engine…", 10.5f,
                UiTheme.textSecondary(), true);
        stage.setMaxLines(1);
        stage.setEllipsize(android.text.TextUtils.TruncateAt.END);
        stageRow.addView(stage, new LinearLayout.LayoutParams(0, -2, 1));
        TextView expandLabel = text(context, "DETAILS  ˄", 8,
                UiTheme.accentInk(UiTheme.selectedAccent(context)), true);
        expandLabel.setPadding(dp(dock, 10), dp(dock, 8), 0, dp(dock, 8));
        stageRow.addView(expandLabel);
        dock.addView(stageRow);

        // The one measured operation line under the stage: what the engine is
        // doing right now, never a guess.
        TextView operationView = text(context, "Waiting for the patch engine", 9,
                UiTheme.textMuted(), false);
        operationView.setMaxLines(1);
        operationView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams operationParams = new LinearLayout.LayoutParams(-1, -2);
        operationParams.topMargin = dp(dock, 3);
        dock.addView(operationView, operationParams);

        LinearLayout details = new LinearLayout(context);
        details.setOrientation(LinearLayout.VERTICAL);
        details.setVisibility(View.GONE);
        View divider = new View(context);
        divider.setBackgroundColor(UiTheme.hairline());
        LinearLayout.LayoutParams dividerParams = new LinearLayout.LayoutParams(-1, dp(dock, 1));
        dividerParams.topMargin = dp(dock, 7);
        dividerParams.bottomMargin = dp(dock, 9);
        details.addView(divider, dividerParams);

        String[] names = {"PREPARE", "ANALYZE", "EXTRACT", "PROCESS",
                "MODIFY", "REBUILD", "VALIDATE", "COMPLETE"};
        TextView[] stepLabels = new TextView[names.length];
        TextView[] stepMarks = new TextView[names.length];
        for (int i = 0; i < names.length; i++) {
            LinearLayout step = row(context);
            step.setGravity(Gravity.CENTER_VERTICAL);
            TextView mark = text(context, "○", 10, UiTheme.textFaint(), true);
            mark.setGravity(Gravity.CENTER);
            step.addView(mark, new LinearLayout.LayoutParams(dp(dock, 20), dp(dock, 20)));
            TextView label = text(context, names[i], 8.5f, UiTheme.textFaint(), true);
            LinearLayout.LayoutParams labelParams = new LinearLayout.LayoutParams(0, -2, 1);
            labelParams.leftMargin = dp(dock, 5);
            step.addView(label, labelParams);
            details.addView(step);
            stepLabels[i] = label;
            stepMarks[i] = mark;
        }

        // The measurable counters: they only exist while the stage really
        // counts files or bytes.
        TextView filesView = text(context, "", 8.5f, UiTheme.textSecondary(), true);
        filesView.setVisibility(View.GONE);
        details.addView(filesView);
        TextView bytesView = text(context, "", 8.5f, UiTheme.textSecondary(), true);
        bytesView.setVisibility(View.GONE);
        details.addView(bytesView);

        TextView packageView = text(context, "PACKAGE  —", 8.5f, UiTheme.textMuted(), false);
        packageView.setPadding(0, dp(dock, 5), 0, 0);
        details.addView(packageView);
        TextView sourceView = text(context, "SOURCE  —", 8.5f, UiTheme.textMuted(), false);
        sourceView.setPadding(0, dp(dock, 3), 0, 0);
        details.addView(sourceView);

        LinearLayout foot = row(context);
        foot.setGravity(Gravity.CENTER_VERTICAL);
        TextView live = text(context, "LIVE ENGINE STATUS", 7.5f,
                UiTheme.textFaint(), true);
        foot.addView(live, new LinearLayout.LayoutParams(0, -2, 1));
        TextView timer = text(context, "00:00", 8.5f, UiTheme.textMuted(), true);
        foot.addView(timer);
        LinearLayout.LayoutParams footParams = new LinearLayout.LayoutParams(-1, -2);
        footParams.topMargin = dp(dock, 8);
        details.addView(foot, footParams);

        // Cancellation is a real action of the job, not a dismiss of the view:
        // the engine stops at the next measured checkpoint and reports it.
        TextView cancelChip = text(context, "✕  CANCEL PATCH", 8.5f,
                UiTheme.textSecondary(), true);
        cancelChip.setGravity(Gravity.CENTER);
        cancelChip.setPadding(dp(dock, 12), dp(dock, 9), dp(dock, 12), dp(dock, 9));
        GradientDrawable cancelBg = new GradientDrawable();
        cancelBg.setColor(UiTheme.chipBg());
        cancelBg.setStroke(dp(dock, 1), UiTheme.chipStroke());
        cancelBg.setCornerRadius(dp(dock, 12));
        cancelChip.setBackground(new RippleDrawable(ColorStateList.valueOf(UiTheme.rippleSoft()),
                cancelBg, null));
        LinearLayout.LayoutParams cancelParams = new LinearLayout.LayoutParams(-1, -2);
        cancelParams.topMargin = dp(dock, 9);
        details.addView(cancelChip, cancelParams);
        TextView log = text(context, "WAITING FOR PATCH ENGINE", 7.5f,
                UiTheme.textMuted(), true);
        log.setPadding(0, dp(dock, 5), 0, 0);
        details.addView(log);
        dock.addView(details);

        FrameLayout.LayoutParams dockParams = new FrameLayout.LayoutParams(-1, -2,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        dockParams.setMargins(dp(dock, 12), 0, dp(dock, 12), dp(dock, 16));
        overlay.addView(dock, dockParams);

        final PatchProgress progress = new PatchProgress(host, overlay, dock, details,
                packageView, sourceView, stage, operationView, filesView, bytesView,
                percent, log, hudLabel, timer, expandLabel, cancelChip, bar, loader,
                stepLabels, stepMarks, names, startedAtWall, hudLoader);
        View.OnClickListener toggle = v -> progress.setExpanded(!details.isShown());
        expandLabel.setOnClickListener(toggle);
        stageRow.setOnClickListener(toggle);
        hud.setOnClickListener(v -> progress.setExpanded(true));
        cancelChip.setOnClickListener(v -> {
            YinetsuDialogs.result(context, "CANCEL PATCH",
                    "Stop this patch job now? The engine stops at the next measured "
                            + "checkpoint and the job is reported as cancelled.",
                    false, "STOP THE PATCH", () -> {
                        try {
                            com.yinetsu.studio.PatchingService.cancel(context);
                        } catch (Throwable ignored) {
                        }
                        cancelChip.setText("CANCELLING…");
                    });
        });
        progress.target(packageName, apkFileName);

        host.addView(overlay, new ViewGroup.LayoutParams(-1, -1));
        overlay.setAlpha(0f);
        overlay.animate().alpha(1f).setDuration(220).start();
        return progress;
    }

    /** Bytes for humans, shared by the data counter. */
    private static String humanBytes(long bytes) {
        if (bytes < 1024L) return bytes + " B";
        if (bytes < 1024L * 1024L) return String.format(java.util.Locale.US, "%.1f KB", bytes / 1024f);
        if (bytes < 1024L * 1024L * 1024L) {
            return String.format(java.util.Locale.US, "%.1f MB", bytes / (1024f * 1024f));
        }
        return String.format(java.util.Locale.US, "%.2f GB", bytes / (1024f * 1024f * 1024f));
    }

    /* --------------------------------------------------------------- results */

    /** Result card used for success and failure messages. */
    public static Dialog result(Context context, String title, String message, boolean success,
                                String actionLabel, final Runnable onAction) {
        LinearLayout box = card(context);

        FrameLayout badge = new FrameLayout(context);
        TextView glyph = text(context, success ? "✓" : "!", 26,
                success ? UiTheme.positive() : UiTheme.accentFill(UiTheme.selectedAccent(context)), true);
        glyph.setGravity(Gravity.CENTER);
        badge.addView(glyph, new FrameLayout.LayoutParams(-1, -1));
        GradientDrawable plate = new GradientDrawable();
        plate.setColor(UiTheme.metricTop());
        plate.setCornerRadius(dp(box, 40));
        plate.setStroke(dp(box, 1), UiTheme.hairline());
        badge.setBackground(plate);
        LinearLayout.LayoutParams badgeParams = new LinearLayout.LayoutParams(dp(box, 64), dp(box, 64));
        badgeParams.bottomMargin = dp(box, 12);
        box.addView(badge, badgeParams);

        TextView titleView = text(context, title, 16, UiTheme.textPrimary(), true);
        titleView.setGravity(Gravity.CENTER);
        box.addView(titleView);

        spacer(box, 8);

        TextView body = text(context, message, 11.5f, UiTheme.textSecondary(), false);
        body.setGravity(Gravity.CENTER);
        body.setLineSpacing(dp(box, 3), 1f);
        box.addView(body);

        spacer(box, 16);

        LinearLayout actions = row(context);
        TextView ok = action(context, actionLabel, true);
        LinearLayout.LayoutParams okParams = new LinearLayout.LayoutParams(0, -2, 1);
        actions.addView(ok, okParams);
        box.addView(actions);

        // A Service owns no window token, so the result card is hosted in an
        // overlay window there. A stock Dialog would die with BadTokenException.
        if (!(context instanceof android.app.Activity)) {
            final OverlayCard.Handle overlay = OverlayCard.show(context, box, false);
            if (overlay == null) {
                // The overlay was refused, so the message still has to reach the
                // user instead of vanishing.
                try {
                    android.widget.Toast.makeText(context, title + "  •  " + message,
                            android.widget.Toast.LENGTH_LONG).show();
                } catch (Throwable ignored) {
                }
            }
            ok.setOnClickListener(v -> {
                if (overlay != null) overlay.dismiss();
                if (onAction != null) onAction.run();
            });
            return null;
        }

        final Dialog dialog = shell(context, box);
        ok.setOnClickListener(v -> {
            animateOut(dialog);
            if (onAction != null) onAction.run();
        });
        dialog.setOnShowListener(ignored -> animateIn(box));
        dialog.show();
        return dialog;
    }

    /* ---------------------------------------------------------------- helpers */

    static int dp(View view, float value) {
        return (int) (value * view.getResources().getDisplayMetrics().density + .5f);
    }
}
