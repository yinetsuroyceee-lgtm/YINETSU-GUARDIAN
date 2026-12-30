package com.yinetsu.studio.ui;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.yinetsu.studio.UiTheme;

import java.util.ArrayList;
import java.util.List;

/**
 * The custom cards of the Guardian.
 *
 * A Service owns no window token, so android.app.Dialog dies with a
 * BadTokenException. Every card is therefore hosted in a TYPE_APPLICATION_OVERLAY
 * window (see {@link OverlayCard}), with the same look as the rest of the app:
 * rounded corners, a gradient, a soft ripple and a scale animation.
 *
 * The LISTS tab uses these for its confirmations, its renames and its menus.
 */
public final class GgSheet {

    /** The answer of a confirmation. */
    public interface ConfirmCallback {
        void onConfirm();
    }

    /** The answer of a choice. */
    public interface ChoiceCallback {
        void onChoice(int index);
    }

    /** The answer of a text prompt. */
    public interface TextCallback {
        void onText(String text);
    }

    /** The answer of a prompt with many fields. */
    public interface MultiCallback {
        void onValues(String[] values);
    }

    private GgSheet() {
    }

    /**
     * The card that is on screen.
     *
     * Only one sheet lives at a time: a second one closes the first, so the
     * overlay windows never pile up on the phone.
     */
    private static OverlayCard.Handle current;

    /* ----------------------------------------------------------------- build */

    private static int dp(Context context, float value) {
        return (int) (value * context.getResources().getDisplayMetrics().density + .5f);
    }

    private static TextView text(Context context, String value, float size, int color, boolean bold) {
        TextView view = new TextView(context);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setGravity(Gravity.CENTER_VERTICAL);
        if (bold) view.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        return view;
    }

    private static TextView chip(Context context, String label, boolean primary) {
        TextView view = text(context, label, 10f,
                primary ? UiTheme.onAccent() : UiTheme.textSecondary(), true);
        view.setGravity(Gravity.CENTER);
        view.setPadding(dp(context, 10), dp(context, 8), dp(context, 10), dp(context, 8));
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(primary ? UiTheme.accentFill(UiTheme.selectedAccent(context))
                : UiTheme.chipBg());
        shape.setCornerRadius(dp(context, 12));
        shape.setStroke(dp(context, 1), primary
                ? UiTheme.accentInk(UiTheme.selectedAccent(context)) : UiTheme.chipStroke());
        view.setBackground(new RippleDrawable(
                android.content.res.ColorStateList.valueOf(UiTheme.rippleSoft()), shape, null));
        return view;
    }

