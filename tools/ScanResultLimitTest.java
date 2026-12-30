import com.yinetsu.studio.ui.ScanResultLimit;

/** Host checks for the Advanced Search result-limit policy. */
public final class ScanResultLimitTest {
    private static int checks;

    public static void main(String[] args) {
        expect(ScanResultLimit.DEFAULT_RESULTS,
                ScanResultLimit.resolve(ScanResultLimit.MODE_DEFAULT, "ignored"));
        expect(1L, ScanResultLimit.resolve(ScanResultLimit.MODE_CUSTOM, "1"));
        expect(50000L, ScanResultLimit.resolve(ScanResultLimit.MODE_CUSTOM, " 50000 "));
        expect(550000L, ScanResultLimit.resolve(ScanResultLimit.MODE_CUSTOM, "550000"));
        expect(99999999L, ScanResultLimit.resolve(ScanResultLimit.MODE_CUSTOM, "99999999"));
        expect(ScanResultLimit.UNLIMITED_RESULTS,
                ScanResultLimit.resolve(ScanResultLimit.MODE_UNLIMITED, "ignored"));
        expect(ScanResultLimit.DEFAULT_RESULTS,
                ScanResultLimit.resolve(99, "also ignored"));

        invalid(null);
        invalid("");
        invalid("0");
        invalid("-1");
        invalid("50k");
        invalid("1.5");
        invalid("12,000");
        invalid("999999999999999999999999");
        invalid("2147483648");

        System.out.println("SCAN RESULT LIMIT JAVA OK " + checks + "/" + checks);
    }

    private static void expect(long wanted, long actual) {
        if (wanted != actual) {
            throw new AssertionError("wanted " + wanted + ", got " + actual);
        }
        checks++;
    }

    private static void invalid(String value) {
        try {
            ScanResultLimit.parseCustom(value);
            throw new AssertionError("accepted invalid custom limit: " + value);
        } catch (IllegalArgumentException expected) {
            if (expected.getMessage() == null || expected.getMessage().length() == 0) {
                throw new AssertionError("empty validation error");
            }
            checks++;
        }
    }
}
