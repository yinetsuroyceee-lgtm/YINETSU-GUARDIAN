package com.yinetsu.studio.ui;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The GROUP search of the MEMORY tab and the refine that belongs to it.
 *
 * <p>A group search looks for several values that live close to each other.
 * GameGuardian refines a group by repeating the search with the new values.
 * Yinetsu also refines it with the normal filters (changed, unchanged,
 * increased, decreased, = value, != value, +N, -N, range): the group keeps a
 * baseline of its own, so a filter can say WHICH member of the group moved
 * and the row shows the values of the group as they are right now.</p>
 *
 * <p>The rules of the filter:</p>
 * <ul>
 *   <li>CHANGED, UNCHANGED, INCREASED and DECREASED look at EVERY member of
 *       the group: a group survives when one of its members moved;</li>
 *   <li>= VALUE, != VALUE and RANGE look at the FIRST value of the group,
 *       because that is the value the user typed;</li>
 *   <li>+N and -N look at every member: a group survives when one of its
 *       members moved by exactly N.</li>
 * </ul>
 *
 * <p>The class is pure Java on purpose: the whole rule set is a host test, so
 * the filter can be proven without a phone and without a game.</p>
 */
public final class GgGroupRefine {

    /** The filters of the group refine. */
    public static final int CHANGED = 0;
    public static final int UNCHANGED = 1;
    public static final int INCREASED = 2;
    public static final int DECREASED = 3;
    public static final int EXACT = 4;
    public static final int NOT_EQUAL = 5;
    public static final int DELTA_UP = 6;
    public static final int DELTA_DOWN = 7;
    public static final int RANGE = 8;
    /** Keep groups when any member changes by an amount inside a signed range. */
    public static final int DELTA_RANGE = 9;

    /** The data types of the scanner. */
    public static final int TYPE_BYTE = 0;
    public static final int TYPE_WORD = 1;
    public static final int TYPE_DWORD = 2;
    public static final int TYPE_QWORD = 3;
    public static final int TYPE_FLOAT = 4;
    public static final int TYPE_DOUBLE = 5;
    public static final int TYPE_XOR = 6;
    public static final int TYPE_AUTO = 7;

    /** The biggest group size the engine accepts. */
    public static final int MAX_GROUP_SIZE = 65536;
    /** The default group size of GameGuardian. */
    public static final int DEFAULT_GROUP_SIZE = 512;

    private GgGroupRefine() {
    }

    /** The outcome of a parse of the value field of the group mode. */
    public static final class Parsed {
        /** The group that was parsed, null when the text is not a group. */
        public final Request request;
        /** Why the text is not a group, empty when it is one. */
        public final String error;
        /** The data type the group uses. */
        public final int type;

        Parsed(Request request, String error, int type) {
            this.request = request;
            this.error = error;
            this.type = type;
        }

        /** True when the text really is a group. */
        public boolean ok() {
            return request != null;
        }
    }

    /** One parsed group search. */
    public static final class Request {
        /** The bytes of every value of the group. */
        public final List<byte[]> needles;
        /** The number of every value of the group. */
        public final List<Double> numbers;
        /** The values as they were typed. */
        public final List<String> labels;
        /** The width of one value in bytes. */
        public final int width;
        /** How far the last value may be from the first one. */
        public final int groupSize;
        /** True when the values have to appear in the order of the search. */
        public final boolean ordered;
        /** The data type of the group. */
        public final int type;

        Request(List<byte[]> needles, List<Double> numbers, List<String> labels,
                int width, int groupSize, boolean ordered, int type) {
            this.needles = needles;
            this.numbers = numbers;
            this.labels = labels;
            this.width = width;
            this.groupSize = groupSize;
            this.ordered = ordered;
            this.type = type;
        }

        /** The number of values of the group. */
        public int count() {
            return needles.size();
        }

        /** The name of the data type, as the scanner knows it. */
        public String typeName() {
            return GgGroupRefine.typeName(type);
        }
    }

    /** One group hit with the baseline of its members. */
    public static final class Group {
        /** The address of the first value of the group. */
        public final long address;
        /** The offset of every member inside the window. */
        public final int[] offsets;
        /** The value of every member at the capture. */
        public final byte[][] base;

        Group(long address, int[] offsets, byte[][] base) {
            this.address = address;
            this.offsets = offsets;
            this.base = base;
        }

