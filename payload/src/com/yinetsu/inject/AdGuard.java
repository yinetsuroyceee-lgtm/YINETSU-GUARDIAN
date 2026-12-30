package com.yinetsu.inject;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;

/**
 * Runtime ad killer for the patched target.
 *
 * <p>The static rewrite of the smali takes the ad entry points of the SDK out,
 * but an app can also show an ad through a view that it inflates itself, and
 * an interstitial is often an ACTIVITY of the ad SDK instead of a dialog. Both
 * cases are handled here, from inside the process of the target:</p>
 *
 * <ul>
 *   <li>every activity of the ad SDK is finished the moment it opens, so an
 *       interstitial or a rewarded video never reaches the screen;</li>
 *   <li>every ad view of the view tree is hidden and collapsed, so a banner
 *       that the app inflates itself leaves no gap behind.</li>
 * </ul>
 *
 * <p>The scan runs on the main thread after every layout change of the
 * window, so an ad that is inflated late is caught as well.</p>
 *
 * <p>The whole thing is switched by {@link AdConfig}: a target that was
 * patched without the REMOVE ADS option keeps its ads.</p>
 */
public final class AdGuard {

    /** The ad view classes that are hidden. */
    private static final String[] AD_VIEW_CLASSES = {
            "com.google.android.gms.ads.AdView",
            "com.google.android.gms.ads.admanager.AdView",
            "com.google.android.gms.ads.nativead.NativeAdView",
            "com.google.android.gms.ads.formats.UnifiedNativeAdView",
            "com.unity3d.ads.UnityBanner",
            "com.unity3d.ads.UnityAd",
            "com.unity3d.services.ads.UnityBanner",
            "com.facebook.ads.AdView",
            "com.facebook.ads.internal.nativead.NativeAdView",
            "com.applovin.ads.AppLovinAdView",
            "com.applovin.impl.ads.AppLovinAdView",
            "com.ironsource.mediationsdk.IronSourceBanner",
            "com.ironsource.mediationsdk.IronSourceAdView",
            "com.vungle.publisher.VungleAdView",
            "com.vungle.ads.VungleAdView",
            "com.mopub.common.MoPubAdView",
            "com.mopub.common.AdView",
            "com.chartboost.sdk.ChartboostBanner",
            "com.inmobi.monetization.InMobiBannerView",
            "com.tapjoy.TapjoyAdView",
            "com.adcolony.sdk.AdColonyAdView",
            "com.startapp.sdk.adsdk.AdView",
            "com.smaato.sdk.view.SmaatoAdView",
            "com.huawei.hms.ads.banner.BannerView",
            "com.bytedance.sdk.openadsdk.stub.activity.StubActivity",
            "com.mbridge.msdk.banner.MBridgeBannerView",
            "com.qq.e.ads.banner.BannerView",
            "com.google.android.libraries.ads.mobile.sdk.banner.AdView",
    };

    /** The ad activity classes that are closed the moment they open. */
    private static final String[] AD_ACTIVITY_MARKERS = {
            "com.google.android.gms.ads.",
            "com.unity3d.ads.",
            "com.facebook.ads.",
            "com.applovin.",
            "com.ironsource.",
            "com.vungle.",
            "com.mopub.",
            "com.chartboost.",
            "com.inmobi.",
            "com.tapjoy.",
            "com.adcolony.",
            "com.startapp.",
            "com.smaato.",
            "com.bytedance.sdk.openadsdk.",
            "com.mbridge.",
            "com.qq.e.ads.",
            "com.huawei.hms.ads.",
            // The NEW Google Mobile Ads SDK and the namespace that the
            // shrinker moves it into: the ad activity of the SDK lives there
            // and the interstitial of a modern game opens it.
            "com.google.android.libraries.ads.mobile.sdk.",
            "ads_mobile_sdk.",
    };

    private static final Object LOCK = new Object();
    private static boolean armed;
    private static WeakReference<Activity> current = new WeakReference<>(null);
    /** The layout listener of the window that is watched right now. */
    private static WeakReference<android.view.ViewTreeObserver.OnGlobalLayoutListener> listener =
            new WeakReference<>(null);

    /** The window the listener belongs to. */
    private static WeakReference<View> watched = new WeakReference<>(null);

    /** The moment of the last sweep, so a layout storm is not walked twice. */
    private static long lastSweep;

    /** The shortest distance between two sweeps of the view tree. */
    private static final long SWEEP_INTERVAL_MS = 250L;

    private AdGuard() {
    }

    /**
     * Starts the ad killer when the target was patched with REMOVE ADS.
     *
     * @param context the context of the patched app
     */
    public static void arm(Context context) {
        if (context == null) return;
        try {
            if (!AdConfig.enabled()) return;
        } catch (Throwable ignored) {
            return;
        }
        synchronized (LOCK) {
            if (armed) return;
            armed = true;
        }
        try {
            Context application = context.getApplicationContext();
            if (!(application instanceof Application)) return;
            ((Application) application).registerActivityLifecycleCallbacks(new Watcher());
        } catch (Throwable ignored) {
        }
    }