    private static LinearLayout shell(Context context, String title, String subtitle) {
        LinearLayout box = new LinearLayout(context);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(context, 18), dp(context, 18), dp(context, 18), dp(context, 14));
        GradientDrawable background = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{UiTheme.cardTop(), UiTheme.cardBottom()});
        background.setCornerRadius(dp(context, 20));
        background.setStroke(dp(context, 1), UiTheme.hairline());
        box.setBackground(background);
        box.addView(text(context, title, 13f, UiTheme.textPrimary(), true));
        if (subtitle != null && subtitle.length() > 0) {
            TextView sub = text(context, subtitle, 8.5f, UiTheme.textMuted(), false);
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
            p.topMargin = dp(context, 4);
            box.addView(sub, p);
        }
        return box;
    }

    private static LinearLayout actionRow(Context context) {
        LinearLayout row = new LinearLayout(context);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
        p.topMargin = dp(context, 10);
        row.setLayoutParams(p);
        return row;
    }

    private static OverlayCard.Handle show(Context context, View card) {
        // The previous card leaves the screen first: the overlay windows of
        // the service are limited and two open cards hide each other.
        if (current != null) {
            try {
                current.dismiss();
            } catch (Throwable ignored) {
            }
            current = null;
        }
        current = OverlayCard.show(context, card, false);
        return current;
    }

    /* -------------------------------------------------------------- confirm */

    /**
     * A confirmation card.
     *
     * The destructive action is the accent one, so the eye lands on it, and
     * the CANCEL chip stays on the left where the thumb is.
     */
    public static void confirm(Context context, String title, String message,
                               String confirmLabel, final ConfirmCallback callback) {
        final LinearLayout box = shell(context, title, message);
        final LinearLayout actions = actionRow(context);
        TextView cancel = chip(context, "CANCEL", false);
        TextView accept = chip(context, confirmLabel == null ? "CONFIRM" : confirmLabel, true);
        LinearLayout.LayoutParams acceptP = new LinearLayout.LayoutParams(0, dp(context, 38), 1);
        acceptP.leftMargin = dp(context, 8);
        actions.addView(cancel, new LinearLayout.LayoutParams(-2, dp(context, 38)));
        actions.addView(accept, acceptP);
        box.addView(actions);
        final OverlayCard.Handle handle = show(context, box);
        cancel.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (handle != null) handle.dismiss();
            }
        });
        accept.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (handle != null) handle.dismiss();
                if (callback != null) callback.onConfirm();
            }
        });
    }

    /* --------------------------------------------------------------- choice */

    /**
     * A menu card: a list of choices.
     *
     * @param options the labels, one per row
     */
    public static void choice(Context context, String title, String subtitle,
                              final List<String> options, final ChoiceCallback callback) {
        if (options == null || options.isEmpty()) return;
        final LinearLayout box = shell(context, title, subtitle);
        final OverlayCard.Handle[] handle = new OverlayCard.Handle[1];
        for (int i = 0; i < options.size(); i++) {
            final int index = i;
            final TextView row = chip(context, options.get(i), false);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(context, 14), dp(context, 12), dp(context, 14), dp(context, 12));
            row.setTextSize(11f);
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, dp(context, 42));
            p.topMargin = dp(context, 6);
            box.addView(row, p);
            row.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    // The card leaves the screen before the choice runs: the
                    // choice opens another card of its own.
                    if (handle[0] != null) handle[0].dismiss();
                    if (callback != null) callback.onChoice(index);
                }
            });
        }
        handle[0] = show(context, box);
    }

    /* ---------------------------------------------------------------- text */

    /** A one field prompt. */
    public static void input(Context context, String title, String subtitle,
                             String initial, String hint, final TextCallback callback) {
        final LinearLayout box = shell(context, title, subtitle);
        final EditText field = field(context, hint);
        if (initial != null) field.setText(initial);
        LinearLayout.LayoutParams fieldP = new LinearLayout.LayoutParams(-1, dp(context, 44));
        fieldP.topMargin = dp(context, 10);
        box.addView(field, fieldP);

        final LinearLayout actions = actionRow(context);
        TextView cancel = chip(context, "CANCEL", false);
        TextView accept = chip(context, "APPLY", true);
        LinearLayout.LayoutParams acceptP = new LinearLayout.LayoutParams(0, dp(context, 38), 1);
        acceptP.leftMargin = dp(context, 8);
        actions.addView(cancel, new LinearLayout.LayoutParams(-2, dp(context, 38)));
        actions.addView(accept, acceptP);
        box.addView(actions);
        final OverlayCard.Handle handle = show(context, box);

        cancel.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (handle != null) handle.dismiss();
            }
        });
        accept.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                final String value = field.getText().toString().trim();
                if (handle != null) handle.dismiss();
                if (callback != null) callback.onText(value);
            }
        });
        focus(context, field);
    }

    /**
     * A prompt with one field per member.
     *
     * This is the bulk edit of a struct: every member gets its own value, so
     * one sheet can write a whole table.
     */
    public static void multiInput(Context context, String title, String subtitle,
                                  List<String> labels, List<String> initial,
                                  final MultiCallback callback) {
        if (labels == null || labels.isEmpty()) return;
        final LinearLayout box = shell(context, title, subtitle);
        final List<EditText> fields = new ArrayList<EditText>();
        final ScrollView scroll = new ScrollView(context);
        scroll.setFillViewport(true);
        LinearLayout column = new LinearLayout(context);
        column.setOrientation(LinearLayout.VERTICAL);
        for (int i = 0; i < labels.size(); i++) {
            TextView label = text(context, labels.get(i), 8f, UiTheme.textMuted(), true);
            LinearLayout.LayoutParams labelP = new LinearLayout.LayoutParams(-1, -2);
            labelP.topMargin = dp(context, 8);
            column.addView(label, labelP);
            EditText field = field(context, "value");
            if (initial != null && i < initial.size() && initial.get(i) != null) {
                field.setText(initial.get(i));
            }
            column.addView(field, new LinearLayout.LayoutParams(-1, dp(context, 42)));
            fields.add(field);
        }
        scroll.addView(column, new ScrollView.LayoutParams(-1, -2));
        LinearLayout.LayoutParams scrollP = new LinearLayout.LayoutParams(-1, dp(context, 260));
        scrollP.topMargin = dp(context, 6);
        box.addView(scroll, scrollP);

        final LinearLayout actions = actionRow(context);
        TextView cancel = chip(context, "CANCEL", false);
        TextView accept = chip(context, "WRITE ALL", true);
        LinearLayout.LayoutParams acceptP = new LinearLayout.LayoutParams(0, dp(context, 38), 1);
        acceptP.leftMargin = dp(context, 8);
        actions.addView(cancel, new LinearLayout.LayoutParams(-2, dp(context, 38)));
        actions.addView(accept, acceptP);
        box.addView(actions);
        final OverlayCard.Handle handle = show(context, box);

        cancel.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (handle != null) handle.dismiss();
            }
        });
        accept.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                String[] values = new String[fields.size()];
                for (int i = 0; i < fields.size(); i++) {
                    values[i] = fields.get(i).getText().toString().trim();
                }
                if (handle != null) handle.dismiss();
                if (callback != null) callback.onValues(values);
            }
        });
    }

    /* --------------------------------------------------------------- helpers */

    private static EditText field(Context context, String hint) {
        EditText field = new EditText(context);
        field.setHint(hint);
        field.setHintTextColor(UiTheme.textMuted());
        field.setTextColor(UiTheme.textPrimary());
        field.setTextSize(13f);
        field.setSingleLine(true);
        field.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        UiTheme.applyEditTextAccent(field, context);
        field.setTypeface(Typeface.MONOSPACE);
        GradientDrawable background = new GradientDrawable();
        background.setColor(UiTheme.chipBg());
        background.setCornerRadius(dp(context, 12));
        background.setStroke(dp(context, 1), UiTheme.chipStroke());
        field.setBackground(background);
        field.setPadding(dp(context, 12), dp(context, 8), dp(context, 12), dp(context, 8));
        return field;
    }

    private static void focus(final Context context, final EditText field) {
        field.requestFocus();
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            public void run() {
                try {
                    InputMethodManager imm = (InputMethodManager)
                            context.getSystemService(Context.INPUT_METHOD_SERVICE);
                    if (imm != null) imm.showSoftInput(field, InputMethodManager.SHOW_IMPLICIT);
                } catch (Throwable ignored) {
                }
            }
        }, 180);
    }
}
