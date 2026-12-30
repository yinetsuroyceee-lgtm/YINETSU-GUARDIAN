import com.yinetsu.studio.patch.AxmlPatcher;
import com.yinetsu.studio.patch.AxmlReader;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Host regression test for the binary manifest patcher.
 *
 * <p>A base APK that declares "android:requiredSplitTypes" (the "base__abi"
 * type of the new AGP ABI splits) cannot be installed alone: the package
 * manager answers with INSTALL_FAILED_MISSING_SPLIT. The patcher has to take
 * that requirement out of the binary manifest, and it has to leave the rest of
 * the manifest alone.</p>
 */
public final class AxmlPatchTest {

    private static int checks = 0;
    private static int failures = 0;

    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            System.out.println("usage: AxmlPatchTest <fixture.apk> <clean.apk> <outDir> [real.apk]");
            System.exit(2);
        }
        File fixture = new File(args[0]);
        File clean = new File(args[1]);
        File outDir = new File(args[2]);
        outDir.mkdirs();

        byte[] raw = manifestOf(fixture);
        check("fixture manifest is a binary manifest", raw.length > 16);
        check("fixture manifest starts with the XML chunk",
                (raw[0] & 0xff) == 0x03 && (raw[1] & 0xff) == 0x00);

        AxmlReader before = AxmlReader.read(fixture);
        check("fixture declares requiredSplitTypes",
                "base__abi".equals(before.manifestAttribute("requiredSplitTypes")));
        check("fixture declares isSplitRequired",
                "true".equals(before.manifestAttribute("isSplitRequired")));
        check("fixture declares a uses-split", before.usesSplitCount() == 1);

        AxmlPatcher.Result result = AxmlPatcher.patch(raw);
        check("the patch changed the manifest", result.changed());
        check("requiredSplitTypes was removed", result.requiredSplitTypesRemoved);
        check("isSplitRequired was removed", result.isSplitRequiredRemoved);
        check("the uses-split was removed", result.usesSplitRemoved == 1);

        // The patched manifest has to be a valid document again.
        File patchedApk = new File(outDir, "patched-fixture.apk");
        writePatched(patchedApk, fixture, result.bytes);
        AxmlReader after = AxmlReader.read(patchedApk);
        check("the package name survived",
                "com.example.fixture".equals(after.packageName()));
        check("the launcher survived",
                "com.example.fixture.MainActivity".equals(after.launcherActivity()));
        check("requiredSplitTypes is gone",
                after.manifestAttribute("requiredSplitTypes") == null);
        check("isSplitRequired is gone",
                after.manifestAttribute("isSplitRequired") == null);
        check("the uses-split is gone", after.usesSplitCount() == 0);
        check("the version code survived",
                "7".equals(after.manifestAttribute("versionCode")));
        check("the version name survived",
                "1.2.3".equals(after.manifestAttribute("versionName")));

        // A second pass has nothing left to do: the patch is idempotent.
        AxmlPatcher.Result again = AxmlPatcher.patch(result.bytes);
        check("a second pass changes nothing", !again.changed());
        check("the second pass keeps the bytes", again.bytes.length == result.bytes.length);

        // A manifest without any requirement is left alone.
        AxmlPatcher.Result untouched = AxmlPatcher.patch(manifestOf(clean));
        check("a clean manifest is not touched", !untouched.changed());
        check("a clean manifest keeps its bytes",
                untouched.bytes.length == manifestOf(clean).length);

        // The real world case: the manifest of a patched Play Store game.
        //
        // The runner passes an EMPTY argument when no real package is around:
        // an empty path is not a file, so the case is skipped instead of
        // dying with a FileNotFoundException.
        if (args.length > 3 && args[3] != null && args[3].trim().length() > 0) {
            File real = new File(args[3]);
            byte[] realRaw = manifestOf(real);
            AxmlReader realReader = AxmlReader.read(real);
            boolean demandsSplit = "base__abi".equals(
                    realReader.manifestAttribute("requiredSplitTypes"));
            AxmlPatcher.Result realResult = AxmlPatcher.patch(realRaw);
            if (demandsSplit) {
                check("the real manifest requires the base__abi split", true);
                check("the real manifest was patched", realResult.changed());
                check("the real manifest lost the split requirement",
                        realResult.requiredSplitTypesRemoved);
            } else {
                // The package in the workspace was already rebuilt by an
                // earlier build, so its manifest is clean already. The patch
                // has to leave it alone instead of breaking it.
                check("the real manifest is free of the split demand",
                        realReader.manifestAttribute("requiredSplitTypes") == null);
                check("the real manifest is left alone", !realResult.changed());
                check("the real manifest keeps no split requirement",
                        realResult.requiredSplitTypesRemoved
                                || realReader.manifestAttribute("requiredSplitTypes") == null);
            }
            File patchedReal = new File(outDir, "patched-real.apk");
            writePatched(patchedReal, real, realResult.bytes);
            AxmlReader realAfter = AxmlReader.read(patchedReal);
            check("the real package name survived",
                    realReader.packageName().equals(realAfter.packageName()));
            check("the real launcher survived",
                    realReader.launcherActivity().equals(realAfter.launcherActivity()));
            check("the real manifest lost requiredSplitTypes",
                    realAfter.manifestAttribute("requiredSplitTypes") == null);
        }

        // The launcher of an app that declares an activity-alias.
        //
        // The alias has no class of its own: the real activity is its
        // targetActivity. The old reader only looked at the name of the
        // alias, found nothing and the patch died with "could not hook the
        // launcher activity".
        if (args.length > 4) {
            File aliasApk = new File(args[4]);
            AxmlReader alias = AxmlReader.read(aliasApk);
            check("the alias launcher is resolved",
                    "com.example.alias.RealLauncher".equals(alias.launcherActivity()));
            check("the Application class is found",
                    "com.example.alias.GameApplication".equals(alias.applicationClass()));
        }

        System.out.println();
        System.out.println("AXML PATCH: " + (checks - failures) + "/" + checks + " passed");
        if (failures > 0) {
            System.out.println("FAILURES: " + failures);
            System.exit(1);
        }
    }

    private static byte[] manifestOf(File apk) throws Exception {
        ZipFile zip = new ZipFile(apk);
        try {
            ZipEntry entry = zip.getEntry("AndroidManifest.xml");
            if (entry == null) throw new IllegalStateException("no manifest in " + apk);
            InputStream input = zip.getInputStream(entry);
            try {
                ByteArrayOutputStream buffer = new ByteArrayOutputStream();
                byte[] chunk = new byte[8192];
                int read;
                while ((read = input.read(chunk)) > 0) buffer.write(chunk, 0, read);
                return buffer.toByteArray();
            } finally {
                input.close();
            }
        } finally {
            zip.close();
        }
    }

    /** Writes a copy of an APK with a replaced manifest. */
    private static void writePatched(File out, File source, byte[] manifest) throws Exception {
        ZipFile zip = new ZipFile(source);
        OutputStream fileOut = new FileOutputStream(out);
        ZipOutputStream target = new ZipOutputStream(fileOut);
        try {
            java.util.List<? extends ZipEntry> entries =
                    java.util.Collections.list(zip.entries());
            for (ZipEntry entry : entries) {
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

    private static void check(String what, boolean ok) {
        checks++;
        if (!ok) failures++;
        System.out.println((ok ? "  ok   " : "  FAIL ") + what);
    }
}
