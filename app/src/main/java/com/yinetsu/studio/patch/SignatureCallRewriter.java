package com.yinetsu.studio.patch;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Redirects the "who am I" questions of the target app to the spoof.
 *
 * The checks that produce the "install this from Play Store" wall all end up
 * in the same two calls: PackageManager.getPackageInfo() for the signature and
 * PackageManager.getInstallerPackageName() for the installer. Both are read
 * from the app's own code, so the calls are rewritten in the smali of the
 * target: the platform call is replaced by the Yinetsu stub, which answers
 * with the certificate the app really had.
 *
 * The rewrite is done on the smali, not at runtime, so it is already in place
 * when the app checks itself in Application.onCreate - long before the agent
 * is awake.
 */
public final class SignatureCallRewriter {

    /** What the rewrite found and changed. */
    public static final class Result {
        /** Number of rewritten call sites. */
        public int callSites;
        /** Number of files that were touched. */
        public int files;
        /** The kinds of call that were rewritten, for the report. */
        public final List<String> kinds = new ArrayList<>();
    }

    private static final String OWNER = "Landroid/content/pm/PackageManager;";
    private static final String STUB = "Lcom/yinetsu/inject/PlayStoreSpoof;";
    /** The API 30 helper, it names a type that does not exist before Android 11. */
    private static final String STUB_30 = "Lcom/yinetsu/inject/PlayStoreSpoof30;";
    /** The API 33 helper, it keeps PackageInfoFlags out of the base payload. */
    private static final String STUB_33 = "Lcom/yinetsu/inject/PlayStoreSpoof33;";

    /** getPackageInfo(String, int): the signature lookup. */
    private static final Pattern PACKAGE_INFO = Pattern.compile(
            "(invoke-(?:virtual|interface))(/range)?\\s*(\\{[^}]*\\}),\\s*" + OWNER
                    + "->getPackageInfo\\(Ljava/lang/String;I\\)Landroid/content/pm/PackageInfo;");

    /** getPackageInfo(String, PackageInfoFlags): the Android 13+ signature lookup. */
    private static final Pattern PACKAGE_INFO_FLAGS = Pattern.compile(
            "(invoke-(?:virtual|interface))(/range)?\\s*(\\{[^}]*\\}),\\s*" + OWNER
                    + "->getPackageInfo\\(Ljava/lang/String;"
                    + "Landroid/content/pm/PackageManager\\$PackageInfoFlags;\\)"
                    + "Landroid/content/pm/PackageInfo;");

    /** getInstallerPackageName(String): the "installed from Play Store" lookup. */
    private static final Pattern INSTALLER = Pattern.compile(
            "(invoke-(?:virtual|interface))(/range)?\\s*(\\{[^}]*\\}),\\s*" + OWNER
                    + "->getInstallerPackageName\\(Ljava/lang/String;\\)Ljava/lang/String;");

    /** getInstallSourceInfo(String): the modern "who installed me" lookup. */
    private static final Pattern INSTALL_SOURCE = Pattern.compile(
            "(invoke-(?:virtual|interface))(/range)?\\s*(\\{[^}]*\\}),\\s*" + OWNER
                    + "->getInstallSourceInfo\\(Ljava/lang/String;\\)Landroid/content/pm/InstallSourceInfo;");

    /** The payload itself is never rewritten: the stub would call itself. */
    private static final String PAYLOAD_PATH = File.separator + "com" + File.separator + "yinetsu";

    private SignatureCallRewriter() {
    }

    /**
     * Rewrites every call site of the given smali trees.
     *
     * @param smaliDirs the disassembled dex folders of the target
     */
    public static Result rewrite(List<File> smaliDirs) throws IOException {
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
                if (child.getAbsolutePath().contains(PAYLOAD_PATH)) continue;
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
        if (source.indexOf(OWNER) < 0) return source;
        int before = result.callSites;
        String rewritten = replace(source, PACKAGE_INFO, result, "getPackageInfo", STUB,
                "(Landroid/content/pm/PackageManager;Ljava/lang/String;I)Landroid/content/pm/PackageInfo;");
        rewritten = replace(rewritten, PACKAGE_INFO_FLAGS, result, "getPackageInfo", STUB_33,
                "(Landroid/content/pm/PackageManager;Ljava/lang/String;"
                + "Landroid/content/pm/PackageManager$PackageInfoFlags;)"
                + "Landroid/content/pm/PackageInfo;");
        rewritten = replace(rewritten, INSTALLER, result, "getInstallerPackageName", STUB,
                "(Landroid/content/pm/PackageManager;Ljava/lang/String;)Ljava/lang/String;");
        rewritten = replace(rewritten, INSTALL_SOURCE, result, "getInstallSourceInfo", STUB_30,
                "(Landroid/content/pm/PackageManager;Ljava/lang/String;)Landroid/content/pm/InstallSourceInfo;");
        if (result.callSites == before) return source;
        return rewritten;
    }

    /** Applies one rule and counts what it touched. */
    private static String replace(String source, Pattern pattern, Result result, String kind,
                                  String stub, String descriptor) {
        Matcher matcher = pattern.matcher(source);
        StringBuffer output = new StringBuffer(source.length() + 64);
        int hits = 0;
        while (matcher.find()) {
            String range = matcher.group(2) == null ? "" : matcher.group(2);
            String registers = matcher.group(3);
            String replacement = "invoke-static" + range + " " + registers + ", " + stub
                    + "->" + kind + descriptor;
            matcher.appendReplacement(output, Matcher.quoteReplacement(replacement));
            hits++;
        }
        matcher.appendTail(output);
        if (hits > 0) {
            result.callSites += hits;
            if (!result.kinds.contains(kind)) result.kinds.add(kind);
        }
        return output.toString();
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
