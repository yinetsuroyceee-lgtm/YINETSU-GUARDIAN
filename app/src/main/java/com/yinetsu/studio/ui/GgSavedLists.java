package com.yinetsu.studio.ui;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * File-backed store for saved memory values (the SAVED LISTS tab).
 *
 * Persisted as JSON in {@code context.getFilesDir()/yinetsu_saved_lists.json}.
 * No third-party dependencies: reading and writing are hand-rolled for the
 * exact shape this store produces.
 *
 * The file format is version 2:
 *
 * <pre>
 * {"version":2,
 *  "activeList":"l1",
 *  "lists":[{"id":"l1","name":"DEFAULT"}],
 *  "groups":[{"label":"STRUCT 1","list":"l1","base":"0x7f00","package":"com.x",
 *             "collapsed":false,"interval":8,"alignment":4,
 *             "template":[{"off":16,"type":"dword"}]}],
 *  "entries":[{"label":"0x7f10","address":"0x7f10","value":"100","type":"dword",
 *              "frozen":false,"group":"STRUCT 1","offset":16,"base":"0x7f00",
 *              "package":"com.x","list":"l1","hex":false,"watch":false}]}
 * </pre>
 *
 * A version 1 file (only an {@code entries} array) is migrated on load: its
 * entries go into the default list and its groups are rebuilt from the group
 * fields of the entries.
 */
public final class GgSavedLists {

    private static final String FILE_NAME = "yinetsu_saved_lists.json";
    /**
     * Guards the store file. Every list operation is a read-modify-write of
     * the same JSON file and the panel, the overlay and the freeze ticker all
     * reach it from different threads.
     */
    private static final Object STORE_LOCK = new Object();
    /** The id of the list every old file is migrated into. */
    public static final String DEFAULT_LIST_ID = "l_default";
    /** The name of the list every old file is migrated into. */
    public static final String DEFAULT_LIST_NAME = "DEFAULT";
    /** The freeze interval the panel uses when a group does not carry one. */
    public static final int DEFAULT_INTERVAL_MS = 8;

    private GgSavedLists() {
    }

    /* ---------------------------------------------------------------- model */

    /** One saved value. */
    public static final class Entry {
        public String label;
        public long address;
        public String value;
        public String type;
        public boolean frozen;
        /**
         * The group this entry belongs to (empty = a lone pinned value).
         *
         * A group is the neighbour capture: the base address of the struct and
         * the members around it, each one with its own offset.
         */
        public String group;
        /** The distance to the base address of the group. */
        public long offset;
        /** The base address of the group (0 for a lone entry). */
        public long base;
        /** The package this entry belongs to, so two games never mix. */
        public String packageName;
        /** The list this entry belongs to. */
        public String list = DEFAULT_LIST_ID;
        /** Show the value in hex instead of decimal. */
        public boolean hex;
        /** Highlight the row when the live value changes. */
        public boolean watch;

        public Entry() {
        }

        public Entry(String label, long address, String value, String type, boolean frozen) {
            this.label = label;
            this.address = address;
            this.value = value;
            this.type = type;
            this.frozen = frozen;
        }

        public String addressHex() {
            return "0x" + Long.toHexString(address);
        }

        /** The offset of the entry inside its group, with a sign. */
        public String offsetHex() {
            final String raw = "0x" + Long.toHexString(Math.abs(offset));
            return (offset < 0 ? "-" : "+") + raw;
        }

        /** The identity of an entry inside its list: address plus data type. */
        public String key() {
            return addressHex() + '|' + normalizeType(type);
        }
    }

    /** The header of one saved group. */
    public static final class Group {
        public String label;
        public long base;
        public String packageName;
        public int members;
        /** The list this group belongs to. */
        public String list = DEFAULT_LIST_ID;
        /** The group is folded: its members are hidden. */
        public boolean collapsed;
        /** The freeze interval of this group in milliseconds. */
        public int intervalMs = DEFAULT_INTERVAL_MS;
        /**
         * The byte alignment chosen when the group was captured.
         *
         * <p>Zero means an old group without the field. Its write path uses
         * the width of the value type instead.
         */
        public int alignment = 0;
        /** The struct template: the slots that can be re-read at another base. */
        public final List<Slot> template = new ArrayList<Slot>();

        public String baseHex() {
            return "0x" + Long.toHexString(base);
        }
    }

    /** One slot of a struct template. */
    public static final class Slot {
        public long offset;
        public String type;

        public Slot() {
        }

        public Slot(long offset, String type) {
            this.offset = offset;
            this.type = type;
        }
    }

    /** One named list (a tab of the SAVED LISTS view). */
    public static final class ListDef {
        public String id;
        public String name;
        public int entries;

        public ListDef() {
        }

        public ListDef(String id, String name) {
            this.id = id;
            this.name = name;
        }
    }

    /**
     * The whole content of the store.
     *
     * The parsing and the writing work on this object alone, so both can be
     * tested on the host without an Android device.
     */
    public static final class Store {
        public final List<ListDef> lists = new ArrayList<ListDef>();
        public final List<Group> groups = new ArrayList<Group>();
        public final List<Entry> entries = new ArrayList<Entry>();
        public String activeList = DEFAULT_LIST_ID;

        public ListDef list(String id) {
            if (id == null) return null;
            for (int i = 0; i < lists.size(); i++) {
                if (lists.get(i) != null && id.equals(lists.get(i).id)) return lists.get(i);
            }
            return null;
        }

        public Group group(String listId, String label) {
            if (label == null) return null;
            for (int i = 0; i < groups.size(); i++) {
                Group g = groups.get(i);
                if (g == null || !label.equals(g.label)) continue;
                if (listId == null || listId.equals(g.list)) return g;
            }
            return null;
        }
    }

    /* --------------------------------------------------------------- storage */

    private static File file(Context context) {
        return new File(context.getFilesDir(), FILE_NAME);
    }

    /** Returns the saved entries of every list, or an empty list. */
    public static List<Entry> load(Context context) {
        return loadStore(context).entries;
    }

    /** Returns the whole store. */
    public static Store loadStore(Context context) {
        synchronized (STORE_LOCK) {
            File f = file(context);
            if (f == null || !f.isFile()) return new Store();
            String json = readFile(f);
            if (json == null || json.trim().isEmpty()) return new Store();
            try {
                return parse(json);
            } catch (Throwable ignored) {
                /* A corrupt store used to come back as a silent empty one, so
                 * the next save wiped every saved list with no warning at all.
                 * The unreadable file is moved aside first: the lists stay
                 * recoverable and the caller sees a real error in the log. */
                File broken = new File(f.getParentFile(),
                        FILE_NAME + ".broken-" + System.currentTimeMillis());
                boolean moved = false;
                try {
                    moved = f.renameTo(broken);
                } catch (Throwable copyFailure) {
                    moved = false;
                }
                android.util.Log.w("GgSavedLists", "saved lists unreadable, kept at "
                        + (moved ? broken.getAbsolutePath() : f.getAbsolutePath())
                        + ": " + ignored);
                return new Store();
            }
        }
    }

    /** Writes the whole store, replacing the previous one. */
    public static void saveStore(Context context, Store store) {
        synchronized (STORE_LOCK) {
            writeFile(context, serialize(store));
        }
    }