        /** The number of members of the group. */
        public int count() {
            return offsets.length;
        }
    }

    /**
     * Parses the value field of the group mode.
     *
     * <p>The GameGuardian syntax is supported:</p>
     * <ul>
     *   <li>"195;6543" - two values, the order does not matter;</li>
     *   <li>"195;6543::300" - the values have to appear in that order and the
     *       group is at most 300 bytes wide;</li>
     *   <li>"195D;6543D" - every value carries its own data type (B, W, D, Q,
     *       F, E); a group with mixed types is refused;</li>
     *   <li>"BAADh" - a hex value (little endian, like GameGuardian).</li>
     * </ul>
     *
     * @param text the value field of the scanner card
     * @param selectedType the data type that is selected in the card
     * @param selectedSize the group size that is selected in the card
     */
    public static Parsed parse(String text, int selectedType, int selectedSize) {
        String body = text == null ? "" : text.trim();
        if (body.length() == 0) {
            return new Parsed(null, "TYPE THE GROUP VALUES  •  e.g. 195;6543", selectedType);
        }
        boolean ordered = false;
        int groupSize = selectedSize > 0 ? selectedSize : DEFAULT_GROUP_SIZE;
        String valuesText = body;
        int marker = body.lastIndexOf("::");
        if (marker >= 0) {
            ordered = true;
            valuesText = body.substring(0, marker);
            String tail = body.substring(marker + 2).trim();
            if (tail.length() > 0) {
                try {
                    groupSize = Integer.parseInt(tail);
                } catch (Throwable ignored) {
                    return new Parsed(null, "THE GROUP SIZE AFTER :: IS NOT A NUMBER", selectedType);
                }
            }
        } else {
            int colon = body.lastIndexOf(':');
            if (colon > 0) {
                String tail = body.substring(colon + 1).trim();
                try {
                    groupSize = Integer.parseInt(tail);
                    valuesText = body.substring(0, colon);
                } catch (Throwable ignored) {
                    // Not a size: the whole text stays the list of the values.
                }
            }
        }
        if (groupSize < 2) groupSize = 2;
        if (groupSize > MAX_GROUP_SIZE) groupSize = MAX_GROUP_SIZE;

        String[] pieces = valuesText.split(";", -1);
        List<String> labels = new ArrayList<String>();
        List<Double> numbers = new ArrayList<Double>();
        int resolvedType = -1;
        for (String piece : pieces) {
            String clean = piece.trim();
            if (clean.length() == 0) continue;
            if (clean.indexOf('~') >= 0) {
                return new Parsed(null,
                        "A RANGE INSIDE A GROUP (190~210) IS NOT SUPPORTED YET", selectedType);
            }
            char last = clean.charAt(clean.length() - 1);
            boolean prefixedHex = clean.startsWith("0x") || clean.startsWith("0X");
            boolean hexMarker = !prefixedHex && (last == 'h' || last == 'H')
                    && clean.length() > 1 && isHexBody(clean.substring(0, clean.length() - 1));
            if (!hexMarker && Character.isLetter(last) && !prefixedHex) {
                int candidate = typeFromSuffix(last);
                if (candidate < 0) {
                    return new Parsed(null, "UNKNOWN DATA TYPE SUFFIX " + last, selectedType);
                }
                if (resolvedType >= 0 && resolvedType != candidate) {
                    return new Parsed(null, "MIXED DATA TYPES IN ONE GROUP ARE NOT SUPPORTED",
                            selectedType);
                }
                resolvedType = candidate;
                clean = clean.substring(0, clean.length() - 1).trim();
                if (clean.length() == 0) {
                    return new Parsed(null, "A GROUP VALUE HAS NO NUMBER", selectedType);
                }
            }
            Double number = parseNumber(clean);
            if (number == null) {
                return new Parsed(null, "GROUP VALUE " + clean + " IS NOT A NUMBER", selectedType);
            }
            labels.add(clean);
            numbers.add(number);
        }
        if (labels.size() < 2) {
            return new Parsed(null, "A GROUP NEEDS AT LEAST TWO VALUES", selectedType);
        }
        int type = resolvedType >= 0 ? resolvedType : selectedType;
        if (type == TYPE_AUTO) type = TYPE_DWORD;
        if (type == TYPE_XOR) {
            return new Parsed(null, "A XOR GROUP IS NOT SUPPORTED", selectedType);
        }
        int width = widthOf(type);
        List<byte[]> needles = new ArrayList<byte[]>();
        for (int index = 0; index < numbers.size(); index++) {
            needles.add(bytesOf(numbers.get(index), type));
        }
        return new Parsed(new Request(needles, numbers, labels, width, groupSize, ordered, type),
                null, type);
    }

