import com.yinetsu.studio.patch.PlayStoreProvenance;
import com.yinetsu.studio.patch.SignatureCallRewriter;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Host regression test for the Play Store identity spoof.
 *
 * <p>A Play Store app is signed by the Play App Signing key. The patched
 * package is signed with the Yinetsu key, so the app looks at itself and sees
 * a stranger: the checks behind the "install this from Play Store" wall trip.
 * The patcher captures the original certificate and redirects the signature
 * lookups of the target to a stub that answers with it.</p>
 *
 * <p>This test covers the two halves of that: the smali rewrite that moves the
 * calls, and the generated origin class that carries the certificate.</p>
 */
public final class PlayStoreSpoofTest {

    private static int checks = 0;
    private static int failures = 0;

    public static void main(String[] args) throws Exception {
        File work = new File(args.length > 0 ? args[0]
                : System.getProperty("java.io.tmpdir") + "/yinetsu-playstore-spoof-test", "work");
        deleteTree(work);
        work.mkdirs();

        testRewritePackageInfo(work);
        testRewritePackageInfoFlags(work);
        testRewriteRange(work);
        testRewriteInstaller(work);
        testLeavesOtherCalls(work);
        testSkipsThePayload(work);
        testCountsTheCallSites(work);
        testOriginSmaliShape();
        testOriginSmaliHexRoundTrip();
        testOriginSmaliEmpty();
        testModernPayloadContract();

        deleteTree(work);
        if (failures > 0) {
            System.out.println("PLAY STORE SPOOF FAILED: " + failures + " of " + checks + " checks");
            System.exit(1);
        }
        System.out.println("PLAY STORE SPOOF OK " + checks + "/" + checks);
    }

    /* --------------------------------------------------------------- rewrite */

    private static void testRewritePackageInfo(File work) throws IOException {
        File dir = new File(work, "rewrite-package-info");
        File file = new File(dir, "Probe.smali");
        writeText(file, sample("    invoke-virtual {p1, p2, p3}, Landroid/content/pm/PackageManager;"
                + "->getPackageInfo(Ljava/lang/String;I)Landroid/content/pm/PackageInfo;\n"));
        SignatureCallRewriter.Result result = SignatureCallRewriter.rewrite(
                Collections.singletonList(dir));
        String source = readText(file);
        check("package info call is redirected",
                source.contains("invoke-static {p1, p2, p3}, Lcom/yinetsu/inject/PlayStoreSpoof;"
                        + "->getPackageInfo(Landroid/content/pm/PackageManager;Ljava/lang/String;I)"
                        + "Landroid/content/pm/PackageInfo;"));
        check("the platform call is gone",
                !source.contains("Landroid/content/pm/PackageManager;->getPackageInfo"));
        check("one call site was counted", result.callSites == 1);
        check("the kind was recorded", result.kinds.contains("getPackageInfo"));
    }

    private static void testRewriteRange(File work) throws IOException {
        File dir = new File(work, "rewrite-range");
        File file = new File(dir, "Probe.smali");
        writeText(file, sample("    invoke-virtual/range {v0 .. v2}, Landroid/content/pm/PackageManager;"
                + "->getPackageInfo(Ljava/lang/String;I)Landroid/content/pm/PackageInfo;\n"));
        SignatureCallRewriter.rewrite(Collections.singletonList(dir));
        String source = readText(file);
        check("a register range keeps its range",
                source.contains("invoke-static/range {v0 .. v2}, Lcom/yinetsu/inject/PlayStoreSpoof;"));
        check("the range call is gone",
                !source.contains("invoke-virtual/range {v0 .. v2}, Landroid/content/pm/PackageManager;"));
    }

    private static void testRewritePackageInfoFlags(File work) throws IOException {
        File dir = new File(work, "rewrite-package-info-flags");
        File file = new File(dir, "Probe.smali");
        writeText(file, sample("    invoke-virtual {p1, p2, p3}, Landroid/content/pm/PackageManager;"
                + "->getPackageInfo(Ljava/lang/String;"
                + "Landroid/content/pm/PackageManager$PackageInfoFlags;)"
                + "Landroid/content/pm/PackageInfo;\n"));
        SignatureCallRewriter.Result result = SignatureCallRewriter.rewrite(
                Collections.singletonList(dir));
        String source = readText(file);
        check("the Android 13 package info call is redirected",
                source.contains("invoke-static {p1, p2, p3}, Lcom/yinetsu/inject/PlayStoreSpoof33;"
                        + "->getPackageInfo(Landroid/content/pm/PackageManager;Ljava/lang/String;"
                        + "Landroid/content/pm/PackageManager$PackageInfoFlags;)"
                        + "Landroid/content/pm/PackageInfo;"));
        check("the platform PackageInfoFlags call is gone",
                !source.contains("Landroid/content/pm/PackageManager;->getPackageInfo"));
        check("the PackageInfoFlags call was counted", result.callSites == 1);
    }

