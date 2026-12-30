import com.yinetsu.studio.ui.GgToolsPolicy;

/**
 * Host regression tests for the TOOLS tab input and range policy.
 */
public final class GgToolsTest {
    private static int checks = 0;
    private static int failed = 0;

    public static void main(String[] args) {
        checkAddress("0x7F1000", 0x7F1000L);
        checkAddress("7f2000", 0x7F2000L);
        checkAddress("0XABCDEF", 0xABCDEFL);
        checkBadAddress("");
        checkBadAddress("0x");
        checkBadAddress("-1000");
        checkBadAddress("+1000");
        checkBadAddress("0xGG");
        checkBadAddress("0");

        check("range: forward", rangeOk(0x1000L, 0x2000L));
        check("range: zero start", !rangeOk(0L, 0x2000L));
        check("range: backwards", !rangeOk(0x2000L, 0x1000L));
        check("range: equal", !rangeOk(0x1000L, 0x1000L));
        check("range: transfer limit", transferOk(1L, 1L + GgToolsPolicy.MAX_TRANSFER_BYTES));
        check("range: over transfer limit", !transferOk(
                1L, 2L + GgToolsPolicy.MAX_TRANSFER_BYTES));

        check("byte: 00", GgToolsPolicy.parseByte("00") == 0);
        check("byte: ff", GgToolsPolicy.parseByte("ff") == 255);
        check("byte: uppercase", GgToolsPolicy.parseByte("A5") == 0xA5);
        checkBadByte("");
        checkBadByte("100");
        checkBadByte("GG");

        check("seconds: integer", GgToolsPolicy.parsePositiveSeconds("30") == 30.0d);
        check("seconds: fraction", GgToolsPolicy.parsePositiveSeconds("30.5") == 30.5d);
        checkBadSeconds("0");
        checkBadSeconds("-1");
        checkBadSeconds("NaN");
        checkBadSeconds("Infinity");
        checkBadSeconds("");
        checkBadSeconds("999999999999");

        check("copy: decimal", GgToolsPolicy.parseCopyLength("4096") == 4096);
        check("copy: hex", GgToolsPolicy.parseCopyLength("0x1000") == 4096);
        checkBadCopyLength("0");
        checkBadCopyLength("-1");
        checkBadCopyLength("abc");
        checkBadCopyLength("16777217");

        check("speed: 1x progress", GgToolsPolicy.progressFor(1.0d) > 0);
        check("speed: slider rounds to 1x", GgToolsPolicy.multFor(
                GgToolsPolicy.progressFor(1.0d)) == 1.0d);
        check("speed: slider rounds to 0.10x", GgToolsPolicy.multFor(
                GgToolsPolicy.progressFor(0.1d)) == 0.1d);
        check("speed: slider clamps low", GgToolsPolicy.multFor(-20) == 0.05d);
        check("speed: slider clamps high", GgToolsPolicy.multFor(2000) == 10.0d);
        final double[] presets = {0.1d, 0.25d, 0.5d, 1.0d, 2.0d, 4.0d, 8.0d};
        check("speed: nearest preset", GgToolsPolicy.nearestPreset(3.9d, presets) == 5);
        check("speed: exact preset", GgToolsPolicy.nearestPreset(4.0d, presets) == 5);

        System.out.println(failed == 0
                ? "TOOLS OK " + checks + "/" + checks
                : "TOOLS FAILED " + failed + "/" + checks);
        if (failed > 0) System.exit(1);
    }

    private static void checkAddress(String text, long expected) {
        try {
            check("address " + text, GgToolsPolicy.parseAddress(text) == expected);
        } catch (Throwable failure) {
            check("address " + text, false);
        }
    }

    private static void checkBadAddress(String text) {
        try {
            GgToolsPolicy.parseAddress(text);
            check("bad address " + text, false);
        } catch (Throwable expected) {
            check("bad address " + text, true);
        }
    }

    private static boolean rangeOk(long from, long to) {
        try {
            GgToolsPolicy.requireRange(from, to);
            return true;
        } catch (Throwable expected) {
            return false;
        }
    }

    private static boolean transferOk(long from, long to) {
        try {
            GgToolsPolicy.requireTransferRange(from, to);
            return true;
        } catch (Throwable expected) {
            return false;
        }
    }

    private static void checkBadByte(String text) {
        try {
            GgToolsPolicy.parseByte(text);
            check("bad byte " + text, false);
        } catch (Throwable expected) {
            check("bad byte " + text, true);
        }
    }

    private static void checkBadSeconds(String text) {
        try {
            GgToolsPolicy.parsePositiveSeconds(text);
            check("bad seconds " + text, false);
        } catch (Throwable expected) {
            check("bad seconds " + text, true);
        }
    }

    private static void checkBadCopyLength(String text) {
        try {
            GgToolsPolicy.parseCopyLength(text);
            check("bad copy length " + text, false);
        } catch (Throwable expected) {
            check("bad copy length " + text, true);
        }
    }

    private static void check(String label, boolean condition) {
        ++checks;
        if (!condition) {
            ++failed;
            System.out.println("FAIL: " + label);
        }
    }
}
