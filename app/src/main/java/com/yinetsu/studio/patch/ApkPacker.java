package com.yinetsu.studio.patch;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Writes APKs with the alignment rules Android expects.
 *
 * <p>Entries are copied from the original package and the patched dex plus the
 * injected native library are added. Native libraries are stored uncompressed
 * and their payload starts on a 4 byte boundary, which is what PackageManager
 * needs when an app ships with android:extractNativeLibs="false".</p>
 *
 * <p>Every payload is streamed through a temporary file instead of being kept
 * as a byte array. The old in-memory writer needed the raw AND the compressed
 * copy of every entry at the same time, so a 90 MB app needed more than 180 MB
 * of heap and the patch died with OutOfMemoryError before the APK was even
 * signed. The streaming writer keeps the memory flat for every APK size.</p>
 */
public final class ApkPacker {
    private static final int LOCAL_HEADER = 0x04034b50;
    private static final int CENTRAL_HEADER = 0x02014b50;
    private static final int END_OF_CENTRAL = 0x06054b50;
    private static final int METHOD_STORED = 0;
    private static final int METHOD_DEFLATED = 8;
    private static final int BUFFER = 65536;

    /**
     * Receives the size of every entry the copy loop lands. The patch engine
     * uses it to keep the repack percentage on real bytes, not on a timer.
     */
    public interface CopyListener {
        void onEntryCopied(long entryBytes);
    }

    private static final class Record {
        final String name;
        final File payload;
        /** Original APK plus the offset of its already-compressed payload. */
        final File rawFile;
        final long rawOffset;
        final int method;
        final int crc;
        final long compressedSize;
        final long uncompressedSize;
        long localOffset;

        Record(String name, File payload, int method, int crc,
               long compressedSize, long uncompressedSize) {
            this(name, payload, null, 0L, method, crc, compressedSize, uncompressedSize);
        }

        Record(String name, File payload, File rawFile, long rawOffset, int method, int crc,
               long compressedSize, long uncompressedSize) {
            this.name = name;
            this.payload = payload;
            this.rawFile = rawFile;
            this.rawOffset = rawOffset;
            this.method = method;
            this.crc = crc;
            this.compressedSize = compressedSize;
            this.uncompressedSize = uncompressedSize;
        }
    }

    private final Map<String, Record> records = new LinkedHashMap<>();
    private final File tempDir;
    private int tempCounter;
    private volatile CopyListener copyListener;
    /** The raw entry offsets of the sources, walked once per source file. */
    private final Map<File, Map<String, Long>> offsetCache = new LinkedHashMap<>();

    /** Attaches the byte listener used during {@link #copyOriginal}. */
    public void setCopyListener(CopyListener listener) {
        this.copyListener = listener;
    }

    public ApkPacker(File tempDir) throws IOException {
        this.tempDir = tempDir;
        if (tempDir == null) throw new IOException("pack temp directory is missing");
        if (!tempDir.isDirectory() && !tempDir.mkdirs()) {
            throw new IOException("pack temp directory could not be created: " + tempDir);
        }
    }

