package com.yinetsu.studio.ui;

import java.util.Locale;

/**
 * Decodes typed values out of a raw memory block.
 *
 * The native engine prints a float with "%.9g" and a double with "%.17g";
 * this helper prints the same numbers, so a value that is read on the phone
 * and a value that is read by the engine look identical.
 */
public final class GgMemValues {

    private GgMemValues() {
    }

    /** The width in bytes of one data type. */
    public static int width(String type) {
        final String t = normalize(type);
        if (t.equals("byte")) return 1;
        if (t.equals("word")) return 2;
        if (t.equals("qword")) return 8;
        if (t.equals("double")) return 8;
        if (t.equals("float")) return 4;
        return 4; // dword
    }

    /**
     * Rounds an address down to the selected alignment.
     *
     * <p>Memory slots are read and written from their exact address. A DWORD
     * that starts one byte after a four-byte boundary shifts every byte of the
     * value, so the capture and every later write use the same aligned base.
     */
    public static long alignDown(long address, int alignment) {
        if (alignment <= 1) return address;
        long remainder = address % alignment;
        if (remainder < 0L) remainder += alignment;
        return address - remainder;
    }

    /** The little endian raw value of a slot. */
    public static long raw(byte[] data, int offset, int size) {
        long value = 0L;
        if (data == null) return 0L;
        for (int index = size - 1; index >= 0; index--) {
            // A slot that hangs over the end of the block reads as zero: a
            // short read must never crash the panel.
            final int at = offset + index;
            final int b = (at >= 0 && at < data.length) ? (data[at] & 0xff) : 0;
            value = (value << 8) | b;
        }
        return value;
    }

    /** The signed value of a slot (the engine compares signed numbers). */
    public static long signed(byte[] data, int offset, int size) {
        final long value = raw(data, offset, size);
        if (size >= 8) return value;
        final long signBit = 1L << (size * 8 - 1);
        return ((value & signBit) != 0) ? value - (1L << (size * 8)) : value;
    }

    /**
     * The printed value of one slot, exactly like the engine prints it.
     *
     * Returns an empty string when the block does not hold the whole slot.
     */
    public static String format(byte[] data, int offset, String type) {
        if (data == null) return "";
        final int size = width(type);
        if (offset < 0 || offset + size > data.length) return "";
        final String t = normalize(type);
        if (t.equals("float")) {
            final int bits = (int) raw(data, offset, 4);
            return formatG(Float.intBitsToFloat(bits), 9);
        }
        if (t.equals("double")) {
            final long bits = raw(data, offset, 8);
            return formatG(Double.longBitsToDouble(bits), 17);
        }
        return Long.toString(signed(data, offset, size));
    }

    /**
     * Prints a number like the C library does.
     *
     * The engine prints a float with snprintf("%.9g") and a double with
     * "%.17g". Java prints "1.50000000" for the same number and rounds a tie
     * up instead of to even, so the layout of the C "%g" is rebuilt here:
     * exact value, round to even, scientific when the exponent is out of
     * range, fixed notation otherwise, trailing zeros removed.
     */
    public static String formatG(double value, int precision) {
        if (Double.isNaN(value)) return "nan";
        if (Double.isInfinite(value)) return value > 0 ? "inf" : "-inf";
        if (precision < 1) precision = 1;
        final boolean negative = value < 0 || (value == 0.0d && Double.doubleToRawLongBits(value) < 0);
        final java.math.BigDecimal rounded = new java.math.BigDecimal(value)
                .round(new java.math.MathContext(precision, java.math.RoundingMode.HALF_EVEN));
        final java.math.BigDecimal magnitude = rounded.abs();
        final String digits = magnitude.unscaledValue().toString();
        // The exponent of the first significant digit.
        final int exp = (digits.length() - 1) - magnitude.scale();
        final String sign = negative ? "-" : "";

        if (exp < -4 || exp >= precision) {
            final StringBuilder scientific = new StringBuilder();
            scientific.append(digits.charAt(0));
            if (digits.length() > 1) {
                scientific.append('.');
                scientific.append(digits, 1, digits.length());
            }
            final StringBuilder out = new StringBuilder(sign);
            out.append(trimZeros(scientific.toString()));
            out.append('e');
            out.append(exp < 0 ? '-' : '+');
            final int power = Math.abs(exp);
            if (power < 10) out.append('0');
            out.append(power);
            return out.toString();
        }

        // The fixed notation: the trailing zeros of an integer live in the
        // scale of the value, so they are written out here.
        final StringBuilder all = new StringBuilder(digits);
        if (exp >= 0) {
            for (int i = digits.length(); i < exp + 1; i++) all.append('0');
        }
        final StringBuilder fixed = new StringBuilder(sign);
        if (exp >= 0) {
            fixed.append(all, 0, Math.min(exp + 1, all.length()));
            final int fraction = precision - 1 - exp;
            if (fraction > 0) {
                fixed.append('.');
                final String rest = all.length() > exp + 1 ? all.substring(exp + 1) : "";
                fixed.append(rest, 0, Math.min(fraction, rest.length()));
                for (int i = rest.length(); i < fraction; i++) fixed.append('0');
            }
        } else {
            fixed.append("0.");
            for (int i = 0; i < -exp - 1; i++) fixed.append('0');
            fixed.append(all);
        }
        return trimZeros(fixed.toString());
    }

    /**
     * Removes the trailing zeros of the fraction, the way the C library does.
     *
     * Only the digits behind the point are touched: the zeros of an integer
     * (100 is one hundred, not one) belong to the number.
     */
    private static String trimZeros(String text) {
        final int dot = text.indexOf('.');
        if (dot < 0) return text;
        int end = text.length();
        while (end > dot + 1 && text.charAt(end - 1) == '0') end--;
        if (end == dot + 1) end = dot;
        final String out = text.substring(0, end);
        if (out.length() == 0 || out.equals("-")) return "0";
        return out;
    }

    /** The lower case name of a data type. */
    public static String normalize(String type) {
        if (type == null) return "dword";
        final String t = type.trim().toLowerCase(Locale.US);
        return t.length() == 0 ? "dword" : t;
    }
}