    /** Writes the full entry list, replacing any previous store. */
    public static void save(Context context, List<Entry> entries) {
        synchronized (STORE_LOCK) {
            Store store = loadStore(context);
            store.entries.clear();
            if (entries != null) store.entries.addAll(entries);
            saveStore(context, store);
        }
    }

    /* ----------------------------------------------------------------- lists */

    /** The named lists, in the order they were created. */
    public static List<ListDef> lists(Context context) {
        return loadStore(context).lists;
    }

    /** The list the panel shows. */
    public static String activeList(Context context) {
        return loadStore(context).activeList;
    }

    /** Selects the list the panel shows. */
    public static void setActiveList(Context context, String id) {
        synchronized (STORE_LOCK) {
            Store store = loadStore(context);
            if (id == null || id.length() == 0) return;
            if (store.list(id) == null) return;
            if (id.equals(store.activeList)) return;
            store.activeList = id;
            saveStore(context, store);
        }
    }

    /** Creates a list and returns its id (an empty string when it failed). */
    public static String createList(Context context, String name) {
        synchronized (STORE_LOCK) {
            Store store = loadStore(context);
            final String id = createListIn(store, name);
            if (id.length() > 0) saveStore(context, store);
            return id;
        }
    }

    /**
     * Creates a list inside a store.
     *
     * The pure part of the list handling lives here, so it can be tested on
     * the host without a device.
     */
    public static String createListIn(Store store, String name) {
        if (store == null) return "";
        final String clean = name == null ? "" : name.trim();
        if (clean.length() == 0) return "";
        for (int i = 0; i < store.lists.size(); i++) {
            ListDef def = store.lists.get(i);
            if (def != null && clean.equalsIgnoreCase(def.name)) return def.id;
        }
        final String id = "l_" + Long.toHexString(System.currentTimeMillis())
                + "_" + store.lists.size() + "_" + store.lists.size();
        store.lists.add(new ListDef(id, clean));
        if (store.lists.size() == 1) store.activeList = id;
        return id;
    }

    /** Renames a list. */
    public static void renameList(Context context, String id, String name) {
        synchronized (STORE_LOCK) {
            Store store = loadStore(context);
            if (renameListIn(store, id, name)) saveStore(context, store);
        }
    }

    /** The pure part of the rename. */
    public static boolean renameListIn(Store store, String id, String name) {
        if (store == null) return false;
        final String clean = name == null ? "" : name.trim();
        if (clean.length() == 0) return false;
        ListDef def = store.list(id);
        if (def == null) return false;
        def.name = clean;
        return true;
    }

    /**
     * Deletes a list.
     *
     * @param moveEntries true moves the entries into the default list, false
     *                    throws them away with the list.
     */
    public static void deleteList(Context context, String id, boolean moveEntries) {
        synchronized (STORE_LOCK) {
            Store store = loadStore(context);
            if (deleteListIn(store, id, moveEntries)) saveStore(context, store);
        }
    }

    /** The pure part of the delete. */
    public static boolean deleteListIn(Store store, String id, boolean moveEntries) {
        if (store == null || store.list(id) == null) return false;
        if (store.lists.size() <= 1) return false; // the last list stays
        final String target = store.list(DEFAULT_LIST_ID) != null
                ? DEFAULT_LIST_ID : store.lists.get(0).id;
        for (int i = store.entries.size() - 1; i >= 0; i--) {
            Entry e = store.entries.get(i);
            if (e == null || !id.equals(e.list)) continue;
            if (moveEntries) {
                e.list = target;
                e.group = "";
                e.base = 0L;
                e.offset = 0L;
            } else {
                store.entries.remove(i);
            }
        }
        for (int i = store.groups.size() - 1; i >= 0; i--) {
            Group g = store.groups.get(i);
            if (g != null && id.equals(g.list)) store.groups.remove(i);
        }
        for (int i = store.lists.size() - 1; i >= 0; i--) {
            ListDef def = store.lists.get(i);
            if (def != null && id.equals(def.id)) store.lists.remove(i);
        }
        if (id.equals(store.activeList)) store.activeList = store.lists.get(0).id;
        return true;
    }

    /** The entries of one list. */
    public static List<Entry> entriesOfList(Context context, String listId) {
        final List<Entry> out = new ArrayList<Entry>();
        Store store = loadStore(context);
        for (int i = 0; i < store.entries.size(); i++) {
            Entry e = store.entries.get(i);
            if (e != null && (listId == null || listId.equals(e.list))) out.add(e);
        }
        return out;
    }

    /** The groups of one list. */
    public static List<Group> groupsOfList(Context context, String listId) {
        final List<Group> out = new ArrayList<Group>();
        Store store = loadStore(context);
        for (int i = 0; i < store.groups.size(); i++) {
            Group g = store.groups.get(i);
            if (g != null && (listId == null || listId.equals(g.list))) out.add(g);
        }
        return out;
    }

    /* --------------------------------------------------------------- entries */

    /**
     * Adds an entry, replacing any existing entry with the same address+type
     * inside the same list.
     */
    public static List<Entry> add(Context context, Entry entry) {
        synchronized (STORE_LOCK) {
            if (entry == null) return load(context);
            Store store = loadStore(context);
            if (entry.list == null || entry.list.length() == 0
                    || store.list(entry.list) == null) {
                entry.list = store.activeList;
            }
            putEntry(store.entries, entry);
            saveStore(context, store);
            return store.entries;
        }
    }

    /**
     * Puts one entry into the list.
     *
     * One address is one entry: a new pin on an address that is already in
     * the store replaces the old one instead of making a duplicate row.
     */
    private static void putEntry(List<Entry> list, Entry entry) {
        final String key = entry.key();
        for (int i = 0; i < list.size(); i++) {
            Entry e = list.get(i);
            if (e != null && e.key().equals(key) && sameList(e, entry)) {
                list.set(i, entry);
                return;
            }
        }
        list.add(entry);
    }

    private static boolean sameList(Entry a, Entry b) {
        final String left = a.list == null ? DEFAULT_LIST_ID : a.list;
        final String right = b.list == null ? DEFAULT_LIST_ID : b.list;
        return left.equals(right);
    }

    /**
     * Stores a whole group: the members of one neighbour capture.
     *
     * The group replaces the members of the same label, so capturing twice
     * does not leave the old copy behind. The template of the group is the
     * list of its slots, so the struct can be re-read at another base.
     */
    public static List<Entry> addGroup(Context context, String label, long base,
                                       String packageName, List<Entry> members) {
        return addGroup(context, null, label, base, packageName, members, 0);
    }

    /** Stores a whole group inside one list. */
    public static List<Entry> addGroup(Context context, String listId, String label, long base,
                                       String packageName, List<Entry> members) {
        return addGroup(context, listId, label, base, packageName, members, 0);
    }

