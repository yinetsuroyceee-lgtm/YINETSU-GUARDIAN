import com.yinetsu.studio.patch.PlayWallGuard;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Host regression test against a REAL Play Store game (5.8.7).
 *
 * <p>The fixture of the play wall test is a hand written smali. This test
 * runs the guard over the smali of a real game that carries the Play App
 * Integrity library and proves that the two vectors that opened the Play
 * Store are really gone:</p>
 *
 * <ul>
 *   <li>the licensing handshake ({@code checkLicense}) — the Play Store
 *       answered "not licensed" and the bundle carried the PAYWALL_INTENT;</li>
 *   <li>the signature check ({@code verifyIntegrity}) — the patched build
 *       carries the Yinetsu key, so the check threw SignatureTamperedException
 *       and the game fell back to the Play Store.</li>
 * </ul>
 *
 * <p>The real tree is COPIED first: the test never writes into the captured
 * analysis folder.</p>
 */
public final class PlayWallRealAppTest {

    private static int checks = 0;
    private static int failures = 0;

    public static void main(String[] args) throws Exception {
        File source = new File(args.length > 0 ? args[0] : "");
        if (!source.isDirectory()) {
            System.out.println("PLAY WALL REAL APP SKIPPED (no decoded tree)");
            return;
        }
        File work = new File(System.getProperty("java.io.tmpdir"),
                "yinetsu-play-wall-real-" + System.nanoTime());
        work.mkdirs();
        try {
            List<File> smaliDirs = new ArrayList<>();
            File[] children = source.listFiles();
            if (children != null) {
                for (File child : children) {
                    if (!child.isDirectory() || !child.getName().startsWith("smali")) continue;
                    File copy = new File(work, child.getName());
                    copyTree(child, copy);
                    smaliDirs.add(copy);
                }
            }
            if (smaliDirs.isEmpty()) {
                System.out.println("PLAY WALL REAL APP SKIPPED (no smali tree)");
                return;
            }

            PlayWallGuard.Result result = PlayWallGuard.apply(smaliDirs);
            check("the guard found the library of the real game", result.methods > 0);
            check("the licensing handshake was taken out",
                    result.notes.contains("checkLicense"));
            check("the signature check was taken out",
                    result.notes.contains("verifyIntegrity"));

            // The methods themselves must be neutralized in the copied tree.
            boolean handshakeNeutralized = false;
            boolean signatureNeutralized = false;
            boolean signatureComparisonNeutralized = false;
            boolean paywallNeutralized = false;
            boolean paywallLambdaNeutralized = false;
            boolean startupBootstrapIntact = false;
            boolean applicationCallsBootstrap = false;
            boolean directPaywallSendRemoved = true;
            boolean activityLambdaNeutralized = false;
            boolean activityExitNeutralized = false;
            boolean activityTaskExitNeutralized = false;
            for (File dir : smaliDirs) {
                File client = new File(dir, "com/pairip/licensecheck/LicenseClient.smali");
                if (client.isFile()) {
                    String text = readText(client);
                    handshakeNeutralized |= methodOnlyReturns(text, "checkLicense");
                    paywallNeutralized |= methodOnlyReturns(text, "startPaywallActivity");
                    paywallLambdaNeutralized |= methodOnlyReturns(
                            text, "lambda$startPaywallActivity$0");
                }
                File signature = new File(dir, "com/pairip/SignatureCheck.smali");
                if (signature.isFile()) {
                    String text = readText(signature);
                    signatureNeutralized |= methodOnlyReturns(text, "verifyIntegrity");
                    signatureComparisonNeutralized |= methodBody(text, "verifySignatureMatches")
                            .contains("const/4 v0, 0x1");
                }
                File startup = new File(dir, "com/pairip/StartupLauncher.smali");
                if (startup.isFile()) {
                    String body = methodBody(readText(startup), "launch");
                    startupBootstrapIntact |= body.contains(
                            "Lcom/pairip/VMRunner;->invoke(Ljava/lang/String;"
                            + "[Ljava/lang/Object;)Ljava/lang/Object;");
                }
                File application = new File(dir,
                        "com/superbinogo/jungleboyadventure/BinoApplication.smali");
                if (application.isFile()) {
                    applicationCallsBootstrap |= readText(application).contains(
                            "Lcom/pairip/StartupLauncher;->launch()V");
                }
                File activity = new File(dir, "com/pairip/licensecheck/LicenseActivity.smali");
                if (activity.isFile()) {
                    String text = readText(activity);
                    if (text.contains("Landroid/app/PendingIntent;->send(")) {
                        directPaywallSendRemoved = false;
                    }
                    activityLambdaNeutralized |= methodOnlyReturns(
                            text, "lambda$showPaywallAndCloseApp$0");
                    activityExitNeutralized |= methodOnlyReturns(text, "exitApp");
                    activityTaskExitNeutralized |= methodOnlyReturns(text, "closeAllTasks");
                }
            }
            check("the handshake of the real game no longer runs", handshakeNeutralized);
            check("the paywall of the real game never starts", paywallNeutralized);
            check("the synthetic paywall of the real game never starts", paywallLambdaNeutralized);
            check("the signature check of the real game never throws", signatureNeutralized);
            check("the direct signature comparison of the real game passes",
                    signatureComparisonNeutralized);
            check("the PAIRIP VM bootstrap still initializes protected strings",
                    startupBootstrapIntact);
            check("the real Application still invokes the PAIRIP VM bootstrap",
                    applicationCallsBootstrap);
            check("the real R8 paywall lambda cannot send its PendingIntent",
                    directPaywallSendRemoved);
            check("the real activity paywall lambda only returns", activityLambdaNeutralized);
            check("the real activity cannot exit the process", activityExitNeutralized);
            check("the real activity cannot clear every task", activityTaskExitNeutralized);
        } finally {
            deleteTree(work);
        }
        if (failures > 0) {
            System.out.println("PLAY WALL REAL APP FAILED: " + failures + " of " + checks + " checks");
            System.exit(1);
        }
        System.out.println("PLAY WALL REAL APP OK " + checks + "/" + checks);
    }

    /** True when the method body does nothing but return. */
    private static boolean methodOnlyReturns(String source, String name) {
        String body = methodBody(source, name);
        if (body.isEmpty()) return false;
        if (!body.contains("return-void")) return false;
        return !body.contains("invoke-");
    }

    /** The body of one method of a smali file. */
    private static String methodBody(String source, String name) {
        String[] lines = source.split("\n");
        StringBuilder body = new StringBuilder();
        boolean inside = false;
        for (String line : lines) {
            if (!inside) {
                if (line.startsWith(".method") && line.contains(name + "(")) inside = true;
                continue;
            }
            if (line.startsWith(".end method")) break;
            body.append(line).append('\n');
        }
        return body.toString();
    }

    private static void copyTree(File source, File target) throws IOException {
        target.mkdirs();
        File[] children = source.listFiles();
        if (children == null) return;
        for (File child : children) {
            File copy = new File(target, child.getName());
            if (child.isDirectory()) {
                copyTree(child, copy);
            } else if (child.getName().endsWith(".smali")) {
                writeText(copy, readText(child));
            }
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

    private static String readText(File file) {
        try {
            InputStream input = new FileInputStream(file);
            try {
                java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
                byte[] chunk = new byte[8192];
                int read;
                while ((read = input.read(chunk)) > 0) buffer.write(chunk, 0, read);
                return new String(buffer.toByteArray(), "UTF-8");
            } finally {
                input.close();
            }
        } catch (IOException failure) {
            return "";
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