    /**
     * Finds the members of a group inside the window that was read.
     *
     * <p>The search follows the engine: the first value sits at the address of
     * the hit and every other value is looked for behind it. An ordered group
     * keeps the order of the search, an unordered group takes the first value
     * that fits behind the head.</p>
     *
     * @return the group, or null when the window does not hold the values
     */
    public static Group capture(long address, byte[] window, Request request) {
        if (window == null || request == null || request.count() < 2) return null;
        int[] offsets = new int[request.count()];
        int head = request.needles.get(0).length;
        if (window.length < head) return null;
        // The head of the group is the value AT the address of the hit.
        for (int index = 0; index < head; index++) {
            if (window[index] != request.needles.get(0)[index]) return null;
        }
        offsets[0] = 0;
        int searchStart = head;
        for (int index = 1; index < request.count(); index++) {
            byte[] needle = request.needles.get(index);
            int found = indexOf(window, needle, searchStart);
            if (found < 0) return null;
            // The group is at most "groupSize" bytes wide behind the head.
            if (found - head >= request.groupSize) return null;
            offsets[index] = found;
            searchStart = request.ordered ? found + needle.length : head;
        }
        byte[][] base = new byte[request.count()][];
        for (int index = 0; index < request.count(); index++) {
            byte[] needle = request.needles.get(index);
            int offset = offsets[index];
            if (offset + needle.length > window.length) return null;
            byte[] copy = new byte[needle.length];
            System.arraycopy(window, offset, copy, 0, needle.length);
            base[index] = copy;
        }
        return new Group(address, offsets, base);
    }

    /**
     * True when the group survives the filter.
     *
     * @param group the group with its baseline
     * @param window the memory of the group, read again
     * @param mode the filter (CHANGED, UNCHANGED, ...)
     * @param value the value of the filter (= VALUE, +N, -N)
     * @param min the lower bound of the range
     * @param max the upper bound of the range
     */
    public static boolean survives(Group group, byte[] window, Request request,
                                   int mode, double value, double min, double max) {
        if (group == null || window == null || request == null) return false;
        boolean changed = false;
        boolean up = false;
        boolean down = false;
        boolean deltaUp = false;
        boolean deltaDown = false;
        final double delta = Math.abs(value);
        for (int index = 0; index < group.count(); index++) {
            int offset = group.offsets[index];
            byte[] base = group.base[index];
            if (offset < 0 || offset + base.length > window.length) return false;
            double now = decode(window, offset, base.length, request.type);
            double before = decode(base, 0, base.length, request.type);
            if (now != before) changed = true;
            if (now > before) up = true;
            if (now < before) down = true;
            if (now - before == delta) deltaUp = true;
            if (before - now == delta) deltaDown = true;
        }
        switch (mode) {
            case CHANGED: return changed;
            case UNCHANGED: return !changed;
            case INCREASED: return up;
            case DECREASED: return down;
            case EXACT: return headValue(group, window, request) == value;
            case NOT_EQUAL: return headValue(group, window, request) != value;
            case DELTA_UP: return deltaUp;
            case DELTA_DOWN: return deltaDown;
            case RANGE: {
                double head = headValue(group, window, request);
                return head >= min && head <= max;
            }
            case DELTA_RANGE: {
                for (int index = 0; index < group.count(); index++) {
                    int offset = group.offsets[index];
                    byte[] base = group.base[index];
                    if (offset < 0 || offset + base.length > window.length) return false;
                    double now = decode(window, offset, base.length, request.type);
                    double before = decode(base, 0, base.length, request.type);
                    double change = now - before;
                    if (change >= min && change <= max) return true;
                }
                return false;
            }
            default: return false;
        }
    }

