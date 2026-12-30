package com.yinetsu.studio.patch;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Rewrites the binary manifest (AXML) of a patched package.
 *
 * <p>Android 16 knows a base APK that declares
 * {@code android:requiredSplitTypes="base__abi"}: the new AGP ABI splits put
 * the native libraries of the base module into a split of their own, and the
 * manifest of the base then says "install me together with a base__abi
 * split". A package manager that reads that refuses the base on its own:</p>
 *
 * <pre>INSTALL_FAILED_MISSING_SPLIT: Missing split for com.example.game</pre>
 *
 * <p>The 5.7.9 build merged the native libraries of the splits into the patched
 * base, so the CONTENT was there, but the manifest still demanded the split:
 * the install died with the very same error. The requirement lives in the
 * manifest, so it is removed there — the attribute is taken out of the
 * {@code manifest} element and every {@code uses-split} element is dropped.</p>
 *
 * <p>The patch is a byte level operation on the binary XML: the chunks of the
 * document are walked, the attributes that are not wanted are left out and the
 * size fields of the touched chunks are fixed. Nothing else in the file is
 * touched, so the manifest keeps its original resources and its original
 * signature check surface.</p>
 */
public final class AxmlPatcher {

    private static final int CHUNK_STRING_POOL = 0x0001;
    private static final int CHUNK_XML = 0x0003;
    private static final int CHUNK_START_ELEMENT = 0x0102;
    private static final int CHUNK_END_ELEMENT = 0x0103;

    /** The attribute that demands a split of a given type. */
    private static final String REQUIRED_SPLIT_TYPES = "requiredSplitTypes";
    /** The old attribute that demands the splits of the package. */
    private static final String IS_SPLIT_REQUIRED = "isSplitRequired";
    /** The element that names a split the package uses. */
    private static final String USES_SPLIT = "uses-split";
    /** PAIRIP's wrapper around the real Application of a protected app. */
    private static final String PAIRIP_APPLICATION = "com.pairip.application.Application";

    private AxmlPatcher() {
    }

    /** What the patcher changed. */
    public static final class Result {
        /** The rewritten manifest. */
        public final byte[] bytes;
        /** True when the manifest demanded split types. */
        public final boolean requiredSplitTypesRemoved;
        /** True when the manifest carried the old split requirement. */
        public final boolean isSplitRequiredRemoved;
        /** Number of uses-split elements that were dropped. */
        public final int usesSplitRemoved;

        Result(byte[] bytes, boolean requiredSplitTypesRemoved, boolean isSplitRequiredRemoved,
               int usesSplitRemoved) {
            this.bytes = bytes;
            this.requiredSplitTypesRemoved = requiredSplitTypesRemoved;
            this.isSplitRequiredRemoved = isSplitRequiredRemoved;
            this.usesSplitRemoved = usesSplitRemoved;
        }

        /** True when something was really changed. */
        public boolean changed() {
            return requiredSplitTypesRemoved || isSplitRequiredRemoved || usesSplitRemoved > 0;
        }

        /** A short, honest description of the change. */
        public String describe() {
            if (!changed()) return "manifest already allows a standalone install";
            StringBuilder builder = new StringBuilder();
            if (requiredSplitTypesRemoved) builder.append("requiredSplitTypes removed");
            if (isSplitRequiredRemoved) {
                if (builder.length() > 0) builder.append(" • ");
                builder.append("isSplitRequired cleared");
            }
            if (usesSplitRemoved > 0) {
                if (builder.length() > 0) builder.append(" • ");
                builder.append(usesSplitRemoved).append(" uses-split removed");
            }
            return builder.toString();
        }
    }

    /** Result of restoring the real Application in the launch path. */
    public static final class ApplicationResult {
        public final byte[] bytes;
        public final String originalApplication;
        public final String originalAppComponentFactory;
        public final boolean changed;
        public final boolean appComponentFactoryChanged;

        ApplicationResult(byte[] bytes, String originalApplication, String originalFactory,
                          boolean changed, boolean factoryChanged) {
            this.bytes = bytes;
            this.originalApplication = originalApplication;
            this.originalAppComponentFactory = originalFactory;
            this.changed = changed;
            this.appComponentFactoryChanged = factoryChanged;
        }

        public String describe() {
            if (!changed) return "application launch path unchanged";
            return "PAIRIP Application shell bypassed • " + originalApplication
                    + (appComponentFactoryChanged
                    ? " • factory=" + originalAppComponentFactory : "");
        }
    }

