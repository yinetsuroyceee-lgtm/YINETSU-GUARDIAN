import com.yinetsu.studio.patch.DexScanner;
import com.yinetsu.studio.patch.SignatureCallRewriter;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Host regression test for the fast patch flow.
 *
 * <p>The patcher used to disassemble and rebuild every dex of the target, so a
 * Play Store game with ten dex files spent fourteen minutes at 55%. The flow
 * is now: scan the dex tables, disassemble only the dex files that really
 * change, rewrite them and copy the rest byte for byte.</p>
 *
 * <p>The runner script builds a real multi dex package with the real smali and
 * baksmali tools, so the decisions of the scanner and the rewrite are tested
 * against real dex files.</p>
 */
public final class PatchFlowTest {

    private static int checks = 0;
    private static int failures = 0;

    public static void main(String[] args) throws Exception {
        File work = new File(args.length > 0 ? args[0] : ".");
        File dex = new File(work, "dex");
        File smali = new File(work, "smali");

        // 1. The scanner decides what has to be rebuilt.
        DexScanner.Result plain = DexScanner.scan(new File(dex, "classes.dex"), "Lcom/example/Launcher;");
        check("the dex without the launcher stays untouched", !plain.needsRebuild(true));
        check("the dex without a signature lookup is not touched", !plain.hasSignatureLookups);

        DexScanner.Result launcher = DexScanner.scan(new File(dex, "classes2.dex"), "Lcom/example/Launcher;");
        check("the dex with the launcher is rebuilt", launcher.needsRebuild(false));
        check("the launcher was found", launcher.hasLauncher);

        DexScanner.Result checker = DexScanner.scan(new File(dex, "classes3.dex"), "Lcom/example/Launcher;");
        check("the dex with the signature lookup is rebuilt", checker.needsRebuild(true));
        check("the signature lookup was found", checker.hasSignatureLookups);

        // 2. Only the dex files that change are disassembled, and the signature
        //    lookups inside them are redirected to the spoof.
        List<File> touched = new ArrayList<>();
        touched.add(new File(smali, "classes2"));
        touched.add(new File(smali, "classes3"));
        SignatureCallRewriter.Result rewrite = SignatureCallRewriter.rewrite(touched);
        check("both lookups were redirected", rewrite.callSites == 2);
        check("both files were touched", rewrite.files == 2);

        // 3. The smali that was rewritten still says what it has to say.
        String second = readText(new File(smali, "classes2/com/example/Launcher.smali"));
        check("the launcher call points at the stub",
                second.contains("Lcom/yinetsu/inject/PlayStoreSpoof;->getPackageInfo"));
        String third = readText(new File(smali, "classes3/com/example/Checker.smali"));
        check("the installer call points at the stub",
                third.contains("Lcom/yinetsu/inject/PlayStoreSpoof;->getInstallerPackageName"));

        if (failures > 0) {
            System.out.println("PATCH FLOW FAILED: " + failures + " of " + checks + " checks");
            System.exit(1);
        }
        System.out.println("PATCH FLOW OK " + checks + "/" + checks);
    }

    private static String readText(File file) throws Exception {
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
