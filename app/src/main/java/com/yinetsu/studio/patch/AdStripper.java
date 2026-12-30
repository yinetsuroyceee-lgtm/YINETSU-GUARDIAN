package com.yinetsu.studio.patch;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Takes the ads out of the target.
 *
 * <p>An ad SDK is asked for two things: the ad data and the place where it is
 * shown. Both of them have a public entry point that the app itself calls:</p>
 *
 * <pre>
 *   AdView.loadAd(AdRequest)                       // banner
 *   InterstitialAd.load(ctx, unit, req, listener)  // full screen
 *   InterstitialAd.show(activity)                  // full screen
 *   RewardedAd.load(ctx, unit, req, listener)
 *   RewardedAd.show(activity, rewardListener)
 *   UnityAds.load(placement)  /  UnityAds.show(placement)
 *   AppLovinAd.show(activity)
 *   IronSource.showInterstitial()  /  showBanner(...)
 *   ConsentForm.loadAndShowConsentFormIfNecessary(...)   // the UMP popup
 * </pre>
 *
 * <p>The method that SHOWS the ad is the one that is taken out. The method
 * that LOADS it is only taken out when it has no callback: a load that carries
 * a listener is left alone, so the app still gets its callback and never waits
 * for an ad that will not come. The result is an app that behaves exactly as
 * before, only without the ad on the screen.</p>
 *
 * <p>The rewrite happens on the smali of the target, so it is in place before
 * the first frame: the ad SDK never gets the chance to put anything on the
 * screen.</p>
 *
 * <p>The class is pure Java on purpose: the rewrite is a host test, so it can
 * be proven without a phone and without an app.</p>
 */
public final class AdStripper {

    /** What the rewrite found and changed. */
    public static final class Result {
        /** Number of methods that were taken out. */
        public int methods;
        /** Number of files that were touched. */
        public int files;
        /** The entry points that were taken out, for the report. */
        public final List<String> notes = new ArrayList<>();

        public boolean patched() {
            return methods > 0;
        }

        /** A short description for the UI. */
        public String describe() {
            if (!patched()) return "";
            StringBuilder builder = new StringBuilder();
            builder.append("ads removed • ").append(methods).append(" entry point(s)");
            for (int index = 0; index < notes.size() && index < 4; index++) {
                builder.append(" • ").append(notes.get(index));
            }
            return builder.toString();
        }
    }