    /**
     * Replaces PAIRIP's Application shell with the real Application class.
     *
     * <p>The shell is the component that invokes SignatureCheck and
     * LicenseClient. The real Application and CoreComponentFactory still call
     * StartupLauncher, so the protected VM strings keep initializing while the
     * licensing entry point is no longer instantiated by Android.</p>
     *
     * <p>A new string is appended to the AXML string pool when the real class
     * name is not present yet. No game name is hardcoded here; the caller
     * derives the superclass from the DEX.</p>
     */
    public static ApplicationResult patchApplication(byte[] axml, String originalApplication)
            throws IOException {
        return patchApplication(axml, PAIRIP_APPLICATION, originalApplication, "");
    }

    /** Restores both the real Application and, when needed, AppComponentFactory. */
    public static ApplicationResult patchApplication(byte[] axml, String shellApplication,
            String originalApplication, String originalFactory) throws IOException {
        if (axml == null || axml.length < 16) throw new IOException("manifest too small");
        if (readU16(axml, 0) != CHUNK_XML) throw new IOException("not a binary manifest");
        if (shellApplication == null || !shellApplication.startsWith("com.pairip.")
                || originalApplication == null || originalApplication.trim().length() == 0
                || shellApplication.equals(originalApplication)) {
            return new ApplicationResult(axml, originalApplication, originalFactory, false, false);
        }
        originalFactory = originalFactory == null ? "" : originalFactory.trim();

        int poolOffset = -1;
        int poolSize = 0;
        int cursor = readU16(axml, 2);
        while (cursor + 8 <= axml.length) {
            int type = readU16(axml, cursor);
            int size = readI32(axml, cursor + 4);
            if (size <= 0 || cursor + size > axml.length) break;
            if (type == CHUNK_STRING_POOL) {
                poolOffset = cursor;
                poolSize = size;
                break;
            }
            cursor += size;
        }
        if (poolOffset < 0) throw new IOException("manifest has no string pool");
        StringPool pool = new StringPool(axml, poolOffset);
        int shellIndex = pool.indexOf(shellApplication);
        int applicationElement = pool.indexOf("application");
        int nameAttribute = pool.indexOf("name");
        int factoryAttribute = pool.indexOf("appComponentFactory");
        if (shellIndex < 0 || applicationElement < 0 || nameAttribute < 0) {
            return new ApplicationResult(axml, originalApplication, originalFactory, false, false);
        }

        int nextStringIndex = pool.strings.size();
        int originalIndex = pool.indexOf(originalApplication);
        byte[] rewrittenPool;
        if (originalIndex < 0) {
            originalIndex = nextStringIndex++;
            rewrittenPool = appendString(axml, poolOffset, poolSize, originalApplication);
        } else {
            rewrittenPool = new byte[poolSize];
            System.arraycopy(axml, poolOffset, rewrittenPool, 0, poolSize);
        }
        int originalFactoryIndex = -1;
        if (originalFactory.length() > 0 && factoryAttribute >= 0) {
            originalFactoryIndex = pool.indexOf(originalFactory);
            if (originalFactoryIndex < 0) {
                originalFactoryIndex = nextStringIndex;
                rewrittenPool = appendString(rewrittenPool, 0, rewrittenPool.length,
                        originalFactory);
            }
        }

        boolean changed = false;
        boolean factoryChanged = false;
        ByteArrayOutputStream output = new ByteArrayOutputStream(
                axml.length + rewrittenPool.length - poolSize);
        output.write(axml, 0, poolOffset);
        output.write(rewrittenPool, 0, rewrittenPool.length);
        cursor = poolOffset + poolSize;
        while (cursor + 8 <= axml.length) {
            int type = readU16(axml, cursor);
            int size = readI32(axml, cursor + 4);
            if (size <= 0 || cursor + size > axml.length) break;
            byte[] chunk = new byte[size];
            System.arraycopy(axml, cursor, chunk, 0, size);
            if (type == CHUNK_START_ELEMENT
                    && readI32(chunk, 20) == applicationElement) {
                int attributeStart = readU16(chunk, 24);
                int attributeSize = readU16(chunk, 26);
                int attributeCount = readU16(chunk, 28);
                int base = 16 + attributeStart;
                for (int index = 0; index < attributeCount; index++) {
                    int attribute = base + index * attributeSize;
                    if (attribute + 20 > chunk.length) break;
                    int currentName = readI32(chunk, attribute + 4);
                    int rawValue = readI32(chunk, attribute + 8);
                    int valueData = readI32(chunk, attribute + 16);
                    if (currentName == nameAttribute
                            && (rawValue == shellIndex || valueData == shellIndex)) {
                        writeI32(chunk, attribute + 8, originalIndex);
                        writeI32(chunk, attribute + 16, originalIndex);
                        changed = true;
                    } else if (currentName == factoryAttribute && originalFactoryIndex >= 0
                            && (pool.string(valueData).startsWith("com.pairip.")
                            || pool.string(rawValue).startsWith("com.pairip."))) {
                        writeI32(chunk, attribute + 8, originalFactoryIndex);
                        writeI32(chunk, attribute + 16, originalFactoryIndex);
                        changed = true;
                        factoryChanged = true;
                    }
                }
            }
            output.write(chunk, 0, chunk.length);
            cursor += size;
        }
        if (!changed) {
            return new ApplicationResult(axml, originalApplication, originalFactory, false, false);
        }
        byte[] result = output.toByteArray();
        writeI32(result, 4, result.length);
        return new ApplicationResult(result, originalApplication, originalFactory,
                true, factoryChanged);
    }

