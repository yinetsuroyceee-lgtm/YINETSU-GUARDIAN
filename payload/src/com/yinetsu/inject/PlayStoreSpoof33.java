package com.yinetsu.inject;

import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;

/** Android 13+ PackageInfoFlags entry point for the captured app identity. */
public final class PlayStoreSpoof33 {

    private PlayStoreSpoof33() {
    }

    public static PackageInfo getPackageInfo(PackageManager pm, String pkg,
            PackageManager.PackageInfoFlags flags) throws PackageManager.NameNotFoundException {
        long requested = flags == null ? 0L : flags.getValue();
        long withSignatures = requested
                | PackageManager.GET_SIGNATURES | PackageManager.GET_SIGNING_CERTIFICATES;
        PackageInfo info = pm.getPackageInfo(pkg,
                PackageManager.PackageInfoFlags.of(withSignatures));
        return PlayStoreSpoof.applyOriginal(info, pkg);
    }
}