    /**
     * Copies every entry of the original APK except the dex and the signature.
     *
     * <p>The dex of the original are written again by the patcher, so they go
     * by their name and not by a prefix: a prefix would also swallow an entry
     * that only starts with the same letters, and the patch of a target must
     * not lose anything.</p>
     *
     * @param original the APK of the target
     * @param skipPrefixes entries that start with one of these are left out
     */
    public void copyOriginal(File original, String[] skipPrefixes) throws IOException {
        ZipFile zip = new ZipFile(original);
        try {
            Map<String, Long> rawOffsets = rawOffsetsFor(original);
            List<? extends ZipEntry> entries = java.util.Collections.list(zip.entries());
            for (ZipEntry entry : entries) {
                if (entry.isDirectory()) continue;
                String name = entry.getName();
                boolean skip = false;
                for (String prefix : skipPrefixes) {
                    if (name.startsWith(prefix)) {
                        skip = true;
                        break;
                    }
                }
                if (skip) continue;
                if (isDexFile(name)) continue;
                // The JAR signature of the original package is worthless after
                // the repack and it collides with the new one, so it goes.
                //
                // Everything else under META-INF STAYS: the service
                // registrations (META-INF/services/...) are read at runtime by
                // ServiceLoader, and dropping them kills the app. A target
                // whose kotlinx coroutines could not find its Main dispatcher
                // any more died on the first frame with "Module with the Main
                // dispatcher is missing".
                if (isSignatureFile(name)) continue;
                int method = entry.getMethod() == ZipEntry.STORED ? METHOD_STORED : METHOD_DEFLATED;
                Long rawOffset = rawOffsets.get(name);
                CopyListener listener = copyListener;
                if (rawOffset != null && entry.getCrc() >= 0L
                        && entry.getCompressedSize() >= 0L && entry.getSize() >= 0L) {
                    // The entry is untouched. Copy its compressed byte stream
                    // directly instead of inflate -> deflate -> temp file for
                    // every asset and library of the game.
                    put(new Record(name, null, original, rawOffset, method,
                            (int) entry.getCrc(), entry.getCompressedSize(), entry.getSize()));
                    if (listener != null) listener.onEntryCopied(
                            entry.getSize() > 0L ? entry.getSize() : entry.getCompressedSize());
                    continue;
                }
                InputStream input = zip.getInputStream(entry);
                try {
                    add(name, input, method);
                    if (listener != null) listener.onEntryCopied(
                            entry.getSize() > 0L ? entry.getSize() : entry.getCompressedSize());
                } finally {
                    closeQuietly(input);
                }
            }
        } finally {
            try {
                zip.close();
            } catch (IOException ignored) {
            }
        }
    }

    /**
     * True for the dex of a package: classes.dex, classes2.dex and so on.
     *
     * <p>Only those names are taken out. A prefix match would also drop an
     * entry that merely starts with the same letters.</p>
     */
    static boolean isDexFile(String name) {
        if (name == null || !name.startsWith("classes")) return false;
        if (!name.endsWith(".dex")) return false;
        String digits = name.substring("classes".length(), name.length() - 4);
        if (digits.length() == 0) return true;
        for (int index = 0; index < digits.length(); index++) {
            char character = digits.charAt(index);
            if (character < '0' || character > '9') return false;
        }
        return true;
    }

    /**
     * True for the files of the JAR signature of a package.
     *
     * <p>Those files belong to the signature of the ORIGINAL package: they
     * hash the old dex and the old resources, so they are worthless after the
     * repack and they collide with the signature that is written afterwards.
     * They go.</p>
     *
     * <p>Everything else under META-INF stays. The most important of those
     * files is META-INF/services: the ServiceLoader of the platform reads them
     * to find the implementation of a service, and the kotlinx coroutines
     * library finds its Main dispatcher that way. A target whose service
     * registration was gone died on the first frame with "Module with the
     * Main dispatcher is missing".</p>
     */
    static boolean isSignatureFile(String name) {
        if (name == null) return false;
        if (!name.startsWith("META-INF/")) return false;
        String upper = name.toUpperCase(java.util.Locale.US);
        if (upper.equals("META-INF/MANIFEST.MF")) return true;
        if (upper.endsWith(".SF")) return true;
        if (upper.endsWith(".RSA")) return true;
        if (upper.endsWith(".DSA")) return true;
        if (upper.endsWith(".EC")) return true;
        if (upper.startsWith("META-INF/SIG-")) return true;
        return false;
    }

    /** True when the package already carries an entry with this name. */
    public boolean has(String name) {
        return records.containsKey(name);
    }

    /** True when at least one entry has this prefix. */
    public boolean hasPrefix(String prefix) {
        if (prefix == null) return false;
        for (String name : records.keySet()) {
            if (name.startsWith(prefix)) return true;
        }
        return false;
    }

    /** Reuses one original entry without changing its compressed byte stream. */
    public void addOriginalEntry(File original, String name) throws IOException {
        ZipFile zip = new ZipFile(original);
        try {
            ZipEntry entry = zip.getEntry(name);
            if (entry == null) throw new IOException("original ZIP entry missing: " + name);
            Long offset = rawOffsetsFor(original).get(name);
            if (offset != null && entry.getCrc() >= 0L
                    && entry.getCompressedSize() >= 0L && entry.getSize() >= 0L) {
                int method = entry.getMethod() == ZipEntry.STORED ? METHOD_STORED : METHOD_DEFLATED;
                put(new Record(name, null, original, offset, method, (int) entry.getCrc(),
                        entry.getCompressedSize(), entry.getSize()));
                return;
            }
            InputStream input = zip.getInputStream(entry);
            try {
                add(name, input, entry.getMethod() == ZipEntry.STORED
                        ? METHOD_STORED : METHOD_DEFLATED);
            } finally {
                closeQuietly(input);
            }
        } finally {
            try { zip.close(); } catch (IOException ignored) { }
        }
    }