    /**
     * The exact rules: the class descriptor of the ad SDK and the method that
     * is taken out.
     *
     * <p>Mode "A" takes the method out whatever its descriptor is. Mode "N"
     * only takes it out when the method has no callback parameter: a load
     * that answers a listener stays, so the app never waits for an ad.</p>
     */
    private static final String[][] RULES = {
            // Google Mobile Ads / AdMob.
            {"Lcom/google/android/gms/ads/AdView;", "loadAd", "N"},
            {"Lcom/google/android/gms/ads/interstitial/InterstitialAd;", "load", "N"},
            {"Lcom/google/android/gms/ads/interstitial/InterstitialAd;", "show", "A"},
            {"Lcom/google/android/gms/ads/rewarded/RewardedAd;", "load", "N"},
            {"Lcom/google/android/gms/ads/rewarded/RewardedAd;", "show", "A"},
            {"Lcom/google/android/gms/ads/rewardedinterstitial/RewardedInterstitialAd;", "load", "N"},
            {"Lcom/google/android/gms/ads/rewardedinterstitial/RewardedInterstitialAd;", "show", "A"},
            {"Lcom/google/android/gms/ads/appopen/AppOpenAd;", "load", "N"},
            {"Lcom/google/android/gms/ads/appopen/AppOpenAd;", "show", "A"},
            {"Lcom/google/android/gms/ads/native/NativeAd;", "load", "N"},
            {"Lcom/google/android/gms/ads/native/NativeAd;", "show", "A"},
            // The NEW Google Mobile Ads SDK (the one that ships as
            // com.google.android.libraries.ads.mobile.sdk). It replaced the
            // old gms ads package and the old rules never touched it, so the
            // ads of a modern game were never taken out.
            {"Lcom/google/android/libraries/ads/mobile/sdk/interstitial/InterstitialAd;", "load", "N"},
            {"Lcom/google/android/libraries/ads/mobile/sdk/rewarded/RewardedAd;", "load", "N"},
            {"Lcom/google/android/libraries/ads/mobile/sdk/rewardedinterstitial/RewardedInterstitialAd;", "load", "N"},
            {"Lcom/google/android/libraries/ads/mobile/sdk/appopen/AppOpenAd;", "load", "N"},
            {"Lcom/google/android/libraries/ads/mobile/sdk/banner/BannerAd;", "load", "N"},
            {"Lcom/google/android/libraries/ads/mobile/sdk/banner/AdView;", "loadAd", "N"},
            {"Lcom/google/android/libraries/ads/mobile/sdk/squeezeback/SqueezebackAd;", "load", "N"},
            {"Lcom/google/android/libraries/ads/mobile/sdk/swipeableinterstitial/SwipeableInterstitialAd;", "load", "N"},
            {"Lcom/google/android/libraries/ads/mobile/sdk/pip/PictureInPictureAd;", "load", "N"},
            {"Lcom/google/android/libraries/ads/mobile/sdk/nativead/NativeAd;", "load", "N"},
            // The consent popup of Google UMP: it asks the user about ads
            // that will never be shown.
            {"Lcom/google/android/ump/ConsentForm;", "loadAndShowConsentFormIfNecessary", "A"},
            // Unity Ads.
            {"Lcom/unity3d/ads/UnityAds;", "load", "N"},
            {"Lcom/unity3d/ads/UnityAds;", "show", "A"},
            {"Lcom/unity3d/services/ads/UnityAds;", "load", "N"},
            {"Lcom/unity3d/services/ads/UnityAds;", "show", "A"},
            // The implementation of the Unity Ads facade: in a modern build
            // the facade itself is gone and this class is the entry point.
            {"Lcom/unity3d/services/ads/UnityAdsImplementation;", "load", "N"},
            {"Lcom/unity3d/services/ads/UnityAdsImplementation;", "show", "A"},
            // AppLovin.
            {"Lcom/applovin/sdk/AppLovinAd;", "show", "A"},
            {"Lcom/applovin/adview/AppLovinAdView;", "setAdUnitId", "A"},
            // ironSource.
            {"Lcom/ironsource/monetization/IronSource;", "showInterstitial", "A"},
            {"Lcom/ironsource/monetization/IronSource;", "showRewardedVideo", "A"},
            {"Lcom/ironsource/monetization/IronSource;", "showBanner", "A"},
            {"Lcom/ironsource/monetization/IronSource;", "loadBanner", "N"},
            {"Lcom/ironsource/monetization/UnityAds;", "show", "A"},
            // Vungle / Liftoff.
            {"Lcom/vungle/ads/VungleAds;", "load", "N"},
            {"Lcom/vungle/ads/VungleAds;", "show", "A"},
            // Meta Audience Network.
            {"Lcom/facebook/ads/AdView;", "loadAd", "N"},
            {"Lcom/facebook/ads/internal/bidder/Bidder;", "loadAd", "N"},
            // MoPub.
            {"Lcom/mopub/common/AdView;", "loadAd", "N"},
            {"Lcom/mopub/common/MoPubAdView;", "loadAd", "N"},
            {"Lcom/mopub/common/MoPubInterstitial;", "show", "A"},
            {"Lcom/mopub/common/MoPubRewardedVideo;", "show", "A"},
            // Chartboost.
            {"Lcom/chartboost/sdk/Chartboost;", "show", "A"},
            // AdColony.
            {"Lcom/adcolony/sdk/AdColony;", "showAd", "A"},
            // Tapjoy.
            {"Lcom/tapjoy/Tapjoy;", "show", "A"},
            // StartApp.
            {"Lcom/startapp/sdk/StartAppSdk;", "showInterstitial", "A"},
            // Smaato.
            {"Lcom/smaato/sdk/SmaatoSdk;", "showInterstitial", "A"},
            // InMobi.
            {"Lcom/inmobi/ads/InMobiSdk;", "show", "A"},
            // Huawei Ads.
            {"Lcom/huawei/hms/ads/HwAds;", "showInterstitial", "A"},
            // Yandex Ads.
            {"Lcom/yandex/ads/YandexAds;", "show", "A"},
    };

