package com.yinetsu.inject;

import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.util.Log;

/**
 * Play Store provenance spoof.
 *
 * The patcher captures the certificate the target was signed with BEFORE it
 * rebuilds and signs it with the Yinetsu key. The smali of the target is then
 * rewritten so every "who am I" question about PackageManager is answered
 * here instead of by the platform. The app therefore keeps seeing the
 * certificate it was built with, and the checks that produce the
 * "install this from Play Store" wall never trip.
 *
 * Two rules keep this safe:
 *   - nothing outside the target's OWN package is ever touched, so a check
 *     about some other app still gets the real answer;
 *   - the class only mentions API 1 types. The API 28 half (SigningInfo) lives
 *     in PlayStoreSpoof28, because a class that names a missing class cannot
 *     be verified and would kill the payload on Android 9 and older.
 */
public final class PlayStoreSpoof {

    private static final Object LOCK = new Object();
    private static boolean loaded;
    private static boolean usable;
    private static Signature[] original;
    private static String targetPackage;
    private static String installer;

    private PlayStoreSpoof() {
    }

    /**
     * Loads the captured certificate. Called from every stub and from the
     * bootstrap, so it is safe to call twice and from any thread.
     */
    public static void arm() {
        synchronized (LOCK) {
            if (loaded) return;
            loaded = true;
            try {
                String hex = PlayStoreOrigin.certHex();
                if (hex == null || hex.length() < 64) return;
                byte[] der = decodeHex(hex);
                if (der == null || der.length == 0) return;
                String pkg = PlayStoreOrigin.packageName();
                if (pkg == null || pkg.length() == 0) return;
                original = new Signature[]{new Signature(der)};
                targetPackage = pkg;
                String from = PlayStoreOrigin.installer();
                installer = (from == null || from.length() == 0) ? "com.android.vending" : from;
                usable = true;
                Log.i("YinetsuPerf", "play store spoof armed • pkg=" + targetPackage
                        + " • signer=" + PlayStoreOrigin.certSha256()
                        + " • installer=" + installer);
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * Stands in for {@code PackageManager.getPackageInfo(String, int)}.
     *
     * The signature flags are added so the platform always fills the signature
     * fields, and the fields are then replaced with the original certificate.
     */
    public static PackageInfo getPackageInfo(PackageManager pm, String pkg, int flags)
            throws PackageManager.NameNotFoundException {
        arm();
        PackageInfo info = pm.getPackageInfo(pkg,
                flags | PackageManager.GET_SIGNATURES | PackageManager.GET_SIGNING_CERTIFICATES);
        return applyOriginal(info, pkg);
    }

    /** Applies the captured identity to an already fetched PackageInfo. */
    static PackageInfo applyOriginal(PackageInfo info, String pkg) {
        arm();
        if (info == null || !usable || original == null || !targetPackage.equals(pkg)) return info;
        try {
            info.signatures = original;
        } catch (Throwable ignored) {
        }
        applySigningInfo(info, original);
        return info;
    }

    /**
     * Stands in for {@code PackageManager.getInstallerPackageName(String)}.
     *
     * "Was this app installed from the Play Store?" is answered with the
     * installer the app really had.
     */
    public static String getInstallerPackageName(PackageManager pm, String pkg) {
        arm();
        if (usable && targetPackage.equals(pkg)) return installer;
        try {
            return pm.getInstallerPackageName(pkg);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * The installer the app is told about.
     *
     * The API 30 helper needs it as well: it answers the modern "who
     * installed me" question with the installer the app really had.
     */
    static String spoofedInstaller() {
        arm();
        if (usable && installer != null && installer.length() > 0) return installer;
        return "com.android.vending";
    }

    /**
     * Fills the signing info on API 28 and newer.
     *
     * The helper is called by name: on Android 9 and older the class does not
     * even load, and that must not become a crash of the target.
     */
    private static void applySigningInfo(PackageInfo info, Signature[] certs) {
        try {
            Class<?> helper = Class.forName("com.yinetsu.inject.PlayStoreSpoof28");
            java.lang.reflect.Method method = helper.getMethod("apply",
                    PackageInfo.class, Signature[].class);
            method.invoke(null, new Object[]{info, certs});
        } catch (Throwable ignored) {
        }
    }

    private static byte[] decodeHex(String hex) {
        int length = hex.length() / 2;
        byte[] out = new byte[length];
        for (int i = 0; i < length; i++) {
            int high = Character.digit(hex.charAt(i * 2), 16);
            int low = Character.digit(hex.charAt(i * 2 + 1), 16);
            if (high < 0 || low < 0) return null;
            out[i] = (byte) ((high << 4) | low);
        }
        return out;
    }
}
