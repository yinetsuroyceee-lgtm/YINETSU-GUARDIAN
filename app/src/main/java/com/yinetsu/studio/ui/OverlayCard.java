package com.yinetsu.studio.ui;

import android.content.Context;
import android.graphics.PixelFormat;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

/**
 * Service safe card host.
 *
 * android.app.Dialog needs a real window token, so it can only be shown from
 * an Activity. The floating scanner lives in a Service, therefore every card
 * the scanner opens (value prompt, write result, edit all result) is hosted in
 * a TYPE_APPLICATION_OVERLAY window instead. No stock dialog, no BadToken.
 */
public final class OverlayCard {

    /** Handle of a card that is currently on screen. */
    public static final class Handle {
        private final WindowManager manager;
        private final View root;
        private boolean dismissed;

        Handle(WindowManager manager, View root) {
            this.manager = manager;
            this.root = root;
        }

        public boolean isShowing() {
            return !dismissed && root.getParent() != null;
        }

        /** Removes the card. Safe to call twice and safe after the service died. */
        public void dismiss() {
            if (dismissed) return;
            dismissed = true;
            try {
                if (root.getParent() != null) manager.removeView(root);
            } catch (Throwable ignored) {
            }
        }
    }

    private OverlayCard() {
    }

    private static int overlayType() {
        return Build.VERSION.SDK_INT >= 26
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;
    }

    /**
     * Shows a card centered on the screen with a dimmed backdrop.
     *
     * @param context              activity or service context
     * @param card                 the card view, already styled
     * @param dismissOnOutsideTap  true closes the card when the backdrop is tapped
     * @return the handle, or null when the overlay could not be added
     */
    public static Handle show(Context context, View card, boolean dismissOnOutsideTap) {
        if (context == null || card == null) return null;
        final WindowManager manager =
                (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
        if (manager == null) return null;

        final FrameLayout root = new FrameLayout(context);
        root.setBackgroundColor(0x8C05060A);

        final LinearLayout holder = new LinearLayout(context);
        holder.setOrientation(LinearLayout.VERTICAL);
        holder.setGravity(Gravity.CENTER);
        holder.setPadding(dp(card, 18), dp(card, 18), dp(card, 18), dp(card, 18));
        FrameLayout.LayoutParams holderParams = new FrameLayout.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        root.addView(holder, holderParams);
        holder.addView(card, new LinearLayout.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT));

        final WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                overlayType(),
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.CENTER;
        params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
                | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE;

        try {
            manager.addView(root, params);
        } catch (Throwable failure) {
            return null;
        }

        final Handle handle = new Handle(manager, root);
        if (dismissOnOutsideTap) {
            root.setOnClickListener(v -> handle.dismiss());
        }
        root.setAlpha(0f);
        root.animate().alpha(1f).setDuration(160).start();
        card.setAlpha(0f);
        card.setScaleX(.9f);
        card.setScaleY(.9f);
        card.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(220)
                .setInterpolator(new DecelerateInterpolator(1.6f)).start();
        return handle;
    }

    private static int dp(View view, float value) {
        return (int) (value * view.getResources().getDisplayMetrics().density + .5f);
    }
}
