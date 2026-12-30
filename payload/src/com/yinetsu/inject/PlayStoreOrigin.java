package com.yinetsu.inject;

/**
 * The identity the target app had BEFORE the patch.
 *
 * A Play Store app is signed by the Play App Signing key. When the patcher
 * rebuilds the package it signs it with the Yinetsu key instead, so the app
 * looks at itself and sees a stranger: the certificate does not match the one
 * it was built with, and the app refuses to start ("install this from Play
 * Store", "signature mismatch", "this app was tampered with").
 *
 * The certificate is different for every app, so it cannot be baked into the
 * Guardian APK. The patcher writes a real implementation of this class into
 * the payload of every target it rebuilds: the class carries the DER of the
 * ORIGINAL signer, the installer that really installed the app and the SHA-256
 * of that certificate. This empty version is only the fallback for a payload
 * that was not rebuilt by the patcher.
 */
public final class PlayStoreOrigin {

    private PlayStoreOrigin() {
    }

    /** DER of the original signer certificate, hex encoded. Empty when unknown. */
    public static String certHex() {
        return "";
    }

    /** The installer that really installed the app, e.g. "com.android.vending". */
    public static String installer() {
        return "";
    }

    /** The package name of the patched target. */
    public static String packageName() {
        return "";
    }

    /** SHA-256 of the original signer certificate, for the log and the UI. */
    public static String certSha256() {
        return "";
    }
}
