package com.yinetsu.studio.patch;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Takes the Play Store wall down.
 *
 * <p>Almost every modern Play Store game carries the Play App Integrity
 * library (PAIRIP, package {@code com.pairip.licensecheck}). It asks the Play
 * Store whether the package is the one Google published:</p>
 *
 * <pre>
 *   LicenseClient.checkLicense(context)        // in Application.attachBaseContext
 *     -> performLocalInstallerCheck()          // getInstallSourceInfo() == com.android.vending?
 *     -> bindService("com.android.vending", ILicensingService)
 *     -> checkLicenseV2()                      // the Play Store verifies the SIGNATURE
 *     -> responseCode 2 (NOT_LICENSED)
 *     -> PAYWALL_INTENT out of the response
 *     -> startPaywallActivity(pendingIntent)   // the "Get this game from Play" screen
 *     -> scheduleAppShutdown()                 // the app is killed after 30 seconds
 * </pre>
 *
 * <p>The patched package is signed with the Yinetsu key, so the Play Store
 * does not recognize it and answers "not licensed". The paywall intent that
 * comes back is the Play Store screen the user sees: "Get this game from Play
 * / To continue using <game>, get it on Google Play".</p>
 *
 * <p>That answer cannot be forged: it is signed by Google and the key is not
 * in the app. What CAN be done is to keep the app from obeying the verdict.
 * The four kill paths of the library are taken out:</p>
 *
 * <ul>
 *   <li>{@code performLocalInstallerCheck} answers "true" - the app was
 *       installed by the Play Store, as far as the library is concerned;</li>
 *   <li>{@code startPaywallActivity} does nothing - the Play Store screen is
 *       never opened;</li>
 *   <li>{@code startErrorDialogActivity} does nothing - the error dialog of
 *       the library is never shown;</li>
 *   <li>{@code scheduleAppShutdown} does nothing - the app is not killed
 *       thirty seconds later.</li>
 * </ul>
 *
 * <p>{@code handleError} is silenced as well: it is the retry loop that ends
 * in the error dialog and the shutdown.</p>
 *
 * <p>The rewrite is done on the smali of the target, so it is in place before
 * the library runs in {@code attachBaseContext} - long before the agent of
 * the payload is awake.</p>
 */
public final class PlayWallGuard {

    /** What the rewrite found and changed. */
    public static final class Result {
        /** Number of methods that were taken out. */
        public int methods;
        /** Number of files that were touched. */
        public int files;
        /** The methods that were taken out, for the report. */
        public final List<String> notes = new ArrayList<>();

        public boolean patched() {
            return methods > 0;
        }

        /** A short description for the UI. */
        public String describe() {
            if (!patched()) return "";
            StringBuilder builder = new StringBuilder();
            builder.append("play wall removed • ").append(methods).append(" guards");
            if (notes.size() > 0) {
                builder.append(" • ").append(notes.get(0));
                for (int index = 1; index < notes.size() && index < 4; index++) {
                    builder.append(", ").append(notes.get(index));
                }
            }
            return builder.toString();
        }
    }

    /** The license client of the Play App Integrity library. */
    private static final String LICENSE_CLIENT = "Lcom/pairip/licensecheck/LicenseClient;";
    /** The activity of the library, it draws the paywall and the error dialog. */
    private static final String LICENSE_ACTIVITY = "Lcom/pairip/licensecheck/LicenseActivity;";
    /**
     * The signature check of the Play App Integrity library (5.8.7).
     *
     * <p>Modern Play Store games use {@code com.pairip.application.Application}
     * as their Application class and it calls
     * {@code com.pairip.SignatureCheck.verifyIntegrity}. The check compares
     * the SHA-256 of the INSTALLED certificate with the one the developer
     * signed the build with: the patched build carries the Yinetsu key, so
     * the check fails and the library throws
     * {@code SignatureTamperedException}. The game then falls back to the
     * Play Store and the user lands on "Get this game from Play" instead of
     * the game.</p>
     *
     * <p>The identity of the target is already spoofed by the
     * {@code PlayStoreSpoof}, so the check has nothing left to do: it is
     * taken out here.</p>
     */
    private static final String SIGNATURE_CHECK = "Lcom/pairip/SignatureCheck;";