    /**
     * Stores a whole group inside one list and keeps its capture alignment.
     *
     * <p>The alignment belongs to the group: every member is read from that
     * grid and every later write has to use the same boundary.
     */
    public static List<Entry> addGroup(Context context, String listId, String label, long base,
                                       String packageName, List<Entry> members, int alignment) {
        synchronized (STORE_LOCK) {
            final String key = label == null ? "" : label;
            Store store = loadStore(context);
            final String list = resolveList(store, listId);
            for (int i = store.entries.size() - 1; i >= 0; i--) {
                Entry e = store.entries.get(i);
                if (e != null && key.equals(e.group == null ? "" : e.group)
                        && list.equals(e.list == null ? DEFAULT_LIST_ID : e.list)) {
                    store.entries.remove(i);
                }
            }
            Group group = store.group(list, key);
            if (group == null) {
                group = new Group();
                group.label = key;
                group.list = list;
                store.groups.add(group);
            }
            group.base = base;
            group.packageName = packageName == null ? "" : packageName;
            group.alignment = alignment > 0 ? alignment : 0;
            group.template.clear();
            if (members != null) {
                for (Entry member : members) {
                    if (member == null) continue;
                    member.group = key;
                    member.base = base;
                    member.list = list;
                    member.packageName = packageName == null ? "" : packageName;
                    putEntry(store.entries, member);
                    group.template.add(new Slot(member.offset, member.type));
                }
            }
            saveStore(context, store);
            return store.entries;
        }
    }

    /**
     * The pure part of the write alignment.
     *
     * <p>The selected entries are updated as well as their stored copies, so
     * the worker writes to the address that the panel will show afterwards.
     */
    public static boolean alignEntriesForWriteIn(Store store, List<Entry> selected) {
        if (store == null || selected == null || selected.isEmpty()) return false;
        boolean changed = false;
        Map<String, Long> alignedBases = new HashMap<String, Long>();
        Map<String, Integer> alignments = new HashMap<String, Integer>();

        for (int i = 0; i < selected.size(); i++) {
            Entry entry = selected.get(i);
            if (entry == null || entry.address == 0L) continue;
            final String group = entry.group == null ? "" : entry.group;
            final String list = entry.list == null ? DEFAULT_LIST_ID : entry.list;
            // A manual address is explicit. It is never silently moved.
            if (group.length() == 0) continue;

            Group record = store.group(list, group);
            if (record == null) continue;
            final String key = groupKey(list, group);
            Long knownBase = alignedBases.get(key);
            final int alignment;
            final long base;
            if (knownBase == null) {
                alignment = record.alignment > 0 ? record.alignment
                        : deriveLegacyGrid(store, list, group);
                if (alignment <= 0) continue;
                base = GgMemValues.alignDown(record.base, alignment);
                alignedBases.put(key, base);
                alignments.put(key, alignment);
                if (record.alignment <= 0) {
                    // The derived grid was validated against every offset, so
                    // it is safe to remember it for the next write.
                    record.alignment = alignment;
                    changed = true;
                }
                if (base != record.base) {
                    // The whole struct moves by one common delta. Every
                    // offset and every template slot stays exactly the same.
                    record.base = base;
                    for (int k = 0; k < store.entries.size(); k++) {
                        Entry member = store.entries.get(k);
                        if (member == null || !sameGroup(member, list, group)) continue;
                        final long memberOld = member.address;
                        member.base = base;
                        member.address = base + member.offset;
                        if (isAddressLabel(member.label, memberOld)) {
                            member.label = "0x" + Long.toHexString(member.address);
                        }
                        changed = true;
                    }
                }
            } else {
                base = knownBase;
                alignment = alignments.get(key);
            }

            // The target is always the canonical base plus the original
            // offset. No member is rounded on its own.
            final long target = base + entry.offset;
            final Entry stored = findStoredGroupMember(store, entry);
            if (stored != null && stored.address != target) {
                final long memberOld = stored.address;
                stored.base = base;
                stored.address = target;
                if (isAddressLabel(stored.label, memberOld)) {
                    stored.label = "0x" + Long.toHexString(target);
                }
                changed = true;
            }
            if (entry.address != target || entry.base != base) {
                final long memberOld = entry.address;
                entry.base = base;
                entry.address = target;
                if (isAddressLabel(entry.label, memberOld)) {
                    entry.label = "0x" + Long.toHexString(target);
                }
                changed = true;
            }
        }
        return changed;
    }

    /**
     * Derives the grid of an old group from its member offsets.
     *
     * <p>The old format did not store the selected alignment. Only a grid
     * that is one of the capture choices (1, 2, 4 or 8) and divides every
     * offset is accepted. Anything else stays untouched: guessing the type
     * width can move two members onto the same address.
     */
    private static int deriveLegacyGrid(Store store, String list, String group) {
        long grid = 0L;
        int members = 0;
        for (int i = 0; i < store.entries.size(); i++) {
            Entry member = store.entries.get(i);
            if (member == null || !sameGroup(member, list, group)) continue;
            final long offset = Math.abs(member.offset);
            grid = greatestCommonDivisor(grid, offset);
            members++;
        }
        if (members < 2 || grid <= 0L) return 0;
        if (grid == 1L || grid == 2L || grid == 4L || grid == 8L) return (int) grid;
        return 0;
    }

    /** The greatest common divisor of two non-negative numbers. */
    private static long greatestCommonDivisor(long left, long right) {
        long a = left < 0L ? -left : left;
        long b = right < 0L ? -right : right;
        while (b != 0L) {
            final long next = a % b;
            a = b;
            b = next;
        }
        return a;
    }

    /** True when one entry belongs to the group inside the list. */
    private static boolean sameGroup(Entry entry, String list, String group) {
        if (entry == null) return false;
        final String entryList = entry.list == null ? DEFAULT_LIST_ID : entry.list;
        if (!entryList.equals(list)) return false;
        final String entryGroup = entry.group == null ? "" : entry.group;
        return entryGroup.equals(group);
    }

    /** Finds a group member by its relative slot, not by its old address. */
    private static Entry findStoredGroupMember(Store store, Entry selected) {
        final String list = selected.list == null ? DEFAULT_LIST_ID : selected.list;
        final String group = selected.group == null ? "" : selected.group;
        for (int i = 0; i < store.entries.size(); i++) {
            Entry stored = store.entries.get(i);
            if (stored == null || !sameGroup(stored, list, group)) continue;
            if (!sameType(stored.type, selected.type)) continue;
            if (stored.offset != selected.offset) continue;
            return stored;
        }
        return null;
    }

    /** True when the label is the automatic address and not a user name. */
    private static boolean isAddressLabel(String label, long oldAddress) {
        if (label == null || label.length() == 0) return true;
        return label.equalsIgnoreCase("0x" + Long.toHexString(oldAddress));
    }

    /** One stable key for a group inside one list. */
    private static String groupKey(String list, String group) {
        return (list == null ? DEFAULT_LIST_ID : list) + "\n"
                + (group == null ? "" : group);
    }

    private static String resolveList(Store store, String listId) {
        if (listId != null && listId.length() > 0 && store.list(listId) != null) return listId;
        if (store.list(store.activeList) != null) return store.activeList;
        if (store.lists.isEmpty()) {
            store.lists.add(new ListDef(DEFAULT_LIST_ID, DEFAULT_LIST_NAME));
            store.activeList = DEFAULT_LIST_ID;
        }
        return store.activeList;
    }

    /** The headers of the saved groups, in the order they were captured. */
    public static List<Group> groups(Context context) {
        return groupsOfList(context, null);
    }

    /** The members of one group. */
    public static List<Entry> membersOf(Context context, String label) {
        return membersOf(context, null, label);
    }

