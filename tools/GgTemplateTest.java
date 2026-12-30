import com.yinetsu.studio.ui.GgTemplate;

/**
 * Host tests for the struct template of the SAVED LISTS tab (5.7.0).
 *
 * The pattern is what the engine looks for in the memory, so the format is
 * checked here: the mask has to hide the value slots, the fixed bytes have
 * to be counted and the base of a copy has to land on the right address.
 */
public final class GgTemplateTest {

    private static int checks = 0;
    private static int failed = 0;

    public static void main(String[] args) {
        // 1. The pattern of a window with nothing masked.
        final byte[] block = {0x01, 0x02, 0x03, 0x04};
        check("pattern: the bytes are hex",
                "01 02 03 04".equals(GgTemplate.pattern(block, null)));
        check("pattern: the fixed bytes are counted", GgTemplate.fixedBytes("01 02 03 04") == 4);
        check("pattern: a wild byte is not counted",
                GgTemplate.fixedBytes("01 ?? 03") == 2);

        // 2. The mask hides the value slots.
        final byte[] window = {0x10, 0x11, 0x12, 0x13, 0x14, 0x15, 0x16, 0x17};
        final long[] offsets = {2, 5};
        final int[] widths = {2, 1};
        final boolean[] masked = GgTemplate.mask(window, offsets, widths);
        check("mask: the first slot", masked[2] && masked[3]);
        check("mask: the second slot", masked[5]);
        check("mask: the byte before is free", !masked[1]);
        check("mask: the byte after is free", !masked[4]);
        check("mask: the last byte is free", !masked[7]);
        check("mask: the size", masked.length == window.length);
        check("pattern: the wild bytes are masked",
                "10 11 ?? ?? 14 ?? 16 17".equals(GgTemplate.pattern(window, masked)));
        check("pattern: the fixed bytes of the window",
                GgTemplate.fixedBytes(GgTemplate.pattern(window, masked)) == 5);

        // 3. A mask that runs over the end of the window is refused.
        final boolean[] over = GgTemplate.mask(window, new long[]{7}, new int[]{4});
        check("mask: the over long slot stops at the end", over.length == window.length);

        // 4. The base of a copy.
        // The window started at 0x1000, the base of the struct is 0x1008:
        // a hit at 0x2000 is a copy whose base is 0x2008.
        check("base: the copy is shifted by the window", GgTemplate.baseAt(0x2000L, 0x1000L, 0x1008L)
                == 0x2008L);
        check("base: a window that starts at the base",
                GgTemplate.baseAt(0x2000L, 0x1000L, 0x1000L) == 0x2000L);

        // 5. The address of a search that the user typed.
        check("address: hex with the prefix", GgTemplate.parseAddress("0x7F1234") == 0x7F1234L);
        check("address: hex with letters", GgTemplate.parseAddress("7F1234") == 0x7F1234L);
        check("address: decimal", GgTemplate.parseAddress("123456") == 123456L);
        check("address: decimal with digits only", GgTemplate.parseAddress("100") == 100L);
        check("address: the empty text", GgTemplate.parseAddress("") == 0L);
        check("address: the null text", GgTemplate.parseAddress(null) == 0L);
        check("address: the garbage", GgTemplate.parseAddress("zzz") == 0L);

        System.out.println();
        System.out.println(failed == 0
                ? "TEMPLATE OK " + checks + "/" + checks
                : "TEMPLATE FAILED " + failed + " of " + checks);
        if (failed != 0) System.exit(1);
    }

    /** One check. */
    private static void check(String name, boolean ok) {
        checks++;
        if (!ok) {
            failed++;
            System.out.println("FAIL  " + name);
        } else {
            System.out.println("ok    " + name);
        }
    }
}