    /**
     * The rules for the SDKs whose entry class lives inside a package: the
     * class of the SDK is relocated by the obfuscator, but the package of the
     * SDK usually survives.
     */
    private static final String[][] PREFIX_RULES = {
            // The namespace that the shrinker moves the NEW Google Mobile Ads
            // SDK into: the public classes keep their name, the classes that
            // really show the ad live in this package. The show of the ad is
            // taken out there, so the interstitial never reaches the screen.
            {"Lads_mobile_sdk/", "show", "A"},
            {"Lads_mobile_sdk/", "showAd", "A"},
            {"Lads_mobile_sdk/", "loadAd", "N"},
            {"Lads_mobile_sdk/", "load", "N"},
            {"Lcom/bytedance/sdk/openadsdk/", "show", "A"},
            {"Lcom/bytedance/sdk/openadsdk/", "showAd", "A"},
            {"Lcom/ss/android/", "showAd", "A"},
            {"Lcom/qq/e/ads/", "show", "A"},
            {"Lcom/qq/e/ads/", "showInterstitial", "A"},
            {"Lcom/qq/e/ads/", "showAd", "A"},
            {"Lcom/kwad/sdk/", "show", "A"},
            {"Lcom/kwad/sdk/", "showAd", "A"},
            {"Lcom/baidu/mobads/", "show", "A"},
            {"Lcom/baidu/mobads/", "showAd", "A"},
            {"Lcom/mbridge/", "show", "A"},
            {"Lcom/mbridge/", "showInterstitial", "A"},
            {"Lcom/amazon/device/ads/", "show", "A"},
            {"Lcom/tradplus/", "show", "A"},
            {"Lcom/tradplus/", "showAd", "A"},
            {"Lcom/sigmob/", "show", "A"},
            {"Lcom/sigmob/", "showAd", "A"},
            {"Lcom/fyber/", "show", "A"},
            {"Lcom/ogury/", "show", "A"},
            {"Lcom/gromore/", "showAd", "A"},
            {"Lcom/smaato/", "showInterstitial", "A"},
            {"Lcom/inmobi/", "show", "A"},
    };

    /**
     * The packages that carry an ad SDK.
     *
     * <p>The scanner uses them to decide which dex files have to be rebuilt:
     * an ad SDK that lives in its own dex file is never disassembled when the
     * app itself does not change, so the ad entry points would survive.</p>
     */
    private static final String[] SDK_PREFIXES = {
            "Lcom/google/android/gms/ads/",
            "Lcom/google/android/libraries/ads/mobile/sdk/",
            "Lads_mobile_sdk/",
            "Lcom/google/android/ump/",
            "Lcom/unity3d/ads/",
            "Lcom/unity3d/services/ads/",
            "Lcom/applovin/",
            "Lcom/ironsource/",
            "Lcom/vungle/",
            "Lcom/facebook/ads/",
            "Lcom/mopub/",
            "Lcom/chartboost/",
            "Lcom/adcolony/",
            "Lcom/tapjoy/",
            "Lcom/startapp/",
            "Lcom/smaato/",
            "Lcom/inmobi/",
            "Lcom/huawei/hms/ads/",
            "Lcom/miui/ads/",
            "Lcom/heytap/",
            "Lcom/vivo/ads/",
            "Lcom/yandex/ads/",
            "Lcom/bytedance/sdk/openadsdk/",
            "Lcom/ss/android/",
            "Lcom/qq/e/ads/",
            "Lcom/kwad/sdk/",
            "Lcom/baidu/mobads/",
            "Lcom/mbridge/",
            "Lcom/amazon/device/ads/",
            "Lcom/tradplus/",
            "Lcom/sigmob/",
            "Lcom/fyber/",
            "Lcom/ogury/",
            "Lcom/gromore/",
    };

    private AdStripper() {
    }

    /**
     * True when the class belongs to a known ad SDK.
     *
     * @param descriptor the descriptor of the class, e.g. "Lcom/unity3d/ads/UnityAds;"
     */
    public static boolean isAdSdkClass(String descriptor) {
        if (descriptor == null || descriptor.length() == 0) return false;
        for (String prefix : SDK_PREFIXES) {
            if (descriptor.startsWith(prefix)) return true;
        }
        return false;
    }

    /**
     * Rewrites every call site of the given smali trees.
     *
     * @param smaliDirs the disassembled dex folders of the target
     */
    public static Result apply(List<File> smaliDirs) throws IOException {
        Result result = new Result();
        if (smaliDirs == null) return result;
        for (File dir : smaliDirs) {
            if (dir == null) continue;
            walk(dir, result);
        }
        return result;
    }