    /** Appends one string without invalidating any existing string-pool index. */
    private static byte[] appendString(byte[] data, int offset, int size, String value)
            throws IOException {
        int stringCount = readI32(data, offset + 8);
        int flags = readI32(data, offset + 16);
        int stringsStart = readI32(data, offset + 20);
        int stylesStart = readI32(data, offset + 24);
        boolean utf8 = (flags & 0x100) != 0;
        int oldStringOffsetsEnd = 28 + stringCount * 4;
        int newStringOffset = size - stringsStart;

        ByteArrayOutputStream pool = new ByteArrayOutputStream(size + value.length() * 2 + 16);
        pool.write(data, offset, oldStringOffsetsEnd);
        pool.write(0);
        pool.write(0);
        pool.write(0);
        pool.write(0);
        pool.write(data, offset + oldStringOffsetsEnd, size - oldStringOffsetsEnd);
        if (utf8) writeUtf8String(pool, value);
        else writeUtf16String(pool, value);
        while ((pool.size() & 3) != 0) pool.write(0);

        byte[] result = pool.toByteArray();
        writeI32(result, 4, result.length);
        writeI32(result, 8, stringCount + 1);
        writeI32(result, 20, stringsStart + 4);
        if (stylesStart > 0) writeI32(result, 24, stylesStart + 4);
        writeI32(result, oldStringOffsetsEnd, newStringOffset);
        return result;
    }

    private static void writeUtf8String(ByteArrayOutputStream output, String value)
            throws IOException {
        byte[] bytes = value.getBytes("UTF-8");
        writeAxmlLength(output, value.length());
        writeAxmlLength(output, bytes.length);
        output.write(bytes, 0, bytes.length);
        output.write(0);
    }

    private static void writeUtf16String(ByteArrayOutputStream output, String value) {
        writeU16ToStream(output, value.length());
        byte[] bytes;
        try {
            bytes = value.getBytes("UTF-16LE");
        } catch (IOException failure) {
            bytes = new byte[0];
        }
        output.write(bytes, 0, bytes.length);
        writeU16ToStream(output, 0);
    }

    private static void writeAxmlLength(ByteArrayOutputStream output, int value) {
        if (value >= 0x80) output.write(0x80 | ((value >> 8) & 0x7f));
        output.write(value & 0xff);
    }

    private static void writeU16ToStream(ByteArrayOutputStream output, int value) {
        output.write(value & 0xff);
        output.write((value >> 8) & 0xff);
    }