    /** The methods of the license client that are taken out. */
    private static final String[][] CLIENT_METHODS = {
            /*
             * The handshake itself (5.8.7).
             *
             * The library binds to the licensing service of the Play Store and
             * asks it whether the package is the one Google published. The
             * patched build carries the Yinetsu key, so the answer is ALWAYS
             * "not licensed" and the bundle carries a PAYWALL_INTENT: a
             * PendingIntent of the Play Store that opens the "Get this game
             * from Play" screen. Taking out the four leaves of the flow was
             * not enough: the handshake itself still ran and the game still
             * ended up in the Play Store. With the handshake gone, the
             * "not licensed" verdict never reaches the game at all.
             */
            {"checkLicense", ""},
            // Alternate entry points used by older providers and by the
            // synthetic startup lambdas. The public checkLicense guard alone
            // does not cover a library that is initialized by its provider.
            {"initializeLicenseCheck", ""},
            {"checkLicenseInternal", ""},
            {"bindToLicensingService", ""},
            {"initiateFreshLicensingServiceConnection", ""},
            // processResponse reads PAYWALL_INTENT and posts the synthetic
            // paywall runnable. Stop both the response and the runnable: on
            // some PAIRIP releases startPaywallActivity is only a scheduler.
            {"processResponse", ""},
            {"lambda$initializeLicenseCheck$0", ""},
            {"lambda$initializeLicenseCheck$1", ""},
            {"lambda$processResponse$0", ""},
            {"lambda$processResponse$1", ""},
            {"lambda$startPaywallActivity$0", ""},
            {"lambda$startErrorDialogActivity$0", ""},
            {"lambda$handleError$0", ""},
            {"lambda$retryOrThrow$0", ""},
            {"lambda$retryOrThrow$1", ""},
            {"retryOrThrow", ""},
            {"createCloseAppIntentOrExitIfAppInBackground", ""},
            {"performLocalInstallerCheck", ""},
            {"startPaywallActivity", ""},
            {"startErrorDialogActivity", ""},
            {"startLicenseActivity", ""},
            {"scheduleAppShutdown", ""},
            {"scheduleRepeatedLicenseCheck", ""},
            {"handleError", ""},
    };

    /**
     * The methods of the signature check that are taken out.
     *
     * <p>{@code verifyIntegrity} answers nothing: the signature of the
     * target is spoofed, so the comparison it makes can only fail.</p>
     */
    private static final String[][] SIGNATURE_METHODS = {
            {"verifyIntegrity", ""},
            // This is also called directly by some PAIRIP builds. Returning
            // true keeps those callers working even when the optional
            // certificate spoof could not be armed (for example after a
            // payload-only update of an already patched package).
            {"verifySignatureMatches", ""},
    };

    /** Legacy PAIRIP provider: it starts licensing before Application. */
    private static final String LICENSE_PROVIDER =
            "Lcom/pairip/licensecheck/LicenseContentProvider;";
    private static final String[][] PROVIDER_METHODS = {
            {"onCreate", ""},
            {"attachInfo", ""},
    };

    /** VM-encryption key-import wall used by newer PAIRIP builds. */
    private static final String KEY_IMPORT_ACTIVITY =
            "Lcom/pairip/vmencryption/KeyImportActivity;";

    /*
     * com.pairip.StartupLauncher is NOT a license/paywall entry point. Its
     * launch() method executes the protected app's VM bootstrap, which
     * initializes obfuscated static strings before Firebase and the game's
     * Application run. Neutralizing it leaves those fields null and can crash
     * immutable-collection builders (for example Guava: "at index 9").
     * Keep StartupLauncher and VMRunner intact in every target.
     */

    /**
     * The body of the activity.
     *
     * The activity is only reached when a path the patch does not know about
     * starts it, so it closes itself right away instead of showing a blank
     * screen over the game.
     */
    private static final String ACTIVITY_BODY =
            "    .registers 1\n"
            + "    invoke-super {p0}, Landroid/app/Activity;->onStart()V\n"
            + "    invoke-virtual {p0}, Landroid/app/Activity;->finish()V\n"
            + "    return-void\n";

    private static final String ON_CREATE_FINISH_BODY =
            "    .registers 2\n"
            + "    invoke-super {p0, p1}, Landroid/app/Activity;->onCreate(Landroid/os/Bundle;)V\n"
            + "    invoke-virtual {p0}, Landroid/app/Activity;->finish()V\n"
            + "    return-void\n";

    private static final String[][] KEY_IMPORT_METHODS = {
            {"onCreate", ON_CREATE_FINISH_BODY},
            {"onStart", ACTIVITY_BODY},
            {"launchPendingIntent", ""},
            {"lambda$launchPendingIntent$0", ""},
            {"showErrorDialog", ""},
            {"lambda$showErrorDialog$0", ""},
            {"lambda$showErrorDialog$1", ""},
            {"closeApp", ""},
            {"exitProcess", ""},
    };

