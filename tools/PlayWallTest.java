import com.yinetsu.studio.patch.PlayWallGuard;
import com.yinetsu.studio.patch.SignatureCallRewriter;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Collections;

/**
 * Host regression test for the Play Store wall.
 *
 * <p>A patched Play Store game carries the Play App Integrity library
 * (PAIRIP). It asks the Play Store whether the package is the one Google
 * published, the Play Store answers "not licensed" because the package is
 * signed with the Yinetsu key, and the library puts up the "Get this game
 * from Play" screen and kills the app afterwards.</p>
 *
 * <p>This test covers the two halves of the fix: the licensing library is
 * taken out of the smali of the target, and the modern "who installed me"
 * lookup is redirected to the spoof, so the local installer check of the
 * library passes as well.</p>
 */
public final class PlayWallTest {

    private static int checks = 0;
    private static int failures = 0;

    public static void main(String[] args) throws Exception {
        File work = new File(args.length > 0 ? args[0]
                : System.getProperty("java.io.tmpdir") + "/yinetsu-play-wall-test", "work");
        deleteTree(work);
        work.mkdirs();

        testLocalInstallerCheckReturnsTrue(work);
        testPaywallIsNeutralized(work);
        testErrorDialogIsNeutralized(work);
        testShutdownIsNeutralized(work);
        testHandleErrorIsNeutralized(work);
        testLicenseActivityClosesItself(work);
        testOtherClassesAreUntouched(work);
        testUnknownMethodsSurvive(work);
        testInstallSourceIsRedirected(work);
        testCountsTheGuards(work);
        testPayloadHasTheApi30Helper();
        testSignatureCheckIsNeutralized(work);
        testLicenseHandshakeIsNeutralized(work);
        testEveryOverloadAndSyntheticPaywallIsNeutralized(work);
        testDirectPendingIntentSendIsNeutralized(work);
        testActivityExitChainIsNeutralized(work);
        testProviderAttachInfoIsNeutralized(work);
        testStartupBootstrapSurvives(work);

        deleteTree(work);
        if (failures > 0) {
            System.out.println("PLAY WALL FAILED: " + failures + " of " + checks + " checks");
            System.exit(1);
        }
        System.out.println("PLAY WALL OK " + checks + "/" + checks);
    }

    /* --------------------------------------------------------------- guards */

    private static void testLocalInstallerCheckReturnsTrue(File work) throws IOException {
        File dir = new File(work, "local-check");
        File file = new File(dir, "LicenseClient.smali");
        writeText(file, client("performLocalInstallerCheck()Z",
                "    invoke-virtual {p0}, Lcom/pairip/licensecheck/LicenseClient;"
                + "->performLocalInstallerCheck()Z\n    move-result v0\n    return v0\n"));
        PlayWallGuard.Result result = PlayWallGuard.apply(Collections.singletonList(dir));
        String source = readText(file);
        check("the local installer check answers true",
                source.contains("const/4 v0, 0x1") && source.contains("return v0"));
        check("the platform call is gone",
                !source.contains("->performLocalInstallerCheck()Z\n"));
        check("one guard was counted", result.methods == 1);
        check("the guard was named", result.notes.contains("performLocalInstallerCheck"));
    }

    private static void testPaywallIsNeutralized(File work) throws IOException {
        File dir = new File(work, "paywall");
        File file = new File(dir, "LicenseClient.smali");
        writeText(file, client("startPaywallActivity(Landroid/app/PendingIntent;)V",
                "    invoke-direct {p0, p1}, Lcom/pairip/licensecheck/LicenseClient;"
                + "->scheduleAppShutdown()V\n    return-void\n"));
        PlayWallGuard.apply(Collections.singletonList(dir));
        String source = readText(file);
        check("the paywall is not started",
                !source.contains("->startPaywallActivity(Landroid/app/PendingIntent;)V\n"));
        check("the paywall body only returns",
                source.contains(".registers 2") && source.contains("return-void"));
    }

