import com.yinetsu.studio.ui.GgMemValues;

import java.util.Locale;

/**
 * Host test for the typed value decoder of the SAVED LISTS tab.
 *
 * The panel reads the live value of a member out of a raw block, and the
 * engine prints the captured value with the C library. Both have to print the
 * same number, otherwise the user sees the value change every time the panel
 * refreshes it.
 *
 * Build and run it with tools/run_gmv_test.sh (the binaries have to live in
 * /tmp, the sdcard mount cannot execute them).
 */
public final class GmvTest {
    private static int checks = 0;
    private static int fails = 0;

    public static void main(String[] args) {
        // dword little endian, signed
        byte[] data = new byte[]{
                (byte) 0x78, (byte) 0x56, (byte) 0x34, (byte) 0x12,
                (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF,
                (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x00,
                (byte) 0xEF, (byte) 0xCD, (byte) 0xAB, (byte) 0x89};

        eq("dword 0x12345678", GgMemValues.format(data, 0, "dword"), "305419896");
        eq("dword signed -1", GgMemValues.format(data, 4, "dword"), "-1");
        eq("qword", GgMemValues.format(data, 8, "qword"), "-8526495043115024384");
        eq("byte", GgMemValues.format(data, 0, "byte"), "120");
        eq("word", GgMemValues.format(data, 0, "word"), "22136");
        eqL("signed width4", GgMemValues.signed(data, 4, 4), -1L);
        eqL("signed width8", GgMemValues.signed(data, 8, 8), -8526495043115024384L);
        eqL("short read is zero", GgMemValues.raw(new byte[]{1}, 0, 8), 1L);

        // float 1.5f = 0x3FC00000 little endian
        eq("float 1.5", GgMemValues.format(new byte[]{0x00, 0x00, (byte) 0xC0, 0x3F}, 0, "float"), "1.5");
        eq("float 1", GgMemValues.format(new byte[]{0x00, 0x00, (byte) 0x80, 0x3F}, 0, "float"), "1");
        eq("float -0", GgMemValues.format(new byte[]{0x00, 0x00, 0x00, (byte) 0x80}, 0, "float"), "-0");

        // width map
        eqL("width byte", GgMemValues.width("byte"), 1);
        eqL("width word", GgMemValues.width("word"), 2);
        eqL("width dword", GgMemValues.width("dword"), 4);
        eqL("width qword", GgMemValues.width("qword"), 8);
        eqL("width float", GgMemValues.width("float"), 4);
        eqL("width default", GgMemValues.width(null), 4);

        // out of range slot
        eq("out of range", GgMemValues.format(new byte[]{1}, 0, "dword"), "");

        // the C library prints the same numbers as the engine
        eq("g 1.5", GgMemValues.formatG(1.5d, 9), "1.5");
        eq("g 1", GgMemValues.formatG(1.0d, 9), "1");
        eq("g 0", GgMemValues.formatG(0.0d, 9), "0");
        eq("g -0", GgMemValues.formatG(-0.0d, 9), "-0");
        eq("g 0.1f", GgMemValues.formatG((double) 0.1f, 9), "0.100000001");
        eq("g big", GgMemValues.formatG(1.0e10d, 9), "1e+10");
        eq("g small", GgMemValues.formatG(1.0e-5d, 9), "1e-05");
        eq("g small float", GgMemValues.formatG((double) 1.0e-5f, 9), "9.99999975e-06");
        eq("g int", GgMemValues.formatG(42.0d, 9), "42");
        eq("g hundred", GgMemValues.formatG(100.0d, 9), "100");
        eq("g tie to even", GgMemValues.formatG(-1514117.625d, 9), "-1514117.62");

        System.out.println((fails == 0 ? "GMV OK" : "GMV FAILED") + "  " + (checks - fails) + "/" + checks);
        if (fails > 0) System.exit(1);
    }

    private static void eq(String what, String got, String want) {
        checks++;
        if (!want.equals(got)) {
            fails++;
            System.out.println("FAIL " + what + " got=" + got + " want=" + want);
        }
    }

    private static void eqL(String what, long got, long want) {
        checks++;
        if (got != want) {
            fails++;
            System.out.println("FAIL " + what + " got=" + got + " want=" + want);
        }
    }
}