    /**
     * Removes the split requirements of a binary manifest.
     *
     * @param axml the bytes of AndroidManifest.xml
     * @return the rewritten manifest and what was changed
     */
    public static Result patch(byte[] axml) throws IOException {
        if (axml == null || axml.length < 16) throw new IOException("manifest too small");
        if (readU16(axml, 0) != CHUNK_XML) throw new IOException("not a binary manifest");

        int poolOffset = -1;
        int poolSize = 0;
        int cursor = readU16(axml, 2);
        while (cursor + 8 <= axml.length) {
            int type = readU16(axml, cursor);
            int size = readI32(axml, cursor + 4);
            if (size <= 0 || cursor + size > axml.length) break;
            if (type == CHUNK_STRING_POOL) {
                poolOffset = cursor;
                poolSize = size;
                break;
            }
            cursor += size;
        }
        if (poolOffset < 0) throw new IOException("manifest has no string pool");
        StringPool pool = new StringPool(axml, poolOffset);

        int requiredTypes = pool.indexOf(REQUIRED_SPLIT_TYPES);
        int splitRequired = pool.indexOf(IS_SPLIT_REQUIRED);
        int usesSplit = pool.indexOf(USES_SPLIT);
        if (requiredTypes < 0 && splitRequired < 0 && usesSplit < 0) {
            return new Result(axml, false, false, 0);
        }

        List<Chunk> chunks = new ArrayList<>();
        cursor = poolOffset + poolSize;
        while (cursor + 8 <= axml.length) {
            int type = readU16(axml, cursor);
            int size = readI32(axml, cursor + 4);
            if (size <= 0 || cursor + size > axml.length) break;
            chunks.add(new Chunk(cursor, size, type));
            cursor += size;
        }

        boolean requiredRemoved = false;
        boolean splitRequiredRemoved = false;
        int usesRemoved = 0;
        List<String> dropped = new ArrayList<>();

        for (Chunk chunk : chunks) {
            if (chunk.type == CHUNK_START_ELEMENT) {
                int nameIndex = readI32(axml, chunk.offset + 20);
                String name = pool.string(nameIndex);
                if (USES_SPLIT.equals(name)) {
                    // The element and its end element are dropped together.
                    chunk.drop = true;
                    dropped.add(name);
                    usesRemoved++;
                    continue;
                }
                // The attributes of the element that has to lose a requirement.
                int attributeStart = readU16(axml, chunk.offset + 24);
                int attributeSize = readU16(axml, chunk.offset + 26);
                int attributeCount = readU16(axml, chunk.offset + 28);
                if (attributeSize <= 0 || attributeCount <= 0) continue;
                int base = chunk.offset + 16 + attributeStart;
                for (int index = 0; index < attributeCount; index++) {
                    int cursorAttribute = base + index * attributeSize;
                    if (cursorAttribute + 20 > axml.length) break;
                    int attributeName = readI32(axml, cursorAttribute + 4);
                    if (attributeName == requiredTypes) {
                        chunk.removeAttribute(index);
                        requiredRemoved = true;
                    } else if (attributeName == splitRequired) {
                        chunk.removeAttribute(index);
                        splitRequiredRemoved = true;
                    }
                }
            } else if (chunk.type == CHUNK_END_ELEMENT && !dropped.isEmpty()) {
                int nameIndex = readI32(axml, chunk.offset + 20);
                String name = pool.string(nameIndex);
                if (name.equals(dropped.get(dropped.size() - 1))) {
                    chunk.drop = true;
                    dropped.remove(dropped.size() - 1);
                }
            }
        }

        if (!requiredRemoved && !splitRequiredRemoved && usesRemoved == 0) {
            return new Result(axml, false, false, 0);
        }

        ByteArrayOutputStream output = new ByteArrayOutputStream(axml.length);
        // The header and the string pool are copied as they are: the strings
        // are still needed by every attribute that stays.
        output.write(axml, 0, poolOffset + poolSize);
        for (Chunk chunk : chunks) {
            if (chunk.drop) continue;
            if (chunk.removedAttributes.isEmpty()) {
                output.write(axml, chunk.offset, chunk.size);
                continue;
            }
            writeFiltered(axml, chunk, output);
        }
        byte[] result = output.toByteArray();
        // The header of the document carries the size of the whole file.
        writeI32(result, 4, result.length);
        return new Result(result, requiredRemoved, splitRequiredRemoved, usesRemoved);
    }

    /** Writes a start element without the attributes that were removed. */
    private static void writeFiltered(byte[] data, Chunk chunk, ByteArrayOutputStream output) {
        int attributeStart = readU16(data, chunk.offset + 24);
        int attributeSize = readU16(data, chunk.offset + 26);
        int attributeCount = readU16(data, chunk.offset + 28);
        int attributesBase = chunk.offset + 16 + attributeStart;
        int removed = chunk.removedAttributes.size();
        int newSize = chunk.size - removed * attributeSize;

        byte[] head = new byte[attributesBase - chunk.offset];
        System.arraycopy(data, chunk.offset, head, 0, head.length);
        writeI32(head, 4, newSize);
        writeU16(head, 28, attributeCount - removed);
        output.write(head, 0, head.length);

        for (int index = 0; index < attributeCount; index++) {
            if (chunk.removedAttributes.contains(index)) continue;
            int cursor = attributesBase + index * attributeSize;
            if (cursor + attributeSize > data.length) break;
            output.write(data, cursor, attributeSize);
        }
    }