    private static void testErrorDialogIsNeutralized(File work) throws IOException {
        File dir = new File(work, "error-dialog");
        File file = new File(dir, "LicenseClient.smali");
        writeText(file, client("startErrorDialogActivity()V",
                "    const-string v0, \"LicenseClient\"\n    return-void\n"));
        PlayWallGuard.apply(Collections.singletonList(dir));
        String source = readText(file);
        check("the error dialog is not started",
                !source.contains("->startErrorDialogActivity()V\n"));
        check("the error dialog body only returns",
                source.contains(".registers 1") && source.contains("return-void"));
    }

    private static void testShutdownIsNeutralized(File work) throws IOException {
        File dir = new File(work, "shutdown");
        File file = new File(dir, "LicenseClient.smali");
        writeText(file, client("scheduleAppShutdown()V",
                "    const-wide v0, 0x7530\n    return-void\n"));
        PlayWallGuard.apply(Collections.singletonList(dir));
        String source = readText(file);
        check("the app is not killed",
                !source.contains("->scheduleAppShutdown()V\n"));
        check("the shutdown body only returns",
                source.contains(".registers 1") && source.contains("return-void"));
    }

    private static void testHandleErrorIsNeutralized(File work) throws IOException {
        File dir = new File(work, "handle-error");
        File file = new File(dir, "LicenseClient.smali");
        writeText(file, client("handleError(Lcom/pairip/licensecheck/LicenseCheckException;)V",
                "    invoke-direct {p0, p1}, Lcom/pairip/licensecheck/LicenseClient;"
                + "->retryOrThrow(Lcom/pairip/licensecheck/LicenseCheckException;)V\n    return-void\n"));
        PlayWallGuard.apply(Collections.singletonList(dir));
        String source = readText(file);
        check("the error is not retried",
                !source.contains("->handleError(Lcom/pairip/licensecheck/LicenseCheckException;)V\n"));
        check("the error handler body only returns",
                source.contains(".registers 2") && source.contains("return-void"));
    }

    private static void testLicenseActivityClosesItself(File work) throws IOException {
        File dir = new File(work, "activity");
        File file = new File(dir, "LicenseActivity.smali");
        writeText(file, activity());
        PlayWallGuard.apply(Collections.singletonList(dir));
        String source = readText(file);
        check("the activity still starts",
                source.contains("invoke-super {p0}, Landroid/app/Activity;->onStart()V"));
        check("the activity closes itself",
                source.contains("invoke-virtual {p0}, Landroid/app/Activity;->finish()V"));
        check("the paywall method only returns",
                onlyReturns(methodBody(source, "showPaywallAndCloseApp")));
        check("the error dialog method only returns",
                onlyReturns(methodBody(source, "showErrorDialog")));
    }

    private static void testOtherClassesAreUntouched(File work) throws IOException {
        File dir = new File(work, "other");
        File file = new File(dir, "Game.smali");
        String source = ".class public Lcom/example/Game;\n.super Ljava/lang/Object;\n\n"
                + ".method public startPaywallActivity()V\n"
                + "    .registers 1\n    return-void\n.end method\n";
        writeText(file, source);
        PlayWallGuard.Result result = PlayWallGuard.apply(Collections.singletonList(dir));
        check("an app class is not touched", readText(file).equals(source));
        check("nothing was counted", result.methods == 0);
        check("no file was touched", result.files == 0);
    }

    private static void testUnknownMethodsSurvive(File work) throws IOException {
        File dir = new File(work, "unknown");
        File file = new File(dir, "LicenseClient.smali");
        String source = client("onServiceConnected(Landroid/os/IBinder;)V",
                "    invoke-static {p0}, Lcom/pairip/licensecheck/LicenseClient;"
                + "->onServiceConnected(Landroid/os/IBinder;)V\n    return-void\n");
        writeText(file, source);
        PlayWallGuard.Result result = PlayWallGuard.apply(Collections.singletonList(dir));
        check("a method that is not on the list survives",
                readText(file).contains("->onServiceConnected(Landroid/os/IBinder;)V"));
        check("nothing was counted", result.methods == 0);
    }

