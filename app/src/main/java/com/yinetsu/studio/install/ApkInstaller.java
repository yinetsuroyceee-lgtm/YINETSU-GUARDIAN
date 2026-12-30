package com.yinetsu.studio.install;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import com.yinetsu.studio.ApkProvider;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import rikka.shizuku.Shizuku;
import rikka.shizuku.ShizukuRemoteProcess;

/**
 * Installation layer of Yinetsu Guardian.
 *
 * Two persisted modes are supported:
 * <ul>
 *   <li>{@link #MODE_NORMAL} - the Android system installer popup is opened with
 *       {@link Intent#ACTION_INSTALL_PACKAGE} and the existing
 *       {@link ApkProvider} content URI.</li>
 *   <li>{@link #MODE_SHIZUKU} - when the Shizuku server is alive and the app
 *       owns the Shizuku permission, the package manager is driven through a
 *       Shizuku shell process, so the APK is installed without any popup.</li>
 * </ul>
 *
 * The silent path is a convenience, never a trap: when Shizuku is missing the
 * caller transparently falls back to the system installer so the user is never
 * stuck without a way to install the patched build.
 *
 * Everything in here is plain {@code android.*} plus the vendored Shizuku API
 * 12.1.0 jars, so it compiles with Java 8 and without AndroidX.
 */
public final class ApkInstaller {

    /** Install through the Android system installer popup. */
    public static final int MODE_NORMAL = 0;
    /** Install silently through the Shizuku shell when it is available. */
    public static final int MODE_SHIZUKU = 1;

    /** Shared preferences file that holds the persisted installation mode. */
    public static final String PREFS = "yinetsu_installer";
    /** Key of the persisted installation mode inside {@link #PREFS}. */
    public static final String KEY_MODE = "install_mode";

    /** Request code used for the Shizuku permission dialog. */
    public static final int SHIZUKU_REQUEST_CODE = 0x59A1;

    /** A single install command must never hang the app forever. */
    private static final long COMMAND_TIMEOUT_SECONDS = 120L;
    /** Where the APK is parked before the package manager is allowed to read it. */
    private static final String SHELL_TMP_APK = "/data/local/tmp/yinetsu_install.apk";
    /** Above this size the APK is streamed into the package manager. */
    private static final long STREAM_THRESHOLD_BYTES = 48L * 1024L * 1024L;
    /** Upper bound for a captured stream, a broken pm must not eat the heap. */
    private static final int MAX_STREAM_CHARS = 64 * 1024;
    /** Longest failure text shown to the user. */
    private static final int MAX_FAILURE_CHARS = 240;
    /**
     * Build stamp of the installer layer.
     *
     * It is printed in the status line of the Patcher, so the user can see at
     * a glance which installer build is running on the device.
     */
    public static final String BUILD_STAMP = "1.0.0";

    /**
     * The real version of the running app.
     *
     * <p>The old status line carried a hardcoded installer stamp, so a 5.7.x
     * build still announced itself as "5.4.6-motion". The stamp is now read
     * from the installed package, so the header can never drift again.</p>
     */
    public static String buildStamp(Context c) {
        try {
            if (c != null) {
                PackageInfo info = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
                if (info != null && info.versionName != null && info.versionName.length() > 0) {
                    return "v" + info.versionName + " (" + info.versionCode + ")";
                }
            }
        } catch (Throwable ignored) {
        }
        return BUILD_STAMP;
    }

    /** The bullet used by the status lines, kept as an escape so the source stays ASCII. */
    private static final String BULLET = "\u2022";

    /** Callbacks always arrive on the main thread. */
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private ApkInstaller() {
    }

    /* ------------------------------------------------------------------ mode */

    /**
     * Returns the persisted installation mode, {@link #MODE_NORMAL} when nothing
     * was stored yet or when the stored value is nonsense.
     */
    public static int mode(Context c) {
        try {
            if (c == null) return MODE_NORMAL;
            SharedPreferences prefs = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            int stored = prefs.getInt(KEY_MODE, MODE_NORMAL);
            return stored == MODE_SHIZUKU ? MODE_SHIZUKU : MODE_NORMAL;
        } catch (Throwable ignored) {
            // A broken preference file must never take the app down.
            return MODE_NORMAL;
        }
    }

    /** Persists the installation mode and applies the change immediately. */
    public static void setMode(Context c, int mode) {
        if (c == null) return;
        int value = (mode == MODE_SHIZUKU) ? MODE_SHIZUKU : MODE_NORMAL;
        try {
            c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putInt(KEY_MODE, value)
                    .apply();
        } catch (Throwable ignored) {
        }
    }

