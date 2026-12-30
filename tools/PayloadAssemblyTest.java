import com.yinetsu.studio.patch.PlayStoreProvenance;
import com.yinetsu.studio.patch.SmaliTreeCheck;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Host regression test for the payload assembly of the patcher.
 *
 * <p>This test walks the path the phone really walks: the payload smali is
 * unpacked from the asset that ships with the Guardian APK, the captured
 * Play Store certificate is written into it as a generated class and the tree
 * is checked before smali assembles it.</p>
 *
 * <p>The 5.7.9 build wrote that generated class into
 * com/yinetsu/com/yinetsu/inject/, so the tree held the class twice, smali
 * refused it with "has already been interned" and every patch of a Play Store
 * app died with "smali failed". The old test only looked at the text of the
 * generated class, so the broken folder went unnoticed.</p>
 */
public final class PayloadAssemblyTest {

    private static int checks = 0;
    private static int failed = 0;

    public static void main(String[] args) throws Exception {
        File work = new File(args[0]);
        File zipFile = new File(args[1]);
        File payloadDir = new File(work, "payload");
        unzip(zipFile, payloadDir);
        File payloadClasses = new File(payloadDir, "com/yinetsu");

        check("payload classes extracted", payloadClasses.isDirectory());

        byte[] certificate = new byte[1024];
        for (int index = 0; index < certificate.length; index++) {
            certificate[index] = (byte) (index * 3);
        }
        PlayStoreProvenance.Origin origin = new PlayStoreProvenance.Origin(
                "com.example.game", "com.android.vending", certificate,
                PlayStoreProvenance.sha256(certificate), true, "installed", 0);

        boolean written = PlayStoreProvenance.writeOriginSmali(payloadClasses, origin);
        check("origin block written", written);

        File generated = new File(payloadClasses, "inject/PlayStoreOrigin.smali");
        check("origin lives in the inject package", generated.isFile());
        check("origin declares the right class",
                "Lcom/yinetsu/inject/PlayStoreOrigin;".equals(SmaliTreeCheck.descriptorOf(generated)));

        List<File> copies = new ArrayList<>();
        collect(payloadClasses, "PlayStoreOrigin.smali", copies);
        check("only one copy of the origin class (" + copies.size() + ")", copies.size() == 1);

        List<SmaliTreeCheck.Problem> duplicates = SmaliTreeCheck.duplicates(payloadClasses);
        check("payload tree has no duplicate class", duplicates.isEmpty());

        // The layout of the 5.7.9 bug: the generated class landed in
        // com/yinetsu/com/yinetsu/inject and the class was declared twice.
        File stray = new File(payloadClasses, "com/yinetsu/inject/PlayStoreOrigin.smali");
        stray.getParentFile().mkdirs();
        copy(generated, stray);
        List<SmaliTreeCheck.Problem> broken = SmaliTreeCheck.duplicates(payloadClasses);
        check("the broken layout is detected (" + broken.size() + ")", broken.size() == 1);
        check("the broken layout names the class", broken.size() == 1
                && "Lcom/yinetsu/inject/PlayStoreOrigin;".equals(broken.get(0).descriptor));

        // The repair: writing the origin again drops the stray copy.
        PlayStoreProvenance.writeOriginSmali(payloadClasses, origin);
        check("the stray copy is gone", !stray.exists());
        check("the tree is clean again", SmaliTreeCheck.isClean(payloadClasses));

        System.out.println((failed == 0 ? "PAYLOAD ASSEMBLY OK" : "PAYLOAD ASSEMBLY FAILED")
                + " • " + (checks - failed) + "/" + checks + " checks");
        if (failed > 0) System.exit(1);
    }

    private static void check(String name, boolean ok) {
        checks++;
        if (!ok) failed++;
        System.out.println((ok ? "  ok   " : "  FAIL ") + name);
    }

    private static void unzip(File archive, File target) throws Exception {
        target.mkdirs();
        ZipFile zip = new ZipFile(archive);
        try {
            java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                File out = new File(target, entry.getName());
                if (entry.isDirectory()) {
                    out.mkdirs();
                    continue;
                }
                out.getParentFile().mkdirs();
                InputStream input = zip.getInputStream(entry);
                OutputStream output = new FileOutputStream(out);
                try {
                    byte[] buffer = new byte[8192];
                    int read;
                    while ((read = input.read(buffer)) > 0) output.write(buffer, 0, read);
                } finally {
                    output.close();
                    input.close();
                }
            }
        } finally {
            zip.close();
        }
    }

    private static void collect(File directory, String name, List<File> out) {
        File[] children = directory.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (child.isDirectory()) {
                collect(child, name, out);
            } else if (child.getName().equals(name)) {
                out.add(child);
            }
        }
    }

    private static void copy(File from, File to) throws Exception {
        InputStream input = new FileInputStream(from);
        OutputStream output = new FileOutputStream(to);
        try {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = input.read(buffer)) > 0) output.write(buffer, 0, read);
        } finally {
            output.close();
            input.close();
        }
    }
}