    /**
     * The licensing handshake itself.
     *
     * <p>The library binds to the licensing service of the Play Store and
     * asks whether the package is the one Google published. The patched build
     * carries the Yinetsu key, so the answer is ALWAYS "not licensed" and the
     * bundle carries a PAYWALL_INTENT: a PendingIntent of the Play Store that
     * opens the "Get this game from Play" screen. Taking out the four leaves
     * of the flow was not enough: the handshake itself still ran.</p>
     */
    private static void testLicenseHandshakeIsNeutralized(File work) throws IOException {
        File dir = new File(work, "handshake");
        File file = new File(dir, "LicenseClient.smali");
        writeText(file, clientWithHandshake("bindToLicensingService(Z)V",
                "    invoke-virtual {p0}, Landroid/content/Context;"
                + "->bindService(Landroid/content/Intent;Landroid/content/ServiceConnection;I)Z\n"
                + "    return-void\n"));
        PlayWallGuard.Result result = PlayWallGuard.apply(Collections.singletonList(dir));
        String source = readText(file);
        check("the licensing handshake never runs",
                onlyReturns(methodBody(source, "checkLicense")));
        check("all handshake entry guards were counted", result.methods == 2);
        check("the handshake guard was named", result.notes.contains("checkLicense"));
    }

    /* --------------------------------------------------------- install source */

    private static void testInstallSourceIsRedirected(File work) throws IOException {
        File dir = new File(work, "install-source");
        File file = new File(dir, "Probe.smali");
        writeText(file, ".class public Lcom/example/Probe;\n.super Ljava/lang/Object;\n\n"
                + ".method public check(Landroid/content/pm/PackageManager;)V\n"
                + "    .registers 3\n"
                + "    invoke-virtual {p1, p2}, Landroid/content/pm/PackageManager;"
                + "->getInstallSourceInfo(Ljava/lang/String;)Landroid/content/pm/InstallSourceInfo;\n"
                + "    move-result-object v0\n"
                + "    return-void\n"
                + ".end method\n");
        SignatureCallRewriter.Result result = SignatureCallRewriter.rewrite(
                Collections.singletonList(dir));
        String source = readText(file);
        check("the install source lookup is redirected",
                source.contains("invoke-static {p1, p2}, Lcom/yinetsu/inject/PlayStoreSpoof30;"
                        + "->getInstallSourceInfo(Landroid/content/pm/PackageManager;"
                        + "Ljava/lang/String;)Landroid/content/pm/InstallSourceInfo;"));
        check("the platform call is gone",
                !source.contains("Landroid/content/pm/PackageManager;->getInstallSourceInfo"));
        check("the call site was counted", result.callSites == 1);
        check("the kind was recorded", result.kinds.contains("getInstallSourceInfo"));
    }

    private static void testCountsTheGuards(File work) throws IOException {
        File dir = new File(work, "count");
        File file = new File(dir, "LicenseClient.smali");
        writeText(file, client("performLocalInstallerCheck()Z", "    return v0\n")
                + client("scheduleAppShutdown()V", "    return-void\n"));
        PlayWallGuard.Result result = PlayWallGuard.apply(Collections.singletonList(dir));
        check("every guard was counted", result.methods == 2);
        check("the file was counted", result.files == 1);
        check("the report names the guards",
                result.describe().contains("performLocalInstallerCheck")
                        && result.describe().contains("scheduleAppShutdown"));
    }