    /** Human readable name of the current mode: {@code NORMAL} or {@code SHIZUKU}. */
    public static String modeName(Context c) {
        return mode(c) == MODE_SHIZUKU ? "SHIZUKU" : "NORMAL";
    }

    /** One short honest line describing the current mode and the Shizuku state. */
    public static String statusText(Context c) {
        final String stamp = buildStamp(c);
        try {
            if (mode(c) != MODE_SHIZUKU) {
                return "NORMAL  " + BULLET + "  SYSTEM INSTALLER DIALOG  "
                        + BULLET + "  BUILD " + stamp;
            }
            if (!shizukuRunning()) {
                return "SHIZUKU  " + BULLET + "  NOT RUNNING  "
                        + BULLET + "  BUILD " + stamp;
            }
            if (!permissionGranted()) {
                return "SHIZUKU  " + BULLET + "  PERMISSION NEEDED  "
                        + BULLET + "  BUILD " + stamp;
            }
            try {
                return "SHIZUKU  " + BULLET + "  READY  " + BULLET + "  UID " + Shizuku.getUid()
                        + "  " + BULLET + "  BUILD " + stamp;
            } catch (Throwable ignored) {
                return "SHIZUKU  " + BULLET + "  READY  " + BULLET + "  BUILD " + stamp;
            }
        } catch (Throwable ignored) {
            return "NORMAL  " + BULLET + "  SYSTEM INSTALLER DIALOG  "
                    + BULLET + "  BUILD " + stamp;
        }
    }

    /* -------------------------------------------------------------- shizuku */

    /** True when the Shizuku binder is alive. */
    public static boolean shizukuRunning() {
        try {
            return Shizuku.pingBinder();
        } catch (Throwable ignored) {
            // pingBinder() throws when the provider was never initialized.
            return false;
        }
    }