    /** Adds an uncompressed entry from a file on disk. */
    public void addStored(String name, File source) throws IOException {
        InputStream input = new BufferedInputStream(new FileInputStream(source), BUFFER);
        try {
            add(name, input, METHOD_STORED);
        } finally {
            closeQuietly(input);
        }
    }

    /** Adds an uncompressed entry from memory. */
    public void addStored(String name, byte[] data) throws IOException {
        add(name, new java.io.ByteArrayInputStream(data), METHOD_STORED);
    }

    /** Adds a deflated entry from a file on disk. */
    public void addDeflated(String name, File source) throws IOException {
        InputStream input = new BufferedInputStream(new FileInputStream(source), BUFFER);
        try {
            add(name, input, METHOD_DEFLATED);
        } finally {
            closeQuietly(input);
        }
    }

    /** Adds a deflated entry from memory. */
    public void addDeflated(String name, byte[] data) throws IOException {
        add(name, new java.io.ByteArrayInputStream(data), METHOD_DEFLATED);
    }

    /** Removes the temporary payload files. */
    public void cleanup() {
        for (Record record : records.values()) {
            if (record.payload != null) record.payload.delete();
        }
        records.clear();
        File[] children = tempDir == null ? null : tempDir.listFiles();
        if (children != null) {
            for (File child : children) child.delete();
        }
    }

    private void add(String name, InputStream source, int method) throws IOException {
        File payload = new File(tempDir, "entry-" + (tempCounter++) + ".bin");
        CRC32 crc = new CRC32();
        long uncompressed = 0;
        OutputStream output = new BufferedOutputStream(new FileOutputStream(payload), BUFFER);
        try {
            byte[] chunk = new byte[BUFFER];
            if (method == METHOD_STORED) {
                int read;
                while ((read = source.read(chunk)) > 0) {
                    crc.update(chunk, 0, read);
                    uncompressed += read;
                    output.write(chunk, 0, read);
                }
            } else {
                // The compression level decides how long the repack of a big
                // game takes. Level 9 (the old default) spends most of the
                // patch on the deflate of data that is already compressed
                // (the assets of a Unity game, the native libraries, the
                // textures): level 1 is several times faster and the result is
                // barely bigger, because those entries do not shrink anyway.
                Deflater deflater = new Deflater(Deflater.BEST_SPEED, true);
                try {
                    byte[] outChunk = new byte[BUFFER];
                    int read;
                    while ((read = source.read(chunk)) > 0) {
                        crc.update(chunk, 0, read);
                        uncompressed += read;
                        deflater.setInput(chunk, 0, read);
                        while (!deflater.needsInput()) {
                            int written = deflater.deflate(outChunk);
                            if (written > 0) output.write(outChunk, 0, written);
                        }
                    }
                    deflater.finish();
                    while (!deflater.finished()) {
                        int written = deflater.deflate(outChunk);
                        if (written > 0) output.write(outChunk, 0, written);
                    }
                } finally {
                    deflater.end();
                }
            }
        } finally {
            closeQuietly(output);
        }
        long compressed = payload.length();
        put(new Record(name, payload, method, (int) crc.getValue(),
                compressed, uncompressed));
    }

    /** Replaces an entry and releases only its temporary payload. */
    private void put(Record record) {
        // A target that was patched before already carries our native library.
        // Replacing the entry keeps the archive valid instead of duplicating it.
        Record previous = records.put(record.name, record);
        if (previous != null && previous.payload != null) previous.payload.delete();
    }

    /** The raw offsets of one source, walked once and reused after that. */
    private Map<String, Long> rawOffsetsFor(File original) throws IOException {
        Map<String, Long> cached = offsetCache.get(original);
        if (cached == null) {
            cached = rawEntryOffsets(original);
            offsetCache.put(original, cached);
        }
        return cached;
    }