    private static void testPayloadHasTheApi30Helper() {
        File source = new File("payload/src/com/yinetsu/inject/PlayStoreSpoof30.java");
        check("the API 30 helper is in the payload", source.isFile());
        if (!source.isFile()) return;
        String text = readText(source);
        check("the helper answers the install source",
                text.contains("getInstallSourceInfo(PackageManager pm, String pkg)"));
        check("the helper builds the source with the installer",
                text.contains("com.android.vending"));
    }

    /**
     * The signature check of the Play App Integrity library.
     *
     * <p>Modern Play Store games use {@code com.pairip.application.Application}
     * as their Application class and it calls
     * {@code com.pairip.SignatureCheck.verifyIntegrity}. The check compares
     * the SHA-256 of the INSTALLED certificate with the one the developer
     * signed the build with: the patched build carries the Yinetsu key, so the
     * check fails, throws {@code SignatureTamperedException} and the game
     * falls back to the Play Store ("Get this game from Play").</p>
     */
    private static void testSignatureCheckIsNeutralized(File work) throws IOException {
        File dir = new File(work, "signature-check");
        File file = new File(dir, "SignatureCheck.smali");
        writeText(file, ".class public Lcom/pairip/SignatureCheck;\n"
                + ".super Ljava/lang/Object;\n\n"
                + ".method public static verifyIntegrity(Landroid/content/Context;)V\n"
                + "    .registers 3\n"
                + "    invoke-static {p0}, Lcom/pairip/SignatureCheck;"
                + "->verifySignatureMatches(Ljava/lang/String;)Z\n"
                + "    return-void\n"
                + ".end method\n\n"
                + ".method public static verifySignatureMatches(Ljava/lang/String;)Z\n"
                + "    .registers 2\n"
                + "    const/4 v0, 0x0\n"
                + "    return v0\n"
                + ".end method\n");
        PlayWallGuard.Result result = PlayWallGuard.apply(Collections.singletonList(dir));
        String source = readText(file);
        check("the signature check does not throw",
                onlyReturns(methodBody(source, "verifyIntegrity")));
        check("the direct signature comparison also answers true",
                methodBody(source, "verifySignatureMatches").contains("const/4 v0, 0x1"));
        check("both signature guards were counted", result.methods == 2);
        check("the signature guard was named", result.notes.contains("verifyIntegrity"));
    }

    /** Overloads and R8 lambdas must not leave a second route to the wall. */
    private static void testEveryOverloadAndSyntheticPaywallIsNeutralized(File work)
            throws IOException {
        File dir = new File(work, "overloads-and-lambdas");
        File file = new File(dir, "LicenseClient.smali");
        writeText(file, ".class public Lcom/pairip/licensecheck/LicenseClient;\n"
                + ".super Ljava/lang/Object;\n\n"
                + ".method public static checkLicense(Landroid/content/Context;)V\n"
                + "    .registers 2\n    invoke-static {}, Lcom/pairip/StartupLauncher;->launch()V\n"
                + "    return-void\n.end method\n\n"
                + ".method public static checkLicense(Landroid/content/Context;I)V\n"
                + "    .registers 3\n    invoke-static {}, Lcom/pairip/StartupLauncher;->launch()V\n"
                + "    return-void\n.end method\n\n"
                + ".method private synthetic lambda$startPaywallActivity$0"
                + "(Landroid/app/PendingIntent;)V\n"
                + "    .registers 3\n"
                + "    invoke-direct {p0, p1}, Lcom/pairip/licensecheck/LicenseClient;"
                + "->startLicenseActivity(Landroid/content/Intent;)V\n"
                + "    return-void\n.end method\n");
        PlayWallGuard.Result result = PlayWallGuard.apply(Collections.singletonList(dir));
        String source = readText(file);
        check("every checkLicense overload is neutralized", result.methods == 3);
        check("no overload retains an invoke", !source.contains("StartupLauncher;->launch"));
        check("the synthetic paywall cannot launch its activity",
                onlyReturns(methodBody(source, "lambda$startPaywallActivity$0")));
    }

