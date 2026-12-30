import com.yinetsu.studio.patch.AxmlPatcher;
import com.yinetsu.studio.patch.AxmlReader;
import com.yinetsu.studio.patch.DexScanner;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/** Exact installed-APK regression for PAIRIP shell restoration. */
public final class PairipManifestTest {
    private static int checks;
    private static int failures;

    public static void main(String[] args) throws Exception {
        if (args.length != 4) {
            System.out.println("usage: PairipManifestTest <apk> <shell.dex> <original> <outDir>");
            System.exit(2);
        }
        File apk = new File(args[0]);
        File dexDir = new File(args[1]);
        String requestedOriginal = args[2];
        File outDir = new File(args[3]);
        outDir.mkdirs();

        AxmlReader before = AxmlReader.read(apk);
        check("the installed APK uses the PAIRIP Application shell",
                before.applicationClass() != null
                        && before.applicationClass().startsWith("com.pairip."));
        String beforeFactory = before.applicationAttribute("appComponentFactory");
        String originalFactory = "";

        DexScanner.Result scan = null;
        File[] dexFiles = dexDir.listFiles();
        if (dexFiles != null) {
            java.util.Arrays.sort(dexFiles);
            for (File dex : dexFiles) {
                if (!dex.getName().matches("classes\\d*\\.dex")) continue;
                DexScanner.Result candidate = DexScanner.scan(dex,
                        "Lcom/pairip/application/Application;");
                if (candidate.pairipOriginalApplication.length() > 0) {
                    scan = candidate;
                    break;
                }
            }
        }
        check("a PAIRIP shell was found in the target DEX set", scan != null);
        if (scan == null) throw new IllegalStateException("no PAIRIP Application shell found");
        String original = "AUTO".equals(requestedOriginal)
                ? scan.pairipOriginalApplication : requestedOriginal;
        originalFactory = scan.pairipOriginalAppComponentFactory;
        check("the shell DEX is selected for rebuilding", scan.hasPairip && scan.needsRebuild(true));
        check("the real Application is recovered from the shell superclass",
                original.equals(scan.pairipOriginalApplication));
        System.out.println("ORIGINAL_APPLICATION=" + original);
        OutputStream originalOut = new FileOutputStream(new File(outDir, "original.txt"));
        try {
            originalOut.write((original + "\n").getBytes("UTF-8"));
        } finally {
            originalOut.close();
        }

        byte[] raw = manifestOf(apk);
        AxmlPatcher.ApplicationResult restored = AxmlPatcher.patchApplication(raw,
                before.applicationClass(), original, originalFactory);
        check("the PAIRIP Application shell was replaced", restored.changed);
        File patched = new File(outDir, "pairip-restored.apk");
        writePatched(patched, apk, restored.bytes);

        AxmlReader after = AxmlReader.read(patched);
        check("the real Application is now in the launch path",
                original.equals(after.applicationClass()));
        check("the package name survived", before.packageName().equals(after.packageName()));
        check("the launcher survived", before.launcherActivity().equals(after.launcherActivity()));
        boolean factoryNeedsRestore = beforeFactory != null
                && beforeFactory.startsWith("com.pairip.");
        check("a PAIRIP AppComponentFactory is replaced when present",
                !factoryNeedsRestore || (originalFactory.length() > 0
                        && originalFactory.equals(after.applicationAttribute("appComponentFactory"))));

        AxmlPatcher.ApplicationResult again = AxmlPatcher.patchApplication(restored.bytes,
                before.applicationClass(), original, originalFactory);
        check("the Application restore is idempotent", !again.changed);
        check("the idempotent pass preserves the manifest bytes",
                java.util.Arrays.equals(restored.bytes, again.bytes));

        AxmlPatcher.Result split = AxmlPatcher.patch(restored.bytes);
        File composed = new File(outDir, "pairip-composed.apk");
        writePatched(composed, apk, split.bytes);
        check("the split-manifest pass preserves the restored Application",
                original.equals(AxmlReader.read(composed).applicationClass()));
        check("the split-manifest pass preserves the restored factory",
                !factoryNeedsRestore || originalFactory.equals(
                        AxmlReader.read(composed).applicationAttribute("appComponentFactory")));

        System.out.println("PAIRIP MANIFEST OK " + (checks - failures) + "/" + checks);
        if (failures > 0) System.exit(1);
    }

    private static byte[] manifestOf(File apk) throws Exception {
        ZipFile zip = new ZipFile(apk);
        try {
            ZipEntry entry = zip.getEntry("AndroidManifest.xml");
            InputStream input = zip.getInputStream(entry);
            try {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] chunk = new byte[8192];
                int read;
                while ((read = input.read(chunk)) > 0) out.write(chunk, 0, read);
                return out.toByteArray();
            } finally {
                input.close();
            }
        } finally {
            zip.close();
        }
    }

    private static void writePatched(File out, File source, byte[] manifest) throws Exception {
        ZipFile zip = new ZipFile(source);
        ZipOutputStream target = new ZipOutputStream(new FileOutputStream(out));
        try {
            for (ZipEntry entry : java.util.Collections.list(zip.entries())) {
                if (entry.isDirectory()) continue;
                ZipEntry copy = new ZipEntry(entry.getName());
                copy.setTime(entry.getTime());
                target.putNextEntry(copy);
                if ("AndroidManifest.xml".equals(entry.getName())) {
                    target.write(manifest);
                } else {
                    InputStream input = zip.getInputStream(entry);
                    try {
                        byte[] chunk = new byte[65536];
                        int read;
                        while ((read = input.read(chunk)) > 0) target.write(chunk, 0, read);
                    } finally {
                        input.close();
                    }
                }
                target.closeEntry();
            }
        } finally {
            target.close();
            zip.close();
        }
    }

    private static void check(String name, boolean condition) {
        checks++;
        if (condition) {
            System.out.println("  ok   " + name);
        } else {
            failures++;
            System.out.println("  FAIL " + name);
        }
    }
}