    /**
     * Locates the compressed bytes of every local ZIP entry. Central-directory
     * sizes are used for the walk because local sizes may be zero when the
     * original used a data descriptor.
     */
    private static Map<String, Long> rawEntryOffsets(File original) throws IOException {
        Map<String, Long> offsets = new LinkedHashMap<>();
        ZipFile zip = new ZipFile(original);
        java.io.RandomAccessFile input = new java.io.RandomAccessFile(original, "r");
        try {
            long position = 0L;
            final long length = input.length();
            byte[] header = new byte[30];
            while (position + header.length <= length) {
                input.seek(position);
                input.readFully(header);
                if (u32(header, 0) != LOCAL_HEADER) break;
                int nameLength = (int) u16(header, 26);
                int extraLength = (int) u16(header, 28);
                byte[] nameBytes = new byte[nameLength];
                input.readFully(nameBytes);
                input.seek(position + header.length + nameLength + (long) extraLength);
                String name = new String(nameBytes, "UTF-8");
                long dataOffset = input.getFilePointer();
                ZipEntry entry = zip.getEntry(name);
                if (entry != null && entry.getCompressedSize() >= 0L
                        && !offsets.containsKey(name)) {
                    offsets.put(name, dataOffset);
                }
                long compressed = entry == null ? u32(header, 18) : entry.getCompressedSize();
                if (compressed < 0L || dataOffset + compressed < dataOffset) break;
                position = dataOffset + compressed;
                if ((u16(header, 6) & 0x08) != 0) {
                    // With bit 3 set the 12-byte data descriptor follows the
                    // payload; its signature is optional and adds four bytes.
                    input.seek(position);
                    byte[] descriptor = new byte[4];
                    input.readFully(descriptor);
                    position += u32(descriptor, 0) == 0x08074b50L ? 16L : 12L;
                }
            }
        } finally {
            try { input.close(); } catch (IOException ignored) { }
            try { zip.close(); } catch (IOException ignored) { }
        }
        return offsets;
    }

    public void write(File target) throws IOException {
        List<Record> ordered = new ArrayList<>(records.values());
        java.io.RandomAccessFile output = new java.io.RandomAccessFile(target, "rw");
        try {
            output.setLength(0);

            // Pass one: work out every local header offset and its alignment padding.
            int[] offsets = new int[ordered.size()];
            int[] extras = new int[ordered.size()];
            int[] paddings = new int[ordered.size()];
            long cursor = 0;
            for (int index = 0; index < ordered.size(); index++) {
                Record record = ordered.get(index);
                byte[] nameBytes = record.name.getBytes("UTF-8");
                offsets[index] = (int) cursor;
                long base = cursor + 30 + nameBytes.length;
                // Native libraries are page aligned, everything else only needs 4 bytes.
                int alignment = record.name.endsWith(".so") ? 4096 : 4;
                // The padding sits inside an extra field, so its 4 byte header counts too.
                int padding = (int) ((alignment - ((base + 4) % alignment)) % alignment);
                paddings[index] = padding;
                extras[index] = record.method == METHOD_STORED ? 4 + padding : 0;
                cursor = base + extras[index] + record.compressedSize;
                record.localOffset = offsets[index];
            }

            // Pass two: local headers and payload. One open handle per source
            // APK: a game with ten thousand entries used to pay ten thousand
            // open/close round trips for its raw copies.
            Map<File, java.io.RandomAccessFile> sources =
                    new LinkedHashMap<File, java.io.RandomAccessFile>();
            try {
                for (int index = 0; index < ordered.size(); index++) {
                    Record record = ordered.get(index);
                    byte[] nameBytes = record.name.getBytes("UTF-8");
                    ByteArrayOutputStream header = new ByteArrayOutputStream();
                    writeInt(header, LOCAL_HEADER);
                    writeShort(header, 20);
                    writeShort(header, 0);
                    writeShort(header, record.method);
                    writeShort(header, 0);
                    writeShort(header, 0x21);
                    writeInt(header, record.crc);
                    writeInt(header, (int) record.compressedSize);
                    writeInt(header, (int) record.uncompressedSize);
                    writeShort(header, nameBytes.length);
                    writeShort(header, extras[index]);
                    header.write(nameBytes, 0, nameBytes.length);
                    if (extras[index] > 0) {
                        writeShort(header, 0xd935);
                        writeShort(header, paddings[index]);
                        for (int pad = 0; pad < paddings[index]; pad++) header.write(0);
                    }
                    output.write(header.toByteArray());
                    if (record.rawFile != null) {
                        copyRaw(sources, record.rawFile, record.rawOffset,
                                record.compressedSize, output);
                    } else {
                        copyFile(record.payload, output);
                    }
                }
            } finally {
                for (java.io.RandomAccessFile handle : sources.values()) {
                    closeQuietly(handle);
                }
            }

            // Pass three: central directory, mirroring the local extra fields.
            int centralOffset = (int) output.getFilePointer();
            for (int index = 0; index < ordered.size(); index++) {
                Record record = ordered.get(index);
                byte[] nameBytes = record.name.getBytes("UTF-8");
                ByteArrayOutputStream header = new ByteArrayOutputStream();
                writeInt(header, CENTRAL_HEADER);
                writeShort(header, 20);
                writeShort(header, 20);
                writeShort(header, 0);
                writeShort(header, record.method);
                writeShort(header, 0);
                writeShort(header, 0x21);
                writeInt(header, record.crc);
                writeInt(header, (int) record.compressedSize);
                writeInt(header, (int) record.uncompressedSize);
                writeShort(header, nameBytes.length);
                writeShort(header, extras[index]);
                writeShort(header, 0);   // file comment length
                writeShort(header, 0);   // disk number start
                writeShort(header, 0);   // internal file attributes
                writeInt(header, 0);     // external file attributes
                writeInt(header, (int) record.localOffset);
                header.write(nameBytes, 0, nameBytes.length);
                if (extras[index] > 0) {
                    writeShort(header, 0xd935);
                    writeShort(header, paddings[index]);
                    for (int pad = 0; pad < paddings[index]; pad++) header.write(0);
                }
                output.write(header.toByteArray());
            }
            int centralSize = (int) output.getFilePointer() - centralOffset;

            ByteArrayOutputStream end = new ByteArrayOutputStream();
            writeInt(end, END_OF_CENTRAL);
            writeShort(end, 0);
            writeShort(end, 0);
            writeShort(end, ordered.size());
            writeShort(end, ordered.size());
            writeInt(end, centralSize);
            writeInt(end, centralOffset);
            writeShort(end, 0);
            output.write(end.toByteArray());
        } finally {
            output.close();
        }
    }