    /** The direct R8 Activity lambda must not send the Play paywall intent. */
    private static void testDirectPendingIntentSendIsNeutralized(File work) throws IOException {
        File dir = new File(work, "direct-pending-intent");
        File file = new File(dir, "LicenseActivity.smali");
        writeText(file, ".class public Lcom/pairip/licensecheck/LicenseActivity;\n"
                + ".super Landroid/app/Activity;\n\n"
                + ".method private synthetic directPaywall(Landroid/app/PendingIntent;)V\n"
                + "    .registers 3\n"
                + "    invoke-virtual {p1}, Landroid/app/PendingIntent;->send()V\n"
                + "    invoke-virtual {p1, v0}, Landroid/app/PendingIntent;"
                + "->send(Landroid/os/Bundle;)V\n"
                + "    return-void\n.end method\n");
        PlayWallGuard.Result result = PlayWallGuard.apply(Collections.singletonList(dir));
        String source = readText(file);
        check("both direct PendingIntent paywall sends are removed",
                !source.contains("Landroid/app/PendingIntent;->send("));
        check("the direct paywall sends are counted", result.methods == 2);
        check("the direct paywall guard is named",
                result.notes.contains("PendingIntent.send"));
    }

    private static void testActivityExitChainIsNeutralized(File work) throws IOException {
        File dir = new File(work, "activity-exit-chain");
        File file = new File(dir, "LicenseActivity.smali");
        writeText(file, ".class public Lcom/pairip/licensecheck/LicenseActivity;\n"
                + ".super Landroid/app/Activity;\n\n"
                + ".method private synthetic lambda$showPaywallAndCloseApp$0(Landroid/app/PendingIntent;)V\n"
                + "    .registers 3\n    invoke-virtual {p1}, Landroid/app/PendingIntent;->send()V\n"
                + "    return-void\n.end method\n\n"
                + ".method private closeApp()V\n"
                + "    .registers 1\n    invoke-virtual {p0}, Lcom/pairip/licensecheck/LicenseActivity;->exitApp()V\n"
                + "    return-void\n.end method\n\n"
                + ".method protected closeAllTasks()V\n"
                + "    .registers 1\n    invoke-virtual {p0}, Lcom/pairip/licensecheck/LicenseActivity;->exitApp()V\n"
                + "    return-void\n.end method\n\n"
                + ".method protected exitApp()V\n"
                + "    .registers 1\n    const/4 v0, 0x0\n    invoke-static {v0}, Ljava/lang/System;->exit(I)V\n"
                + "    return-void\n.end method\n");
        PlayWallGuard.apply(Collections.singletonList(dir));
        String source = readText(file);
        check("the activity paywall lambda only returns",
                onlyReturns(methodBody(source, "lambda$showPaywallAndCloseApp$0")));
        check("the activity closeApp path only returns", onlyReturns(methodBody(source, "closeApp")));
        check("the activity task kill path only returns", onlyReturns(methodBody(source, "closeAllTasks")));
        check("the activity process exit path only returns", onlyReturns(methodBody(source, "exitApp")));
        check("no direct paywall send survives the activity chain",
                !source.contains("Landroid/app/PendingIntent;->send("));
    }

    private static void testProviderAttachInfoIsNeutralized(File work) throws IOException {
        File dir = new File(work, "provider-attach-info");
        File file = new File(dir, "LicenseContentProvider.smali");
        writeText(file, ".class public Lcom/pairip/licensecheck/LicenseContentProvider;\n"
                + ".super Landroid/content/ContentProvider;\n\n"
                + ".method public attachInfo(Landroid/content/Context;Landroid/content/pm/ProviderInfo;)V\n"
                + "    .registers 3\n    invoke-static {p1}, Lcom/pairip/licensecheck/LicenseClient;->checkLicense(Landroid/content/Context;)V\n"
                + "    return-void\n.end method\n");
        PlayWallGuard.apply(Collections.singletonList(dir));
        check("the provider cannot initialize licensing from attachInfo",
                onlyReturns(methodBody(readText(file), "attachInfo")));
    }