    /** The members of one group inside one list. */
    public static List<Entry> membersOf(Context context, String listId, String label) {
        final List<Entry> out = new ArrayList<Entry>();
        if (label == null) return out;
        Store store = loadStore(context);
        for (int i = 0; i < store.entries.size(); i++) {
            Entry e = store.entries.get(i);
            if (e == null || !label.equals(e.group == null ? "" : e.group)) continue;
            if (listId != null && !listId.equals(e.list == null ? DEFAULT_LIST_ID : e.list)) continue;
            out.add(e);
        }
        return out;
    }

    /** Removes a group and every member of it. */
    public static void removeGroup(Context context, String label) {
        removeGroup(context, null, label);
    }

    /** Removes a group and every member of it inside one list. */
    public static void removeGroup(Context context, String listId, String label) {
        synchronized (STORE_LOCK) {
            if (label == null) return;
            Store store = loadStore(context);
            boolean removed = false;
            for (int i = store.entries.size() - 1; i >= 0; i--) {
                Entry e = store.entries.get(i);
                if (e == null || !label.equals(e.group == null ? "" : e.group)) continue;
                if (listId != null && !listId.equals(e.list == null ? DEFAULT_LIST_ID : e.list)) continue;
                store.entries.remove(i);
                removed = true;
            }
            for (int i = store.groups.size() - 1; i >= 0; i--) {
                Group g = store.groups.get(i);
                if (g == null || !label.equals(g.label)) continue;
                if (listId != null && !listId.equals(g.list == null ? DEFAULT_LIST_ID : g.list)) continue;
                store.groups.remove(i);
                removed = true;
            }
            if (removed) saveStore(context, store);
        }
    }

    /** Removes the entry with the given address+type, if present. */
    public static void remove(Context context, long address, String type) {
        remove(context, null, null, address, type);
    }

    /**
     * Removes one entry.
     *
     * The group and the list are part of the identity: the same address can
     * live in two lists, and two groups can hold the same address.
     */
    public static void remove(Context context, String listId, String group,
                              long address, String type) {
        synchronized (STORE_LOCK) {
            Store store = loadStore(context);
            boolean removed = false;
            for (int i = store.entries.size() - 1; i >= 0; i--) {
                Entry e = store.entries.get(i);
                if (e == null || e.address != address || !sameType(e.type, type)) continue;
                if (listId != null && !listId.equals(e.list == null ? DEFAULT_LIST_ID : e.list)) continue;
                if (group != null && !group.equals(e.group == null ? "" : e.group)) continue;
                store.entries.remove(i);
                removed = true;
            }
            if (removed) saveStore(context, store);
        }
    }

    /**
     * Removes one entry, exactly as it is.
     *
     * The identity of an entry is its list, its group, its address and its
     * type: a bulk delete has to take the member of a group with it, not
     * only the loose values.
     */
    public static void removeEntry(Context context, String listId, Entry entry) {
        synchronized (STORE_LOCK) {
            if (entry == null) return;
            Store store = loadStore(context);
            if (removeEntryIn(store, listId, entry)) saveStore(context, store);
        }
    }

    /** The pure part of the delete of one entry. */
    public static boolean removeEntryIn(Store store, String listId, Entry entry) {
        if (store == null || entry == null) return false;
        boolean removed = false;
        for (int i = store.entries.size() - 1; i >= 0; i--) {
            Entry e = store.entries.get(i);
            if (e == null) continue;
            if (e.address != entry.address || !sameType(e.type, entry.type)) continue;
            if (listId != null && !listId.equals(e.list == null ? DEFAULT_LIST_ID : e.list)) continue;
            final String left = e.group == null ? "" : e.group;
            final String right = entry.group == null ? "" : entry.group;
            if (!left.equals(right)) continue;
            store.entries.remove(i);
            removed = true;
        }
        return removed;
    }

    /**
     * Adds or replaces a group record.
     *
     * The undo of a deleted group puts the record back, so the struct shows
     * its base, its package and its template again.
     */
    public static void putGroup(Context context, String listId, Group group) {
        synchronized (STORE_LOCK) {
            if (group == null) return;
            Store store = loadStore(context);
            if (putGroupIn(store, listId, group)) saveStore(context, store);
        }
    }

    /** The pure part of the group record. */
    public static boolean putGroupIn(Store store, String listId, Group group) {
        if (store == null || group == null) return false;
        final String list = resolveList(store, listId);
        group.list = list;
        for (int i = 0; i < store.groups.size(); i++) {
            Group existing = store.groups.get(i);
            if (existing == null || !group.label.equals(existing.label)) continue;
            final String id = existing.list == null ? DEFAULT_LIST_ID : existing.list;
            if (!id.equals(list)) continue;
            store.groups.set(i, group);
            return true;
        }
        store.groups.add(group);
        return true;
    }

    /** Removes every entry of a list. */
    public static void clearList(Context context, String listId) {
        synchronized (STORE_LOCK) {
            Store store = loadStore(context);
            for (int i = store.entries.size() - 1; i >= 0; i--) {
                Entry e = store.entries.get(i);
                if (e != null && listId.equals(e.list == null ? DEFAULT_LIST_ID : e.list)) {
                    store.entries.remove(i);
                }
            }
            for (int i = store.groups.size() - 1; i >= 0; i--) {
                Group g = store.groups.get(i);
                if (g != null && listId.equals(g.list == null ? DEFAULT_LIST_ID : g.list)) {
                    store.groups.remove(i);
                }
            }
            saveStore(context, store);
        }
    }

    /** Replaces the entry with the same address+type (no-op when absent). */
    public static void update(Context context, Entry entry) {
        synchronized (STORE_LOCK) {
            if (entry == null) return;
            Store store = loadStore(context);
            putEntry(store.entries, entry);
            saveStore(context, store);
        }
    }

    /**
     * Compares two data types.
     *
     * The type of a pinned value can be written by hand ("DWORD"), so the
     * comparison ignores the case: a live read of a "DWORD" entry has to
     * find the "dword" entry of the store.
     */
    private static boolean sameType(String a, String b) {
        return normalizeType(a).equals(normalizeType(b));
    }

    /** The lower case name of a data type. */
    private static String normalizeType(String type) {
        return type == null ? "" : type.trim().toLowerCase(Locale.US);
    }

    /* ------------------------------------------------------------ live values */

    /**
     * Writes a live value back into the store.
     *
     * The value in the store is the snapshot of the capture, so the panel
     * writes the value it just read from the target back into the file. The
     * rest of the store is re-read first: a full save of a stale list would
     * wipe what another tab wrote in the meantime.
     */
    public static void updateValue(Context context, long address, String type, String value) {
        synchronized (STORE_LOCK) {
            List<Entry> list = load(context);
            boolean changed = false;
            for (int i = 0; i < list.size(); i++) {
                Entry e = list.get(i);
                if (e != null && e.address == address && sameType(e.type, type)) {
                    e.value = value == null ? "" : value;
                    changed = true;
                }
            }
            if (changed) {
                save(context, list);
            }
        }
    }

