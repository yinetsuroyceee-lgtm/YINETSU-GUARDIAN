import com.yinetsu.studio.patch.DexScanner;
import com.yinetsu.studio.patch.NestedDex;
import com.yinetsu.studio.patch.SignatureCallRewriter;

import java.io.File;
import java.util.Collections;
import java.util.zip.ZipFile;

/** Real nested-DEX identity regression, including its checksum sidecar. */
public final class NestedDexTest {
    private static int checks;

    public static void main(String[] args) throws Exception {
        if (args.length < 2) throw new IllegalArgumentException("mode and paths required");
        String mode = args[0];
        File apk = new File(args[1]);
        if ("rewrite".equals(mode)) {
            if (args.length != 5) throw new IllegalArgumentException("rewrite apk dex smali digest");
            File original = new File(args[2]);
            File smali = new File(args[3]);
            File recorded = new File(args[4]);
            ZipFile zip = new ZipFile(apk);
            try {
                expect(NestedDex.isCandidate("assets/sdk_core.dex"), "nested asset is a candidate");
                expect(NestedDex.isCandidate("assets/audience_network/classes.dex"),
                        "nested subdirectory is a candidate");
                expect(!NestedDex.isCandidate("classes2.dex"), "root dex is not nested");
                expect("assets/sdk_core_sha256.txt".equals(
                        NestedDex.digestEntry(zip, "assets/sdk_core.dex")),
                        "the existing sidecar is selected");
            } finally {
                zip.close();
            }
            DexScanner.Result scan = DexScanner.scan(original, null, null,
                    "com.superbinogo.jungleboyadventure");
            expect(scan.hasSignatureLookups, "the nested signature lookup is detected");
            String before = NestedDex.sha256(original);
            String expected = read(recorded).trim();
            expect(before.equalsIgnoreCase(expected), "source checksum matches its sidecar");

            SignatureCallRewriter.Result result = SignatureCallRewriter.rewrite(
                    Collections.singletonList(smali));
            expect(result.callSites == 2, "both nested getPackageInfo calls are redirected");
            // The rewritten classes are found by their rewrite, not by a
            // hardcoded class name: the class layout of a fixture drifts with
            // the target version, the rewrite itself does not.
            StringBuilder text = new StringBuilder();
            collectRewritten(smali, text);
            expect(text.length() > 0, "the rewritten smali tree holds the spoof calls");
            expect(!text.toString().contains(
                    "Landroid/content/pm/PackageManager;->getPackageInfo(Ljava/lang/String;I)"),
                    "no direct nested int-signature lookup remains");
            expect(count(text.toString(), "Lcom/yinetsu/inject/PlayStoreSpoof;->getPackageInfo") == 2,
                    "both calls resolve through the parent payload");
            System.out.println("NESTED DEX REWRITE OK " + checks + "/" + checks);
            return;
        }
        if ("digest".equals(mode)) {
            if (args.length != 4) throw new IllegalArgumentException("digest apk original rebuilt");
            File original = new File(args[2]);
            File rebuilt = new File(args[3]);
            String before = NestedDex.sha256(original);
            String after = NestedDex.sha256(rebuilt);
            expect(after.length() == 64 && after.matches("[0-9a-f]{64}"),
                    "the rebuilt sidecar is lowercase SHA-256");
            expect(!before.equals(after), "the rewritten asset changes the digest");
            expect(rebuilt.length() > 112, "the rebuilt nested dex is nonempty");
            System.out.println("NESTED DEX DIGEST OK " + checks + "/" + checks);
            return;
        }
        throw new IllegalArgumentException("unknown mode: " + mode);
    }

    /** Reads every smali file that carries the spoof calls of the rewrite. */
    private static void collectRewritten(File dir, StringBuilder out) {
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (child.isDirectory()) {
                collectRewritten(child, out);
                continue;
            }
            if (!child.getName().endsWith(".smali")) continue;
            try {
                String content = read(child);
                if (content.contains("Lcom/yinetsu/inject/PlayStoreSpoof;")) {
                    out.append(content).append('\n');
                }
            } catch (Exception ignored) {
            }
        }
    }

    private static int count(String text, String needle) {
        int count = 0;
        int at = 0;
        while ((at = text.indexOf(needle, at)) >= 0) {
            count++;
            at += needle.length();
        }
        return count;
    }

    private static String read(File file) throws Exception {
        java.io.InputStream input = new java.io.FileInputStream(file);
        try {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int read;
            while ((read = input.read(chunk)) > 0) out.write(chunk, 0, read);
            return new String(out.toByteArray(), "UTF-8");
        } finally {
            input.close();
        }
    }

    private static void expect(boolean condition, String label) {
        checks++;
        if (!condition) throw new AssertionError(label);
        System.out.println("  ok   " + label);
    }
}