    /** One chunk of the binary document. */
    private static final class Chunk {
        final int offset;
        final int size;
        final int type;
        boolean drop;
        final Set<Integer> removedAttributes = new HashSet<>();

        Chunk(int offset, int size, int type) {
            this.offset = offset;
            this.size = size;
            this.type = type;
        }

        void removeAttribute(int index) {
            removedAttributes.add(index);
        }
    }

    /**
     * The string pool of a binary document.
     *
     * <p>The UTF-8 flavour of the pool is decoded the way the platform does it:
     * the length of the string in UTF-16 code units comes first (one or two
     * bytes), then the length in bytes (one or two bytes), then the bytes.
     * The reader of the patcher had the length of the UTF-16 part wrong for
     * every string of 128 code units or more, which is why the decoding lives
     * here.</p>
     */
    private static final class StringPool {
        private final List<String> strings = new ArrayList<>();

        StringPool(byte[] data, int offset) {
            int count = readI32(data, offset + 8);
            int flags = readI32(data, offset + 16);
            int stringsStart = readI32(data, offset + 20);
            boolean utf8 = (flags & 0x100) != 0;
            int base = offset + 28;
            for (int index = 0; index < count; index++) {
                int stringOffset = readI32(data, base + index * 4);
                int position = offset + stringsStart + stringOffset;
                if (position < 0 || position >= data.length) {
                    strings.add("");
                    continue;
                }
                strings.add(utf8 ? decodeUtf8(data, position) : decodeUtf16(data, position));
            }
        }

        int indexOf(String value) {
            for (int index = 0; index < strings.size(); index++) {
                if (value.equals(strings.get(index))) return index;
            }
            return -1;
        }

        String string(int index) {
            if (index < 0 || index >= strings.size()) return "";
            return strings.get(index);
        }

        private static String decodeUtf8(byte[] data, int position) {
            int cursor = position;
            int utf16Length = data[cursor++] & 0xff;
            if ((utf16Length & 0x80) != 0) {
                utf16Length = ((utf16Length & 0x7f) << 8) | (data[cursor++] & 0xff);
            }
            int utf8Length = data[cursor++] & 0xff;
            if ((utf8Length & 0x80) != 0) {
                utf8Length = ((utf8Length & 0x7f) << 8) | (data[cursor++] & 0xff);
            }
            if (cursor + utf8Length > data.length) utf8Length = Math.max(0, data.length - cursor);
            try {
                return new String(data, cursor, utf8Length, "UTF-8");
            } catch (Throwable ignored) {
                return "";
            }
        }

        private static String decodeUtf16(byte[] data, int position) {
            int length = readU16(data, position);
            int cursor = position + 2;
            int bytes = length * 2;
            if (cursor + bytes > data.length) bytes = Math.max(0, data.length - cursor);
            try {
                return new String(data, cursor, bytes, "UTF-16LE");
            } catch (Throwable ignored) {
                return "";
            }
        }
    }

    private static int readU16(byte[] data, int offset) {
        return (data[offset] & 0xff) | ((data[offset + 1] & 0xff) << 8);
    }

    private static int readI32(byte[] data, int offset) {
        return (data[offset] & 0xff) | ((data[offset + 1] & 0xff) << 8)
                | ((data[offset + 2] & 0xff) << 16) | ((data[offset + 3] & 0xff) << 24);
    }

    private static void writeU16(byte[] data, int offset, int value) {
        data[offset] = (byte) (value & 0xff);
        data[offset + 1] = (byte) ((value >> 8) & 0xff);
    }

    private static void writeI32(byte[] data, int offset, int value) {
        data[offset] = (byte) (value & 0xff);
        data[offset + 1] = (byte) ((value >> 8) & 0xff);
        data[offset + 2] = (byte) ((value >> 16) & 0xff);
        data[offset + 3] = (byte) ((value >> 24) & 0xff);
    }
}