    /** True when Shizuku runs and this app already owns the Shizuku permission. */
    public static boolean shizukuReady() {
        try {
            return shizukuRunning() && permissionGranted();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * True when the Shizuku permission still has to be granted by the user.
     * Without a live binder the permission cannot be requested at all, so the
     * answer is false and the caller shows "not running" instead.
     */
    public static boolean needsShizukuPermission(Context c) {
        try {
            if (!shizukuRunning()) return false;
            return !permissionGranted();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Asks the Shizuku manager for the permission. Does nothing when the binder
     * is dead, the caller then shows "Shizuku is not running".
     */
    public static void requestShizukuPermission(Activity a) {
        try {
            if (a == null) return;
            if (!shizukuRunning()) return;
            if (permissionGranted()) return;
            Shizuku.requestPermission(SHIZUKU_REQUEST_CODE);
        } catch (Throwable ignored) {
            // The service can die between the check and the request.
        }
    }

    /** True when the silent Shizuku path can actually be used right now. */
    public static boolean silentAvailable(Context c) {
        try {
            return mode(c) == MODE_SHIZUKU && shizukuReady();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Stops the target process through the existing Shizuku shell.
     *
     * startActivity() alone only raises the old task. A native payload update
     * needs a new process so the newly installed libyinetsu_native.so is the
     * image that Android actually maps. Call this on a worker thread.
     */
    public static boolean forceStopShizuku(Context c, String packageName) {
        if (c == null || packageName == null || packageName.length() == 0) return false;
        if (!shizukuReady()) return false;
        try {
            ProcessResult result = runShizuku(new String[]{"am", "force-stop", packageName});
            return !result.timedOut && result.exitCode == 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Reads the Shizuku permission, a dead binder simply means "not granted". */
    private static boolean permissionGranted() {
        try {
            return Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /* --------------------------------------------------------------- install */

    /** Result of an install attempt, always delivered on the main thread. */
    public interface Callback {
        void onResult(boolean success, String message, boolean usedShizuku);

        /**
         * Reports the current step of the install.
         *
         * The silent install has no popup of its own, so the caller shows the
         * work itself. The steps arrive on the main thread, the default
         * implementation simply ignores them.
         */
        default void onStage(String stage) {
        }
    }

    /** Reports one step of the install on the main thread. */
    private static void stage(final Callback cb, final String text) {
        if (cb == null || text == null) return;
        MAIN.post(new Runnable() {
            @Override public void run() {
                try {
                    cb.onStage(text);
                } catch (Throwable ignored) {
                }
            }
        });
    }

    /**
     * Installs the APK in the selected mode.
     *
     * The work happens on a background thread, the callback is delivered on the
     * main thread. This method never throws: every failure is reported through
     * the callback.
     */
    public static void install(Context c, final File apk, final String packageName,
                               final boolean uninstallFirst, final Callback cb) {
        startInstall(c, apk, packageName, uninstallFirst, cb, false);
    }

    /**
     * Removes one installed package through Shizuku only after the caller has
     * shown an explicit confirmation to the user. This is intentionally a
     * separate action from install(), so install can never delete an app as
     * an implicit side effect.
     */
    public static void uninstallShizuku(Context context, final String packageName,
                                        final Callback callback) {
        if (packageName == null || packageName.trim().length() == 0) {
            report(callback, false, "PACKAGE NAME IS MISSING", true);
            return;
        }
        if (!shizukuReady()) {
            report(callback, false, "SHIZUKU IS NOT READY OR PERMISSION WAS REVOKED", true);
            return;
        }
        Thread worker = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    ProcessResult result = runShizuku(new String[]{"pm", "uninstall", packageName});
                    boolean success = result.succeeded();
                    String message = success ? "PACKAGE REMOVED" : failureMessage(result);
                    report(callback, success, message, true);
                } catch (Throwable failure) {
                    report(callback, false, describe(failure), true);
                }
            }
        }, "yinetsu-explicit-uninstall");
        worker.setDaemon(true);
        worker.start();
    }

    /**
     * Installs the APK silently, whatever mode is persisted.
     *
     * This is the escape hatch of the normal mode: when the Android installer
     * refuses the build, the silent path gives the user a second chance
     * without a popup.
     */
    public static void installSilently(Context c, final File apk, final String packageName,
                                       final boolean uninstallFirst, final Callback cb) {
        startInstall(c, apk, packageName, uninstallFirst, cb, true);
    }

    /** Starts the install worker, the work never happens on the UI thread. */
    private static void startInstall(final Context c, final File apk, final String packageName,
                                     final boolean uninstallFirst, final Callback cb,
                                     final boolean forceSilent) {
        try {
            Thread worker = new Thread(new Runnable() {
                @Override public void run() {
                    installWorker(c, apk, packageName, uninstallFirst, cb, forceSilent);
                }
            }, forceSilent ? "yinetsu-apk-installer-silent" : "yinetsu-apk-installer");
            worker.setDaemon(true);
            worker.start();
        } catch (Throwable failure) {
            // The thread could not even be created, report it instead of crashing.
            report(cb, false, describe(failure), false);
        }
    }

    /** The actual install worker, it always runs off the UI thread. */
    private static void installWorker(Context c, File apk, String packageName,
                                      boolean uninstallFirst, Callback cb, boolean forceSilent) {
        try {
            if (c == null) throw new IllegalArgumentException("context is missing");
            if (apk == null) throw new IllegalArgumentException("apk file is missing");

            int selected = forceSilent ? MODE_SHIZUKU : mode(c);
            if (selected != MODE_SHIZUKU) {
                // Android 8+ only opens the package installer when the app may
                // install packages and the user granted "install unknown apps".
                // Without it the installer screen never appears, so the state is
                // checked first and the settings page is opened instead.
                if (!unknownSourcesGranted(c)) {
                    openUnknownSourcesSettings(c);
                    report(cb, false, "INSTALL PERMISSION NEEDED  " + BULLET + "  ALLOW \"INSTALL UNKNOWN APPS\"", false);
                    return;
                }
                launchSystemInstaller(c, apk);
                report(cb, true, "INSTALLER OPENED", false);
                return;
            }

            if (!shizukuReady()) {
                // Never leave the user without a way to install: fall back to the popup.
                if (!unknownSourcesGranted(c)) {
                    openUnknownSourcesSettings(c);
                    report(cb, false, "INSTALL PERMISSION NEEDED  " + BULLET + "  ALLOW \"INSTALL UNKNOWN APPS\"", false);
                    return;
                }
                launchSystemInstaller(c, apk);
                report(cb, true, "SHIZUKU NOT READY  " + BULLET + "  INSTALLER OPENED", false);
                return;
            }

            if (!apk.isFile()) {
                report(cb, false, "APK NOT FOUND  " + BULLET + "  " + apk.getAbsolutePath(), true);
                return;
            }

            // The workspace lives on the external storage (FUSE) and the
            // package manager runs inside system_server: it is not allowed to
            // open a FUSE file, so stage a readable copy for Package Manager.
            makeReadable(apk);

            // Legacy callers may request replacement after their own flow has
            // already confirmed this action. PatchActivity now uses the newer
            // separate confirmation flow and always passes false here.
            if (uninstallFirst && packageName != null && packageName.length() > 0) {
                try {
                    ProcessResult removal = runShizuku(new String[]{"pm", "uninstall", packageName});
                    if (!removal.succeeded()) {
                        // The old build is still there. A monolithic package can
                        // never update a split install, so the install would die
                        // with INSTALL_FAILED_MISSING_SPLIT. Saying so now is
                        // better than a mystery error from the installer.
                        report(cb, false, "THE OLD BUILD COULD NOT BE REMOVED  •  "
                                + removal.combined().trim(), true);
                        return;
                    }
                } catch (Throwable ignored) {
                    // The subsequent install reports the package manager's real result.
                }
            }

            long started = System.currentTimeMillis();
            ProcessResult result = installViaShizuku(apk, cb);
            long elapsed = System.currentTimeMillis() - started;

            if (result.succeeded()) {
                report(cb, true, "INSTALLED SILENTLY  " + BULLET + "  " + elapsed + " ms", true);
                return;
            }
            report(cb, false, failureMessage(result), true);
        } catch (Throwable failure) {
            report(cb, false, describe(failure), false);
        }
    }

    /**
     * Makes the APK readable for the shell user.
     *
     * The workspace files are created with private permissions, and the Shizuku
     * shell runs as uid 2000. Without this the silent install fails with a
     * permission error that looks like a broken package.
     */
    private static void makeReadable(File apk) {
        try {
            apk.setReadable(true, false);
        } catch (Throwable ignored) {
            // A file system that refuses the change is not fatal: pm reports the
            // real reason and the system installer path still works.
        }
    }

    /**
     * Installs the APK through the Shizuku shell.
     *
     * The workspace file can never be given to the package manager: the
     * manager lives inside system_server and system_server is not allowed to
     * read the FUSE mount of the external storage, the install dies with
     * "AVC: DENIED { READ } FOR SCONTEXT=U:R:SYSTEM_SERVER:S0". The APK is
     * therefore streamed into /data/local/tmp (a shell owned directory every
     * reader may open) and the package manager installs that copy.
     *
     * When the staged copy is refused anyway, the APK is streamed straight
     * into the package manager, so no path is involved at all.
     */
    private static ProcessResult installViaShizuku(File apk, Callback cb) throws Exception {
        // A big APK is streamed straight into the package manager.
        //
        // The staged copy in /data/local/tmp is a second full write of the
        // file: a 180 MB game was written there before the package manager
        // even saw it. The stream needs no path at all, so system_server never
        // opens a file of the external storage either.
        if (apk.length() > STREAM_THRESHOLD_BYTES) {
            stage(cb, "STREAMING APK…");
            ProcessResult streamed = runShizukuWithApk(new String[]{
                    "pm", "install", "-r", "-d", "-S",
                    String.valueOf(apk.length()), SHELL_TMP_APK}, apk);
            if (streamed != null) {
                if (streamed.succeeded()) {
                    streamed.note = "APK STREAMED INTO PM  " + BULLET + "  NO FILE PATH";
                    return streamed;
                }
                if (isPackageManagerVerdict(streamed)) {
                    // The package manager answered: that is the real reason of
                    // the failure, not a broken stream. The staged copy would
                    // only repeat the same error.
                    streamed.note = "APK STREAMED INTO PM  " + BULLET + "  NO FILE PATH";
                    return streamed;
                }
            }
            // The stream itself did not work: the staged copy is the fallback.
        }
        stage(cb, "STAGING APK…");
        StageResult stage = stageToShellTmp(apk);
        if (stage.ok) {
            stage(cb, "INSTALLING…");
            ProcessResult install = runShizuku(new String[]{
                    "pm", "install", "-r", "-d", SHELL_TMP_APK});
            ProcessResult streamed = null;
            if (!install.succeeded()) {
                // Some builds refuse to open the staged copy, the APK then goes
                // straight into the pipe of the package manager.
                stage(cb, "INSTALLING…");
                streamed = runShizukuWithApk(new String[]{
                        "pm", "install", "-r", "-d", "-S",
                        String.valueOf(apk.length()), SHELL_TMP_APK}, apk);
            }
            removeShellTmp();
            if (install.succeeded()) {
                install.note = stage.note;
                return install;
            }
            if (streamed != null && streamed.succeeded()) {
                streamed.note = "APK STREAMED INTO PM  " + BULLET + "  NO FILE PATH";
                return streamed;
            }
            if (install.combined().trim().length() > 0) {
                // The first error names the real reason (a wrong signature, a
                // missing permission), the streamed attempt only repeats it.
                install.note = stage.note;
                return install;
            }
            if (streamed != null) {
                streamed.note = stage.note;
                return streamed;
            }
            install.note = stage.note;
            return install;
        }

        // The upload did not work: the APK goes straight into the pipe.
        stage(cb, "STREAMING APK…");
        ProcessResult streamed = runShizukuWithApk(new String[]{
                "pm", "install", "-r", "-d", "-S",
                String.valueOf(apk.length()), SHELL_TMP_APK}, apk);
        if (streamed != null) {
            if (streamed.succeeded()) {
                streamed.note = "APK STREAMED INTO PM  " + BULLET + "  NO FILE PATH";
            } else {
                streamed.note = stage.note;
            }
            return streamed;
        }
        ProcessResult failed = new ProcessResult();
        failed.err = stage.note;
        failed.note = stage.note;
        return failed;
    }

    /**
     * True when the package manager itself answered.
     *
     * The output of "pm install" names the reason of the refusal
     * ("Failure [INSTALL_FAILED_MISSING_SPLIT: ...]"). A stream that broke on
     * the way has no such verdict: that one is worth a second try with the
     * staged copy.
     */
    private static boolean isPackageManagerVerdict(ProcessResult result) {
        if (result == null) return false;
        String text = result.combined();
        return text.contains("INSTALL_FAILED") || text.contains("Failure [");
    }

    /** The outcome of the staging step. */
    private static final class StageResult {
        boolean ok;
        String note = "";
        long stagedSize;
    }

    /**
     * Copies the APK into /data/local/tmp through the Shizuku shell.
     *
     * The file belongs to the shell user, the permissions are widened so the
     * package manager may open it, and the size is verified: a truncated
     * upload is a broken APK and must never reach the package manager.
     */
    private static StageResult stageToShellTmp(File apk) {
        StageResult stage = new StageResult();
        ProcessResult upload = uploadToShellTmp(apk);
        if (upload == null || !upload.succeeded()) {
            stage.note = "UPLOAD TO " + SHELL_TMP_APK + " FAILED";
            return stage;
        }
        // The umask of the shell can be strict, the copy has to stay readable.
        try {
            runShizuku(new String[]{"chmod", "644", SHELL_TMP_APK});
        } catch (Throwable ignored) {
        }
        long expected = apk.length();
        long actual = shellFileSize(SHELL_TMP_APK);
        if (expected > 0 && actual > 0 && actual != expected) {
            stage.note = "STAGED COPY IS TRUNCATED  " + BULLET + "  " + actual
                    + " OF " + expected + " B";
            return stage;
        }
        stage.ok = true;
        stage.stagedSize = actual > 0 ? actual : expected;
        stage.note = "APK STAGED AT " + SHELL_TMP_APK + "  " + BULLET + "  "
                + stage.stagedSize + " B";
        return stage;
    }

    /** Reads the size of a file inside the shell, -1 when it cannot be read. */
    private static long shellFileSize(String path) {
        try {
            ProcessResult result = runShizuku(new String[]{"stat", "-c", "%s", path});
            String text = result.out == null ? "" : result.out.trim();
            if (text.length() == 0) {
                result = runShizuku(new String[]{"wc", "-c", path});
                text = result.out == null ? "" : result.out.trim();
                int space = text.indexOf(' ');
                if (space > 0) text = text.substring(0, space);
            }
            return Long.parseLong(text.trim());
        } catch (Throwable ignored) {
            return -1L;
        }
    }

    /** Removes the staged copy, the next run overwrites it anyway. */
    private static void removeShellTmp() {
        try {
            runShizuku(new String[]{"rm", "-f", SHELL_TMP_APK});
        } catch (Throwable ignored) {
        }
    }

    /**
     * Streams the APK into /data/local/tmp through the Shizuku shell.
     *
     * "cat > file" is run by the shell, the APK bytes are written into its
     * standard input. The file ends up owned by the shell user, so pm can open
     * it without any FUSE or SELinux trouble.
     */
    private static ProcessResult uploadToShellTmp(File apk) {
        ShizukuRemoteProcess process = null;
        try {
            process = Shizuku.newProcess(new String[]{
                    "sh", "-c", "umask 022; cat > " + SHELL_TMP_APK}, null, null);
            if (process == null) return null;
            ProcessResult result = new ProcessResult();
            StreamReader outReader = null;
            StreamReader errReader = null;
            try {
                outReader = new StreamReader(process.getInputStream());
                errReader = new StreamReader(process.getErrorStream());
                outReader.start();
                errReader.start();

                streamApkTo(process, apk);

                boolean finished = waitForProcess(process, COMMAND_TIMEOUT_SECONDS);
                result.timedOut = !finished;
                if (!finished) {
                    try { process.destroy(); } catch (Throwable ignored) { }
                }
                joinQuietly(outReader, 5000L);
                joinQuietly(errReader, 5000L);
                result.out = outReader == null ? "" : outReader.text();
                result.err = errReader == null ? "" : errReader.text();
                try {
                    result.exitCode = process.exitValue();
                } catch (Throwable ignored) {
                    result.exitCode = -1;
                }
            } finally {
                try { process.destroy(); } catch (Throwable ignored) { }
            }
            if (result.timedOut) return null;
            // "cat" prints nothing, so an exit code of zero is the success.
            return result.exitCode == 0 ? result : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Runs a command through the Shizuku shell and streams the APK into its
     * standard input.
     *
     * This is the path without any file: the package manager receives the
     * bytes through the pipe, so no path is opened by system_server and the
     * FUSE denial can not happen anymore.
     */
    private static ProcessResult runShizukuWithApk(String[] command, File apk) {
        ShizukuRemoteProcess process = null;
        try {
            process = Shizuku.newProcess(command, null, null);
            if (process == null) return null;
            ProcessResult result = new ProcessResult();
            StreamReader outReader = null;
            StreamReader errReader = null;
            try {
                outReader = new StreamReader(process.getInputStream());
                errReader = new StreamReader(process.getErrorStream());
                outReader.start();
                errReader.start();

                streamApkTo(process, apk);

                boolean finished = waitForProcess(process, COMMAND_TIMEOUT_SECONDS);
                result.timedOut = !finished;
                if (!finished) {
                    try { process.destroy(); } catch (Throwable ignored) { }
                }
                joinQuietly(outReader, 5000L);
                joinQuietly(errReader, 5000L);
                result.out = outReader == null ? "" : outReader.text();
                result.err = errReader == null ? "" : errReader.text();
                try {
                    result.exitCode = process.exitValue();
                } catch (Throwable ignored) {
                    result.exitCode = -1;
                }
            } finally {
                try { process.destroy(); } catch (Throwable ignored) { }
            }
            return result;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Streams the whole APK into the standard input of a running process. */
    private static void streamApkTo(ShizukuRemoteProcess process, File apk) throws Exception {
        OutputStream sink = process.getOutputStream();
        InputStream source = new FileInputStream(apk);
        try {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = source.read(buffer)) > 0) {
                sink.write(buffer, 0, read);
            }
            sink.flush();
        } finally {
            try { sink.close(); } catch (Throwable ignored) { }
            try { source.close(); } catch (Throwable ignored) { }
        }
    }

    /**
     * True when the app may open the system package installer.
     *
     * Android 8+ needs the REQUEST_INSTALL_PACKAGES permission plus the
     * "install unknown apps" switch of this app. Without both the installer
     * activity refuses to start and nothing shows up on the screen.
     */
    public static boolean unknownSourcesGranted(Context c) {
        try {
            if (c == null) return false;
            if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O) return true;
            return c.getPackageManager().canRequestPackageInstalls();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Opens the "install unknown apps" page of this app.
     *
     * When the per app page is not available the app details page is used, so
     * the user always lands on a place where the switch can be flipped.
     */
    public static void openUnknownSourcesSettings(Context c) {
        try {
            if (c == null) return;
            Intent intent = new Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + c.getPackageName()));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(intent);
            return;
        } catch (Throwable ignored) {
        }
        try {
            Intent fallback = new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + c.getPackageName()));
            fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(fallback);
        } catch (Throwable ignored) {
        }
    }

    /**
     * Opens the Android system installer for the given APK through the existing
     * {@link ApkProvider} content URI.
     */
    public static void launchSystemInstaller(Context c, File apk) {
        if (c == null) throw new IllegalArgumentException("context is missing");
        if (apk == null) throw new IllegalArgumentException("apk file is missing");
        // The installer runs as system_server and cannot read a FUSE file of the
        // external storage, so the APK is copied into the private cache first.
        // When that copy fails the install is stopped right here: serving the
        // workspace file again would only bring the same AVC denial back.
        File served = ApkProvider.setPending(c, apk);
        if (served == null) {
            throw new IllegalStateException("the APK could not be staged in the app cache");
        }
        Intent intent = new Intent(Intent.ACTION_INSTALL_PACKAGE);
        intent.setDataAndType(ApkProvider.uri(), "application/vnd.android.package-archive");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        if (!(c instanceof Activity)) {
            // A service or application context cannot start an activity in its own task.
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        }
        c.startActivity(intent);
    }

    /* ------------------------------------------------------------ shizuku pm */

    /** Captured result of one Shizuku shell command. */
    private static final class ProcessResult {
        String out = "";
        String err = "";
        int exitCode = -1;
        boolean timedOut;
        /** Extra context for the failure line, for example the staged copy. */
        String note = "";

        String combined() {
            return out + "\n" + err;
        }

        /** The package manager prints "Success" when the package was installed. */
        boolean succeeded() {
            if (timedOut) return false;
            if (combined().contains("Success")) return true;
            // A silent pm without any output and a zero exit code is a success too.
            return exitCode == 0 && out.trim().length() == 0 && err.trim().length() == 0;
        }
    }

    /**
     * Runs one command through the Shizuku shell and captures stdout and stderr.
     * Both streams are drained on their own threads, a full pipe buffer must
     * never deadlock the install.
     */
    private static ProcessResult runShizuku(String[] command) throws Exception {
        ShizukuRemoteProcess process = Shizuku.newProcess(command, null, null);
        if (process == null) throw new IllegalStateException("Shizuku did not start the process");
        ProcessResult result = new ProcessResult();
        StreamReader outReader = null;
        StreamReader errReader = null;
        try {
            outReader = new StreamReader(process.getInputStream());
            errReader = new StreamReader(process.getErrorStream());
            outReader.start();
            errReader.start();

            boolean finished = waitForProcess(process, COMMAND_TIMEOUT_SECONDS);
            result.timedOut = !finished;
            if (!finished) {
                try {
                    process.destroy();
                } catch (Throwable ignored) {
                }
            }

            // The pipes close with the process, give the readers a short grace period.
            joinQuietly(outReader, 5000L);
            joinQuietly(errReader, 5000L);
            result.out = outReader == null ? "" : outReader.text();
            result.err = errReader == null ? "" : errReader.text();
            try {
                result.exitCode = process.exitValue();
            } catch (Throwable ignored) {
                result.exitCode = -1;
            }
        } finally {
            try {
                process.destroy();
            } catch (Throwable ignored) {
            }
        }
        return result;
    }

    /**
     * Waits for a Shizuku process with a hard timeout.
     *
     * Newer Shizuku builds know waitForTimeout, older ones only know waitFor,
     * so the fallback waits on a helper thread instead of blocking forever.
     */
    private static boolean waitForProcess(ShizukuRemoteProcess process, long timeoutSeconds) {
        try {
            return process.waitForTimeout(timeoutSeconds, TimeUnit.SECONDS);
        } catch (NoSuchMethodError | AbstractMethodError missing) {
            return waitForGuarded(process, timeoutSeconds);
        } catch (InterruptedException interrupted) {
            // The thread was interrupted: the command is not finished.
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Fallback for Shizuku builds without waitForTimeout: wait on a helper thread. */
    private static boolean waitForGuarded(final ShizukuRemoteProcess process, long timeoutSeconds) {
        Thread waiter = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    process.waitFor();
                } catch (Throwable ignored) {
                }
            }
        }, "yinetsu-shizuku-wait");
        waiter.setDaemon(true);
        waiter.start();
        try {
            waiter.join(timeoutSeconds * 1000L);
        } catch (Throwable ignored) {
        }
        return !waiter.isAlive();
    }

    /** Drains one process stream into memory without blocking the caller. */
    private static final class StreamReader extends Thread {
        private final InputStream input;
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();

        StreamReader(InputStream input) {
            super("yinetsu-shizuku-stream");
            this.input = input;
            setDaemon(true);
        }

        @Override public void run() {
            byte[] chunk = new byte[4096];
            try {
                int read;
                while ((read = input.read(chunk)) > 0) {
                    if (buffer.size() + read > MAX_STREAM_CHARS) {
                        int room = MAX_STREAM_CHARS - buffer.size();
                        if (room > 0) buffer.write(chunk, 0, room);
                        break;
                    }
                    buffer.write(chunk, 0, read);
                }
            } catch (Throwable ignored) {
                // A closed pipe ends the stream, the exit code carries the real verdict.
            }
        }

        String text() {
            try {
                return new String(buffer.toByteArray(), "UTF-8");
            } catch (Throwable ignored) {
                return "";
            }
        }
    }

    private static void joinQuietly(Thread thread, long millis) {
        if (thread == null) return;
        try {
            thread.join(millis);
        } catch (Throwable ignored) {
        }
    }

    /* --------------------------------------------------------------- output */

    /**
     * Builds the short failure line from the package manager output.
     *
     * The line carries the real reason of the package manager plus the note
     * of the installer (where the APK was staged), so the next report is
     * actionable instead of a guess.
     */
    private static String failureMessage(ProcessResult result) {
        if (result.timedOut) {
            return "INSTALL TIMED OUT AFTER " + COMMAND_TIMEOUT_SECONDS + " S";
        }
        StringBuilder builder = new StringBuilder();
        builder.append("SHIZUKU INSTALL FAILED");
        String first = firstMeaningfulLine(result.err);
        if (first == null) first = firstMeaningfulLine(result.out);
        if (first == null) {
            builder.append("  ").append(BULLET).append("  EXIT ").append(result.exitCode);
        } else {
            builder.append("  ").append(BULLET).append("  ").append(cleanFailure(first));
        }
        // The two classic verdicts of the package manager are explained in one
        // line: the raw text of the package manager only repeats the code and
        // leaves the user without an action.
        String hint = installHint(first);
        if (hint != null) {
            builder.append("\n").append(hint);
        } else {
            String second = secondMeaningfulLine(result.err, result.out);
            if (second != null && !repeats(first, second)) {
                builder.append("\n").append(cleanFailure(second));
            }
        }
        if (result.note != null && result.note.trim().length() > 0
                && (hint == null || !result.note.toUpperCase(Locale.US).contains("INSTALL FAILED"))) {
            builder.append("\n").append(result.note.trim());
        }
        String message = builder.toString();
        if (message.length() > MAX_FAILURE_CHARS) {
            message = message.substring(0, MAX_FAILURE_CHARS - 3) + "...";
        }
        return message;
    }

    /**
     * The action that solves a verdict of the package manager.
     *
     * <p>A missing split means that the app that is still installed was
     * installed as a split package. A monolithic APK can never take the place
     * of a split install, so the old app has to go first. The package manager
     * only says "MISSING SPLIT" and leaves the rest to a guess.</p>
     */
    private static String installHint(String first) {
        if (first == null) return null;
        String flat = first.toUpperCase(Locale.US).replace('_', ' ');
        if (flat.contains("MISSING SPLIT")) {
            return "THE INSTALLED APP IS A SPLIT PACKAGE  " + BULLET
                    + "  REMOVE IT FIRST, THEN INSTALL AGAIN";
        }
        if (flat.contains("UPDATE INCOMPATIBLE") || flat.contains("INSTALL PARSE FAILED")) {
            return "THE INSTALLED APP WAS SIGNED WITH ANOTHER KEY  " + BULLET
                    + "  REMOVE IT FIRST, THEN INSTALL AGAIN";
        }
        return null;
    }

    /** True when the second line only repeats the first one. */
    private static boolean repeats(String first, String second) {
        if (first == null || second == null) return false;
        String a = cleanFailure(first);
        String b = cleanFailure(second);
        if (a.equals(b)) return true;
        return b.startsWith(a) || a.startsWith(b);
    }

    /** Cleans one raw line of the package manager output. */
    private static String cleanFailure(String line) {
        String cleaned = line.trim();
        if (cleaned.startsWith("Failure [")) cleaned = cleaned.substring("Failure [".length());
        if (cleaned.endsWith("]")) cleaned = cleaned.substring(0, cleaned.length() - 1);
        cleaned = cleaned.replace("!", "").trim();
        if (cleaned.length() == 0) return "UNKNOWN ERROR";
        return cleaned.toUpperCase(Locale.US);
    }

    /** Returns the first line that carries information, skipping empty noise. */
    private static String firstMeaningfulLine(String text) {
        if (text == null) return null;
        String[] lines = text.split("\\r?\\n");
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.length() == 0) continue;
            if ("Failure [".equals(trimmed)) continue;
            if ("Failure".equals(trimmed)) continue;
            if ("]".equals(trimmed)) continue;
            if ("[".equals(trimmed)) continue;
            return trimmed;
        }
        return null;
    }

    /** Returns the second informative line, the detail behind the headline. */
    private static String secondMeaningfulLine(String first, String second) {
        String head = firstMeaningfulLine(first);
        String[] lines = (second == null ? "" : second).split("\\r?\\n");
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.length() == 0) continue;
            if ("Failure [".equals(trimmed)) continue;
            if ("Failure".equals(trimmed)) continue;
            if ("]".equals(trimmed)) continue;
            if ("[".equals(trimmed)) continue;
            if (head != null && trimmed.equals(head)) continue;
            return trimmed;
        }
        return null;
    }

    /** Exception text that is safe to show to the user. */
    private static String describe(Throwable failure) {
        try {
            String message = failure.getMessage();
            if (message == null || message.trim().length() == 0) {
                message = failure.getClass().getSimpleName();
            }
            String upper = message.toUpperCase(Locale.US);
            if (upper.length() > MAX_FAILURE_CHARS) {
                upper = upper.substring(0, MAX_FAILURE_CHARS - 3) + "...";
            }
            return upper;
        } catch (Throwable ignored) {
            return "INSTALL FAILED";
        }
    }

    /** Delivers the result on the main thread, a broken callback is ignored. */
    private static void report(final Callback cb, final boolean success, final String message,
                               final boolean usedShizuku) {
        if (cb == null) return;
        try {
            MAIN.post(new Runnable() {
                @Override public void run() {
                    try {
                        cb.onResult(success, message, usedShizuku);
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable ignored) {
        }
    }
}
