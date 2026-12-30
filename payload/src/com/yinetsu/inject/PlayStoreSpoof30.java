package com.yinetsu.inject;

import android.content.pm.InstallSourceInfo;
import android.content.pm.PackageManager;
import android.content.pm.SigningInfo;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;

/**
 * The API 30 install source spoof.
 *
 * <p>{@code getInstallerPackageName()} is the old way to ask "who installed
 * me" and it is what the identity spoof answered until now. Since Android 11
 * the modern API is {@code PackageManager.getInstallSourceInfo()}, and the
 * Play App Integrity library (PAIRIP) uses exactly that one:</p>
 *
 * <pre>
 *   InstallSourceInfo info = pm.getInstallSourceInfo(packageName);
 *   if (!"com.android.vending".equals(info.getInstallingPackageName())) {
 *       // "Local install check failed due to wrong installer."
 *   }
 * </pre>
 *
 * <p>A patched package is installed by the shell, not by the Play Store, so
 * that check fails and the Play Store answers the license request with
 * "not licensed" and a paywall intent: the "Get this game from Play" screen.
 * This class answers the question with the installer the app really had.</p>
 *
 * <p>The class lives apart from {@link PlayStoreSpoof} because it names
 * {@code InstallSourceInfo}, a type that does not exist before Android 11. A
 * class that names a missing type cannot be verified, and the identity spoof
 * has to survive on old devices.</p>
 */
public final class PlayStoreSpoof30 {

    private PlayStoreSpoof30() {
    }

    /**
     * Stands in for {@code PackageManager.getInstallSourceInfo(String)}.
     *
     * Only the target's own package is answered with the spoofed installer.
     * A question about another app still gets the real answer.
     */
    public static InstallSourceInfo getInstallSourceInfo(PackageManager pm, String pkg) {
        try {
            if (pm == null || pkg == null) return null;
            String target = PlayStoreOrigin.packageName();
            if (target == null || target.length() == 0 || !target.equals(pkg)) {
                return pm.getInstallSourceInfo(pkg);
            }
            InstallSourceInfo real = pm.getInstallSourceInfo(pkg);
            InstallSourceInfo spoofed = build(PlayStoreSpoof.spoofedInstaller(), real);
            if (spoofed != null) return spoofed;
            return real;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Builds an install source that names the given installer.
     *
     * The constructor of {@code InstallSourceInfo} is not part of the public
     * API on every release, so its runtime parameter shapes are mapped and the
     * real answer is used when none of them fits.
     */
    private static InstallSourceInfo build(String installer, InstallSourceInfo template) {
        String name = (installer == null || installer.length() == 0)
                ? "com.android.vending" : installer;
        try {
            exemptHiddenApis();
            for (Constructor<?> constructor : InstallSourceInfo.class.getDeclaredConstructors()) {
                Class<?>[] types = constructor.getParameterTypes();
                Object[] arguments = new Object[types.length];
                int strings = 0;
                boolean supported = types.length > 0;
                for (int index = 0; index < types.length; index++) {
                    Class<?> type = types[index];
                    if (type == String.class) {
                        arguments[index] = name;
                        strings++;
                    } else if (type == SigningInfo.class) {
                        arguments[index] = template == null
                                ? null : template.getInitiatingPackageSigningInfo();
                    } else if (type == int.class || type == Integer.class) {
                        arguments[index] = Integer.valueOf(template == null
                                ? 0 : template.getPackageSource());
                    } else {
                        supported = false;
                        break;
                    }
                }
                // All known layouts carry at least initiating/installing
                // package strings. This accepts the old three-string shape,
                // Android 13+'s SigningInfo shape and the six-argument shape
                // without pinning the payload to one platform release.
                if (!supported || strings < 2) continue;
                constructor.setAccessible(true);
                Object result = constructor.newInstance(arguments);
                if (result instanceof InstallSourceInfo) return (InstallSourceInfo) result;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** Opens only the package-manager hidden types used by the constructor. */
    private static void exemptHiddenApis() {
        try {
            Class<?> vmRuntime = Class.forName("android.runtime.VMRuntime");
            Method getRuntime = vmRuntime.getDeclaredMethod("getRuntime");
            Object runtime = getRuntime.invoke(null);
            Method setExemptions = vmRuntime.getDeclaredMethod("setHiddenApiExemptions", String[].class);
            setExemptions.invoke(runtime, (Object) new String[]{
                    "Landroid.content.pm.InstallSourceInfo;",
                    "Landroid.content.pm.SigningInfo;",
                    "Landroid.runtime.VMRuntime;"});
        } catch (Throwable ignored) {
        }
    }
}
