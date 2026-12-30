import com.yinetsu.studio.patch.ApkPacker;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Host regression test for the streaming APK writer.
 *
 * <p>The old writer kept the raw AND the compressed copy of every entry in
 * memory. The test packs a 48 MB incompressible entry inside a 96 MB heap:
 * the old writer died with OutOfMemoryError, the streaming writer has to
 * finish and produce a valid, page aligned zip.</p>
 */
public final class ApkPackerTest {

    private static int checks = 0;
    private static final long BIG_BYTES = 48L * 1024L * 1024L;

    public static void main(String[] args) throws Exception {
        File work = new File(args.length > 0 ? args[0] : "apk-packer-test-work");
        delete(work);
        work.mkdirs();

        File big = new File(work, "big.bin");
        long bigCrc = writeRandom(big, BIG_BYTES);
        File small = new File(work, "small.txt");
        OutputStream smallOut = new FileOutputStream(small);
        smallOut.write("yinetsu guardian streaming packer\n".getBytes("UTF-8"));
        smallOut.close();
        File lib = new File(work, "libfoo.so");
        long libCrc = writeRandom(lib, 1024L * 1024L);

        File out = new File(work, "packed.apk");
        File temp = new File(work, "pack");
        ApkPacker packer = new ApkPacker(temp);
        packer.addDeflated("assets/big.bin", big);
        packer.addDeflated("assets/small.txt", small);
        packer.addStored("lib/arm64-v8a/libfoo.so", lib);
        // Replacing an entry must not leave a duplicate behind.
        File replacement = new File(work, "replacement.txt");
        OutputStream replacementOut = new FileOutputStream(replacement);
        replacementOut.write("replacement payload\n".getBytes("UTF-8"));
        replacementOut.close();
        packer.addDeflated("assets/small.txt", replacement);
        packer.write(out);
        packer.cleanup();

        expect(out.isFile() && out.length() > BIG_BYTES, "the packed apk exists and is not empty");
        expect(temp.listFiles() == null || temp.listFiles().length == 0,
                "cleanup removed the temporary payload files");

        ZipFile zip = new ZipFile(out);
        try {
            expect(zip.getEntry("assets/big.bin") != null, "the big entry is present");
            expect(zip.getEntry("assets/small.txt") != null, "the replaced entry is present");
            expect(zip.getEntry("lib/arm64-v8a/libfoo.so") != null, "the native entry is present");
            expect(count(zip, "assets/small.txt") == 1, "the replaced entry appears once");

            ZipEntry bigEntry = zip.getEntry("assets/big.bin");
            expect(bigEntry.getSize() == BIG_BYTES, "the big entry keeps its size");
            expect(entryCrc(zip, bigEntry) == bigCrc, "the big entry keeps its content");

            ZipEntry libEntry = zip.getEntry("lib/arm64-v8a/libfoo.so");
            expect(libEntry.getMethod() == ZipEntry.STORED, "the native entry is stored");
            expect(entryCrc(zip, libEntry) == libCrc, "the native entry keeps its content");

            String replacementText = read(zip, zip.getEntry("assets/small.txt"));
            expect(replacementText.contains("replacement payload"),
                    "the replacement payload wins: " + replacementText);
        } finally {
            zip.close();
        }

        long soOffset = payloadOffset(out, "lib/arm64-v8a/libfoo.so");
        expect(soOffset >= 0, "the native payload offset was found");
        expect(soOffset % 4096L == 0L, "the native payload is page aligned: " + soOffset);

        System.out.println("APK PACKER OK " + checks + "/" + checks);
    }

    private static int count(ZipFile zip, String name) {
        int total = 0;
        java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
        while (entries.hasMoreElements()) {
            if (entries.nextElement().getName().equals(name)) total++;
        }
        return total;
    }

    private static long writeRandom(File target, long bytes) throws Exception {
        CRC32 crc = new CRC32();
        OutputStream output = new FileOutputStream(target);
        byte[] chunk = new byte[65536];
        long state = 0x123456789L;
        long written = 0;
        try {
            while (written < bytes) {
                int size = (int) Math.min(chunk.length, bytes - written);
                for (int index = 0; index < size; index++) {
                    state = state * 6364136223846793005L + 1442695040888963407L;
                    chunk[index] = (byte) (state >>> 33);
                }
                output.write(chunk, 0, size);
                crc.update(chunk, 0, size);
                written += size;
            }
        } finally {
            output.close();
        }
        return crc.getValue();
    }

    private static long entryCrc(ZipFile zip, ZipEntry entry) throws Exception {
        CRC32 crc = new CRC32();
        InputStream input = zip.getInputStream(entry);
        try {
            byte[] chunk = new byte[65536];
            int read;
            while ((read = input.read(chunk)) > 0) crc.update(chunk, 0, read);
        } finally {
            input.close();
        }
        return crc.getValue();
    }

    private static String read(ZipFile zip, ZipEntry entry) throws Exception {
        InputStream input = zip.getInputStream(entry);
        try {
            java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            int read;
            while ((read = input.read(chunk)) > 0) output.write(chunk, 0, read);
            return new String(output.toByteArray(), "UTF-8");
        } finally {
            input.close();
        }
    }

    /** Walks the local headers and returns the payload offset of one entry. */
    private static long payloadOffset(File apk, String name) throws Exception {
        RandomAccessFile file = new RandomAccessFile(apk, "r");
        try {
            long position = 0;
            long length = file.length();
            byte[] header = new byte[30];
            while (position + 30 <= length) {
                file.seek(position);
                file.readFully(header);
                if (u32(header, 0) != 0x04034b50L) return -1L;
                long compressed = u32(header, 18);
                int nameLength = (int) u16(header, 26);
                int extraLength = (int) u16(header, 28);
                byte[] nameBytes = new byte[nameLength];
                file.readFully(nameBytes);
                String entryName = new String(nameBytes, "UTF-8");
                long dataOffset = position + 30 + nameLength + extraLength;
                if (entryName.equals(name)) return dataOffset;
                position = dataOffset + compressed;
            }
            return -1L;
        } finally {
            file.close();
        }
    }

    /** ZIP is little endian, RandomAccessFile.readInt is not. */
    private static long u32(byte[] data, int offset) {
        return (data[offset] & 0xffL)
                | ((data[offset + 1] & 0xffL) << 8)
                | ((data[offset + 2] & 0xffL) << 16)
                | ((data[offset + 3] & 0xffL) << 24);
    }

    private static long u16(byte[] data, int offset) {
        return (data[offset] & 0xffL) | ((data[offset + 1] & 0xffL) << 8);
    }

    private static void expect(boolean condition, String label) {
        checks++;
        if (!condition) throw new AssertionError("FAILED: " + label);
    }

    private static void delete(File file) {
        if (file == null || !file.exists()) return;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) for (File child : children) delete(child);
        }
        file.delete();
    }
}