    private static void copyFile(File source, java.io.RandomAccessFile output) throws IOException {
        InputStream input = new BufferedInputStream(new FileInputStream(source), BUFFER);
        try {
            byte[] chunk = new byte[BUFFER];
            int read;
            while ((read = input.read(chunk)) > 0) output.write(chunk, 0, read);
        } finally {
            closeQuietly(input);
        }
    }

    /** Copies exactly one compressed payload from the shared source handle. */
    private void copyRaw(Map<File, java.io.RandomAccessFile> sources, File source, long offset,
                         long size, java.io.RandomAccessFile output) throws IOException {
        java.io.RandomAccessFile input = sources.get(source);
        if (input == null) {
            input = new java.io.RandomAccessFile(source, "r");
            sources.put(source, input);
        }
        input.seek(offset);
        byte[] chunk = new byte[BUFFER];
        long remaining = size;
        while (remaining > 0L) {
            int read = input.read(chunk, 0, (int) Math.min(chunk.length, remaining));
            if (read < 0) throw new IOException("truncated raw ZIP entry: " + source.getName());
            output.write(chunk, 0, read);
            remaining -= read;
        }
    }

    private static long u32(byte[] data, int offset) {
        return (data[offset] & 0xffL) | ((data[offset + 1] & 0xffL) << 8)
                | ((data[offset + 2] & 0xffL) << 16) | ((data[offset + 3] & 0xffL) << 24);
    }

    private static int u16(byte[] data, int offset) {
        return (data[offset] & 0xff) | ((data[offset + 1] & 0xff) << 8);
    }

    private static void closeQuietly(java.io.Closeable closeable) {
        if (closeable == null) return;
        try {
            closeable.close();
        } catch (IOException ignored) {
        }
    }

    private static void writeShort(OutputStream output, int value) throws IOException {
        output.write(value & 0xff);
        output.write((value >> 8) & 0xff);
    }

    private static void writeInt(OutputStream output, int value) throws IOException {
        output.write(value & 0xff);
        output.write((value >> 8) & 0xff);
        output.write((value >> 16) & 0xff);
        output.write((value >> 24) & 0xff);
    }
}
