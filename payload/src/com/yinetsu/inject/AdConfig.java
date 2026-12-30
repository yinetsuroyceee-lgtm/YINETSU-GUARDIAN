package com.yinetsu.inject;

/**
 * The ad switch of THIS patched target.
 *
 * <p>The payload is shared by every patched app, so the switch cannot live in
 * the payload itself: the patcher writes this class into the payload of the
 * target when the ads are removed. The empty version here is the fallback of
 * a payload that was not rebuilt by the patcher: the ads stay.</p>
 */
public final class AdConfig {

    private AdConfig() {
    }

    /** True when the ads of this target have to be taken out. */
    public static boolean enabled() {
        return false;
    }
}