    /** PAIRIP's VM bootstrap initializes app data; it is not a paywall. */
    private static void testStartupBootstrapSurvives(File work) throws IOException {
        File dir = new File(work, "startup-bootstrap");
        File file = new File(dir, "StartupLauncher.smali");
        String source = ".class public final Lcom/pairip/StartupLauncher;\n"
                + ".super Ljava/lang/Object;\n\n"
                + ".method public static launch()V\n"
                + "    .registers 2\n"
                + "    const-string v0, \"protected-startup\"\n"
                + "    const/4 v1, 0x0\n"
                + "    invoke-static {v0, v1}, Lcom/pairip/VMRunner;"
                + "->invoke(Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/Object;\n"
                + "    return-void\n.end method\n";
        writeText(file, source);
        PlayWallGuard.Result result = PlayWallGuard.apply(Collections.singletonList(dir));
        check("the PAIRIP startup VM bootstrap is byte-for-byte intact",
                readText(file).equals(source));
        check("the startup VM bootstrap is not counted as a paywall guard",
                result.methods == 0);
        check("the startup VM bootstrap file is not rewritten", result.files == 0);
    }

    /* --------------------------------------------------------------- helpers */

    /** A license client with one method of the Play App Integrity library. */
    private static String client(String signature, String body) {
        StringBuilder builder = new StringBuilder();
        builder.append(".class public Lcom/pairip/licensecheck/LicenseClient;\n");
        builder.append(".super Ljava/lang/Object;\n\n");
        builder.append(".method private ").append(signature).append('\n');
        builder.append("    .registers 4\n");
        builder.append(body);
        builder.append(".end method\n\n");
        builder.append(".method public static onServiceConnected(Landroid/os/IBinder;)V\n");
        builder.append("    .registers 2\n    return-void\n.end method\n");
        return builder.toString();
    }

    /** A license client that also carries the licensing handshake. */
    private static String clientWithHandshake(String signature, String body) {
        return client(signature, body)
                + "\n.method public static checkLicense(Landroid/content/Context;)V\n"
                + "    .registers 2\n"
                + "    invoke-static {p0}, Lcom/pairip/licensecheck/LicenseClient;"
                + "->onServiceConnected(Landroid/os/IBinder;)V\n"
                + "    return-void\n"
                + ".end method\n";
    }

    /** The activity of the Play App Integrity library. */
    private static String activity() {
        return ".class public Lcom/pairip/licensecheck/LicenseActivity;\n"
                + ".super Landroid/app/Activity;\n\n"
                + ".method public onStart()V\n"
                + "    .registers 3\n"
                + "    invoke-super {p0}, Landroid/app/Activity;->onStart()V\n"
                + "    invoke-direct {p0}, Lcom/pairip/licensecheck/LicenseActivity;"
                + "->showPaywallAndCloseApp()V\n"
                + "    invoke-direct {p0}, Lcom/pairip/licensecheck/LicenseActivity;"
                + "->showErrorDialog()V\n"
                + "    return-void\n"
                + ".end method\n\n"
                + ".method private showPaywallAndCloseApp()V\n"
                + "    .registers 1\n    return-void\n.end method\n\n"
                + ".method private showErrorDialog()V\n"
                + "    .registers 1\n    return-void\n.end method\n";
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

    /** True when the body does nothing but return. */
    private static boolean onlyReturns(String body) {
        if (!body.contains("return-void")) return false;
        return !body.contains("invoke-");
    }

    private static void check(String name, boolean condition) {        checks++;
        if (condition) {
            System.out.println("  ok   " + name);
        } else {
            failures++;
            System.out.println("  FAIL " + name);
        }
    }

    private static String readText(File file) {
        try {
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