    private static void testRewriteInstaller(File work) throws IOException {
        File dir = new File(work, "rewrite-installer");
        File file = new File(dir, "Probe.smali");
        writeText(file, sample("    invoke-virtual {p1, p2}, Landroid/content/pm/PackageManager;"
                + "->getInstallerPackageName(Ljava/lang/String;)Ljava/lang/String;\n"));
        SignatureCallRewriter.Result result = SignatureCallRewriter.rewrite(
                Collections.singletonList(dir));
        String source = readText(file);
        check("the installer lookup is redirected",
                source.contains("invoke-static {p1, p2}, Lcom/yinetsu/inject/PlayStoreSpoof;"
                        + "->getInstallerPackageName(Landroid/content/pm/PackageManager;"
                        + "Ljava/lang/String;)Ljava/lang/String;"));
        check("the installer kind was recorded", result.kinds.contains("getInstallerPackageName"));
    }

    private static void testLeavesOtherCalls(File work) throws IOException {
        File dir = new File(work, "rewrite-other");
        File file = new File(dir, "Probe.smali");
        String other = "    invoke-virtual {p1, p2}, Landroid/content/pm/PackageManager;"
                + "->getApplicationInfo(Ljava/lang/String;I)Landroid/content/pm/ApplicationInfo;\n";
        writeText(file, sample(other));
        SignatureCallRewriter.Result result = SignatureCallRewriter.rewrite(
                Collections.singletonList(dir));
        String source = readText(file);
        check("other package manager calls stay", source.contains(other.trim()));
        check("nothing was counted", result.callSites == 0);
        check("no file was touched", result.files == 0);
    }

    private static void testSkipsThePayload(File work) throws IOException {
        File dir = new File(work, "rewrite-payload");
        File file = new File(dir, "com/yinetsu/inject/Probe.smali");
        file.getParentFile().mkdirs();
        String call = "    invoke-virtual {p1, p2, p3}, Landroid/content/pm/PackageManager;"
                + "->getPackageInfo(Ljava/lang/String;I)Landroid/content/pm/PackageInfo;\n";
        writeText(file, sample(call));
        SignatureCallRewriter.Result result = SignatureCallRewriter.rewrite(
                Collections.singletonList(dir));
        String source = readText(file);
        check("the payload is never rewritten", source.contains(call.trim()));
        check("the payload is not counted", result.callSites == 0);
    }

    private static void testCountsTheCallSites(File work) throws IOException {
        File dir = new File(work, "rewrite-count");
        File first = new File(dir, "A.smali");
        File second = new File(dir, "B.smali");
        String call = "    invoke-virtual {p1, p2, p3}, Landroid/content/pm/PackageManager;"
                + "->getPackageInfo(Ljava/lang/String;I)Landroid/content/pm/PackageInfo;\n";
        writeText(first, sample(call));
        writeText(second, sample(call + call));
        SignatureCallRewriter.Result result = SignatureCallRewriter.rewrite(
                Collections.singletonList(dir));
        check("every call site is counted", result.callSites == 3);
        check("both files are counted", result.files == 2);
    }

    /* --------------------------------------------------------------- origin */

    private static void testOriginSmaliShape() {
        byte[] certificate = new byte[512];
        for (int index = 0; index < certificate.length; index++) certificate[index] = (byte) index;
        PlayStoreProvenance.Origin origin = new PlayStoreProvenance.Origin(
                "com.example.game", "com.android.vending", certificate,
                PlayStoreProvenance.sha256(certificate), true, "installed", 2);
        String smali = PlayStoreProvenance.buildOriginSmali(origin);
        check("the class is public and final",
                smali.startsWith(".class public final Lcom/yinetsu/inject/PlayStoreOrigin;"));
        check("the certificate method exists",
                smali.contains(".method public static certHex()Ljava/lang/String;"));
        check("the installer method exists",
                smali.contains(".method public static installer()Ljava/lang/String;"));
        check("the package method exists",
                smali.contains(".method public static packageName()Ljava/lang/String;"));
        check("the digest method exists",
                smali.contains(".method public static certSha256()Ljava/lang/String;"));
        check("the installer is inside the class",
                smali.contains("\"com.android.vending\""));
        check("the package is inside the class",
                smali.contains("\"com.example.game\""));
        check("the digest is inside the class",
                smali.contains("\"" + PlayStoreProvenance.sha256(certificate) + "\""));
        check("the class has a constructor",
                smali.contains(".method public constructor <init>()V"));
    }