    /** Writes many live values back into the store with one file write. */
    public static void updateValues(Context context, List<Entry> updates) {
        synchronized (STORE_LOCK) {
            if (updates == null || updates.isEmpty()) {
                return;
            }
            Store store = loadStore(context);
            boolean changed = false;
            for (int i = 0; i < updates.size(); i++) {
                Entry update = updates.get(i);
                if (update == null) continue;
                for (int k = 0; k < store.entries.size(); k++) {
                    Entry e = store.entries.get(k);
                    if (e != null && e.address == update.address && sameType(e.type, update.type)
                            && sameList(e, update)) {
                        if (update.value != null && !update.value.equals(e.value)) {
                            e.value = update.value;
                            changed = true;
                        }
                    }
                }
            }
            if (changed) {
                saveStore(context, store);
            }
        }
    }

    /** Sets the frozen flag of every entry with that address+type. */
    public static void setFrozen(Context context, long address, String type, boolean frozen) {
        synchronized (STORE_LOCK) {
            List<Entry> list = load(context);
            boolean changed = false;
            for (int i = 0; i < list.size(); i++) {
                Entry e = list.get(i);
                if (e != null && e.address == address && sameType(e.type, type)) {
                    e.frozen = frozen;
                    changed = true;
                }
            }
            if (changed) {
                save(context, list);
            }
        }
    }

    /**
     * Sets the frozen flag of many entries with one file write.
     *
     * A struct holds dozens of members: one write per member would hammer
     * the disk for nothing.
     */
    public static void setFrozen(Context context, List<Entry> entries, boolean frozen) {
        synchronized (STORE_LOCK) {
            if (entries == null || entries.isEmpty()) return;
            Store store = loadStore(context);
            boolean changed = false;
            for (int i = 0; i < entries.size(); i++) {
                Entry update = entries.get(i);
                if (update == null) continue;
                for (int k = 0; k < store.entries.size(); k++) {
                    Entry e = store.entries.get(k);
                    if (e != null && e.address == update.address && sameType(e.type, update.type)
                            && sameList(e, update)) {
                        if (e.frozen != frozen) {
                            e.frozen = frozen;
                            changed = true;
                        }
                    }
                }
            }
            if (changed) {
                saveStore(context, store);
            }
        }
    }

    /** Sets the watch flag of many entries with one file write. */
    public static void setWatch(Context context, List<Entry> entries, boolean watch) {
        synchronized (STORE_LOCK) {
            if (entries == null || entries.isEmpty()) return;
            Store store = loadStore(context);
            boolean changed = false;
            for (int i = 0; i < entries.size(); i++) {
                Entry update = entries.get(i);
                if (update == null) continue;
                for (int k = 0; k < store.entries.size(); k++) {
                    Entry e = store.entries.get(k);
                    if (e != null && e.address == update.address && sameType(e.type, update.type)
                            && e.list != null && update.list != null && e.list.equals(update.list)) {
                        if (e.watch != watch) {
                            e.watch = watch;
                            changed = true;
                        }
                    }
                }
            }
            if (changed) saveStore(context, store);
        }
    }

    /** Sets the hex flag of many entries with one file write. */
    public static void setHex(Context context, List<Entry> entries, boolean hex) {
        synchronized (STORE_LOCK) {
            if (entries == null || entries.isEmpty()) return;
            Store store = loadStore(context);
            boolean changed = false;
            for (int i = 0; i < entries.size(); i++) {
                Entry update = entries.get(i);
                if (update == null) continue;
                for (int k = 0; k < store.entries.size(); k++) {
                    Entry e = store.entries.get(k);
                    if (e != null && e.address == update.address && sameType(e.type, update.type)
                            && e.list != null && update.list != null && e.list.equals(update.list)) {
                        if (e.hex != hex) {
                            e.hex = hex;
                            changed = true;
                        }
                    }
                }
            }
            if (changed) saveStore(context, store);
        }
    }

    /** Renames one entry (its label). */
    public static void rename(Context context, String listId, String group,
                              long address, String type, String label) {
        synchronized (STORE_LOCK) {
            Store store = loadStore(context);
            boolean changed = false;
            for (int i = 0; i < store.entries.size(); i++) {
                Entry e = store.entries.get(i);
                if (e == null || e.address != address || !sameType(e.type, type)) continue;
                if (listId != null && !listId.equals(e.list == null ? DEFAULT_LIST_ID : e.list)) continue;
                if (group != null && !group.equals(e.group == null ? "" : e.group)) continue;
                if (!label.equals(e.label)) {
                    e.label = label;
                    changed = true;
                }
            }
            if (changed) saveStore(context, store);
        }
    }

    /** Changes the data type of one entry and stores the value it holds now. */
    public static void retype(Context context, String listId, String group,
                              long address, String type, String newType, String value) {
        synchronized (STORE_LOCK) {
            Store store = loadStore(context);
            boolean changed = false;
            for (int i = 0; i < store.entries.size(); i++) {
                Entry e = store.entries.get(i);
                if (e == null || e.address != address || !sameType(e.type, type)) continue;
                if (listId != null && !listId.equals(e.list == null ? DEFAULT_LIST_ID : e.list)) continue;
                if (group != null && !group.equals(e.group == null ? "" : e.group)) continue;
                e.type = newType;
                if (value != null) e.value = value;
                changed = true;
            }
            if (changed) saveStore(context, store);
        }
    }

    /** Moves one entry to another address. */
    public static void moveAddress(Context context, String listId, String group,
                                   long address, String type, long newAddress, String value) {
        synchronized (STORE_LOCK) {
            Store store = loadStore(context);
            boolean changed = false;
            for (int i = 0; i < store.entries.size(); i++) {
                Entry e = store.entries.get(i);
                if (e == null || e.address != address || !sameType(e.type, type)) continue;
                if (listId != null && !listId.equals(e.list == null ? DEFAULT_LIST_ID : e.list)) continue;
                if (group != null && !group.equals(e.group == null ? "" : e.group)) continue;
                e.address = newAddress;
                if (value != null) e.value = value;
                changed = true;
            }
            if (changed) saveStore(context, store);
        }
    }

    /** Sets the folded state of a group. */
    public static void setCollapsed(Context context, String listId, String label, boolean collapsed) {
        synchronized (STORE_LOCK) {
            Store store = loadStore(context);
            boolean changed = false;
            for (int i = 0; i < store.groups.size(); i++) {
                Group g = store.groups.get(i);
                if (g == null || !label.equals(g.label)) continue;
                if (listId != null && !listId.equals(g.list == null ? DEFAULT_LIST_ID : g.list)) continue;
                if (g.collapsed != collapsed) {
                    g.collapsed = collapsed;
                    changed = true;
                }
            }
            if (changed) saveStore(context, store);
        }
    }

    /** Sets the freeze interval of a group. */
    public static void setInterval(Context context, String listId, String label, int intervalMs) {
        synchronized (STORE_LOCK) {
            Store store = loadStore(context);
            boolean changed = false;
            for (int i = 0; i < store.groups.size(); i++) {
                Group g = store.groups.get(i);
                if (g == null || !label.equals(g.label)) continue;
                if (listId != null && !listId.equals(g.list == null ? DEFAULT_LIST_ID : g.list)) continue;
                if (g.intervalMs != intervalMs) {
                    g.intervalMs = intervalMs;
                    changed = true;
                }
            }
            if (changed) saveStore(context, store);
        }
    }

