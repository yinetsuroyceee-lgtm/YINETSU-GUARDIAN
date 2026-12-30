import com.yinetsu.studio.patch.DexScanner;

import java.io.File;

/**
 * Host regression test for the dex scanner.
 *
 * <p>The patcher used to disassemble and rebuild every dex of the target, so a
 * Play Store game with ten dex files spent fourteen minutes at 55%. The
 * scanner reads the dex tables directly and decides which dex files really
 * have to change.</p>
 *
 * <p>The sample dex files are built by the runner script with the real smali
 * tool, so the scanner is tested against real dex, not against a mock.</p>
 */
public final class DexScannerTest {

    private static int checks = 0;
    private static int failures = 0;

    public static void main(String[] args) throws Exception {
        File sample = new File(args.length > 0 ? args[0] : "sample.dex");
        File plain = new File(args.length > 1 ? args[1] : "plain.dex");
        File payload = new File(args.length > 2 ? args[2] : "payload.dex");
        File pairipOnly = new File(args.length > 3 ? args[3] : "pairip-only.dex");

        if (sample.isFile()) {
            DexScanner.Result result = DexScanner.scan(sample, "Lcom/example/Launcher;");
            check("the launcher class is found", result.hasLauncher);
            check("the signature lookups are found", result.hasSignatureLookups);
            check("the classes are counted", result.classCount == 2);
            check("the methods are counted", result.methodCount > 0);
            check("a dex with the launcher is rebuilt", result.needsRebuild(true));
            check("a dex with the launcher is rebuilt without the spoof",
                    result.needsRebuild(false));

            DexScanner.Result other = DexScanner.scan(sample, "Lcom/example/Nothing;");
            check("a wrong launcher is not found", !other.hasLauncher);
            check("the signature lookups do not depend on the launcher",
                    other.hasSignatureLookups);
        }

        if (plain.isFile()) {
            DexScanner.Result result = DexScanner.scan(plain, "Lcom/example/Launcher;");
            check("a dex without the launcher stays untouched", !result.hasLauncher);
            check("a dex without a signature lookup stays untouched",
                    !result.hasSignatureLookups);
            check("an untouched dex is not rebuilt", !result.needsRebuild(true));
            check("a target dex is not payload-only", !result.payloadOnly);
        }

        if (payload.isFile()) {
            DexScanner.Result result = DexScanner.scan(payload, null);
            check("the payload classes are found", result.hasPayload);
            check("a dex with the payload is rebuilt", result.needsRebuild(false));
            check("the injected dex is payload-only", result.payloadOnly);
        }

        if (pairipOnly.isFile()) {
            DexScanner.Result result = DexScanner.scan(pairipOnly, null);
            check("any PAIRIP package marks the dex for the wall pass", result.hasPairip);
            check("a PAIRIP-only variant dex is rebuilt", result.needsRebuild(false));
        }

        if (failures > 0) {
            System.out.println("DEX SCANNER FAILED: " + failures + " of " + checks + " checks");
            System.exit(1);
        }
        System.out.println("DEX SCANNER OK " + checks + "/" + checks);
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
