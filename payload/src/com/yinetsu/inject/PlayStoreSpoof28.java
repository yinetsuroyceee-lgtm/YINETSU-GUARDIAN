package com.yinetsu.inject;

import android.content.pm.PackageInfo;
import android.content.pm.Signature;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * API 28+ half of the Play Store spoof.
 *
 * Modern apps ask for {@code PackageInfo.signingInfo} instead of the legacy
 * {@code signatures} array, so the spoof has to answer that one too. The
 * object cannot be built with public API: both constructors of SigningInfo are
 * hidden. It lives in its own class on purpose: SigningInfo does not exist on
 * Android 9 and older, and a class that names a missing class fails to verify.
 * PlayStoreSpoof calls this one by name, so an old device simply skips it.
 */
public final class PlayStoreSpoof28 {

    private PlayStoreSpoof28() {
    }

    /**
     * Puts the original certificate into the signing info of the package info.
     */
    public static void apply(PackageInfo info, Signature[] certs) {
        if (info == null || certs == null || certs.length == 0) return;
        try {
            Object signing = build(certs);
            if (signing == null) return;
            info.signingInfo = (android.content.pm.SigningInfo) signing;
        } catch (Throwable ignored) {
        }
    }

    /**
     * Builds a SigningInfo that carries the original signer.
     *
     * Two shapes are tried: the four argument constructor of Android 13 and
     * newer, and the SigningDetails constructor of Android 9 and newer.
     */
    private static Object build(Signature[] certs) {
        exemptHiddenApis();
        Object built = buildModern(certs);
        if (built != null) return built;
        return buildLegacy(certs);
    }

    /** Android 13 and newer: SigningInfo(scheme, signers, keys, past). */
    private static Object buildModern(Signature[] certs) {
        try {
            Class<?> clazz = Class.forName("android.content.pm.SigningInfo");
            Constructor<?> constructor = clazz.getDeclaredConstructor(int.class,
                    Collection.class, Collection.class, Collection.class);
            constructor.setAccessible(true);
            List<Signature> signers = new ArrayList<>();
            List<java.security.PublicKey> keys = new ArrayList<>();
            List<Signature> past = new ArrayList<>();
            for (Signature signer : certs) signers.add(signer);
            int scheme = certs.length > 1 ? 2 : 1;
            return constructor.newInstance(Integer.valueOf(scheme), signers, keys, past);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Android 9 to 12: SigningInfo(SigningDetails(Signature[])). */
    private static Object buildLegacy(Signature[] certs) {
        try {
            Class<?> detailsClass = Class.forName("android.content.pm.SigningDetails");
            Constructor<?> detailsConstructor = detailsClass.getDeclaredConstructor(Signature[].class);
            detailsConstructor.setAccessible(true);
            Object details = detailsConstructor.newInstance((Object) certs);
            Class<?> infoClass = Class.forName("android.content.pm.SigningInfo");
            Constructor<?> infoConstructor = infoClass.getDeclaredConstructor(detailsClass);
            infoConstructor.setAccessible(true);
            return infoConstructor.newInstance(details);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Asks the runtime for an exemption for the hidden classes used above.
     *
     * The call is a no-op on runtimes that do not know it and it never throws:
     * when the exemption is refused the reflective build still has a chance.
     */
    private static void exemptHiddenApis() {
        try {
            Class<?> vmRuntime = Class.forName("android.runtime.VMRuntime");
            Method getRuntime = vmRuntime.getDeclaredMethod("getRuntime");
            Object runtime = getRuntime.invoke(null);
            Method setExemptions = vmRuntime.getDeclaredMethod("setHiddenApiExemptions", String[].class);
            setExemptions.invoke(runtime, (Object) new String[]{
                    "Landroid.content.pm.SigningInfo;",
                    "Landroid.content.pm.SigningDetails;",
                    "Landroid.content.pm.InstallSourceInfo;",
                    "Landroid.runtime.VMRuntime;"});
        } catch (Throwable ignored) {
        }
    }
}