    /** Watches every activity of the target. */
    private static final class Watcher implements Application.ActivityLifecycleCallbacks {
        @Override public void onActivityCreated(Activity activity, Bundle state) {
            // An interstitial of the ad SDK is an activity: it is closed
            // before the user can see a single frame of it.
            if (isAdActivity(activity)) {
                try {
                    activity.finish();
                } catch (Throwable ignored) {
                }
                return;
            }
            current = new WeakReference<>(activity);
            attach(activity);
        }

        @Override public void onActivityStarted(Activity activity) {
        }

        @Override public void onActivityResumed(Activity activity) {
            if (isAdActivity(activity)) {
                try {
                    activity.finish();
                } catch (Throwable ignored) {
                }
                return;
            }
            current = new WeakReference<>(activity);
            attach(activity);
            sweep(activity);
        }

        @Override public void onActivityPaused(Activity activity) {
        }

        @Override public void onActivityStopped(Activity activity) {
        }

        @Override public void onActivitySaveInstanceState(Activity activity, Bundle state) {
        }

        @Override public void onActivityDestroyed(Activity activity) {
        }
    }

    /**
     * Hooks the window of the activity.
     *
     * <p>The layout listener runs after every layout pass of the window, so
     * an ad that is inflated late is caught by the next pass. The listener of
     * the previous window is removed first: an activity that is resumed again
     * and again used to stack one listener on the other, and the view tree was
     * walked once per listener.</p>
     */
    private static void attach(Activity activity) {
        try {
            Window window = activity.getWindow();
            if (window == null) return;
            final View decor = window.getDecorView();
            if (decor == null) return;
            android.view.ViewTreeObserver observer = decor.getViewTreeObserver();
            if (!observer.isAlive()) return;
            android.view.ViewTreeObserver.OnGlobalLayoutListener old = listener.get();
            if (old != null) {
                View previous = watched.get();
                if (previous != null) {
                    android.view.ViewTreeObserver previousObserver = previous.getViewTreeObserver();
                    if (previousObserver.isAlive()) previousObserver.removeOnGlobalLayoutListener(old);
                }
            }
            android.view.ViewTreeObserver.OnGlobalLayoutListener fresh =
                    new android.view.ViewTreeObserver.OnGlobalLayoutListener() {
                        @Override public void onGlobalLayout() {
                            Activity live = current.get();
                            if (live == null || live.isFinishing()) return;
                            sweep(live);
                        }
                    };
            observer.addOnGlobalLayoutListener(fresh);
            listener = new WeakReference<>(fresh);
            watched = new WeakReference<>(decor);
        } catch (Throwable ignored) {
        }
    }

    /**
     * Hides every ad view of the window.
     *
     * <p>The tree is not walked more than once every {@link #SWEEP_INTERVAL_MS}:
     * a layout pass can fire dozens of times per second and the walk of a
     * deep tree is not free.</p>
     */
    private static void sweep(Activity activity) {
        long now = System.currentTimeMillis();
        if (now - lastSweep < SWEEP_INTERVAL_MS) return;
        lastSweep = now;
        try {
            Window window = activity.getWindow();
            if (window == null) return;
            View decor = window.getDecorView();
            if (decor == null) return;
            List<View> found = new ArrayList<>();
            collect(decor, found);
            for (int index = 0; index < found.size(); index++) {
                hide(found.get(index));
            }
        } catch (Throwable ignored) {
        }
    }

    /** Collects the ad views of the tree. */
    private static void collect(View view, List<View> out) {
        if (view == null) return;
        if (isAdView(view)) out.add(view);
        if (!(view instanceof ViewGroup)) return;
        ViewGroup group = (ViewGroup) view;
        int count = group.getChildCount();
        for (int index = 0; index < count; index++) {
            collect(group.getChildAt(index), out);
        }
    }

    /** Hides one ad view and takes its space away. */
    private static void hide(View view) {
        try {
            view.setVisibility(View.GONE);
            ViewGroup.LayoutParams params = view.getLayoutParams();
            if (params != null) {
                params.height = 0;
                params.width = 0;
                view.setLayoutParams(params);
            }
        } catch (Throwable ignored) {
        }
    }

    /** True when the view is an ad view of a known SDK. */
    private static boolean isAdView(View view) {
        try {
            String name = view.getClass().getName();
            for (int index = 0; index < AD_VIEW_CLASSES.length; index++) {
                if (AD_VIEW_CLASSES[index].equals(name)) return true;
            }
            // A relocated SDK keeps its package but not its class names: the
            // view of an ad is still a view of an ad SDK.
            for (int index = 0; index < AD_ACTIVITY_MARKERS.length; index++) {
                if (!name.startsWith(AD_ACTIVITY_MARKERS[index])) continue;
                if (name.endsWith("AdView") || name.endsWith("Banner")
                        || name.endsWith("BannerView") || name.endsWith("AdBanner")) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /** True when the activity belongs to an ad SDK. */
    private static boolean isAdActivity(Activity activity) {
        try {
            String name = activity.getClass().getName();
            for (int index = 0; index < AD_ACTIVITY_MARKERS.length; index++) {
                if (name.startsWith(AD_ACTIVITY_MARKERS[index])) return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }
}