    /** The methods of the license activity that are taken out. */
    private static final String[][] ACTIVITY_METHODS = {
            {"onCreate", ON_CREATE_FINISH_BODY},
            {"onStart", ACTIVITY_BODY},
            {"showPaywallAndCloseApp", ""},
            {"lambda$showPaywallAndCloseApp$0", ""},
            {"showErrorDialog", ""},
            {"lambda$showErrorDialog$0", ""},
            {"lambda$showErrorDialog$1", ""},
            {"logAndShowErrorDialog", ""},
            {"closeApp", ""},
            {"closeAllTasks", ""},
            {"exitApp", ""},
    };

    private PlayWallGuard() {
    }

    /**
     * Rewrites every call site of the given smali trees.
     *
     * @param smaliDirs the disassembled dex folders of the target
     */
    public static Result apply(List<File> smaliDirs) throws IOException {
        Result result = new Result();
        if (smaliDirs == null) return result;
        for (File dir : smaliDirs) {
            if (dir == null) continue;
            walk(dir, result);
        }
        return result;
    }

    private static void walk(File directory, Result result) throws IOException {
        File[] children = directory.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (child.isDirectory()) {
                walk(child, result);
                continue;
            }
            if (!child.getName().endsWith(".smali")) continue;
            rewriteFile(child, result);
        }
    }

    /** Rewrites one smali file and writes it back when something changed. */
    private static void rewriteFile(File file, Result result) throws IOException {
        String source = readText(file);
        String rewritten = rewriteSource(source, result);
        if (rewritten == null || rewritten.equals(source)) return;
        writeText(file, rewritten);
        result.files++;
    }

    /**
     * Applies every rule to one smali source.
     *
     * <p>Public so the single pass of the patch engine can apply the identity
     * rewrite, the play wall rewrite and the ad rewrite to the same text
     * instead of walking the whole smali tree once per rewrite.</p>
     *
     * @return the rewritten source, the same text when nothing changed
     */
    public static String rewriteSource(String source, Result result) {
        if (source == null || result == null) return source;
        if (source.indexOf("com/pairip/") < 0) return source;
        String rewritten = source;
        if (source.contains(LICENSE_CLIENT)) {
            rewritten = neutralizeAll(rewritten, CLIENT_METHODS, null, result);
        }
        if (source.contains(LICENSE_ACTIVITY)) {
            rewritten = neutralizeAll(rewritten, ACTIVITY_METHODS, null, result);
        }
        if (source.contains(SIGNATURE_CHECK)) {
            rewritten = neutralizeAll(rewritten, SIGNATURE_METHODS, null, result);
        }
        if (source.contains(LICENSE_PROVIDER)) {
            rewritten = neutralizeAll(rewritten, PROVIDER_METHODS, null, result);
        }
        if (source.contains(KEY_IMPORT_ACTIVITY)) {
            rewritten = neutralizeAll(rewritten, KEY_IMPORT_METHODS, null, result);
        }
        if (source.contains("Lcom/pairip/")) {
            rewritten = neutralizeTerminalCalls(rewritten, result);
        }
        if (rewritten.equals(source)) return source;
        return rewritten;
    }

    /** Covers R8 paywall lambdas and exit runnables outside the named methods. */
    private static String neutralizeTerminalCalls(String source, Result result) {
        String[] lines = source.split("\n", -1);
        StringBuilder builder = new StringBuilder(source.length());
        int changed = 0;
        int exits = 0;
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.startsWith("invoke-")
                    && trimmed.contains("Landroid/app/PendingIntent;->send(")) {
                changed++;
                continue;
            }
            if (trimmed.startsWith("invoke-")
                    && (trimmed.contains("Ljava/lang/System;->exit(I)V")
                    || trimmed.contains("Ljava/lang/Runtime;->exit(I)V")
                    || trimmed.contains("Landroid/os/Process;->killProcess(I)V"))) {
                changed++;
                exits++;
                continue;
            }
            builder.append(line).append('\n');
        }
        if (changed == 0) return source;
        result.methods += changed;
        if (changed > exits && !result.notes.contains("PendingIntent.send")) {
            result.notes.add("PendingIntent.send");
        }
        if (exits > 0 && !result.notes.contains("process exit")) result.notes.add("process exit");
        return builder.toString();
    }

    /** Takes out every method of the list that the file really has. */
    private static String neutralizeAll(String source, String[][] methods, String defaultBody,
                                        Result result) {
        String rewritten = source;
        for (String[] method : methods) {
            String name = method[0];
            String body = method.length > 1 && method[1].length() > 0 ? method[1] : defaultBody;
            rewritten = neutralize(rewritten, name, body, result);
        }
        return rewritten;
    }

    /**
     * Takes out every overload of one method name.
     *
     * The body of the method is replaced by a return, so the library keeps
     * its shape but the verdict of the Play Store no longer reaches the app.
     * The register count follows the descriptor of the method, so a version
     * of the library with another signature is still patched.
     */
    static String neutralize(String source, String name, String customBody, Result result) {
        String[] lines = source.split("\n", -1);
        StringBuilder builder = new StringBuilder(source.length() + 64);
        int changed = 0;
        for (int index = 0; index < lines.length; index++) {
            String line = lines[index];
            builder.append(line).append('\n');
            if (!line.startsWith(".method")) continue;
            int found = line.indexOf(name + "(");
            if (found < 0) continue;
            int before = found - 1;
            if (before >= 0 && isNameChar(line.charAt(before))) continue;
            String descriptor = descriptorOf(line, found + name.length());
            if (descriptor == null) continue;
            int end = index + 1;
            while (end < lines.length && !lines[end].startsWith(".end method")) end++;
            if (end >= lines.length) continue;
            String body = customBody != null ? customBody : body(descriptor);
            builder.append(body);
            builder.append(lines[end]).append('\n');
            index = end;
            changed++;
        }
        if (changed == 0) return source;
        result.methods += changed;
        if (!result.notes.contains(name)) result.notes.add(name);
        return builder.toString();
    }

    /**
     * The descriptor of a method, taken from its header.
     *
     * "(Landroid/app/PendingIntent;)V" for example.
     */
    private static String descriptorOf(String header, int openBracket) {
        if (openBracket >= header.length()) return null;
        int depth = 0;
        int end = -1;
        for (int index = openBracket; index < header.length(); index++) {
            char character = header.charAt(index);
            if (character == '(') depth++;
            else if (character == ')') {
                depth--;
                if (depth == 0) {
                    end = index;
                    break;
                }
            }
        }
        if (end < 0 || end + 1 >= header.length()) return null;
        return header.substring(openBracket, end + 2);
    }

    /**
     * The body that replaces the method.
     *
     * A method that answers a boolean returns true, everything else returns
     * without doing anything. The register count covers the "this" pointer,
     * the parameters and one local for the boolean.
     */
    private static String body(String descriptor) {
        int slots = parameterSlots(descriptor);
        boolean returnsBoolean = descriptor.endsWith(")Z");
        boolean returnsWide = descriptor.endsWith(")J") || descriptor.endsWith(")D");
        boolean returnsVoid = descriptor.endsWith(")V");
        int registers = slots + 1 + (returnsBoolean ? 1 : 0);
        if (!returnsVoid && !returnsBoolean) registers = slots + (returnsWide ? 3 : 2);
        StringBuilder builder = new StringBuilder();
        builder.append("    .registers ").append(registers).append('\n');
        if (returnsBoolean) {
            builder.append("    const/4 v0, 0x1\n");
            builder.append("    return v0\n");
        } else if (returnsVoid) {
            builder.append("    return-void\n");
        } else if (returnsWide) {
            builder.append("    const-wide v0, 0x0\n");
            builder.append("    return-wide v0\n");
        } else if (descriptor.endsWith(")B") || descriptor.endsWith(")S")
                || descriptor.endsWith(")C") || descriptor.endsWith(")I")
                || descriptor.endsWith(")F")) {
            builder.append("    const/4 v0, 0x0\n");
            builder.append("    return v0\n");
        } else {
            builder.append("    const/4 v0, 0x0\n");
            builder.append("    return-object v0\n");
        }
        return builder.toString();
    }

    /** The number of register slots the parameters of a descriptor need. */
    private static int parameterSlots(String descriptor) {
        int open = descriptor.indexOf('(');
        int close = descriptor.lastIndexOf(')');
        if (open < 0 || close < open) return 0;
        int slots = 0;
        int index = open + 1;
        while (index < close) {
            char character = descriptor.charAt(index);
            if (character == 'L') {
                int end = descriptor.indexOf(';', index);
                if (end < 0 || end > close) return slots;
                index = end + 1;
                slots++;
                continue;
            }
            if (character == '[') {
                index++;
                continue;
            }
            if (character == 'J' || character == 'D') slots += 2;
            else slots++;
            index++;
        }
        return slots;
    }

    /** True for the characters that can be part of a method name. */
    private static boolean isNameChar(char character) {
        return Character.isLetterOrDigit(character) || character == '_' || character == '$';
    }

    private static String readText(File file) throws IOException {
        InputStream input = new FileInputStream(file);
        try {
            java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
            byte[] chunk = new byte[16384];
            int read;
            while ((read = input.read(chunk)) > 0) buffer.write(chunk, 0, read);
            return new String(buffer.toByteArray(), "UTF-8");
        } finally {
            input.close();
        }
    }

    private static void writeText(File file, String value) throws IOException {
        OutputStream output = new FileOutputStream(file);
        try {
            output.write(value.getBytes("UTF-8"));
        } finally {
            output.close();
        }
    }
}