    /** Renames a group (the label of every member follows). */
    public static void renameGroup(Context context, String listId, String label, String newLabel) {
        synchronized (STORE_LOCK) {
            final String clean = newLabel == null ? "" : newLabel.trim();
            if (clean.length() == 0) return;
            Store store = loadStore(context);
            boolean changed = false;
            for (int i = 0; i < store.groups.size(); i++) {
                Group g = store.groups.get(i);
                if (g == null || !label.equals(g.label)) continue;
                if (listId != null && !listId.equals(g.list == null ? DEFAULT_LIST_ID : g.list)) continue;
                g.label = clean;
                changed = true;
            }
            for (int i = 0; i < store.entries.size(); i++) {
                Entry e = store.entries.get(i);
                if (e == null || !label.equals(e.group == null ? "" : e.group)) continue;
                if (listId != null && !listId.equals(e.list == null ? DEFAULT_LIST_ID : e.list)) continue;
                e.group = clean;
                changed = true;
            }
            if (changed) saveStore(context, store);
        }
    }

    /* --------------------------------------------------------- import/export */

    /**
     * The store as a JSON document.
     *
     * The same shape the file uses, so a backup can be dropped back in.
     */
    public static String exportJson(Context context, String listId) {
        Store store = loadStore(context);
        Store out = new Store();
        out.activeList = store.activeList;
        for (int i = 0; i < store.lists.size(); i++) {
            ListDef def = store.lists.get(i);
            if (def == null) continue;
            if (listId != null && !listId.equals(def.id)) continue;
            out.lists.add(new ListDef(def.id, def.name));
        }
        for (int i = 0; i < store.groups.size(); i++) {
            Group g = store.groups.get(i);
            if (g == null) continue;
            if (listId != null && !listId.equals(g.list == null ? DEFAULT_LIST_ID : g.list)) continue;
            out.groups.add(g);
        }
        for (int i = 0; i < store.entries.size(); i++) {
            Entry e = store.entries.get(i);
            if (e == null) continue;
            if (listId != null && !listId.equals(e.list == null ? DEFAULT_LIST_ID : e.list)) continue;
            out.entries.add(e);
        }
        return serialize(out);
    }

