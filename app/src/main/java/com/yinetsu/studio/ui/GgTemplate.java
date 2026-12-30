package com.yinetsu.studio.ui;

import java.util.Locale;

/**
 * The struct template of the SAVED LISTS tab.
 *
 * A captured struct is a shape in the memory: some bytes hold the values of
 * the game and change every frame, the bytes between them do not. The
 * template is the byte pattern of that window with the values masked out, so
 * the engine can look for the same shape somewhere else in the process.
 *
 * The helper is pure Java on purpose: the pattern can be checked on the
 * host, without a phone and without a target.
 */
public final class GgTemplate {

    /** The token of a byte that may be anything. */
    public static final String WILD = "??";

    private GgTemplate() {
    }

    /**
     * The pattern of a window with the value slots masked out.
     *
     * @param block    the bytes of the window
     * @param masked   one flag per byte: true when the byte holds a value
     *                 that changes and may be anything
     * @return the pattern in the format of the engine ("DF 59 ?? 5F 00")
     */
    public static String pattern(byte[] block, boolean[] masked) {
        if (block == null || block.length == 0) return "";
        final StringBuilder out = new StringBuilder();
        for (int i = 0; i < block.length; i++) {
            if (i > 0) out.append(' ');
            final boolean wild = masked != null && i < masked.length && masked[i];
            if (wild) {
                out.append(WILD);
            } else {
                out.append(String.format(Locale.US, "%02X", block[i] & 0xff));
            }
        }
        return out.toString();
    }

    /**
     * The mask of a window: the bytes of the values are the wild ones.
     *
     * @param block   the bytes of the window
     * @param offsets the offset of every value slot inside the window
     * @param widths  the width in bytes of every slot
     * @return one flag per byte of the window
     */
    public static boolean[] mask(byte[] block, long[] offsets, int[] widths) {
        final boolean[] masked = new boolean[block == null ? 0 : block.length];
        if (offsets == null || widths == null) return masked;
        final int count = Math.min(offsets.length, widths.length);
        for (int i = 0; i < count; i++) {
            final int from = (int) offsets[i];
            final int width = widths[i];
            for (int k = 0; k < width; k++) {
                final int at = from + k;
                if (at >= 0 && at < masked.length) masked[at] = true;
            }
        }
        return masked;
    }

    /**
     * The base address of a copy of the struct.
     *
     * The engine reports the address where the PATTERN starts, and the
     * pattern starts at the beginning of the window. The base of the struct
     * is that address plus the distance between the window and the base.
     *
     * @param hitAddress   the address the engine reported
     * @param windowStart  the address the window started at
     * @param base         the base address of the original struct
     * @return the base of the copy
     */
    public static long baseAt(long hitAddress, long windowStart, long base) {
        return hitAddress + (base - windowStart);
    }

    /**
     * The number of bytes of the pattern that have to match.
     *
     * A pattern that is mostly wild matches everywhere: the search would
     * return noise, so the caller refuses it.
     */
    public static int fixedBytes(String pattern) {
        if (pattern == null) return 0;
        int fixed = 0;
        final String[] tokens = pattern.split(" ");
        for (int i = 0; i < tokens.length; i++) {
            final String token = tokens[i].trim();
            if (token.length() == 0) continue;
            if (WILD.equals(token) || "?".equals(token) || "**".equals(token)) continue;
            fixed++;
        }
        return fixed;
    }

    /**
     * Parses the address of a search that the user typed.
     *
     * A plain number is a decimal address unless it carries hex letters:
     * "7F1234" is hex, "1234" is decimal.
     */
    public static long parseAddress(String text) {
        if (text == null) return 0L;
        final String s = text.trim();
        if (s.length() == 0) return 0L;
        try {
            if (s.startsWith("0x") || s.startsWith("0X")) {
                return Long.parseLong(s.substring(2), 16);
            }
            if (s.matches(".*[A-Fa-f].*")) return Long.parseLong(s, 16);
            return Long.parseLong(s, 10);
        } catch (Throwable ignored) {
            try {
                return Long.parseLong(s, 16);
            } catch (Throwable ignored2) {
                return 0L;
            }
        }
    }
}
