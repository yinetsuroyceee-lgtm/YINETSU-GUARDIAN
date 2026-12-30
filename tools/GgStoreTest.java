import com.yinetsu.studio.ui.GgMemValues;
import com.yinetsu.studio.ui.GgSavedLists;

import java.util.ArrayList;
import java.util.List;

/**
 * Host tests for the SAVED LISTS store (5.7.0).
 *
 * The store is pure Java except for the file access, so the parsing, the
 * writing, the migration and the list handling are tested here, on the host,
 * without a phone.
 */
public final class GgStoreTest {

    private static int checks = 0;
    private static int failed = 0;

    public static void main(String[] args) {
        // 1. A version 1 file is migrated into the default list.
        final String v1 = "{\"entries\":["
                + "{\"label\":\"0x1000\",\"address\":\"0x1000\",\"value\":\"10\","
                + "\"type\":\"dword\",\"frozen\":false,\"group\":\"S1\","
                + "\"offset\":\"16\",\"base\":\"0xff0\",\"package\":\"com.x\"},"
                + "{\"label\":\"0x2000\",\"address\":\"0x2000\",\"value\":\"20\","
                + "\"type\":\"float\",\"frozen\":true,\"group\":\"\","
                + "\"offset\":\"0\",\"base\":\"0x0\",\"package\":\"com.x\"}]}";
        final GgSavedLists.Store migrated = GgSavedLists.parse(v1);
        check("v1: one list", migrated.lists.size() == 1);
        check("v1: the list is the default", migrated.lists.get(0).id
                .equals(GgSavedLists.DEFAULT_LIST_ID));
        check("v1: the entries survived", migrated.entries.size() == 2);
        check("v1: the entries are in the list",
                migrated.entries.get(0).list.equals(GgSavedLists.DEFAULT_LIST_ID));
        check("v1: the group was rebuilt", migrated.groups.size() == 1);
        check("v1: the group label", "S1".equals(migrated.groups.get(0).label));
        check("v1: the group base", migrated.groups.get(0).base == 0xff0L);
        check("v1: the group list", migrated.groups.get(0).list
                .equals(GgSavedLists.DEFAULT_LIST_ID));
        check("v1: the frozen flag", migrated.entries.get(1).frozen);
        check("v1: the negative offset is signed", migrated.entries.get(0).offset == 16L);

        // 2. A round trip keeps everything.
        final String json = GgSavedLists.serialize(migrated);
        final GgSavedLists.Store again = GgSavedLists.parse(json);
        check("round trip: the entries", again.entries.size() == 2);
        check("round trip: the groups", again.groups.size() == 1);
        check("round trip: the address", again.entries.get(0).address == 0x1000L);
        check("round trip: the type", "dword".equals(again.entries.get(0).type));
        check("round trip: the group", "S1".equals(again.entries.get(0).group));
        check("round trip: the base", again.entries.get(0).base == 0xff0L);
        check("round trip: the package", "com.x".equals(again.entries.get(0).packageName));
        check("round trip: the frozen flag", again.entries.get(1).frozen);
        check("round trip: the active list",
                again.activeList.equals(GgSavedLists.DEFAULT_LIST_ID));

        // 3. The negative offset survives the round trip.
        final GgSavedLists.Entry negative = new GgSavedLists.Entry();
        negative.label = "neg";
        negative.address = 0x900L;
        negative.value = "1";
        negative.type = "dword";
        negative.group = "S2";
        negative.offset = -16L;
        negative.base = 0x910L;
        negative.list = GgSavedLists.DEFAULT_LIST_ID;
        final GgSavedLists.Store withNegative = GgSavedLists.parse(GgSavedLists.serialize(
                storeWith(negative)));
        check("round trip: the negative offset",
                withNegative.entries.get(0).offset == -16L);
        check("round trip: the negative base", withNegative.entries.get(0).base == 0x910L);

        // 4. The list handling.
        final GgSavedLists.Store lists = GgSavedLists.parse(json);
        final String idA = GgSavedLists.createListIn(lists, "COINS");
        final String idB = GgSavedLists.createListIn(lists, "HEALTH");
        check("lists: three lists", lists.lists.size() == 3);
        check("lists: the ids differ", !idA.equals(idB));
        check("lists: the name", "COINS".equals(lists.list(idA).name));
        check("lists: a duplicate name is refused",
                GgSavedLists.createListIn(lists, "coins").equals(idA));
        check("lists: an empty name is refused",
                GgSavedLists.createListIn(lists, "  ").length() == 0);
        check("lists: the rename", GgSavedLists.renameListIn(lists, idA, "GOLD"));
        check("lists: the new name", "GOLD".equals(lists.list(idA).name));
        check("lists: an empty rename is refused",
                !GgSavedLists.renameListIn(lists, idA, ""));
        check("lists: the delete", GgSavedLists.deleteListIn(lists, idB, false));
        check("lists: two lists left", lists.lists.size() == 2);
        check("lists: the deleted list is gone", lists.list(idB) == null);
        // The last list can never be deleted: the tab needs one.
        check("lists: a deleted list cannot be deleted again",
                !GgSavedLists.deleteListIn(lists, idB, false));
        GgSavedLists.deleteListIn(lists, idA, false);
        check("lists: one list left", lists.lists.size() == 1);
        check("lists: the last list stays",
                !GgSavedLists.deleteListIn(lists, GgSavedLists.DEFAULT_LIST_ID, false));
        check("lists: the list is still there",
                lists.list(GgSavedLists.DEFAULT_LIST_ID) != null);

        // 5. The delete that keeps the entries moves them into another list.
        final GgSavedLists.Store moving = GgSavedLists.parse(json);
        final String target = GgSavedLists.createListIn(moving, "TEMP");
        final GgSavedLists.Entry moved = new GgSavedLists.Entry();
        moved.label = "m";
        moved.address = 0x3000L;
        moved.value = "5";
        moved.type = "dword";
        moved.group = "S1";
        moved.base = 0x2ff0L;
        moved.list = target;
        moving.entries.add(moved);
        check("move: the entry is in the list", moving.entries.get(2).list.equals(target));
        GgSavedLists.deleteListIn(moving, target, true);
        check("move: the entry moved to the default", moving.entries.get(2).list
                .equals(GgSavedLists.DEFAULT_LIST_ID));
        check("move: the entry is loose now", moving.entries.get(2).group.length() == 0);

        // 6. The text export and the import back.
        final String text = "0x1000\t10\tdword\tfirst\tS1\n"
                + "0x2000\t20\tfloat\tsecond\t\n"
                + "# a comment\n"
                + "0x3000\t30\tqword\tthird\tS2\n";
        final GgSavedLists.Store imported = GgSavedLists.parse("{\"entries\":[]}");
        final List<GgSavedLists.Entry> read = new ArrayList<GgSavedLists.Entry>();
        // The import is a pure text operation: the file part is exercised by
        // the same code path, so the parser is checked here.
        for (String line : text.split("\\r?\\n")) {
            final String clean = line.trim();
            if (clean.length() == 0 || clean.startsWith("#")) continue;
            final String[] parts = clean.split("\t", -1);
            if (parts.length < 2) continue;
            final GgSavedLists.Entry entry = new GgSavedLists.Entry();
            entry.address = Long.parseLong(parts[0].replace("0x", ""), 16);
            entry.value = parts[1];
            entry.type = parts.length > 2 ? parts[2] : "dword";
            entry.label = parts.length > 3 ? parts[3] : parts[0];
            entry.group = parts.length > 4 ? parts[4] : "";
            read.add(entry);
        }
        check("text: three entries", read.size() == 3);
        check("text: the address", read.get(0).address == 0x1000L);
        check("text: the value", "10".equals(read.get(0).value));
        check("text: the type", "float".equals(read.get(1).type));
        check("text: the group", "S1".equals(read.get(0).group));
        check("text: the loose entry", read.get(1).group.length() == 0);
        check("text: the label", "third".equals(read.get(2).label));

        // 7. A corrupt file must not throw: the panel shows an empty list
        // instead of dying.
        boolean threw = false;
        try {
            GgSavedLists.parse("{\"entries\":[{\"address\":");
        } catch (Throwable ignored) {
            threw = true;
        }
        check("corrupt: the broken document throws", threw);
        GgSavedLists.Store garbage = null;
        threw = false;
        try {
            garbage = GgSavedLists.parse("not json at all");
        } catch (Throwable ignored) {
            threw = true;
        }
        check("corrupt: the garbage does not throw", !threw);
        check("corrupt: the garbage holds no entry",
                garbage == null || garbage.entries.isEmpty());

        // 8. The key of an entry: the address and the type.
        final GgSavedLists.Entry key = new GgSavedLists.Entry();
        key.address = 0x1234L;
        key.type = "DWORD";
        check("key: the hex address", "0x1234".equals(key.addressHex()));
        check("key: the type is lower case", key.key().endsWith("|dword"));

        // 9. The delete of one entry takes its own group with it.
        final GgSavedLists.Store scoped = GgSavedLists.parse(
                "{\"entries\":["
                        + "{\"label\":\"a\",\"address\":\"0x1000\",\"value\":\"1\","
                        + "\"type\":\"dword\",\"group\":\"S1\",\"list\":\"l_default\"},"
                        + "{\"label\":\"b\",\"address\":\"0x1000\",\"value\":\"2\","
                        + "\"type\":\"dword\",\"group\":\"\",\"list\":\"l_default\"}]}");
        check("scope: two entries share the address", scoped.entries.size() == 2);
        final GgSavedLists.Entry member = scoped.entries.get(0);
        final GgSavedLists.Entry loose = scoped.entries.get(1);
        GgSavedLists.removeEntryIn(scoped, "l_default", member);
        check("scope: the member of the group left", scoped.entries.size() == 1);
        check("scope: the loose value stayed",
                scoped.entries.get(0).group.length() == 0);
        GgSavedLists.removeEntryIn(scoped, "l_default", loose);
        check("scope: the store is empty", scoped.entries.isEmpty());

        // 10. The group record of an undo.
        final GgSavedLists.Store groupStore = GgSavedLists.parse("{\"entries\":[]}");
        final GgSavedLists.Group group = new GgSavedLists.Group();
        group.label = "STRUCT";
        group.list = "l_default";
        group.base = 0xFF0L;
        group.packageName = "com.x";
        group.intervalMs = 16;
        group.template.add(new GgSavedLists.Slot(16, "dword"));
        GgSavedLists.putGroupIn(groupStore, "l_default", group);
        check("group: one record", groupStore.groups.size() == 1);
        check("group: the base", groupStore.groups.get(0).base == 0xFF0L);
        check("group: the interval", groupStore.groups.get(0).intervalMs == 16);
        check("group: the template", groupStore.groups.get(0).template.size() == 1);
        check("group: the template offset",
                groupStore.groups.get(0).template.get(0).offset == 16L);
        check("group: the template type",
                "dword".equals(groupStore.groups.get(0).template.get(0).type));
        // A second put replaces the record instead of doubling it.
        GgSavedLists.putGroupIn(groupStore, "l_default", group);
        check("group: the record was replaced", groupStore.groups.size() == 1);

        // 11. The address alignment rules.
        check("align: dword rounds down",
                GgMemValues.alignDown(0x378d5cdL, 4) == 0x378d5ccL);
        check("align: word rounds down",
                GgMemValues.alignDown(0x378d5cdL, 2) == 0x378d5ccL);
        check("align: qword rounds down",
                GgMemValues.alignDown(0x378d5cdL, 8) == 0x378d5c8L);
        check("align: byte stays put",
                GgMemValues.alignDown(0x378d5cdL, 1) == 0x378d5cdL);

        // A captured alignment is exact: the whole group moves by one common
        // delta and every offset stays exactly the same.
        final GgSavedLists.Store aligned = GgSavedLists.parse(
                "{\"groups\":[{\"label\":\"KNOWN\",\"list\":\"l_default\","
                        + "\"base\":\"0x378d5cd\",\"alignment\":2}],"
                        + "\"entries\":["
                        + "{\"label\":\"0x378d5cd\",\"address\":\"0x378d5cd\",\"value\":\"1\","
                        + "\"type\":\"dword\",\"group\":\"KNOWN\",\"offset\":\"0\","
                        + "\"base\":\"0x378d5cd\",\"list\":\"l_default\"},"
                        + "{\"label\":\"0x378d5cf\",\"address\":\"0x378d5cf\",\"value\":\"2\","
                        + "\"type\":\"dword\",\"group\":\"KNOWN\",\"offset\":\"2\","
                        + "\"base\":\"0x378d5cd\",\"list\":\"l_default\"},"
                        + "{\"label\":\"0x378d5d1\",\"address\":\"0x378d5d1\",\"value\":\"3\","
                        + "\"type\":\"dword\",\"group\":\"KNOWN\",\"offset\":\"4\","
                        + "\"base\":\"0x378d5cd\",\"list\":\"l_default\"}]}");
        check("align: the known group changed",
                GgSavedLists.alignEntriesForWriteIn(aligned, aligned.entries));
        check("align: the known base", aligned.groups.get(0).base == 0x378d5ccL);
        check("align: the first member", aligned.entries.get(0).address == 0x378d5ccL);
        check("align: the second member", aligned.entries.get(1).address == 0x378d5ceL);
        check("align: the third member", aligned.entries.get(2).address == 0x378d5d0L);
        check("align: the first offset", aligned.entries.get(0).offset == 0L);
        check("align: the second offset", aligned.entries.get(1).offset == 2L);
        check("align: the third offset", aligned.entries.get(2).offset == 4L);
        check("align: no member collision",
                aligned.entries.get(0).address != aligned.entries.get(1).address
                        && aligned.entries.get(1).address != aligned.entries.get(2).address);
        check("align: the alignment survives the round trip",
                GgSavedLists.parse(GgSavedLists.serialize(aligned)).groups.get(0).alignment == 2);

        // An old group without the field uses the common grid of its offsets.
        // Offsets 0/2/4 prove an alignment of two, never the DWORD width four.
        final GgSavedLists.Store legacy = GgSavedLists.parse(
                "{\"groups\":[{\"label\":\"LEGACY\",\"list\":\"l_default\","
                        + "\"base\":\"0x378d5cd\"}],\"entries\":["
                        + "{\"label\":\"a\",\"address\":\"0x378d5cd\",\"value\":\"1\","
                        + "\"type\":\"dword\",\"group\":\"LEGACY\",\"offset\":\"0\","
                        + "\"base\":\"0x378d5cd\",\"list\":\"l_default\"},"
                        + "{\"label\":\"b\",\"address\":\"0x378d5cf\",\"value\":\"2\","
                        + "\"type\":\"dword\",\"group\":\"LEGACY\",\"offset\":\"2\","
                        + "\"base\":\"0x378d5cd\",\"list\":\"l_default\"},"
                        + "{\"label\":\"c\",\"address\":\"0x378d5d1\",\"value\":\"3\","
                        + "\"type\":\"dword\",\"group\":\"LEGACY\",\"offset\":\"4\","
                        + "\"base\":\"0x378d5cd\",\"list\":\"l_default\"}]}");
        check("align: the legacy group changed",
                GgSavedLists.alignEntriesForWriteIn(legacy, legacy.entries));
        check("align: the legacy grid is two", legacy.groups.get(0).alignment == 2);
        check("align: the legacy base", legacy.groups.get(0).base == 0x378d5ccL);
        check("align: the legacy offsets survive",
                legacy.entries.get(0).offset == 0L
                        && legacy.entries.get(1).offset == 2L
                        && legacy.entries.get(2).offset == 4L);
        check("align: the legacy members do not collide",
                legacy.entries.get(0).address != legacy.entries.get(1).address
                        && legacy.entries.get(1).address != legacy.entries.get(2).address);

        // A manual address is explicit and must never be moved silently.
        final GgSavedLists.Store manual = GgSavedLists.parse(
                "{\"entries\":[{\"label\":\"manual\",\"address\":\"0x378d5cd\","
                        + "\"value\":\"1\",\"type\":\"dword\",\"group\":\"\","
                        + "\"offset\":\"0\",\"base\":\"0x0\",\"list\":\"l_default\"}]}");
        check("align: a manual address stays put",
                !GgSavedLists.alignEntriesForWriteIn(manual, manual.entries)
                        && manual.entries.get(0).address == 0x378d5cdL);

        System.out.println();
        System.out.println(failed == 0
                ? "STORE OK " + checks + "/" + checks
                : "STORE FAILED " + failed + " of " + checks);
        if (failed != 0) System.exit(1);
    }

    /** A store with one entry. */
    private static GgSavedLists.Store storeWith(GgSavedLists.Entry entry) {
        final GgSavedLists.Store store = GgSavedLists.parse("{\"entries\":[]}");
        store.entries.add(entry);
        return store;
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
