package com.yinetsu.studio.agent;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Remembers the patched packages the Guardian app has already found.
 *
 * The full device scan reads the ZIP directory of every installed package, so
 * it costs a couple of seconds. The result is cached: the target list then
 * opens instantly and the device scan only runs in the background to catch
 * packages that were patched somewhere else.
 */
public final class TargetCache {
    private static final String PREFS = "yinetsu_target_cache";
    private static final String KEY = "packages";

    private TargetCache() {
    }

    /** Packages that were patched, as plain package names. */
    public static List<String> load(Context context) {
        List<String> result = new ArrayList<>();
        try {
            Set<String> stored = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getStringSet(KEY, null);
            if (stored == null) return result;
            for (String value : stored) {
                if (value != null && value.length() > 0) result.add(value);
            }
        } catch (Throwable ignored) {
        }
        return result;
    }

    /** Stores the packages that were patched. */
    public static void save(Context context, List<String> packages) {
        try {
            Set<String> stored = new HashSet<>();
            for (String value : packages) {
                if (value != null && value.length() > 0) stored.add(value);
            }
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putStringSet(KEY, stored).apply();
        } catch (Throwable ignored) {
        }
    }
}
