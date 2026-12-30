package com.yinetsu.studio.ui;

/**
 * Input and range policy for the TOOLS tab.
 *
 * <p>The class is deliberately free of Android imports so every boundary can
 * be tested on the host. The UI and the injected agent must agree on these
 * limits; otherwise a button can report success while the native engine
 * refuses the same request.</p>
 */
public final class GgToolsPolicy {
    private GgToolsPolicy() {
    }

    /** The native engine refuses one transfer larger than 16 MiB. */
    public static final long MAX_TRANSFER_BYTES = 16L * 1024L * 1024L;

    /** Copy used when the user does not enter a size. */
    public static final int DEFAULT_COPY_BYTES = 4096;

    /** Speed rail bounds. */
    public static final double MIN_SPEED = 0.05d;
    public static final double MAX_SPEED = 10.0d;

    /** A year is already far beyond a normal gameplay clock adjustment. */
    public static final double MAX_TIME_JUMP_SECONDS = 365.0d * 24.0d * 60.0d * 60.0d;

    /** Parses a positive hexadecimal user-space address. */
    public static long parseAddress(CharSequence value) {
        if (value == null) throw new NumberFormatException("missing address");
        String text = value.toString().trim();
        if (text.startsWith("0x") || text.startsWith("0X")) {
            text = text.substring(2);
        }
        if (text.length() == 0) throw new NumberFormatException("missing address");
        final char sign = text.charAt(0);
        if (sign == '+' || sign == '-') throw new NumberFormatException("bad address");
        final long address;
        try {
            address = Long.parseLong(text, 16);
        } catch (NumberFormatException failure) {
            throw new NumberFormatException("bad address");
        }
        if (address <= 0L) throw new NumberFormatException("bad address");
        return address;
    }

    /** Requires a non-empty, forward memory range. */
    public static void requireRange(long from, long to) {
        if (from <= 0L || to <= from) {
            throw new IllegalArgumentException("bad range");
        }
    }

    /** Requires a range that fits the native engine's transfer limit. */
    public static void requireTransferRange(long from, long to) {
        requireRange(from, to);
        final long length = to - from;
        if (length > MAX_TRANSFER_BYTES) {
            throw new IllegalArgumentException("range too large");
        }
    }

    /** Parses one hexadecimal byte in the inclusive range 00..FF. */
    public static int parseByte(CharSequence value) {
        if (value == null) throw new NumberFormatException("missing byte");
        final String text = value.toString().trim();
        if (text.length() == 0 || text.length() > 2) {
            throw new NumberFormatException("bad byte");
        }
        final int parsed;
        try {
            parsed = Integer.parseInt(text, 16);
        } catch (NumberFormatException failure) {
            throw new NumberFormatException("bad byte");
        }
        if (parsed < 0 || parsed > 255) throw new NumberFormatException("bad byte");
        return parsed;
    }

    /** Parses a finite, positive number of seconds. */
    public static double parsePositiveSeconds(CharSequence value) {
        if (value == null) throw new NumberFormatException("missing seconds");
        final String text = value.toString().trim();
        if (text.length() == 0) throw new NumberFormatException("bad seconds");
        final double seconds;
        try {
            seconds = Double.parseDouble(text);
        } catch (NumberFormatException failure) {
            throw new NumberFormatException("bad seconds");
        }
        if (!Double.isFinite(seconds) || seconds <= 0.0d
                || seconds > MAX_TIME_JUMP_SECONDS) {
            throw new NumberFormatException("bad seconds");
        }
        return seconds;
    }

    /** Parses a decimal (or 0x-prefixed) copy length. */
    public static int parseCopyLength(CharSequence value) {
        if (value == null) throw new NumberFormatException("missing copy size");
        final String text = value.toString().trim();
        if (text.length() == 0) throw new NumberFormatException("bad copy size");
        final int length;
        try {
            if (text.startsWith("0x") || text.startsWith("0X")) {
                length = Integer.parseInt(text.substring(2), 16);
            } else {
                length = Integer.parseInt(text, 10);
            }
        } catch (NumberFormatException failure) {
            throw new NumberFormatException("bad copy size");
        }
        if (length <= 0 || length > MAX_TRANSFER_BYTES) {
            throw new NumberFormatException("bad copy size");
        }
        return length;
    }

    /** Maps a speed multiplier to the 0..1000 slider position. */
    public static int progressFor(double multiplier) {
        final double clamped = Math.max(MIN_SPEED, Math.min(MAX_SPEED, multiplier));
        return (int) Math.round((clamped - MIN_SPEED) / (MAX_SPEED - MIN_SPEED) * 1000.0d);
    }

    /** Maps a 0..1000 slider position back to a speed multiplier. */
    public static double multFor(int progress) {
        final int clamped = Math.max(0, Math.min(1000, progress));
        return roundSpeed(MIN_SPEED + (clamped / 1000.0d) * (MAX_SPEED - MIN_SPEED));
    }

    /**
     * The rail has 1001 positions. Without this rounding, a position that is
     * displayed as 1.00x could really send 0.99525x to the target.
     */
    public static double roundSpeed(double multiplier) {
        return Math.round(multiplier * 100.0d) / 100.0d;
    }

    /** Finds the closest preset, or -1 when the value is not a preset. */
    public static int nearestPreset(double multiplier, double[] presets) {
        if (presets == null) return -1;
        int nearest = -1;
        double nearestDistance = Double.MAX_VALUE;
        for (int index = 0; index < presets.length; index++) {
            final double distance = Math.abs(presets[index] - multiplier);
            if (distance < nearestDistance) {
                nearest = index;
                nearestDistance = distance;
            }
        }
        return nearest;
    }
}
