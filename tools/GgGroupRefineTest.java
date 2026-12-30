import com.yinetsu.studio.ui.GgGroupRefine;

/**
 * Host regression test for the GROUP search of the MEMORY tab.
 *
 * <p>A group search had no refine at all: the filter buttons stayed disabled
 * and the panel said "NO BASELINE". The group keeps a baseline of its own now,
 * so every filter of GameGuardian works on it. The test builds the memory of a
 * group and checks every filter.</p>
 */
public final class GgGroupRefineTest {

    private static int checks = 0;
    private static int failures = 0;

    public static void main(String[] args) {
        // ---- the parse of the group ------------------------------------
        GgGroupRefine.Parsed plain = GgGroupRefine.parse("195;6543",
                GgGroupRefine.TYPE_DWORD, GgGroupRefine.DEFAULT_GROUP_SIZE);
        check("two values are a group", plain.ok());
        check("the group has two members", plain.request.count() == 2);
        check("the group is not ordered", !plain.request.ordered);
        check("the group size is the default", plain.request.groupSize == 512);
        check("the type is dword", plain.request.type == GgGroupRefine.TYPE_DWORD);

        GgGroupRefine.Parsed ordered = GgGroupRefine.parse("195;6543::300",
                GgGroupRefine.TYPE_DWORD, GgGroupRefine.DEFAULT_GROUP_SIZE);
        check(":: makes the group ordered", ordered.ok() && ordered.request.ordered);
        check("::300 sets the group size", ordered.request.groupSize == 300);

        GgGroupRefine.Parsed sized = GgGroupRefine.parse("195;6543:300",
                GgGroupRefine.TYPE_DWORD, GgGroupRefine.DEFAULT_GROUP_SIZE);
        check(":300 sets the group size", sized.ok() && sized.request.groupSize == 300);
        check(":300 does not make the group ordered", !sized.request.ordered);

        GgGroupRefine.Parsed typed = GgGroupRefine.parse("195D;6543D",
                GgGroupRefine.TYPE_WORD, GgGroupRefine.DEFAULT_GROUP_SIZE);
        check("the suffix decides the type", typed.ok() && typed.request.type == GgGroupRefine.TYPE_DWORD);
        check("the width follows the type", typed.request.width == 4);

        GgGroupRefine.Parsed mixed = GgGroupRefine.parse("195W;6543D",
                GgGroupRefine.TYPE_DWORD, GgGroupRefine.DEFAULT_GROUP_SIZE);
        check("mixed types are refused", !mixed.ok() && mixed.error.contains("MIXED"));

        GgGroupRefine.Parsed wildcard = GgGroupRefine.parse("195;0~~0",
                GgGroupRefine.TYPE_DWORD, GgGroupRefine.DEFAULT_GROUP_SIZE);
        check("a range inside a group is refused", !wildcard.ok());

        GgGroupRefine.Parsed single = GgGroupRefine.parse("195",
                GgGroupRefine.TYPE_DWORD, GgGroupRefine.DEFAULT_GROUP_SIZE);
        check("one value is not a group", !single.ok());

        GgGroupRefine.Parsed negative = GgGroupRefine.parse("-5;10",
                GgGroupRefine.TYPE_DWORD, GgGroupRefine.DEFAULT_GROUP_SIZE);
        check("a negative value is a group", negative.ok());
        check("the negative value keeps its sign",
                negative.request.numbers.get(0).doubleValue() == -5.0);

        GgGroupRefine.Parsed hex = GgGroupRefine.parse("BAADh;1",
                GgGroupRefine.TYPE_DWORD, GgGroupRefine.DEFAULT_GROUP_SIZE);
        check("a hex value is a group", hex.ok());
        check("the hex value is read",
                hex.request.numbers.get(0).doubleValue() == 0xBAAD);

        // ---- the capture of a group ------------------------------------
        byte[] window = new byte[64];
        putInt(window, 0, 195);
        putInt(window, 8, 6543);
        GgGroupRefine.Request request = plain.request;
        GgGroupRefine.Group group = GgGroupRefine.capture(0x1000L, window, request);
        check("the group is found", group != null);
        check("the head is at the address", group.offsets[0] == 0);
        check("the second member is behind the head", group.offsets[1] == 8);

        byte[] wrong = new byte[64];
        putInt(wrong, 0, 196);
        putInt(wrong, 8, 6543);
        check("a window without the head is not a group",
                GgGroupRefine.capture(0x1000L, wrong, request) == null);

        // ---- the filters -----------------------------------------------
        check("nothing changed keeps the group", GgGroupRefine.survives(group, window, request,
                GgGroupRefine.UNCHANGED, 0, 0, 0));
        check("nothing changed is not a change", !GgGroupRefine.survives(group, window, request,
                GgGroupRefine.CHANGED, 0, 0, 0));

        byte[] moved = window.clone();
        putInt(moved, 8, 7000);
        check("a moved member is a change", GgGroupRefine.survives(group, moved, request,
                GgGroupRefine.CHANGED, 0, 0, 0));
        check("a moved member is not the same", !GgGroupRefine.survives(group, moved, request,
                GgGroupRefine.UNCHANGED, 0, 0, 0));
        check("a moved member is up", GgGroupRefine.survives(group, moved, request,
                GgGroupRefine.INCREASED, 0, 0, 0));
        check("a moved member is not down", !GgGroupRefine.survives(group, moved, request,
                GgGroupRefine.DECREASED, 0, 0, 0));

        byte[] lower = window.clone();
        putInt(lower, 8, 100);
        check("a lower member is down", GgGroupRefine.survives(group, lower, request,
                GgGroupRefine.DECREASED, 0, 0, 0));

        check("the head is the value", GgGroupRefine.survives(group, window, request,
                GgGroupRefine.EXACT, 195, 0, 0));
        check("the head is not another value", GgGroupRefine.survives(group, window, request,
                GgGroupRefine.NOT_EQUAL, 7000, 0, 0));
        check("the head is not the value", !GgGroupRefine.survives(group, window, request,
                GgGroupRefine.EXACT, 7000, 0, 0));

        check("a delta of one keeps the group", GgGroupRefine.survives(group, moved, request,
                GgGroupRefine.DELTA_UP, 457, 0, 0));
        check("the wrong delta drops the group", !GgGroupRefine.survives(group, moved, request,
                GgGroupRefine.DELTA_UP, 1, 0, 0));
        check("a negative delta keeps the group", GgGroupRefine.survives(group, lower, request,
                GgGroupRefine.DELTA_DOWN, 6443, 0, 0));

        check("the head is in the range", GgGroupRefine.survives(group, window, request,
                GgGroupRefine.RANGE, 0, 100, 300));
        check("the head is out of the range", !GgGroupRefine.survives(group, window, request,
                GgGroupRefine.RANGE, 0, 300, 400));

        check("change range keeps a member with +457 delta",
                GgGroupRefine.survives(group, moved, request,
                        GgGroupRefine.DELTA_RANGE, 0, 450, 460));
        check("change range drops a member outside the delta window",
                !GgGroupRefine.survives(group, moved, request,
                        GgGroupRefine.DELTA_RANGE, 0, 500, 600));
        check("change range mode is mapped",
                GgGroupRefine.modeOf("rangeDelta", "-10~10") == GgGroupRefine.DELTA_RANGE);

        // ---- the row of the result --------------------------------------
        String shown = GgGroupRefine.values(group, moved, request);
        check("the row shows the values of the group", "195;7000".equals(shown));

        // ---- the baseline moves with the refine ------------------------
        GgGroupRefine.Group rebased = GgGroupRefine.rebase(group, moved, request);
        check("the new baseline is the memory of the moment",
                !GgGroupRefine.survives(rebased, moved, request, GgGroupRefine.CHANGED, 0, 0, 0));
        check("the new baseline still sees the old memory",
                GgGroupRefine.survives(rebased, window, request, GgGroupRefine.CHANGED, 0, 0, 0));

        // ---- a float group ----------------------------------------------
        GgGroupRefine.Parsed floats = GgGroupRefine.parse("1.5;2.5",
                GgGroupRefine.TYPE_FLOAT, GgGroupRefine.DEFAULT_GROUP_SIZE);
        check("a float group is a group", floats.ok());
        byte[] floatWindow = new byte[32];
        putFloat(floatWindow, 0, 1.5f);
        putFloat(floatWindow, 8, 2.5f);
        GgGroupRefine.Group floatGroup = GgGroupRefine.capture(0x2000L, floatWindow, floats.request);
        check("the float group is found", floatGroup != null);
        check("the float row shows the values",
                "1.5;2.5".equals(GgGroupRefine.values(floatGroup, floatWindow, floats.request)));
        byte[] floatMoved = floatWindow.clone();
        putFloat(floatMoved, 8, 9.5f);
        check("a float member that moved is a change",
                GgGroupRefine.survives(floatGroup, floatMoved, floats.request,
                        GgGroupRefine.CHANGED, 0, 0, 0));

        System.out.println((failures == 0 ? "OK" : "FAILED") + " group refine: "
                + (checks - failures) + "/" + checks + " checks");
        if (failures > 0) System.exit(1);
    }

    private static void putInt(byte[] data, int offset, int value) {
        data[offset] = (byte) (value & 0xff);
        data[offset + 1] = (byte) ((value >> 8) & 0xff);
        data[offset + 2] = (byte) ((value >> 16) & 0xff);
        data[offset + 3] = (byte) ((value >> 24) & 0xff);
    }

    private static void putFloat(byte[] data, int offset, float value) {
        int bits = Float.floatToIntBits(value);
        for (int index = 0; index < 4; index++) {
            data[offset + index] = (byte) ((bits >>> (8 * index)) & 0xff);
        }
    }

    private static void check(String what, boolean ok) {
        checks++;
        if (!ok) {
            failures++;
            System.out.println("FAIL: " + what);
        } else {
            System.out.println("ok: " + what);
        }
    }
}