    private static void walk(File directory, Result result) throws IOException {
        File[] children = directory.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (child.isDirectory()) {
                walk(child, result);
                continue;
            }
            if (!child.getName().endsWith(".smali")) continue;
            rewriteFile(child, result);
        }
    }

    /**
     * Rewrites one smali file and writes it back when something changed.
     *
     * <p>The file is read once and every rule of the file is applied to the
     * same text: the ad SDK of a file is one class, so the walk of the tree
     * stays a single pass over the disk.</p>
     */
    private static void rewriteFile(File file, Result result) throws IOException {
        String source = readText(file);
        String rewritten = rewriteSource(source, result);
        if (rewritten == null || rewritten.equals(source)) return;
        writeText(file, rewritten);
        result.files++;
    }

    /**
     * Applies every rule to one smali source.
     *
     * <p>Public so the single pass of the patch engine can apply the identity
     * rewrite, the play wall rewrite and the ad rewrite to the same text
     * instead of walking the whole tree three times.</p>
     *
     * @return the rewritten source, the same text when nothing changed
     */
    public static String rewriteSource(String source, Result result) {
        if (source == null || result == null) return source;
        String descriptor = classDescriptor(source);
        if (descriptor == null) return source;
        if (!isAdSdkClass(descriptor)) return source;
        String rewritten = source;
        for (String[] rule : RULES) {
            if (!rule[0].equals(descriptor)) continue;
            rewritten = neutralize(rewritten, rule[1], rule[2], result);
        }
        for (String[] rule : PREFIX_RULES) {
            if (!descriptor.startsWith(rule[0])) continue;
            rewritten = neutralize(rewritten, rule[1], rule[2], result);
        }
        return rewritten;
    }

    /**
     * Takes out one method of the class.
     *
     * <p>Every overload of the method is taken out: a class of an ad SDK
     * carries several of them and the first one that was found was the only
     * one that was replaced.</p>
     *
     * @param name the name of the method
     * @param mode "A" always, "N" only when the method has no callback
     */
    private static String neutralize(String source, String name, String mode, Result result) {
        String[] lines = source.split("\n", -1);
        StringBuilder builder = new StringBuilder(source.length() + 64);
        boolean changed = false;
        int index = 0;
        while (index < lines.length) {
            String line = lines[index];
            if (!line.startsWith(".method")) {
                builder.append(line).append('\n');
                index++;
                continue;
            }
            int end = -1;
            for (int scan = index + 1; scan < lines.length; scan++) {
                if (lines[scan].startsWith(".end method")) {
                    end = scan;
                    break;
                }
            }
            if (end < 0) {
                builder.append(line).append('\n');
                index++;
                continue;
            }
            String descriptor = null;
            int found = line.indexOf(name + "(");
            if (found >= 0) {
                // The name has to be the name of the method and not the tail of
                // another one ("show" inside "showBanner" for example).
                int before = found - 1;
                if (before < 0 || !isNameChar(line.charAt(before))) {
                    descriptor = descriptorOf(line, found + name.length());
                }
            }
            // An abstract method has no body: it cannot be replaced.
            // A load that answers a listener stays: the app waits for that
            // callback, and a load that never answers would freeze the flow.
            // The show of the ad is taken out anyway, so the ad that was
            // loaded never reaches the screen.
            boolean replace = descriptor != null
                    && !line.contains(" abstract ")
                    && !("N".equals(mode) && hasCallback(descriptor));
            if (replace) {
                builder.append(line).append('\n');
                builder.append(body(descriptor, line.contains(" static ")));
                for (int scan = end; scan < lines.length; scan++) {
                    builder.append(lines[scan]).append('\n');
                }
                result.methods++;
                if (!result.notes.contains(name)) result.notes.add(name);
                changed = true;
            } else {
                for (int scan = index; scan <= end; scan++) {
                    builder.append(lines[scan]).append('\n');
                }
            }
            index = end + 1;
        }
        return changed ? builder.toString() : source;
    }

    /**
     * The body that replaces the method.
     *
     * <p>A method that answers a boolean answers false (there is no ad to
     * show), a method that answers an object answers null and a method that
     * answers a number answers zero.</p>
     *
     * <p>The register count follows the descriptor: the parameters of the
     * method are the incoming registers and the return value is written into
     * the FIRST free register. The parameters of a method live in the LAST
     * registers of the frame, so the free register is always v0 and never
     * v{incoming}: returning v{incoming} returned the parameter itself.</p>
     */
    static String body(String descriptor, boolean isStatic) {
        int slots = parameterSlots(descriptor);
        int incoming = slots + (isStatic ? 0 : 1);
        char kind = descriptor.length() > 1 ? descriptor.charAt(descriptor.length() - 2) : 'V';
        boolean wide = kind == 'J' || kind == 'D';
        StringBuilder builder = new StringBuilder();
        if (descriptor.endsWith(")V")) {
            // A void method needs no register for the answer, but a frame
            // always carries at least one register.
            builder.append("    .registers ").append(Math.max(1, incoming)).append('\n');
            builder.append("    return-void\n");
            return builder.toString();
        }
        builder.append("    .registers ").append(incoming + (wide ? 2 : 1)).append('\n');
        if (wide) {
            builder.append("    const-wide/16 v0, 0x0\n");
            builder.append("    return-wide v0\n");
            return builder.toString();
        }
        builder.append("    const/4 v0, 0x0\n");
        if (kind == 'L' || kind == '[') {
            // A zero is a valid null reference, so the register can be
            // returned as an object.
            builder.append("    return-object v0\n");
        } else {
            builder.append("    return v0\n");
        }
        return builder.toString();
    }

    /** True when the descriptor carries a callback or a listener. */
    private static boolean hasCallback(String descriptor) {
        if (descriptor == null) return false;
        return descriptor.contains("Listener;")
                || descriptor.contains("Callback;")
                || descriptor.contains("OnAd")
                || descriptor.contains("OnLoad")
                || descriptor.contains("OnComplete");
    }

    /**
     * The descriptor of a method, taken from its header.
     *
     * "(Landroid/app/PendingIntent;)V" for example.
     */
    private static String descriptorOf(String header, int openBracket) {
        if (openBracket >= header.length()) return null;
        int depth = 0;
        int end = -1;
        for (int index = openBracket; index < header.length(); index++) {
            char character = header.charAt(index);
            if (character == '(') depth++;
            else if (character == ')') {
                depth--;
                if (depth == 0) {
                    end = index;
                    break;
                }
            }
        }
        if (end < 0 || end + 1 >= header.length()) return null;
        return header.substring(openBracket, end + 2);
    }

    /** The number of register slots the parameters of a descriptor need. */
    private static int parameterSlots(String descriptor) {
        int open = descriptor.indexOf('(');
        int close = descriptor.lastIndexOf(')');
        if (open < 0 || close < open) return 0;
        int slots = 0;
        int index = open + 1;
        while (index < close) {
            char character = descriptor.charAt(index);
            if (character == 'L') {
                int end = descriptor.indexOf(';', index);
                if (end < 0 || end > close) return slots;
                index = end + 1;
                slots++;
                continue;
            }
            if (character == '[') {
                index++;
                continue;
            }
            if (character == 'J' || character == 'D') slots += 2;
            else slots++;
            index++;
        }
        return slots;
    }

    /** True for the characters that can be part of a method name. */
    private static boolean isNameChar(char character) {
        return Character.isLetterOrDigit(character) || character == '_' || character == '$';
    }

    /**
     * The descriptor of the class that the smali file declares.
     *
     * <p>Null when the file is not a class file.</p>
     */
    static String classDescriptor(String source) {
        if (source == null) return null;
        int start = source.indexOf(".class ");
        if (start < 0) return null;
        int end = source.indexOf('\n', start);
        if (end < 0) end = source.length();
        String line = source.substring(start, end).trim();
        int space = line.lastIndexOf(' ');
        if (space < 0 || space + 1 >= line.length()) return null;
        String descriptor = line.substring(space + 1).trim();
        if (!descriptor.startsWith("L") || !descriptor.endsWith(";")) return null;
        return descriptor;
    }

    private static String readText(File file) throws IOException {
        InputStream input = new FileInputStream(file);
        try {
            java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
            byte[] chunk = new byte[16384];
            int read;
            while ((read = input.read(chunk)) > 0) buffer.write(chunk, 0, read);
            return new String(buffer.toByteArray(), "UTF-8");
        } finally {
            input.close();
        }
    }

    private static void writeText(File file, String value) throws IOException {
        OutputStream output = new FileOutputStream(file);
        try {
            output.write(value.getBytes("UTF-8"));
        } finally {
            output.close();
        }
    }
}
