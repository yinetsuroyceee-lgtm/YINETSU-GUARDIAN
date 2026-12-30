package com.yinetsu.studio.ui;

/**
 * Result-storage policy of a memory scan.
 *
 * The page size is deliberately separate: the overlay still draws only a small
 * page, while this value controls how many matches the native engine retains
 * for paging, refining and bulk edits. A wire value of zero means unlimited.
 */
public final class ScanResultLimit {
    public static final int MODE_DEFAULT = 0;
    public static final int MODE_CUSTOM = 1;
    public static final int MODE_UNLIMITED = 2;

    public static final long DEFAULT_RESULTS = 50000L;
    public static final long UNLIMITED_RESULTS = 0L;
    public static final long MAX_CUSTOM_RESULTS = Integer.MAX_VALUE;

    private ScanResultLimit() {
    }

    /** Resolves the selected option to the maxResults value sent to the agent. */
    public static long resolve(int mode, String customValue) {
        if (mode == MODE_UNLIMITED) return UNLIMITED_RESULTS;
        if (mode == MODE_CUSTOM) return parseCustom(customValue);
        return DEFAULT_RESULTS;
    }

    /** Parses a positive whole number without silently clamping the request. */
    public static long parseCustom(String raw) {
        final String value = raw == null ? "" : raw.trim();
        if (value.length() == 0) {
            throw new IllegalArgumentException("ENTER YOUR CUSTOM RESULT LIMIT");
        }
        for (int index = 0; index < value.length(); index++) {
            final char digit = value.charAt(index);
            if (digit < '0' || digit > '9') {
                throw new IllegalArgumentException(errorMessage());
            }
        }
        final long parsed;
        try {
            parsed = Long.parseLong(value);
        } catch (NumberFormatException tooLarge) {
            throw new IllegalArgumentException(errorMessage());
        }
        if (parsed < 1L || parsed > MAX_CUSTOM_RESULTS) {
            throw new IllegalArgumentException(errorMessage());
        }
        return parsed;
    }

    private static String errorMessage() {
        return "CUSTOM LIMIT MUST BE 1 TO " + MAX_CUSTOM_RESULTS;
    }
}
