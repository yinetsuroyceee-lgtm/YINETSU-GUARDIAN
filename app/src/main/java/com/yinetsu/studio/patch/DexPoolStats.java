package com.yinetsu.studio.patch;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;

/**
 * The id tables of a dex file, read straight from the header.
 *
 * <p>Every id table of a dex is addressed with a 16 bit index, so a table can
 * hold at most 65536 entries (index 0 .. 65535). A target whose table is over
 * that limit cannot be rebuilt as a single dex: dexlib2 aborts the write with
 * "Unsigned short value out of range" while it stores the id.</p>
 *
 * <p>The header tells us the real numbers before the rebuild starts, so the
 * engine knows two things in advance: whether the payload still fits inside
 * the target dex, and whether the target has to be split over several dex
 * files. Nothing here touches Android, so the host regression tests can use
 * it directly.</p>
 */
public final class DexPoolStats {

    /** A dex id table holds indices 0 .. 65535. */
    public static final int LIMIT = 65536;

    public final int strings;
    public final int types;
    public final int protos;
    public final int fields;
    public final int methods;
    public final int classes;

    public DexPoolStats(int strings, int types, int protos, int fields,
                        int methods, int classes) {
        this.strings = strings;
        this.types = types;
        this.protos = protos;
        this.fields = fields;
        this.methods = methods;
        this.classes = classes;
    }

    /**
     * Reads the pool sizes of a dex file.
     *
     * <p>The dex header is little endian, so the sizes are read byte by byte
     * instead of through RandomAccessFile.readInt(), which is big endian.</p>
     */
    public static DexPoolStats read(File dex) throws IOException {
        if (dex == null || !dex.isFile()) throw new IOException("dex file missing");
        RandomAccessFile file = new RandomAccessFile(dex, "r");
        try {
            byte[] header = new byte[0x70];
            file.readFully(header);
            if (header[0] != 'd' || header[1] != 'e' || header[2] != 'x' || header[3] != '\n') {
                throw new IOException("not a dex file: " + dex.getName());
            }
            return new DexPoolStats(
                    u32(header, 0x38),   // string_ids
                    u32(header, 0x40),   // type_ids
                    u32(header, 0x48),   // proto_ids
                    u32(header, 0x50),   // field_ids
                    u32(header, 0x58),   // method_ids
                    u32(header, 0x60));  // class_defs
        } finally {
            file.close();
        }
    }

    private static int u32(byte[] data, int offset) {
        return (data[offset] & 0xff)
                | ((data[offset + 1] & 0xff) << 8)
                | ((data[offset + 2] & 0xff) << 16)
                | ((data[offset + 3] & 0xff) << 24);
    }

    public int freeStrings() {
        return LIMIT - strings;
    }

    public int freeTypes() {
        return LIMIT - types;
    }

    public int freeProtos() {
        return LIMIT - protos;
    }

    public int freeFields() {
        return LIMIT - fields;
    }

    public int freeMethods() {
        return LIMIT - methods;
    }

    /**
     * True when this dex can still take the given id tables on top of its own.
     *
     * <p>The check is deliberately pessimistic: the tables are added without
     * any credit for the entries both sides share, because the writer may
     * order them differently than the original dex did.</p>
     */
    public boolean canAbsorb(DexPoolStats extra) {
        return canAbsorb(extra, 0);
    }

    /**
     * True when this dex can still take the given id tables on top of its own.
     *
     * <p>The check is deliberately pessimistic: the tables are added without
     * any credit for the entries both sides share, because the writer may
     * order them differently than the original dex did. The margin keeps a
     * little room for the difference between the original table and the one
     * the rebuild produces.</p>
     */
    public boolean canAbsorb(DexPoolStats extra, int margin) {
        if (extra == null) return false;
        return freeStrings() >= extra.strings + margin
                && freeTypes() >= extra.types + margin
                && freeProtos() >= extra.protos + margin
                && freeFields() >= extra.fields + margin
                && freeMethods() >= extra.methods + margin;
    }

    /** True when this dex still has room for a few more entries. */
    public boolean hasRoomFor(int entries) {
        return freeStrings() >= entries
                && freeTypes() >= entries
                && freeProtos() >= entries
                && freeFields() >= entries
                && freeMethods() >= entries;
    }

    /** True when at least one id table is already over the 16 bit limit. */
    public boolean overLimit() {
        return strings >= LIMIT || types >= LIMIT || protos >= LIMIT
                || fields >= LIMIT || methods >= LIMIT;
    }

    /** The table that comes closest to the limit. */
    public String tightest() {
        String name = "strings";
        int worst = freeStrings();
        if (freeTypes() < worst) {
            worst = freeTypes();
            name = "types";
        }
        if (freeProtos() < worst) {
            worst = freeProtos();
            name = "protos";
        }
        if (freeFields() < worst) {
            worst = freeFields();
            name = "fields";
        }
        if (freeMethods() < worst) {
            worst = freeMethods();
            name = "methods";
        }
        return name;
    }

    /** One line summary of every table, for the log and the error card. */
    public String describe() {
        return "strings " + strings + ", types " + types + ", protos " + protos
                + ", fields " + fields + ", methods " + methods
                + ", classes " + classes + " (limit " + LIMIT + ")";
    }
}