    /**
     * The values of the group as they are right now.
     *
     * <p>The row of the result shows them the way the engine shows them:
     * "195;6543".</p>
     */
    public static String values(Group group, byte[] window, Request request) {
        if (group == null || window == null || request == null) return "";
        StringBuilder out = new StringBuilder();
        for (int index = 0; index < group.count(); index++) {
            if (index > 0) out.append(';');
            int offset = group.offsets[index];
            int width = request.needles.get(index).length;
            if (offset < 0 || offset + width > window.length) {
                out.append('?');
                continue;
            }
            out.append(GgMemValues.format(window, offset, request.typeName()));
        }
        return out.toString();
    }

    /**
     * A new group whose baseline is the memory of the moment.
     *
     * <p>The next refine compares against the values of this moment, the same
     * way the engine moves its baseline after a refine.</p>
     */
    public static Group rebase(Group group, byte[] window, Request request) {
        if (group == null || window == null || request == null) return group;
        byte[][] base = new byte[group.count()][];
        for (int index = 0; index < group.count(); index++) {
            int offset = group.offsets[index];
            int width = request.needles.get(index).length;
            if (offset < 0 || offset + width > window.length) return group;
            byte[] copy = new byte[width];
            System.arraycopy(window, offset, copy, 0, width);
            base[index] = copy;
        }
        return new Group(group.address, group.offsets, base);
    }

    /** The filter of a refine mode of the scanner. */
    public static int modeOf(String refineMode, String valueText) {
        if (refineMode == null) return CHANGED;
        if ("changed".equals(refineMode)) return CHANGED;
        if ("unchanged".equals(refineMode)) return UNCHANGED;
        if ("increased".equals(refineMode)) return INCREASED;
        if ("decreased".equals(refineMode)) return DECREASED;
        if ("exact".equals(refineMode)) return EXACT;
        if ("notEqual".equals(refineMode)) return NOT_EQUAL;
        if ("delta".equals(refineMode)) {
            double value = parseNumber(valueText) == null ? 0.0 : parseNumber(valueText);
            return value < 0.0 ? DELTA_DOWN : DELTA_UP;
        }
        if ("valueRange".equals(refineMode)) return RANGE;
        if ("rangeDelta".equals(refineMode)) return DELTA_RANGE;
        return CHANGED;
    }