    private static void testOriginSmaliHexRoundTrip() {
        byte[] certificate = new byte[900];
        for (int index = 0; index < certificate.length; index++) {
            certificate[index] = (byte) ((index * 7) ^ 0x5A);
        }
        String hex = PlayStoreProvenance.hex(certificate);
        PlayStoreProvenance.Origin origin = new PlayStoreProvenance.Origin(
                "com.example.game", "com.android.vending", certificate,
                PlayStoreProvenance.sha256(certificate), true, "installed", 0);
        String smali = PlayStoreProvenance.buildOriginSmali(origin);
        check("the certificate is cut into pieces", countOccurrences(smali, "const-string") >= 3);
        check("the pieces rebuild the certificate", extractStrings(smali, "certHex").equals(hex));
        check("the hex is the certificate", hex.length() == certificate.length * 2);
        check("certificate chunks call concat as an instance method",
                smali.contains("invoke-virtual {v0, v1}, Ljava/lang/String;"
                        + "->concat(Ljava/lang/String;)Ljava/lang/String;"));
        check("certificate chunks never emit the verifier-breaking static concat",
                !smali.contains("invoke-static {v0, v1}, Ljava/lang/String;"
                        + "->concat(Ljava/lang/String;)Ljava/lang/String;"));
    }

    private static void testOriginSmaliEmpty() {
        PlayStoreProvenance.Origin origin = new PlayStoreProvenance.Origin(
                "com.example.game", "", null, "", false, "", 0);
        String smali = PlayStoreProvenance.buildOriginSmali(origin);
        check("an unknown origin still builds", smali.contains("certHex()Ljava/lang/String;"));
        check("an unknown installer falls back to the play store",
                smali.contains("\"com.android.vending\""));
    }

    private static void testModernPayloadContract() throws IOException {
        File api33 = new File("payload/src/com/yinetsu/inject/PlayStoreSpoof33.java");
        File api30 = new File("payload/src/com/yinetsu/inject/PlayStoreSpoof30.java");
        check("the API 33 payload helper exists", api33.isFile());
        String flags = readText(api33);
        check("the API 33 helper preserves flag bits",
                flags.contains("flags.getValue()") && flags.contains("PackageInfoFlags.of"));
        check("the API 33 helper applies the original identity",
                flags.contains("PlayStoreSpoof.applyOriginal"));
        String installSource = readText(api30);
        check("install source constructors accept SigningInfo",
                installSource.contains("type == SigningInfo.class"));
        check("install source constructors preserve package source",
                installSource.contains("template.getPackageSource()"));
        check("install source no longer requires three strings",
                !installSource.contains("types.length != 3"));
    }

    /* --------------------------------------------------------------- helpers */

    private static String sample(String body) {
        return ".class public Lcom/example/Probe;\n"
                + ".super Ljava/lang/Object;\n\n"
                + ".method public check(Landroid/content/pm/PackageManager;)V\n"
                + "    .registers 4\n"
                + body
                + "    return-void\n"
                + ".end method\n";
    }

    /** Pulls the constant strings of one method back out of the generated smali. */
    private static String extractStrings(String smali, String method) {
        StringBuilder builder = new StringBuilder();
        boolean inside = false;
        for (String line : smali.split("\n")) {
            if (line.contains(".method public static " + method + "()")) {
                inside = true;
                continue;
            }
            if (inside && line.startsWith(".end method")) break;
            if (!inside) continue;
            int start = line.indexOf("const-string v");
            if (start < 0) continue;
            int first = line.indexOf('"', start);
            int last = line.lastIndexOf('"');
            if (first < 0 || last <= first) continue;
            builder.append(line.substring(first + 1, last));
        }
        return builder.toString();
    }

    private static int countOccurrences(String haystack, String needle) {
        int count = 0;
        int index = haystack.indexOf(needle);
        while (index >= 0) {
            count++;
            index = haystack.indexOf(needle, index + needle.length());
        }
        return count;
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

    private static String readText(File file) throws IOException {
        java.io.InputStream input = new java.io.FileInputStream(file);
        try {
            java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int read;
            while ((read = input.read(chunk)) > 0) buffer.write(chunk, 0, read);
            return new String(buffer.toByteArray(), "UTF-8");
        } finally {
            input.close();
        }
    }

    private static void writeText(File file, String value) throws IOException {
        file.getParentFile().mkdirs();
        OutputStream output = new FileOutputStream(file);
        try {
            output.write(value.getBytes("UTF-8"));
        } finally {
            output.close();
        }
    }

    private static void deleteTree(File file) {
        if (file == null || !file.exists()) return;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) deleteTree(child);
            }
        }
        file.delete();
    }
}
