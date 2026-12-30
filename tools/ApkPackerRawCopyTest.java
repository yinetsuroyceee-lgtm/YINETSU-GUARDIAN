import com.yinetsu.studio.patch.ApkPacker;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/** Untouched APK entries must stay compressed; only replacements are deflated. */
public final class ApkPackerRawCopyTest {
    private static int checks;

    public static void main(String[] args) throws Exception {
        File work = new File(args.length > 0 ? args[0] : "raw-copy-test");
        delete(work);
        work.mkdirs();
        File original = new File(work, "original.apk");
        byte[] asset = new byte[256 * 1024];
        for (int i = 0; i < asset.length; i++) asset[i] = (byte) (i * 31 + 7);
        byte[] library = new byte[8192];
        for (int i = 0; i < library.length; i++) library[i] = (byte) (i * 17 + 3);

        ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(original));
        put(zip, "assets/data.bin", asset, true);
        put(zip, "lib/arm64-v8a/libfixture.so", library, false);
        put(zip, "META-INF/services/fixture.Service", "fixture.Provider\n".getBytes("UTF-8"), true);
        put(zip, "classes.dex", "dex\n035\0fixture".getBytes("UTF-8"), true);
        put(zip, "META-INF/MANIFEST.MF", "Manifest-Version: 1.0\n".getBytes("UTF-8"), true);
        zip.close();

        File packTemp = new File(work, "pack");
        ApkPacker packer = new ApkPacker(packTemp);
        packer.copyOriginal(original, new String[0]);
        File[] temporary = packTemp.listFiles();
        expect(temporary != null && temporary.length == 0,
                "untouched entries use raw compressed streams, not inflate/deflate temp files");
        expect(packer.hasPrefix("META-INF/services/"),
                "existing service registrations skip dex recovery work");
        expect(!packer.has("classes.dex"), "old dex is not offered for repack");
        packer.addOriginalEntry(original, "classes.dex");
        expect(packer.has("classes.dex") && packTemp.listFiles().length == 0,
                "fast payload update preserves the original dex byte stream");

        packer.addDeflated("assets/yinetsu.agent", "yinetsu-agent|1|fixture\n".getBytes("UTF-8"));
        File output = new File(work, "patched.apk");
        packer.write(output);
        packer.cleanup();

        ZipFile patched = new ZipFile(output);
        try {
            expect(patched.getEntry("classes.dex") != null,
                    "explicitly preserved target dex is included");
            expect(patched.getEntry("META-INF/MANIFEST.MF") == null, "old signature is excluded");
            expect(read(patched, "assets/data.bin").length == asset.length, "raw asset size survives");
            expect(java.util.Arrays.equals(read(patched, "assets/data.bin"), asset),
                    "raw asset bytes survive");
            expect(java.util.Arrays.equals(read(patched, "lib/arm64-v8a/libfixture.so"), library),
                    "raw native library bytes survive");
            expect(patched.getEntry("assets/data.bin").getMethod() == ZipEntry.DEFLATED,
                    "original compression method survives");
            expect(patched.getEntry("lib/arm64-v8a/libfixture.so").getMethod() == ZipEntry.STORED,
                    "stored native method survives");
            expect(new String(read(patched, "META-INF/services/fixture.Service"), "UTF-8")
                    .contains("fixture.Provider"), "service registration survives");
            expect(patched.getEntry("assets/yinetsu.agent") != null, "new payload is present");
        } finally {
            patched.close();
        }
        System.out.println("APK RAW COPY OK " + checks + "/" + checks);
    }

    private static void put(ZipOutputStream zip, String name, byte[] data, boolean deflate)
            throws Exception {
        ZipEntry entry = new ZipEntry(name);
        entry.setMethod(deflate ? ZipEntry.DEFLATED : ZipEntry.STORED);
        if (!deflate) {
            entry.setSize(data.length);
            entry.setCompressedSize(data.length);
            java.util.zip.CRC32 crc = new java.util.zip.CRC32();
            crc.update(data);
            entry.setCrc(crc.getValue());
        }
        zip.putNextEntry(entry);
        zip.write(data);
        zip.closeEntry();
    }

    private static byte[] read(ZipFile zip, String name) throws Exception {
        ZipEntry entry = zip.getEntry(name);
        if (entry == null) throw new AssertionError("missing entry " + name);
        InputStream input = zip.getInputStream(entry);
        try {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] chunk = new byte[16384];
            int count;
            while ((count = input.read(chunk)) >= 0) output.write(chunk, 0, count);
            return output.toByteArray();
        } finally {
            input.close();
        }
    }

    private static void expect(boolean condition, String label) {
        checks++;
        if (!condition) throw new AssertionError(label);
    }

    private static void delete(File file) {
        if (!file.exists()) return;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) for (File child : children) delete(child);
        }
        if (!file.delete()) throw new AssertionError("could not delete " + file);
    }
}
