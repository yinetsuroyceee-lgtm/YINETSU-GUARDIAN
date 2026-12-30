package com.yinetsu.inject;

import android.content.Context;

/**
 * Entry point of the injected Yinetsu payload.
 *
 * The patched target app starts this from the launcher activity hook (and from
 * the provider hook), so the bridge agent runs inside the target process. It
 * carries no interface at all: the whole user interface lives in the Yinetsu
 * Guardian overlay, which talks to this agent over a local socket.
 */
public final class ModBootstrap {
    private static final Object LOCK = new Object();
    private static boolean started = false;

    private ModBootstrap() {
    }

    public static void start(Context context) {
        if (context == null) return;
        synchronized (LOCK) {
            if (started) return;
            started = true;
        }
        try {
            // Start the bridge first and pass the hooked Context itself. In
            // attachBaseContext the launcher supplies p1 (the base Context);
            // resolving getApplicationContext() here used to happen before
            // the agent and could abort the whole bootstrap silently.
            YinetsuAgent.start(context);
        } catch (Throwable failure) {
            try {
                android.util.Log.e("YinetsuPerf", "agent bootstrap failed", failure);
            } catch (Throwable ignored) {
            }
        }
        try {
            // The identity of the app is loaded first: the signature lookups
            // of the target are redirected to the spoof, and the stub arms
            // itself anyway, but a warm spoof is one step ahead of the app.
            PlayStoreSpoof.arm();
        } catch (Throwable ignored) {
        }
        try {
            // The ad killer: it only starts when the target was patched with
            // the REMOVE ADS option.
            AdGuard.arm(context);
        } catch (Throwable ignored) {
        }
    }
}