    /**
     * The store as plain text, one entry per line.
     *
     * The format is the packed row of the scanner:
     * {@code 0xADDRESS<TAB>VALUE<TAB>TYPE<TAB>LABEL<TAB>GROUP}.
     */
    public static String exportText(Context context, String listId) {
        Store store = loadStore(context);
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < store.entries.size(); i++) {
            Entry e = store.entries.get(i);
            if (e == null) continue;
            if (listId != null && !listId.equals(e.list == null ? DEFAULT_LIST_ID : e.list)) continue;
            b.append(e.addressHex()).append('\t')
                    .append(e.value == null ? "" : e.value).append('\t')
                    .append(e.type == null ? "dword" : e.type).append('\t')
                    .append(e.label == null ? "" : e.label).append('\t')
                    .append(e.group == null ? "" : e.group).append('\n');
        }
        return b.toString();
    }

    /**
     * Reads a text export back into the store.
     *
     * @return the number of entries that were read.
     */
    public static int importText(Context context, String text, String listId) {
        synchronized (STORE_LOCK) {
            if (text == null || text.trim().length() == 0) return 0;
            Store store = loadStore(context);
            final String list = resolveList(store, listId);
            int count = 0;
            String[] lines = text.split("\\r?\\n");
            for (int i = 0; i < lines.length; i++) {
                final String line = lines[i].trim();
                if (line.length() == 0 || line.startsWith("#")) continue;
                final String[] parts = line.split("\t", -1);
                if (parts.length < 2) continue;
                final long address = parseAddress(parts[0]);
                if (address == 0L) continue;
                Entry entry = new Entry();
                entry.address = address;
                entry.label = parts.length > 3 && parts[3].length() > 0 ? parts[3] : parts[0];
                entry.value = parts[1];
                entry.type = parts.length > 2 && parts[2].length() > 0 ? parts[2] : "dword";
                entry.frozen = false;
                entry.group = parts.length > 4 ? parts[4] : "";
                entry.list = list;
                putEntry(store.entries, entry);
                count++;
            }
            if (count > 0) saveStore(context, store);
            return count;
        }
    }

    /**
     * Reads a JSON backup back into the store.
     *
     * The entries of the backup are merged into the current lists: an entry
     * that is already there is replaced, a new one is added.
     *
     * @return the number of entries that were read.
     */
    public static int importJson(Context context, String json, String listId) {
        synchronized (STORE_LOCK) {
            if (json == null || json.trim().length() == 0) return 0;
            Store incoming;
            try {
                incoming = parse(json);
            } catch (Throwable failure) {
                return -1;
            }
            Store store = loadStore(context);
            final String list = resolveList(store, listId);
            int count = 0;
            for (int i = 0; i < incoming.lists.size(); i++) {
                ListDef def = incoming.lists.get(i);
                if (def == null || def.id == null) continue;
                if (store.list(def.id) == null) store.lists.add(new ListDef(def.id, def.name));
            }
            for (int i = 0; i < incoming.groups.size(); i++) {
                Group g = incoming.groups.get(i);
                if (g == null || g.label == null) continue;
                if (store.group(g.list, g.label) == null) store.groups.add(g);
            }
            for (int i = 0; i < incoming.entries.size(); i++) {
                Entry e = incoming.entries.get(i);
                if (e == null) continue;
                if (e.list == null || e.list.length() == 0
                        || store.list(e.list) == null) {
                    e.list = list;
                }
                putEntry(store.entries, e);
                count++;
            }
            if (count > 0) saveStore(context, store);
            return count;
        }
    }

    private static long parseAddress(String text) {
        if (text == null) return 0L;
        String s = text.trim();
        if (s.startsWith("0x") || s.startsWith("0X")) s = s.substring(2);
        try {
            return Long.parseLong(s, 16);
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    /* ------------------------------------------------------------- serialize */

    /**
     * Reads a store document.
     *
     * A version 1 document (only an entries array) is migrated: the entries
     * go into the default list and the groups are rebuilt from the group
     * fields of the entries.
     */
    public static Store parse(String json) {
        Store store = new Store();
        Object value = new JSONReader(json).parseValue();
        if (!(value instanceof Map)) return store;
        Map<String, Object> m = (Map<String, Object>) value;

        Object rawLists = m.get("lists");
        if (rawLists instanceof List) {
            for (Object item : (List<Object>) rawLists) {
                if (!(item instanceof Map)) continue;
                Map<String, Object> one = (Map<String, Object>) item;
                ListDef def = new ListDef();
                def.id = asString(one.get("id"), "");
                def.name = asString(one.get("name"), def.id);
                if (def.id.length() == 0) continue;
                store.lists.add(def);
            }
        }
        if (store.lists.isEmpty()) {
            store.lists.add(new ListDef(DEFAULT_LIST_ID, DEFAULT_LIST_NAME));
        }
        store.activeList = asString(m.get("activeList"), store.lists.get(0).id);
        if (store.list(store.activeList) == null) store.activeList = store.lists.get(0).id;

        Object rawGroups = m.get("groups");
        if (rawGroups instanceof List) {
            for (Object item : (List<Object>) rawGroups) {
                if (!(item instanceof Map)) continue;
                Map<String, Object> one = (Map<String, Object>) item;
                Group g = new Group();
                g.label = asString(one.get("label"), "");
                g.list = asString(one.get("list"), store.activeList);
                g.base = asAddress(one.get("base"));
                g.packageName = asString(one.get("package"), "");
                g.collapsed = asBoolean(one.get("collapsed"), false);
                g.intervalMs = (int) asLong(one.get("interval"), DEFAULT_INTERVAL_MS);
                g.alignment = (int) asLong(one.get("alignment"), 0);
                Object rawTemplate = one.get("template");
                if (rawTemplate instanceof List) {
                    for (Object slotItem : (List<Object>) rawTemplate) {
                        if (!(slotItem instanceof Map)) continue;
                        Map<String, Object> slot = (Map<String, Object>) slotItem;
                        Slot s = new Slot();
                        s.offset = asSigned(slot.get("off"));
                        s.type = asString(slot.get("type"), "dword");
                        g.template.add(s);
                    }
                }
                if (g.label.length() == 0) continue;
                store.groups.add(g);
            }
        }

        Object raw = m.get("entries");
        if (raw instanceof List) {
            for (Object item : (List<Object>) raw) {
                if (!(item instanceof Map)) continue;
                Map<String, Object> one = (Map<String, Object>) item;
                Entry e = new Entry();
                e.label = asString(one.get("label"), "");
                e.address = asAddress(one.get("address"));
                e.value = asString(one.get("value"), "");
                e.type = asString(one.get("type"), "byte");
                e.frozen = asBoolean(one.get("frozen"), false);
                e.group = asString(one.get("group"), "");
                e.offset = asSigned(one.get("offset"));
                e.base = asAddress(one.get("base"));
                e.packageName = asString(one.get("package"), "");
                e.list = asString(one.get("list"), store.activeList);
                e.hex = asBoolean(one.get("hex"), false);
                e.watch = asBoolean(one.get("watch"), false);
                if (store.list(e.list) == null) e.list = store.activeList;
                store.entries.add(e);
            }
        }

        // The migration of a version 1 file: the groups are rebuilt from the
        // entries, because the old format had no group table.
        if (rawGroups == null) {
            Map<String, Group> byLabel = new LinkedHashMap<String, Group>();
            for (int i = 0; i < store.entries.size(); i++) {
                Entry e = store.entries.get(i);
                if (e == null) continue;
                final String label = e.group == null ? "" : e.group;
                if (label.length() == 0) continue;
                Group g = byLabel.get(label);
                if (g == null) {
                    g = new Group();
                    g.label = label;
                    g.list = e.list;
                    g.base = e.base;
                    g.packageName = e.packageName;
                    byLabel.put(label, g);
                    store.groups.add(g);
                }
            }
        }
        for (int i = 0; i < store.groups.size(); i++) {
            Group g = store.groups.get(i);
            if (g == null) continue;
            if (g.intervalMs <= 0) g.intervalMs = DEFAULT_INTERVAL_MS;
        }
        return store;
    }

    /** Writes a store document. */
    public static String serialize(Store store) {
        final Store safe = store == null ? new Store() : store;
        StringBuilder b = new StringBuilder();
        b.append("{\"version\":2");
        b.append(",\"activeList\":").append(jsonString(safe.activeList == null
                ? DEFAULT_LIST_ID : safe.activeList));
        b.append(",\"lists\":[");
        for (int i = 0; i < safe.lists.size(); i++) {
            ListDef def = safe.lists.get(i);
            if (def == null) continue;
            if (i > 0) b.append(',');
            b.append("{\"id\":").append(jsonString(def.id == null ? "" : def.id));
            b.append(",\"name\":").append(jsonString(def.name == null ? "" : def.name));
            b.append('}');
        }
        b.append("],\"groups\":[");
        for (int i = 0; i < safe.groups.size(); i++) {
            Group g = safe.groups.get(i);
            if (g == null) continue;
            if (i > 0) b.append(',');
            b.append("{\"label\":").append(jsonString(g.label == null ? "" : g.label));
            b.append(",\"list\":").append(jsonString(g.list == null ? DEFAULT_LIST_ID : g.list));
            b.append(",\"base\":").append(jsonString("0x" + Long.toHexString(g.base)));
            b.append(",\"package\":").append(jsonString(g.packageName == null ? "" : g.packageName));
            b.append(",\"collapsed\":").append(g.collapsed ? "true" : "false");
            b.append(",\"interval\":").append(g.intervalMs <= 0 ? DEFAULT_INTERVAL_MS : g.intervalMs);
            b.append(",\"alignment\":").append(g.alignment > 0 ? g.alignment : 0);
            b.append(",\"template\":[");
            for (int k = 0; k < g.template.size(); k++) {
                Slot s = g.template.get(k);
                if (s == null) continue;
                if (k > 0) b.append(',');
                b.append("{\"off\":").append(jsonString(Long.toString(s.offset)));
                b.append(",\"type\":").append(jsonString(s.type == null ? "dword" : s.type));
                b.append('}');
            }
            b.append("]}");
        }
        b.append("],\"entries\":[");
        for (int i = 0; i < safe.entries.size(); i++) {
            Entry e = safe.entries.get(i);
            if (e == null) continue;
            if (i > 0) b.append(',');
            b.append("{\"label\":").append(jsonString(e.label == null ? "" : e.label));
            b.append(",\"address\":").append(jsonString(e.addressHex()));
            b.append(",\"value\":").append(jsonString(e.value == null ? "" : e.value));
            b.append(",\"type\":").append(jsonString(e.type == null ? "byte" : e.type));
            b.append(",\"frozen\":").append(e.frozen ? "true" : "false");
            b.append(",\"group\":").append(jsonString(e.group == null ? "" : e.group));
            b.append(",\"offset\":").append(jsonString(Long.toString(e.offset)));
            b.append(",\"base\":").append(jsonString("0x" + Long.toHexString(e.base)));
            b.append(",\"package\":").append(jsonString(e.packageName == null ? "" : e.packageName));
            b.append(",\"list\":").append(jsonString(e.list == null ? DEFAULT_LIST_ID : e.list));
            b.append(",\"hex\":").append(e.hex ? "true" : "false");
            b.append(",\"watch\":").append(e.watch ? "true" : "false");
            b.append('}');
        }
        b.append("]}");
        return b.toString();
    }

    /* --------------------------------------------------------------- storage */

    private static String readFile(File f) {
        FileInputStream in = null;
        try {
            in = new FileInputStream(f);
            byte[] buf = new byte[8192];
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            return out.toString("UTF-8");
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * Writes the store through a temporary file.
     *
     * <p>The old version truncated the real file first and then wrote into it,
     * so a process kill, a full storage or a concurrent reader in the middle
     * of the write left a half written JSON behind: every saved list was gone
     * and the next save overwrote whatever was left. Writing to a sibling
     * file, forcing it to the disk and renaming it over the real one makes the
     * replacement atomic: a reader either sees the old store or the new one.</p>
     */
    private static void writeFile(Context context, String json) {
        File target = file(context);
        File temp = new File(target.getParentFile(), FILE_NAME + ".tmp");
        FileOutputStream out = null;
        boolean written = false;
        try {
            if (target.getParentFile() != null) target.getParentFile().mkdirs();
            out = new FileOutputStream(temp);
            out.write(json.getBytes("UTF-8"));
            out.flush();
            // Without the sync the rename can land while the bytes are still
            // in the page cache and a power loss keeps the empty file.
            try {
                out.getFD().sync();
            } catch (Throwable ignored) {
            }
            written = true;
        } catch (Throwable ignored) {
            written = false;
        } finally {
            if (out != null) {
                try {
                    out.close();
                } catch (Throwable ignored) {
                }
            }
        }
        if (!written) {
            try {
                temp.delete();
            } catch (Throwable ignored) {
            }
            return;
        }
        if (temp.renameTo(target)) return;
        // A file system that refuses the rename still gets the data: the copy
        // is the fallback, and the temporary file is removed either way.
        FileOutputStream direct = null;
        try {
            direct = new FileOutputStream(target);
            direct.write(json.getBytes("UTF-8"));
            direct.flush();
        } catch (Throwable ignored) {
        } finally {
            if (direct != null) {
                try {
                    direct.close();
                } catch (Throwable ignored) {
                }
            }
            try {
                temp.delete();
            } catch (Throwable ignored) {
            }
        }
    }

    /* ----------------------------------------------------------------- json */

    private static String jsonString(String s) {
        StringBuilder b = new StringBuilder();
        b.append('"');
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '"':
                    b.append("\\\"");
                    break;
                case '\\':
                    b.append("\\\\");
                    break;
                case '\b':
                    b.append("\\b");
                    break;
                case '\f':
                    b.append("\\f");
                    break;
                case '\n':
                    b.append("\\n");
                    break;
                case '\r':
                    b.append("\\r");
                    break;
                case '\t':
                    b.append("\\t");
                    break;
                default:
                    if (ch < 0x20) {
                        b.append("\\u");
                        b.append(String.format("%04x", (int) ch));
                    } else {
                        b.append(ch);
                    }
            }
        }
        b.append('"');
        return b.toString();
    }

    private static String asString(Object o, String def) {
        return o == null ? def : String.valueOf(o);
    }

    private static boolean asBoolean(Object o, boolean def) {
        return o instanceof Boolean ? (Boolean) o : def;
    }

    private static long asLong(Object o, long def) {
        if (o instanceof Number) return ((Number) o).longValue();
        if (o == null) return def;
        try {
            return Long.parseLong(String.valueOf(o).trim());
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static long asAddress(Object o) {
        if (o == null) {
            return 0L;
        }
        String s = String.valueOf(o).trim();
        try {
            if (s.startsWith("0x") || s.startsWith("0X")) {
                s = s.substring(2);
            }
            return Long.parseLong(s, 16);
        } catch (NumberFormatException ignored) {
            try {
                return Long.parseLong(s);
            } catch (NumberFormatException ignored2) {
                return 0L;
            }
        }
    }

    /**
     * A signed number of the store.
     *
     * The offset of a group member can be negative, so it is stored as a
     * decimal string: the hex reader would read "-16" as a broken address.
     */
    private static long asSigned(Object o) {
        if (o == null) return 0L;
        final String s = String.valueOf(o).trim();
        if (s.length() == 0) return 0L;
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException ignored) {
        }
        try {
            if (s.startsWith("0x") || s.startsWith("0X")) {
                return Long.parseLong(s.substring(2), 16);
            }
            return Long.parseLong(s, 16);
        } catch (NumberFormatException ignored2) {
            return 0L;
        }
    }

    /** Tiny JSON reader for the store's own file format. */
    private static final class JSONReader {
        private final String s;
        private int i;

        JSONReader(String s) {
            this.s = s;
        }

        private void ws() {
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
                i++;
            }
        }

        Object parseValue() {
            ws();
            if (i >= s.length()) {
                return null;
            }
            char ch = s.charAt(i);
            if (ch == '{') {
                return parseObject();
            }
            if (ch == '[') {
                return parseArray();
            }
            if (ch == '"') {
                return parseString();
            }
            if (ch == 't' || ch == 'f') {
                boolean v = ch == 't';
                i += (v ? 4 : 5);
                return v;
            }
            if (ch == 'n') {
                i += 4;
                return null;
            }
            return parseNumber();
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> parseObject() {
            i++;
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            ws();
            if (i < s.length() && s.charAt(i) == '}') {
                i++;
                return m;
            }
            for (;;) {
                ws();
                String key = parseString();
                ws();
                if (i >= s.length() || s.charAt(i) != ':') {
                    throw new IllegalArgumentException("expected ':'");
                }
                i++;
                m.put(key, parseValue());
                ws();
                if (i < s.length() && s.charAt(i) == ',') {
                    i++;
                    continue;
                }
                if (i < s.length() && s.charAt(i) == '}') {
                    i++;
                    break;
                }
                throw new IllegalArgumentException("expected ',' or '}'");
            }
            return m;
        }

        List<Object> parseArray() {
            i++;
            List<Object> a = new ArrayList<Object>();
            ws();
            if (i < s.length() && s.charAt(i) == ']') {
                i++;
                return a;
            }
            for (;;) {
                a.add(parseValue());
                ws();
                if (i < s.length() && s.charAt(i) == ',') {
                    i++;
                    continue;
                }
                if (i < s.length() && s.charAt(i) == ']') {
                    i++;
                    break;
                }
                throw new IllegalArgumentException("expected ',' or ']'");
            }
            return a;
        }

        String parseString() {
            ws();
            if (i >= s.length() || s.charAt(i) != '"') {
                throw new IllegalArgumentException("expected string");
            }
            i++;
            StringBuilder b = new StringBuilder();
            while (i < s.length()) {
                char ch = s.charAt(i++);
                if (ch == '"') {
                    return b.toString();
                }
                if (ch == '\\') {
                    char esc = i < s.length() ? s.charAt(i++) : 0;
                    switch (esc) {
                        case '"':
                            b.append('"');
                            break;
                        case '\\':
                            b.append('\\');
                            break;
                        case '/':
                            b.append('/');
                            break;
                        case 'b':
                            b.append('\b');
                            break;
                        case 'f':
                            b.append('\f');
                            break;
                        case 'n':
                            b.append('\n');
                            break;
                        case 'r':
                            b.append('\r');
                            break;
                        case 't':
                            b.append('\t');
                            break;
                        case 'u': {
                            String hex = i + 4 <= s.length() ? s.substring(i, i + 4) : "0000";
                            i += 4;
                            // A corrupt store must not kill the lists tab.
                            try {
                                b.append((char) Integer.parseInt(hex, 16));
                            } catch (NumberFormatException ignored) {
                                b.append((char) 0);
                            }
                            break;
                        }
                        default:
                            b.append(esc);
                    }
                } else {
                    b.append(ch);
                }
            }
            throw new IllegalArgumentException("unterminated string");
        }

        Object parseNumber() {
            int start = i;
            while (i < s.length()) {
                char ch = s.charAt(i);
                if (ch == '-' || ch == '+' || ch == '.' || ch == 'e' || ch == 'E'
                        || Character.isDigit(ch)) {
                    i++;
                } else {
                    break;
                }
            }
            String num = s.substring(start, i);
            try {
                if (num.indexOf('.') < 0 && num.indexOf('e') < 0 && num.indexOf('E') < 0) {
                    return Long.parseLong(num);
                }
            } catch (NumberFormatException ignored) {
            }
            try {
                return Double.parseDouble(num);
            } catch (NumberFormatException ignored) {
                // A corrupt store must not kill the lists tab.
                return 0.0d;
            }
        }
    }
}