    /** The number of a value, or null when the text is not a number. */
    public static Double parseNumber(String text) {
        if (text == null) return null;
        String body = text.trim();
        if (body.length() == 0) return null;
        boolean negative = false;
        if (body.charAt(0) == '-') {
            negative = true;
            body = body.substring(1);
        } else if (body.charAt(0) == '+') {
            body = body.substring(1);
        }
        if (body.length() == 0) return null;
        boolean hex = false;
        if (body.length() > 2 && body.charAt(0) == '0'
                && (body.charAt(1) == 'x' || body.charAt(1) == 'X')) {
            hex = true;
            body = body.substring(2);
        } else if (body.length() > 1
                && (body.charAt(body.length() - 1) == 'h' || body.charAt(body.length() - 1) == 'H')
                && isHexBody(body.substring(0, body.length() - 1))) {
            hex = true;
            body = body.substring(0, body.length() - 1);
        }
        if (body.length() == 0) return null;
        if (hex) {
            try {
                java.math.BigInteger magnitude = new java.math.BigInteger(body, 16);
                if (negative) magnitude = magnitude.negate();
                return Double.valueOf(magnitude.doubleValue());
            } catch (Throwable ignored) {
                return null;
            }
        }
        try {
            long value = Long.parseLong(body);
            return Double.valueOf(negative ? -value : value);
        } catch (Throwable ignored) {
        }
        try {
            return Double.valueOf(Double.parseDouble((negative ? "-" : "") + body));
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** The name of a data type. */
    public static String typeName(int type) {
        switch (type) {
            case TYPE_BYTE: return "byte";
            case TYPE_WORD: return "word";
            case TYPE_QWORD: return "qword";
            case TYPE_FLOAT: return "float";
            case TYPE_DOUBLE: return "double";
            case TYPE_XOR: return "xor";
            default: return "dword";
        }
    }

    /** The width of one value in bytes. */
    public static int widthOf(int type) {
        switch (type) {
            case TYPE_BYTE: return 1;
            case TYPE_WORD: return 2;
            case TYPE_QWORD: return 8;
            case TYPE_FLOAT: return 4;
            case TYPE_DOUBLE: return 8;
            default: return 4;
        }
    }

    /** The data type of a GameGuardian suffix (B, W, D, Q, F, E). */
    private static int typeFromSuffix(char suffix) {
        switch (Character.toUpperCase(suffix)) {
            case 'B': return TYPE_BYTE;
            case 'W': return TYPE_WORD;
            case 'D': return TYPE_DWORD;
            case 'Q': return TYPE_QWORD;
            case 'F': return TYPE_FLOAT;
            case 'E': return TYPE_DOUBLE;
            default: return -1;
        }
    }

    /** The bytes of one value, the way the engine writes them. */
    private static byte[] bytesOf(double number, int type) {
        int width = widthOf(type);
        byte[] out = new byte[width];
        if (type == TYPE_FLOAT) {
            int bits = Float.floatToIntBits((float) number);
            for (int index = 0; index < 4; index++) out[index] = (byte) ((bits >>> (8 * index)) & 0xff);
            return out;
        }
        if (type == TYPE_DOUBLE) {
            long bits = Double.doubleToLongBits(number);
            for (int index = 0; index < 8; index++) out[index] = (byte) ((bits >>> (8 * index)) & 0xff);
            return out;
        }
        long value = (long) number;
        for (int index = 0; index < width; index++) out[index] = (byte) ((value >>> (8 * index)) & 0xff);
        return out;
    }

    /** The number of a slot of the memory. */
    private static double decode(byte[] data, int offset, int width, int type) {
        if (data == null || offset < 0 || offset + width > data.length) return 0.0;
        if (type == TYPE_FLOAT) {
            int bits = 0;
            for (int index = 3; index >= 0; index--) bits = (bits << 8) | (data[offset + index] & 0xff);
            return Float.intBitsToFloat(bits);
        }
        if (type == TYPE_DOUBLE) {
            long bits = 0;
            for (int index = 7; index >= 0; index--) bits = (bits << 8) | (data[offset + index] & 0xff);
            return Double.longBitsToDouble(bits);
        }
        long value = 0;
        for (int index = width - 1; index >= 0; index--) value = (value << 8) | (data[offset + index] & 0xff);
        if (width < 8) {
            long signBit = 1L << (width * 8 - 1);
            if ((value & signBit) != 0) value -= (1L << (width * 8));
        }
        return value;
    }

    /** The number of the first value of the group. */
    private static double headValue(Group group, byte[] window, Request request) {
        if (group.count() == 0) return 0.0;
        int offset = group.offsets[0];
        int width = request.needles.get(0).length;
        if (offset < 0 || offset + width > window.length) return 0.0;
        return decode(window, offset, width, request.type);
    }

    /** The first place where the needle sits behind the start. */
    private static int indexOf(byte[] window, byte[] needle, int start) {
        if (window == null || needle == null || needle.length == 0) return -1;
        int from = Math.max(0, start);
        for (int index = from; index + needle.length <= window.length; index++) {
            boolean match = true;
            for (int position = 0; position < needle.length; position++) {
                if (window[index + position] != needle[position]) {
                    match = false;
                    break;
                }
            }
            if (match) return index;
        }
        return -1;
    }

    /** True when the character is a hex digit. */
    private static boolean isHexDigit(char character) {
        return (character >= '0' && character <= '9')
                || (character >= 'a' && character <= 'f')
                || (character >= 'A' && character <= 'F');
    }

    /** True when every character of the text is a hex digit. */
    private static boolean isHexBody(String text) {
        if (text == null || text.length() == 0) return false;
        for (int index = 0; index < text.length(); index++) {
            if (!isHexDigit(text.charAt(index))) return false;
        }
        return true;
    }

    /** The name of the filter, for the status line. */
    public static String filterName(int mode) {
        switch (mode) {
            case CHANGED: return "CHANGED";
            case UNCHANGED: return "SAME";
            case INCREASED: return "UP";
            case DECREASED: return "DOWN";
            case EXACT: return "= VALUE";
            case NOT_EQUAL: return "!= VALUE";
            case DELTA_UP: return "+N";
            case DELTA_DOWN: return "-N";
            case RANGE: return "RANGE";
            case DELTA_RANGE: return "CHANGE RANGE";
            default: return "CHANGED";
        }
    }

    /** The filter name in lower case, for the log. */
    public static String filterNameLower(int mode) {
        return filterName(mode).toLowerCase(Locale.US);
    }
}
