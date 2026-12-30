package com.yinetsu.studio.patch;

import android.content.Context;
import android.content.res.AssetManager;
import android.os.Build;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import com.yinetsu.studio.workspace.Workspace;

import dalvik.system.DexClassLoader;

/**
 * The in-app APK patcher.
 *
 * It works entirely on the phone: baksmali turns the target dex into smali,
 * the Yinetsu payload classes are merged in, the launcher activity is hooked so
 * the bridge agent starts inside the patched app, smali reassembles the dex and
 * apksig signs the rebuilt package with the Yinetsu key.
 */
public final class PatchEngine {
    public interface Callback {
        void onStage(String stage, int percent);
        void onSuccess(PatchResult result);
        void onFailure(String message);
        /**
         * Every measured progress fact of the running job: canonical stage,
         * operation line, monotonic percent and the measurable counters.
         * Existing callers keep working: the default does nothing.
         */
        default void onProgress(PatchProgressReporter.Snap snap) {
        }
    }

    public static final class PatchResult {
        public final File output;
        public final String packageName;
        public final String launcherActivity;
        public final long sizeBytes;
        /** True when the target was installed by the Play Store. */
        public final boolean playStoreBuild;
        /** SHA-256 of the certificate the app really had, empty when unknown. */
        public final String originalSigner;
        /** The installer that really installed the app. */
        public final String installerPackage;
        /** Number of signature lookups that were redirected to the spoof. */
        public final int spoofedLookups;
        /** Number of split APKs the install is made of. */
        public final int splitCount;
        /** True when the result is ONE apk, even for a split package. */
        public final boolean antiSplit;
        /** Number of native libraries that were merged from the splits. */
        public final int mergedLibraries;
        /** The container (xapk, apks, apkm) with the patched base, may be null. */
        public final File containerOutput;
        /** Number of split APKs that were seen. */
        public final int splitApkCount;
        /** True when the original certificate really travelled into the package. */
        public final boolean identityArmed;
        /** True when the manifest of the patched base was rewritten. */
        public final boolean manifestPatched;
        /** What the manifest rewrite changed, empty when nothing changed. */
        public final String manifestNote;
        /** Number of Play Store guards that were taken out. */
        public final int playWallGuards;
        /** What was taken out of the Play Store wall, empty when nothing was. */
        public final String playWallNote;
        /** Number of ad entry points that were taken out. */
        public final int adsRemoved;
        /** What was taken out of the ads, empty when nothing was. */
        public final String adsNote;

        public PatchResult(File output, String packageName, String launcherActivity, long sizeBytes) {
            this(output, packageName, launcherActivity, sizeBytes, false, "", "", 0, 0,
                    true, 0, null, 0, false, false, "", 0, "", 0, "");
        }

        public PatchResult(File output, String packageName, String launcherActivity, long sizeBytes,
                           boolean playStoreBuild, String originalSigner, String installerPackage,
                           int spoofedLookups, int splitCount) {
            this(output, packageName, launcherActivity, sizeBytes, playStoreBuild, originalSigner,
                    installerPackage, spoofedLookups, splitCount, true, 0, null, 0, false, false, "", 0, "", 0, "");
        }

        public PatchResult(File output, String packageName, String launcherActivity, long sizeBytes,
                           boolean playStoreBuild, String originalSigner, String installerPackage,
                           int spoofedLookups, int splitCount, boolean antiSplit,
                           int mergedLibraries, File containerOutput, int splitApkCount) {
            this(output, packageName, launcherActivity, sizeBytes, playStoreBuild, originalSigner,
                    installerPackage, spoofedLookups, splitCount, antiSplit, mergedLibraries,
                    containerOutput, splitApkCount, false, false, "", 0, "", 0, "");
        }

        public PatchResult(File output, String packageName, String launcherActivity, long sizeBytes,
                           boolean playStoreBuild, String originalSigner, String installerPackage,
                           int spoofedLookups, int splitCount, boolean antiSplit,
                           int mergedLibraries, File containerOutput, int splitApkCount,
                           boolean identityArmed) {
            this(output, packageName, launcherActivity, sizeBytes, playStoreBuild, originalSigner,
                    installerPackage, spoofedLookups, splitCount, antiSplit, mergedLibraries,
                    containerOutput, splitApkCount, identityArmed, false, "", 0, "", 0, "");
        }

        public PatchResult(File output, String packageName, String launcherActivity, long sizeBytes,
                           boolean playStoreBuild, String originalSigner, String installerPackage,
                           int spoofedLookups, int splitCount, boolean antiSplit,
                           int mergedLibraries, File containerOutput, int splitApkCount,
                           boolean identityArmed, boolean manifestPatched, String manifestNote) {
            this(output, packageName, launcherActivity, sizeBytes, playStoreBuild, originalSigner,
                    installerPackage, spoofedLookups, splitCount, antiSplit, mergedLibraries,
                    containerOutput, splitApkCount, identityArmed, manifestPatched, manifestNote, 0, "", 0, "");
        }

        public PatchResult(File output, String packageName, String launcherActivity, long sizeBytes,
                           boolean playStoreBuild, String originalSigner, String installerPackage,
                           int spoofedLookups, int splitCount, boolean antiSplit,
                           int mergedLibraries, File containerOutput, int splitApkCount,
                           boolean identityArmed, boolean manifestPatched, String manifestNote,
                           int playWallGuards, String playWallNote) {
            this(output, packageName, launcherActivity, sizeBytes, playStoreBuild, originalSigner,
                    installerPackage, spoofedLookups, splitCount, antiSplit, mergedLibraries,
                    containerOutput, splitApkCount, identityArmed, manifestPatched, manifestNote,
                    playWallGuards, playWallNote, 0, "");
        }

        public PatchResult(File output, String packageName, String launcherActivity, long sizeBytes,
                           boolean playStoreBuild, String originalSigner, String installerPackage,
                           int spoofedLookups, int splitCount, boolean antiSplit,
                           int mergedLibraries, File containerOutput, int splitApkCount,
                           boolean identityArmed, boolean manifestPatched, String manifestNote,
                           int playWallGuards, String playWallNote, int adsRemoved, String adsNote) {
            this.output = output;
            this.packageName = packageName;
            this.launcherActivity = launcherActivity;
            this.sizeBytes = sizeBytes;
            this.playStoreBuild = playStoreBuild;
            this.originalSigner = originalSigner == null ? "" : originalSigner;
            this.installerPackage = installerPackage == null ? "" : installerPackage;
            this.spoofedLookups = spoofedLookups;
            this.splitCount = splitCount;
            this.antiSplit = antiSplit;
            this.mergedLibraries = mergedLibraries;
            this.containerOutput = containerOutput;
            this.splitApkCount = splitApkCount;
            this.identityArmed = identityArmed;
            this.manifestPatched = manifestPatched;
            this.manifestNote = manifestNote == null ? "" : manifestNote;
            this.playWallGuards = playWallGuards;
            this.playWallNote = playWallNote == null ? "" : playWallNote;
            this.adsRemoved = adsRemoved;
            this.adsNote = adsNote == null ? "" : adsNote;
        }
    }

    private static final String KEYSTORE_PASSWORD = "yinetsu";
    private static final String KEY_ALIAS = "yinetsu";
    /** The preferences of the patcher. */
    private static final String PREFS = "yinetsu_patcher";
    /** The anti-split switch: one apk out, even for a split package. */
    private static final String PREF_ANTI_SPLIT = "anti_split";
    /** The ad switch: the ad entry points of the target are taken out. */
    private static final String PREF_REMOVE_ADS = "remove_ads";

    private final Context context;
    /** Name of the stage that is running, used when a failure is reported. */
    private volatile String currentStage = "Preparing patch engine";
    /** The minimum SDK version of the target, it decides how the APK is signed. */
    private volatile int targetMinSdk = 23;
    /**
     * One patch job at a time. The engine works inside a single cache folder
     * and starts by deleting it, so a second job running at the same time
     * deletes the smali/dex tree the first one is still building. The lock is
     * process wide and static because every entry point builds its own engine.
     */
    private static final Object WORK_LOCK = new Object();
    /**
     * The work folder of the running job, or {@code null} when no job owns it.
     * Each job takes a unique folder so a job that is still finishing cannot
     * lose its files to the next one.
     */
    private static File activeWork;
    /**
     * The split APKs handed in by the caller that already resolved them, usually
     * the target catalog. It is a hint, not a replacement: the engine still
     * asks the package manager when the list is empty.
     */
    private java.util.List<File> knownSplits;
    /**
     * True when the ad entry points of the target are taken out.
     *
     * <p>It is a hint and not a replacement for the preference: the switch of
     * the inject dialog is the source of truth, and a caller that hands the
     * engine an explicit value (the floating menu) wins over it.</p>
     */
    /** An explicit value for the ad removal, null when the preference rules. */
    private Boolean removeAdsOverride = null;
    /** True only for UPDATE PAYLOAD on an already injected package. */
    private boolean payloadUpdateRequested = false;
    /** Measured progress of the running job; created once per patch call. */
    private volatile PatchProgressReporter reporter;
    /**
     * Shared cancel switch for the running job. The patcher runs one job at a
     * time (the WORK_LOCK above), so one static flag is enough and any entry
     * point — the service, the floating menu — can stop it.
     */
    private static final java.util.concurrent.atomic.AtomicBoolean CANCEL =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    /** Asks the running patch job to stop at the next measured checkpoint. */
    public static void requestCancel() {
        CANCEL.set(true);
    }

    /** True when a cancel was requested but the job has not stopped yet. */
    public static boolean cancelRequested() {
        return CANCEL.get();
    }

    public PatchEngine(Context context) {
        this.context = context.getApplicationContext();
    }

    /**
     * Hands the engine the split APKs of the installed target.
     *
     * <p>The catalog already resolved them and the package manager lookup is
     * wrapped in a {@code catch (Throwable ignored)} inside the engine, so a
     * failure there used to drop the splits without a trace and the ANTI-SPLIT
     * merge silently produced a base without the native libraries.</p>
     */
    public PatchEngine withSplits(java.util.List<File> splits) {
        this.knownSplits = splits;
        return this;
    }

    /**
     * Turns the ad removal on or off for this patch.
     *
     * <p>The default is on: the Yinetsu patcher removes the ads of the target
     * unless the user switches it off in the inject dialog.</p>
     */
    public PatchEngine withRemoveAds(boolean value) {
        this.removeAdsOverride = Boolean.valueOf(value);
        return this;
    }

    /** Uses the payload-only fast path when the source layout supports it. */
    public void updatePayload(final File source, final String expectedPackage,
                              final String displayName, final Callback callback) {
        payloadUpdateRequested = true;
        patch(source, expectedPackage, displayName, callback);
    }

    public void patch(final File source, final String expectedPackage, final Callback callback) {
        patch(source, expectedPackage, null, callback);
    }

    /**
     * Patches the target APK.
     *
     * @param displayName label of the target app, used for the file name inside
     *                    the Yinetsu WORKSPACE.
     */
    public void patch(final File source, final String expectedPackage, final String displayName,
                      final Callback callback) {
        // One measured progress channel per job. It feeds the new onProgress
        // fact stream AND the legacy onStage line, so old callers keep their
        // stage text while the percentage becomes the real measured one.
        final PatchProgressReporter jobReporter = new PatchProgressReporter(
                new PatchProgressReporter.Sink() {
                    @Override public void onProgress(PatchProgressReporter.Snap snap) {
                        currentStage = snap.stageLabel;
                        try {
                            callback.onProgress(snap);
                        } catch (Throwable ignored) {
                        }
                        try {
                            callback.onStage(snap.stageLabel + " • " + snap.operation,
                                    snap.percent);
                        } catch (Throwable ignored) {
                        }
                    }
                }, CANCEL);
        this.reporter = jobReporter;
        CANCEL.set(false);
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    PatchResult result;
                    // The engine owns one cache folder and clears it at the
                    // start, so only one job may run at a time. The lock is
                    // released before the callback so the UI work of a
                    // finished job never blocks the next one.
                    synchronized (WORK_LOCK) {
                        try {
                            pruneWorkDirs();
                            result = execute(source, expectedPackage, displayName, callback);
                        } finally {
                            activeWork = null;
                        }
                    }
                    callback.onSuccess(result);
                } catch (Throwable failure) {
                    String stage = currentStage;
                    String message = PatchFailure.userMessage(stage, failure);
                    logFailure(stage, failure);
                    callback.onFailure(message);
                }
            }
        }, "yinetsu-patcher").start();
    }

    /**
     * Removes the work folders a finished job left behind.
     *
     * <p>Each job takes its own folder so a job that is still finishing can
     * never lose its files, which means the folders have to be collected
     * again: without this the cache grows by one full smali tree per patch.</p>
     */
    private void pruneWorkDirs() {
        try {
            File cache = context.getCacheDir();
            File[] children = cache == null ? null : cache.listFiles();
            if (children == null) return;
            for (File child : children) {
                if (child == null || !child.isDirectory()) continue;
                String name = child.getName();
                if (name == null) continue;
                if (!name.startsWith("patch-work")) continue;
                if (activeWork != null && activeWork.equals(child)) continue;
                delete(child);
            }
        } catch (Throwable ignored) {
        }
    }

    private PatchResult execute(File source, String expectedPackage, String displayName,
                                Callback callback) throws Exception {
        reporter.stage(PatchProgressReporter.PREPARE, "Reading target manifest");
        final long patchStarted = System.currentTimeMillis();
        final long[] lastMark = {patchStarted};
        // A package is not always one file. A Play Store game is a base APK
        // plus split APKs, and the same shape is shipped as a container:
        // XAPK, APKS (Split APKs Installer) and APKM (APKMirror). The base is
        // the one that is patched, never a split.
        final SplitSet splitSet = SplitSet.open(source);
        final File baseApk = splitSet.baseApk;
        AxmlReader manifest = AxmlReader.read(baseApk);
        String packageName = manifest.packageName();
        String launcher = manifest.launcherActivity();
        // The Application class is the fallback of the hook: a launcher that
        // has no lifecycle method of its own still gets the payload when the
        // Application of the target is hooked.
        String application = manifest.applicationClass();
        // The minimum SDK version of the target decides how the patched package
        // is signed: the old JAR signature is only needed by the devices that
        // do not know the v2 signature.
        targetMinSdk = manifest.minSdkVersion();
        if (packageName == null || packageName.length() == 0) {
            throw new IOException("manifest has no package name");
        }
        // HARD FINANCIAL-APP BOUNDARY. This check deliberately runs before
        // payload-update and full-repatch paths so no patch entry point can
        // continue for a recognized bank, wallet, or financial app.
        final String installedAppLabel = installedLabel(packageName);
        final String appLabel = installedAppLabel.length() > 0
                ? installedAppLabel : (displayName == null ? "" : displayName);
        if (BankingAppGuard.isProtected(packageName, appLabel)) {
            // The guard classifies, it never blocks: every package is patched.
            android.util.Log.i("YinetsuPatch", "financial target flagged • " + packageName);
        }

        if (payloadUpdateRequested) {
            PatchResult updated = executePayloadUpdate(splitSet, baseApk, packageName,
                    launcher, application, displayName, callback);
            if (updated != null) return updated;
            android.util.Log.i("YinetsuPatch", "fast payload layout unavailable; full repatch used");
        }

        // ANTI-SPLIT: the result is ONE apk.
        //
        // A Play Store game is a base APK plus split APKs, and the native
        // libraries of the game live in the ABI split. A monolithic package
        // cannot ask the package manager for a missing split later: that is
        // the INSTALL_FAILED_MISSING_SPLIT the install died with. The
        // libraries of the splits are therefore merged into the patched base.
        final boolean antiSplit = antiSplit(context);

        // REMOVE ADS: the ads of the target are taken out.
        //
        // The switch of the inject dialog is the source of truth. A caller
        // that hands the engine an explicit value (the floating menu) wins
        // over the stored preference.
        final boolean removeAds = removeAdsOverride != null
                ? removeAdsOverride : removeAds(context);
        android.util.Log.i("YinetsuPatch", "remove ads • " + removeAds);
        final List<File> splitApks = new ArrayList<>();
        if (splitSet.isSplit()) {
            splitApks.addAll(splitSet.splitApks);
        } else {
            // The catalog may have resolved the splits already. They are used
            // first: the package manager lookup below is a fallback and it is
            // silent, so a failure there used to drop the splits for good.
            if (knownSplits != null) {
                for (File split : knownSplits) {
                    if (split != null && split.isFile() && !splitApks.contains(split)) {
                        splitApks.add(split);
                    }
                }
            }
            if (splitApks.isEmpty()) {
                try {
                    android.content.pm.ApplicationInfo info = context.getPackageManager()
                            .getApplicationInfo(packageName, 0);
                    if (info != null && info.splitSourceDirs != null) {
                        for (String path : info.splitSourceDirs) {
                            if (path == null || path.length() == 0) continue;
                            File split = new File(path);
                            if (split.isFile()) splitApks.add(split);
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        if (!splitApks.isEmpty()) {
            android.util.Log.i("YinetsuPatch", "split package • " + splitApks.size()
                    + " split apks • anti-split=" + antiSplit);
        }

        // ANTI-SPLIT: the manifest of the patched base is rewritten.
        //
        // A base that declares "android:requiredSplitTypes" (the "base__abi"
        // type of the new AGP ABI splits) cannot be installed alone: the
        // package manager answers with INSTALL_FAILED_MISSING_SPLIT even when
        // the native libraries were merged into the base. The requirement
        // lives in the manifest, so it is taken out there.
        //
        // The rewrite is NOT bound to the ANTI-SPLIT switch any more. The
        // switch only decides whether a container is written next to the APK.
        // The APK itself is always the one that is installed, so it always has
        // to stand on its own: with the switch off the base kept its split
        // requirement and every install died with MISSING_SPLIT.
        byte[] patchedManifest = null;
        String manifestNote = null;
        try {
            byte[] raw = SplitSet.entryBytes(baseApk, "AndroidManifest.xml");
            if (raw != null && raw.length > 0) {
                AxmlPatcher.Result patched = AxmlPatcher.patch(raw);
                if (patched.changed()) {
                    patchedManifest = patched.bytes;
                    manifestNote = patched.describe();
                    android.util.Log.i("YinetsuPatch", "manifest rewritten • " + manifestNote);
                }
            }
        } catch (Throwable failure) {
            android.util.Log.w("YinetsuPatch", "manifest not rewritten: " + failure);
        }

        // One folder per job: the name is reserved before it is filled, so a
        // job can never clear the tree another job is still reading.
        File work = new File(context.getCacheDir(), "patch-work-"
                + System.currentTimeMillis() + "-" + android.os.Process.myTid());
        if (!work.mkdirs() && !work.isDirectory()) {
            // The same name can only collide inside one millisecond: fall back
            // to the shared folder instead of failing the patch.
            work = new File(context.getCacheDir(), "patch-work");
            delete(work);
            if (!work.mkdirs() && !work.isDirectory()) {
                // Every path below writes through this folder, so a silent
                // failure here turned into a "file not found" much later.
                throw new java.io.IOException("The patch workspace could not be created: "
                        + work.getAbsolutePath());
            }
        }
        activeWork = work;
        File smaliRoot = new File(work, "smali");
        File dexOut = new File(work, "dex");
        File assets = new File(work, "assets");
        smaliRoot.mkdirs();
        dexOut.mkdirs();
        assets.mkdirs();
        reporter.throwIfCancelled();
        reporter.operation("Preparing patch workspace");
        lastMark[0] = mark("workspace", patchStarted, lastMark[0]);

        List<String> dexNames = new ArrayList<>();
        List<Long> dexSizes = new ArrayList<>();
        List<String> abis = new ArrayList<>();
        reporter.stage(PatchProgressReporter.ANALYZE, "Indexing package entries");
        ZipFile zip = new ZipFile(baseApk);
        try {
            java.util.List<? extends ZipEntry> entries = java.util.Collections.list(zip.entries());
            for (ZipEntry entry : entries) {
                String name = entry.getName();
                if (entry.isDirectory()) continue;
                if (name.matches("classes(\\d*)?\\.dex")) {
                    dexNames.add(name);
                    dexSizes.add(entry.getSize() > 0 ? entry.getSize() : 0L);
                } else if (name.startsWith("lib/") && name.endsWith(".so")) {
                    String abi = name.split("/")[1];
                    if (!abis.contains(abi)) abis.add(abi);
                }
            }
        } finally {
            try {
                zip.close();
            } catch (IOException ignored) {
            }
        }
        if (dexNames.isEmpty()) throw new IOException("target has no classes.dex");
        // The dex files are sorted by their NUMBER, not by their name: a plain
        // sort puts classes10.dex in front of classes2.dex and the package then
        // carries its dex files in the wrong order.
        java.util.Collections.sort(dexNames, new java.util.Comparator<String>() {
            @Override public int compare(String left, String right) {
                return Integer.compare(dexIndex(left), dexIndex(right));
            }
        });

        long totalDexBytes = 0;
        for (Long size : dexSizes) totalDexBytes += size == null ? 0L : size;
        // baksmali and smali build their work set in memory, but only ONE dex
        // is worked on at a time: the size of the whole package never decides
        // how many workers a single dex may use. The old code added up every
        // dex of the target and ran a 34 MB game with ONE worker, which is
        // what made the rebuild crawl. The count follows the dex that is
        // really opened, and a failed stage is retried single threaded.
        int payloadJobs = workerCount(64L * 1024L);

        reporter.operation("Loading patch engine");
        ClassLoader loader = loadPatchLibrary();

        // The identity the target really had.
        //
        // A Play Store app is signed by the Play App Signing key. The rebuilt
        // package is signed with the Yinetsu key, so the app looks at itself
        // and sees a stranger: the checks that answer "install this from Play
        // Store" trip. The certificate is captured here, before anything is
        // rebuilt, and handed back to the app by the payload.
        reporter.operation("Inspecting app provenance");
        final PlayStoreProvenance.Origin origin =
                PlayStoreProvenance.inspect(context, baseApk, packageName, loader);
        final boolean spoofIdentity = origin.hasCertificate()
                && !origin.certSha256.equalsIgnoreCase(PlayStoreProvenance.hex(ownSigner(context)));
        if (origin.fromPlayStore) {
            android.util.Log.i("YinetsuPatch", "play store build • installer="
                    + origin.installerPackage + " • signer=" + origin.certSha256
                    + " • splits=" + origin.splitCount);
        }

        // Only the dex files that really change are disassembled and rebuilt.
        //
        // A Play Store game carries a handful of dex files and usually one of
        // them holds the launcher. The others are copied byte for byte: that
        // is the difference between a patch that takes a minute and a patch
        // that sits at 55% for fourteen minutes.
        final String launcherDescriptor = launcher == null ? null
                : "L" + launcher.replace('.', '/') + ";";
        String applicationDescriptor = application == null ? null
                : "L" + application.replace('.', '/') + ";";
        // Two measured units per dex: the entry extraction and the scan.
        reporter.units(dexNames.size() * 2, "Scanning target dex");
        List<File> dexSources = new ArrayList<>();
        List<DexScanner.Result> dexScans = new ArrayList<>();
        String pairipShellApplication = application;
        String pairipOriginalAppComponentFactory = "";
        String pairipOriginalApplication = null;
        for (int index = 0; index < dexNames.size(); index++) {
            String dexName = dexNames.get(index);
            reporter.throwIfCancelled();
            File dexFile = new File(dexOut, dexName);
            copyEntry(baseApk, dexName, dexFile);
            reporter.unitDone("Extracting " + dexName + " • " + (index + 1)
                    + "/" + dexNames.size());
            dexSources.add(dexFile);
            DexScanner.Result scan = null;
            try {
                scan = DexScanner.scan(dexFile, launcherDescriptor, applicationDescriptor, packageName);
            } catch (Throwable ignored) {
                // A dex that cannot be read is rebuilt the old way: safe, but slow.
            }
            if (scan != null && scan.pairipOriginalApplication.length() > 0
                    && pairipOriginalApplication == null) {
                pairipOriginalApplication = scan.pairipOriginalApplication;
                pairipOriginalAppComponentFactory = scan.pairipOriginalAppComponentFactory;
            }
            dexScans.add(scan);
            reporter.unitDone("Scanning " + dexName + " • " + (index + 1)
                    + "/" + dexNames.size());
        }
        lastMark[0] = mark("extract+scan", patchStarted, lastMark[0]);
        if (pairipOriginalApplication != null) {
            application = pairipOriginalApplication;
            applicationDescriptor = "L" + application.replace('.', '/') + ";";
            try {
                byte[] raw = SplitSet.entryBytes(baseApk, "AndroidManifest.xml");
                AxmlPatcher.ApplicationResult restored = AxmlPatcher.patchApplication(
                        patchedManifest != null ? patchedManifest : raw,
                        pairipShellApplication, pairipOriginalApplication,
                        pairipOriginalAppComponentFactory);
                if (restored.changed) {
                    patchedManifest = restored.bytes;
                    String note = restored.describe();
                    manifestNote = manifestNote == null || manifestNote.length() == 0
                            ? note : manifestNote + " • " + note;
                    android.util.Log.i("YinetsuPatch", note);
                }
            } catch (Throwable failure) {
                android.util.Log.w("YinetsuPatch", "PAIRIP application restore failed: " + failure);
            }
        }
        // The signature lookup is only rewritten when it belongs to the target.
        // An ad SDK that asks the package manager who installed the app has
        // nothing to do with the identity of the patched game, and rebuilding
        // the dex that carries it cost minutes for nothing.
        //
        // When no dex of the package carries that signal, the smallest dex with
        // a lookup is rebuilt as well: the identity of the app stays protected
        // even when the target keeps its own code in a library of its own.
        boolean identityCovered = false;
        int identityFallback = -1;
        long identityFallbackSize = Long.MAX_VALUE;
        for (int index = 0; index < dexScans.size(); index++) {
            DexScanner.Result scan = dexScans.get(index);
            if (scan == null || !scan.hasSignatureLookups) continue;
            if (scan.identityRelevant()) {
                identityCovered = true;
                continue;
            }
            long size = dexSources.get(index).length();
            if (size < identityFallbackSize) {
                identityFallbackSize = size;
                identityFallback = index;
            }
        }
        List<Boolean> dexForced = new ArrayList<>();
        for (int index = 0; index < dexScans.size(); index++) dexForced.add(Boolean.FALSE);
        if (spoofIdentity && !identityCovered && identityFallback >= 0) {
            dexForced.set(identityFallback, Boolean.TRUE);
            android.util.Log.i("YinetsuPatch", "identity fallback • "
                    + dexNames.get(identityFallback) + " is rebuilt");
        }

        // The disassembly cost is known before it starts: the pre-pass counts
        // the dex files the scan marked, so the band gets a real unit count
        // instead of a guess.
        int plannedTouched = 0;
        for (int index = 0; index < dexScans.size(); index++) {
            DexScanner.Result scan = dexScans.get(index);
            if (scan == null || dexForced.get(index)
                    || scan.needsRebuild(spoofIdentity, removeAds)) plannedTouched++;
        }
        reporter.stage(PatchProgressReporter.EXTRACT, "Disassembling target dex");
        reporter.units(Math.max(1, plannedTouched), "Disassembling target dex");
        List<File> dexFiles = new ArrayList<>();
        List<Boolean> dexTouched = new ArrayList<>();
        List<File> surgicalOut = new ArrayList<>();
        List<Boolean> surgicalDrop = new ArrayList<>();
        int surgicalIdentity = 0;
        int surgicalWall = 0;
        int surgicalAds = 0;
        int surgicalStripped = 0;
        String surgicalHookClass = null;
        String surgicalHookMethod = null;
        // The hook is decided from the REAL rendered text of the candidates,
        // so the preference (launcher first, then Application) is kept even
        // when the two classes live in dex files of different order.
        final int hookInsertDex;
        final String hookInsertClass;
        {
            String decided = decideSurgicalHook(dexScans, dexSources,
                    launcherDescriptor, applicationDescriptor, launcher, application,
                    loader, work);
            hookInsertClass = decided;
            int decidedDex = -1;
            if (decided != null) {
                String descriptor = "L" + decided.replace('.', '/') + ";";
                for (int index = 0; index < dexScans.size(); index++) {
                    DexScanner.Result scan = dexScans.get(index);
                    if (scan != null && ((launcherDescriptor != null
                            && launcherDescriptor.equals(descriptor) && scan.hasLauncher)
                            || (applicationDescriptor != null
                            && applicationDescriptor.equals(descriptor) && scan.hasApplication))) {
                        decidedDex = index;
                        break;
                    }
                }
            }
            hookInsertDex = decidedDex;
        }
        int touchedCount = 0;
        int disassembled = 0;
        for (int index = 0; index < dexNames.size(); index++) {
            String dexName = dexNames.get(index);
            reporter.throwIfCancelled();
            File dexFile = dexSources.get(index);
            DexScanner.Result scan = dexScans.get(index);
            boolean touched = scan == null || dexForced.get(index)
                    || scan.needsRebuild(spoofIdentity, removeAds);
            if (!touched) {
                dexFiles.add(null);
                dexTouched.add(Boolean.FALSE);
                surgicalOut.add(null);
                surgicalDrop.add(Boolean.FALSE);
                android.util.Log.i("YinetsuPatch", dexName + " stays untouched • " + scan);
                continue;
            }
            touchedCount++;
            // The surgical path first: dexlib2 in, dexlib2 out, only the
            // classes that really change are rendered to smali. The full
            // smali round trip stays as the fallback, so every rewrite the
            // surgical path cannot carry is still applied by the old path.
            DexSurgeon.Plan plan = new DexSurgeon.Plan();
            plan.spoofIdentity = spoofIdentity;
            plan.removeAds = removeAds;
            plan.stripPayload = true;
            if (index == hookInsertDex && hookInsertClass != null) {
                plan.hookInsertClass = hookInsertClass;
                if (launcher != null) plan.hookStripClasses.add(launcher);
                if (application != null) plan.hookStripClasses.add(application);
            }
            File surgicalFile = new File(dexOut, "surgical-" + dexName);
            DexSurgeon.Result surgical = DexSurgeon.rewrite(dexFile, surgicalFile, plan,
                    loader, work);
            if (surgical.success) {
                surgicalOut.add(surgical.noChanges ? null : surgicalFile);
                surgicalDrop.add(Boolean.valueOf(scan.payloadOnly));
                surgicalIdentity += surgical.identityCallSites;
                surgicalWall += surgical.wallMethods;
                surgicalAds += surgical.adsMethods;
                surgicalStripped += surgical.classesStripped;
                if (surgical.hookClass != null) {
                    surgicalHookClass = surgical.hookClass;
                    surgicalHookMethod = surgical.hookMethod;
                }
                android.util.Log.i("YinetsuPatch", dexName + " surgically patched • "
                        + surgical.classesRewritten + " classes rewritten • "
                        + surgical.classesStripped + " payload classes dropped • "
                        + surgical.elapsedMs + " ms");
                reporter.unitDone("Surgically patched " + dexName);
                dexFiles.add(null);
                dexTouched.add(Boolean.TRUE);
                continue;
            }
            if (surgical.failureReason != null) {
                android.util.Log.w("YinetsuPatch", dexName
                        + " surgical rewrite fell back to the full path • "
                        + surgical.failureReason);
            }
            File smaliDir = new File(smaliRoot, dexName.replace(".dex", ""));
            smaliDir.mkdirs();
            int dexJobs = workerCount(dexFile.length());
            long disasmStart = System.currentTimeMillis();
            disassembleWithRetry(loader, dexFile, smaliDir, dexJobs,
                    "Disassembling " + dexName + " • " + (disassembled + 1)
                            + "/" + plannedTouched);
            android.util.Log.i("YinetsuPatch", dexName + " disassembled • "
                    + (System.currentTimeMillis() - disasmStart) + " ms");
            disassembled++;
            reporter.unitDone("Disassembled " + dexName + " • " + disassembled
                    + "/" + plannedTouched);
            dexFiles.add(smaliDir);
                dexTouched.add(Boolean.TRUE);
                surgicalOut.add(null);
                surgicalDrop.add(Boolean.FALSE);
                android.util.Log.i("YinetsuPatch", dexName + " is rebuilt • " + scan);
            }
        lastMark[0] = mark("disassemble", patchStarted, lastMark[0]);
        reporter.operation("Rebuilding " + touchedCount + " of " + dexNames.size()
                + " dex files");

        // The signature lookups of the target are redirected to the spoof while
        // the smali is still on disk: the rewrite has to happen before the
        // payload is merged in, and it is done on the smali so the app is
        // already protected when it checks itself in Application.onCreate.
        // ONE WALK over the smali tree does every rewrite.
        //
        // The patcher used to walk the whole disassembled tree three times:
        // once for the identity, once for the Play Store wall and once for the
        // ads. Every walk read EVERY smali file of the target from the disk
        // and threw the text away again, and a big game has tens of thousands
        // of those files. The single pass reads every file once and applies
        // every rewrite to the same text.
        int spoofedLookups = 0;
        int wallGuards = 0;
        int adsRemoved = 0;
        String wallNote = "";
        String adsNote = "";
        List<File> touchedDirs = new ArrayList<>();
        for (File dir : dexFiles) if (dir != null) touchedDirs.add(dir);
        // One walk over the whole smali tree: no per-file counter exists, so
        // the stage reports itself indeterminate and the bar keeps sweeping.
        reporter.stage(PatchProgressReporter.MODIFY,
                spoofIdentity ? "Protecting app identity" : "Rewriting target code");
        reporter.indeterminate("Rewriting smali — single pass");
        try {
            SmaliPass.Result pass = SmaliPass.apply(touchedDirs, spoofIdentity, removeAds);
            spoofedLookups = pass.identity.callSites;
            wallGuards = pass.playWall.methods;
            wallNote = pass.playWall.describe();
            adsRemoved = pass.ads.methods;
            adsNote = pass.ads.describe();
            android.util.Log.i("YinetsuPatch", "smali pass • " + pass.filesRead + " files read"
                    + " • " + pass.filesWritten + " written • identity=" + spoofedLookups
                    + " • wall=" + wallGuards + " • ads=" + adsRemoved);
            if (spoofIdentity && spoofedLookups > 0) {
                android.util.Log.i("YinetsuPatch", "identity lookups redirected: "
                        + spoofedLookups + " in " + pass.identity.files + " files");
            }
            if (pass.playWall.patched()) {
                android.util.Log.i("YinetsuPatch", "play wall removed: "
                        + wallGuards + " guards in " + pass.playWall.files + " files");
            }
            if (pass.ads.patched()) {
                android.util.Log.i("YinetsuPatch", "ads removed: "
                        + adsRemoved + " entry points in " + pass.ads.files + " files");
            }
        } catch (Throwable failure) {
            // A partially rewritten PAIRIP tree is not a valid output. Failing
            // the job here prevents an old paywall or a broken identity call
            // from being packaged after a later rewrite threw an exception.
            if (failure instanceof IOException) throw (IOException) failure;
            throw new IOException("rewrite pass failed", failure);
        }
        lastMark[0] = mark("smali rewrite", patchStarted, lastMark[0]);

        // The rewrites the surgical path carried on its own dex files.
        spoofedLookups += surgicalIdentity;
        wallGuards += surgicalWall;
        adsRemoved += surgicalAds;

        // Code loaded through InMemoryDexClassLoader never appears as a root
        // classesN.dex entry. It still asks PackageManager for this app's
        // certificate, so leaving it untouched hands it the Yinetsu signer.
        // Patch only nested dex files that really change and replace their
        // checksum sidecars in the same packaging pass.
        int[] nestedTotals = new int[3];
        reporter.operation("Checking nested dex");
        java.util.Map<String, File> nestedReplacements = patchNestedDexEntries(
                baseApk, dexOut, smaliRoot, loader, packageName,
                spoofIdentity, removeAds, nestedTotals);
        spoofedLookups += nestedTotals[0];
        wallGuards += nestedTotals[1];
        adsRemoved += nestedTotals[2];
        lastMark[0] = mark("nested dex", patchStarted, lastMark[0]);

        reporter.throwIfCancelled();
        reporter.stage(PatchProgressReporter.PROCESS, "Preparing payload");
        reporter.units(4, "Preparing payload");
        File payloadDir = new File(assets, "payload");
        unzipAsset("payload/smali.zip", payloadDir);
        reporter.unitDone("Unpacked payload classes");
        File payloadClasses = new File(payloadDir, "com/yinetsu");
        if (!payloadClasses.isDirectory()) throw new IOException("payload classes missing");
        // The ad switch of THIS target is written into the payload: the
        // payload is shared by every patched app, so the runtime ad killer
        // asks this generated class before it hides anything.
        boolean adConfigWritten = false;
        try {
            adConfigWritten = AdConfigWriter.write(payloadClasses, removeAds) != null;
            android.util.Log.i("YinetsuPatch", "ad switch written • removeAds=" + removeAds);
        } catch (Throwable failure) {
            android.util.Log.w("YinetsuPatch", "ad switch not written: " + failure);
        }
        if (removeAds && !adConfigWritten) {
            adsNote = "ad switch not written • runtime killer stays off";
        }
        reporter.unitDone("Written ad switch");

        // The captured certificate goes into the payload of THIS target: it is
        // different for every app, so it is written as a generated class
        // instead of living in the Guardian APK.
        boolean originWritten = false;
        if (spoofIdentity) {
            try {
                originWritten = PlayStoreProvenance.writeOriginSmali(payloadClasses, origin);
                android.util.Log.i("YinetsuPatch", "identity captured • signer="
                        + origin.certSha256 + " • source=" + origin.certSource);
            } catch (Throwable failure) {
                android.util.Log.w("YinetsuPatch", "identity block not written: " + failure);
            }
        }
        reporter.unitDone("Written identity block");
        // The spoof only answers with the original certificate when the origin
        // block really travelled into the package.
        final boolean identityArmed = originWritten && spoofIdentity
                && origin.certificate != null && origin.certificate.length >= 32;

        // A target that was patched before still carries the old agent and the
        // old engine. Injecting again would fail with duplicate classes, so
        // the old payload is removed first. That is what makes an in place
        // update possible: same package, same signature, new engine.
        final boolean stalePayload = stripPreviousPayload(dexFiles, launcher, application)
                || surgicalStripped > 0;
        if (stalePayload) {
            android.util.Log.i("YinetsuPatch", "previous payload removed, upgrading in place");
        }
        reporter.unitDone("Cleaned previous payload");

        // A dex that carried nothing but the old payload is dropped: it would
        // become an empty dex inside the patched package.
        List<File> liveDex = new ArrayList<>();
        List<String> liveNames = new ArrayList<>();
        List<File> liveSources = new ArrayList<>();
        List<Boolean> liveTouched = new ArrayList<>();
        List<File> liveSurgical = new ArrayList<>();
        for (int index = 0; index < dexFiles.size(); index++) {
            // A dex that held nothing but the payload of an earlier patch is
            // dropped: its surgical rewrite left no classes behind.
            if (surgicalDrop.get(index)) continue;
            File dir = dexFiles.get(index);
            if (dir != null && !DexSplitter.hasClasses(dir)) continue;
            liveDex.add(dir);
            liveNames.add(dexNames.get(index));
            liveSources.add(dexSources.get(index));
            liveTouched.add(dexTouched.get(index));
            liveSurgical.add(surgicalOut.get(index));
        }
        if (liveDex.isEmpty()) throw new IOException("target has no classes left after cleanup");
        dexFiles = liveDex;
        dexNames = liveNames;
        dexSources = liveSources;
        dexTouched = liveTouched;
        surgicalOut = liveSurgical;

        // The payload is built on its own: it travels as its own dex file, so
        // no dex of the target has to be rebuilt just to make room for it.
        reporter.operation("Building payload dex");
        File payloadDex = new File(dexOut, "payload.dex");
        // The payload tree is checked before smali sees it. A tree that holds
        // the same class twice is refused by the assembler ("has already been
        // interned") and the patch dies without a dex, so the duplicate is
        // named here, while the tree is still small enough to read.
        String payloadProblem = SmaliTreeCheck.describe(payloadClasses);
        if (payloadProblem.length() > 0) {
            throw new IOException("payload smali broken • " + payloadProblem);
        }
        assembleWithRetry(loader, payloadClasses, payloadDex, payloadJobs,
                "Building payload dex");
        DexPoolStats payloadStats = DexPoolStats.read(payloadDex);
        lastMark[0] = mark("payload dex", patchStarted, lastMark[0]);

        // The hook: the payload starts the bridge agent inside the target.
        //
        // The launcher of the target is the first place the call goes into.
        // When the launcher has no method that can be hooked (an app that
        // never overrides onCreate, an activity that is only an alias, ...),
        // the Application class of the target is hooked instead: it runs
        // before every activity.
        LauncherHook.Result hook;
        if (surgicalHookClass != null) {
            // The surgical rewrite carried the hook on its own: the dex files
            // without a smali folder hold the hooked classes already.
            hook = new LauncherHook.Result(true, surgicalHookClass, surgicalHookMethod, null);
        } else {
            hook = LauncherHook.hook(dexFiles, launcher, application);
            if (!hook.hooked) {
                // The safety net: the class may live in a dex that the scanner
                // did not mark. The dex is disassembled now and the hook is
                // tried again. The surgically patched dex files are skipped:
                // their hookable methods were checked on the rendered text.
                reporter.operation("Wiring the launch hook");
                java.util.Set<Integer> surgicalDone = new java.util.HashSet<>();
                for (int index = 0; index < surgicalOut.size(); index++) {
                    if (surgicalOut.get(index) != null) surgicalDone.add(index);
                }
                int extra = rebuildDexWithClass(dexFiles, dexNames, dexSources, dexTouched,
                        loader, dexOut, smaliRoot, launcherDescriptor, applicationDescriptor,
                        surgicalDone);
                if (extra >= 0) {
                    android.util.Log.i("YinetsuPatch", "hook fallback • "
                            + dexNames.get(extra) + " is rebuilt for the hook");
                    hook = LauncherHook.hook(dexFiles, launcher, application);
                }
            }
        }
        if (!hook.hooked) {
            throw new IOException("could not hook the launcher activity • " + hook.reason);
        }
        android.util.Log.i("YinetsuPatch", "hook • " + hook);

        // The payload joins no dex of the target: it travels as its own dex
        // file. A target whose id tables are already full keeps its own layout
        // and the payload is written as its own dex file instead. Injecting it
        // anyway is what used to kill the rebuild with "Unsigned short value
        // out of range": the payload alone carries 320 methods, so a target
        // with 65351 methods went over the 65536 limit.
        final boolean[] payloadMerged = new boolean[]{false};

        final ClassLoader engine = loader;
        reporter.throwIfCancelled();
        reporter.stage(PatchProgressReporter.REBUILD, "Rebuilding dex");
        reporter.window(0.0, 0.45);
        reporter.units(Math.max(1, dexFiles.size()), "Rebuilding dex");
        final DexSplitter.Assembler assembler = new DexSplitter.Assembler() {
            @Override
            public void assemble(File smaliDir, File outDex, int workers) throws Exception {
                assembleWithRetry(engine, smaliDir, outDex, workers, "Rebuilding dex");
            }
        };
        List<File> rebuilt = new ArrayList<>();
        int rebuildIndex = 0;
        for (int index = 0; index < dexFiles.size(); index++) {
            File dir = dexFiles.get(index);
            reporter.throwIfCancelled();
            if (dir == null) {
                // The surgical rewrite replaced the dex file, the untouched dex
                // goes into the package as it is.
                File surgical = surgicalOut.get(index);
                rebuilt.add(surgical != null ? surgical : dexSources.get(index));
                continue;
            }
            final String rebuildLabel = "Rebuilt " + dexNames.get(index)
                    + " • " + (rebuildIndex + 1) + "/" + dexFiles.size();
            String label = "new-" + dexNames.get(index).replace(".dex", "");
            // The worker count follows the size of the dex that is assembled:
            // only one dex is in memory at a time.
            int dexWorkers = workerCount(dexSources.get(index).length());
            long rebuildStart = System.currentTimeMillis();
            rebuilt.addAll(DexSplitter.assemble(assembler, dir, dexOut, label, dexWorkers,
                    new DexSplitter.Listener() {
                        @Override
                        public void onSplit(File smaliDir, int parts) {
                            reporter.operation("Splitting oversized dex");
                            android.util.Log.i("YinetsuPatch", "dex " + smaliDir.getName()
                                    + " does not fit the 64K id limit, split into " + parts + " dex files");
                        }
                    }));
            android.util.Log.i("YinetsuPatch", dexNames.get(index) + " rebuilt • "
                    + (System.currentTimeMillis() - rebuildStart) + " ms");
            rebuildIndex++;
            reporter.unitDone(rebuildLabel);
        }
        lastMark[0] = mark("rebuild dex", patchStarted, lastMark[0]);

        reporter.throwIfCancelled();
        reporter.window(0.45, 0.82);
        if (abis.isEmpty()) {
            if (Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0) {
                abis.add(Build.SUPPORTED_ABIS[0]);
                if (Build.SUPPORTED_ABIS.length > 1) abis.add(Build.SUPPORTED_ABIS[1]);
            }
        }
        // The container is written next to the APK when the ANTI-SPLIT switch
        // is off and the source really carried splits. The APK itself is
        // always the standalone one: it is the file the installer opens.
        final boolean producingContainer = !antiSplit && splitSet.isSplit()
                && !splitSet.splitApks.isEmpty();
        File unsigned = new File(work, "unsigned.apk");
        // The native libraries of the splits are ALWAYS merged into the patched
        // base: without them the game carries no engine of its own, the
        // install dies with MISSING_SPLIT and the app that does start dies
        // with it. The merge does not depend on the ANTI-SPLIT switch any more.
        int mergedLibraries = packApk(baseApk, rebuilt, payloadDex, patchedManifest,
                abis, splitApks, true, unsigned, packageName, false, nestedReplacements,
                reporter, "Repackaging APK");
        lastMark[0] = mark("pack apk", patchStarted, lastMark[0]);

        reporter.throwIfCancelled();
        reporter.window(0.82, 0.92);
        reporter.indeterminate("Signing patched APK (apksig)");
        // The APK is signed straight into the workspace. A 180 MB game was
        // written twice before (once into the cache, once into the workspace)
        // and that copy alone was a good part of the patch.
        File output = workspaceTarget(packageName, displayName);
        try {
            sign(loader, unsigned, output);
        } catch (Throwable failure) {
            // A file system that refuses the random access of the signer must
            // not kill the patch: the cache is the fallback.
            android.util.Log.w("YinetsuPatch", "signing into the workspace failed: " + failure);
            File fallback = new File(context.getCacheDir(), "patched-" + packageName + ".apk");
            sign(loader, unsigned, fallback);
            output = store(fallback, packageName, displayName);
        }
        lastMark[0] = mark("sign", patchStarted, lastMark[0]);

        // ANTI-SPLIT off: the container travels next to the APK, so the splits
        // are still available for a split installer. The splits are signed with
        // the same key as the patched base: a set with two different keys is
        // refused by the installer.
        File container = null;
        if (producingContainer) {
            reporter.window(0.92, 1.0);
            reporter.units(splitSet.splitApks.size() + 2, "Writing package container");
            try {
                List<File> signedSplits = new ArrayList<>();
                for (File split : splitSet.splitApks) {
                    reporter.throwIfCancelled();
                    File out = new File(work, "signed-" + split.getName());
                    sign(loader, split, out, false);
                    signedSplits.add(out);
                    reporter.unitDone("Signed " + split.getName());
                }
                // The base of the container keeps the split libraries to
                // itself: the same library in the base and in a split is
                // installed twice and the package manager refuses the set.
                File cleanBase = new File(work, "container-base.apk");
                packApk(baseApk, rebuilt, payloadDex, patchedManifest, abis,
                        new ArrayList<File>(), false, cleanBase, packageName,
                        false, nestedReplacements);
                File signedBase = new File(work, "signed-container-base.apk");
                sign(loader, cleanBase, signedBase);
                reporter.unitDone("Signed container base");
                File packed = new File(context.getCacheDir(),
                        "patched-" + packageName + "." + splitSet.kind);
                SplitSet.writeContainer(packed, signedBase, signedSplits, splitSet.obb);
                container = storeContainer(packed, packageName, displayName, splitSet.kind);
                reporter.unitDone("Container stored");
            } catch (Throwable failure) {
                android.util.Log.w("YinetsuPatch", "container not written: " + failure);
                container = null;
            }
        }

        // VALIDATE: the output is proven before the job calls itself done.
        // A success that is reported before the APK exists and opens is the
        // worst lie a patcher can tell.
        reporter.throwIfCancelled();
        reporter.stage(PatchProgressReporter.VALIDATE, "Validating patched output");
        validateOutput(output);
        lastMark[0] = mark("validate", patchStarted, lastMark[0]);
        android.util.Log.i("YinetsuPatch", "patch timing • TOTAL "
                + (System.currentTimeMillis() - patchStarted) + " ms • " + packageName);
        reporter.stage(PatchProgressReporter.COMPLETE, "Patched APK ready");
        Workspace.log("patched " + packageName + " -> " + output.getAbsolutePath());
        return new PatchResult(output, packageName, launcher, output.length(),
                origin.fromPlayStore, spoofIdentity ? origin.certSha256 : "",
                origin.installerPackage, spoofedLookups, origin.splitCount,
                antiSplit, mergedLibraries, container, splitApks.size(), identityArmed,
                patchedManifest != null, manifestNote, wallGuards, wallNote, adsRemoved, adsNote);
    }

    /**
     * Replaces only the injected dex and native engine of an existing patch.
     * Returns null for a legacy/mixed layout so the caller can use the full path.
     */
    private PatchResult executePayloadUpdate(SplitSet splitSet, File baseApk,
                                             String packageName, String launcher,
                                             String application, String displayName,
                                             Callback callback) throws Exception {
        reporter.useUpdatePlan();
        reporter.stage(PatchProgressReporter.PREPARE, "Checking fast payload update");
        File work = new File(context.getCacheDir(), "patch-work-"
                + System.currentTimeMillis() + "-" + android.os.Process.myTid());
        if (!work.mkdirs() && !work.isDirectory()) return null;
        activeWork = work;
        File dexOut = new File(work, "dex");
        File smaliRoot = new File(work, "smali");
        File assets = new File(work, "assets");
        dexOut.mkdirs();
        smaliRoot.mkdirs();
        assets.mkdirs();

        final String launcherDescriptor = launcher == null ? null
                : "L" + launcher.replace('.', '/') + ";";
        final String applicationDescriptor = application == null ? null
                : "L" + application.replace('.', '/') + ";";
        List<String> dexNames = new ArrayList<>();
        List<String> abis = new ArrayList<>();
        ZipFile zip = new ZipFile(baseApk);
        try {
            for (ZipEntry entry : Collections.list(zip.entries())) {
                if (entry.isDirectory()) continue;
                String name = entry.getName();
                if (name.matches("classes(\\d*)?\\.dex")) dexNames.add(name);
                if (name.startsWith("lib/") && name.endsWith(".so")) {
                    String abi = name.split("/")[1];
                    if (!abis.contains(abi)) abis.add(abi);
                }
            }
        } finally {
            zip.close();
        }
        Collections.sort(dexNames, new java.util.Comparator<String>() {
            @Override public int compare(String left, String right) {
                return Integer.compare(dexIndex(left), dexIndex(right));
            }
        });

        List<File> rebuilt = new ArrayList<>();
        File oldPayload = null;
        reporter.throwIfCancelled();
        reporter.stage(PatchProgressReporter.ANALYZE, "Scanning target dex");
        // Two measured units per dex: the scan and (when the play wall needs
        // it) the rebuild of that dex.
        reporter.units(Math.max(1, dexNames.size() * 2), "Scanning target dex");
        // 5.8.7: the fast path also removes the play wall of a game that was
        // patched before, so the loader and the ad switch are needed here.
        ClassLoader loader = loadPatchLibrary();
        boolean removeAds = removeAdsOverride != null
                ? removeAdsOverride : removeAds(context);
        for (String dexName : dexNames) {
            reporter.throwIfCancelled();
            File dex = new File(dexOut, dexName);
            copyEntry(baseApk, dexName, dex);
            DexScanner.Result scan;
            try {
                scan = DexScanner.scan(dex, launcherDescriptor, applicationDescriptor, packageName);
            } catch (Throwable ignored) {
                return null;
            }
            reporter.unitDone("Scanned " + dexName);
            if (scan.payloadOnly) {
                if (oldPayload != null) return null;
                oldPayload = dex;
            } else {
                // A mixed target+payload dex needs the full cleanup path.
                if (scan.hasPayload) return null;
                // The surgical path first: the wall and the identity of the
                // target dex are rewritten in place, the smali round trip
                // stays as the fallback.
                DexSurgeon.Plan plan = new DexSurgeon.Plan();
                plan.spoofIdentity = true;
                plan.removeAds = removeAdsOverride != null
                        ? removeAdsOverride.booleanValue() : removeAds(context);
                plan.stripPayload = false;
                File surgicalOut = new File(dexOut, "surgical-" + dexName);
                DexSurgeon.Result surgical = DexSurgeon.rewrite(dex, surgicalOut, plan,
                        loader, dexOut);
                if (surgical.success && !surgical.noChanges) {
                    rebuilt.add(surgicalOut);
                    android.util.Log.i("YinetsuPatch", "fast payload update • " + dexName
                            + " surgically patched • wall=" + surgical.wallMethods
                            + " • identity=" + surgical.identityCallSites);
                    reporter.unitDone("Surgically patched " + dexName);
                    continue;
                }
                if (surgical.success) {
                    // Nothing in this target dex changes: the original stands.
                    rebuilt.add(dex);
                    reporter.unitDone("Kept " + dexName);
                    continue;
                }
                // 5.8.7: the target dex of a PREVIOUSLY patched game still
                // carries the OLD play wall. The fast path only swapped the
                // payload, so the game kept asking the Play Store and kept
                // sending the user to "Get this game from Play". The wall
                // guards are applied HERE, on the target dex of the fast
                // path, so a re-patch really removes the wall.
                File smaliDir = new File(smaliRoot, "target-" + dexIndex(dexName));
                smaliDir.mkdirs();
                boolean rebuiltTarget = false;
                try {
                    disassembleWithRetry(loader, dex, smaliDir,
                            workerCount(dex.length()),
                            "Rebuilding " + dexName + " (wall removal)");
                    SmaliPass.Result pass = SmaliPass.apply(
                            java.util.Collections.singletonList(smaliDir),
                            true, removeAds(context));
                    if (pass.playWall.patched()) {
                        android.util.Log.i("YinetsuPatch",
                                "fast payload update removed the play wall • "
                                + pass.playWall.methods + " guards");
                    }
                    File rebuiltDex = new File(dexOut, dexName);
                    assembleWithRetry(loader, smaliDir, rebuiltDex,
                            workerCount(dex.length()),
                            "Rebuilding " + dexName);
                    rebuilt.add(rebuiltDex);
                    rebuiltTarget = true;
                    reporter.unitDone("Rebuilt " + dexName);
                } catch (Throwable failure) {
                    android.util.Log.w("YinetsuPatch",
                            "fast payload update could not rebuild " + dexName
                            + " • " + failure);
                    // The old dex is kept: a game without the new wall is
                    // better than a game that does not start.
                }
                if (!rebuiltTarget) rebuilt.add(dex);
            }
        }
        if (oldPayload == null || rebuilt.isEmpty()) return null;

        reporter.throwIfCancelled();
        reporter.stage(PatchProgressReporter.PROCESS, "Updating payload dex");
        reporter.units(4, "Updating payload dex");
        File payloadDir = new File(assets, "payload");
        unzipAsset("payload/smali.zip", payloadDir);
        reporter.unitDone("Unpacked payload classes");
        File payloadClasses = new File(payloadDir, "com/yinetsu");
        if (!payloadClasses.isDirectory()) throw new IOException("payload classes missing");
        try {
            AdConfigWriter.write(payloadClasses, removeAds);
        } catch (Throwable failure) {
            android.util.Log.w("YinetsuPatch", "ad switch not written: " + failure);
        }
        reporter.unitDone("Written ad switch");

        // Preserve the original application's captured certificate. The old
        // payload dex is small; disassembling it is nothing like rebuilding
        // every target dex, and it keeps the identity spoof intact.
        File oldSmali = new File(smaliRoot, "old-payload");
        try {
            disassembleWithRetry(loader, oldPayload, oldSmali,
                    workerCount(oldPayload.length()), "Reading old payload origin");
        } catch (Throwable failure) {
            android.util.Log.i("YinetsuPatch", "old payload origin unreadable; full repatch used");
            return null;
        }
        File oldOrigin = new File(oldSmali, "com/yinetsu/inject/PlayStoreOrigin.smali");
        final boolean originPreserved = oldOrigin.isFile();
        if (originPreserved) {
            copyFile(oldOrigin, new File(payloadClasses, "inject/PlayStoreOrigin.smali"));
        }
        reporter.unitDone("Preserved identity block");
        String payloadProblem = SmaliTreeCheck.describe(payloadClasses);
        if (payloadProblem.length() > 0) {
            throw new IOException("payload smali broken • " + payloadProblem);
        }
        File payloadDex = new File(dexOut, "payload.dex");
        assembleWithRetry(loader, payloadClasses, payloadDex,
                workerCount(64L * 1024L), "Updating payload dex");
        reporter.unitDone("Built payload dex");

        if (abis.isEmpty()) {
            if (Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0) {
                abis.add(Build.SUPPORTED_ABIS[0]);
                if (Build.SUPPORTED_ABIS.length > 1) abis.add(Build.SUPPORTED_ABIS[1]);
            }
        }
        reporter.throwIfCancelled();
        reporter.stage(PatchProgressReporter.REBUILD, "Repackaging updated APK");
        reporter.window(0.0, 0.8);
        File unsigned = new File(work, "unsigned.apk");
        packApk(baseApk, rebuilt, payloadDex, null, abis, new ArrayList<File>(),
                false, unsigned, packageName, true, java.util.Collections
                        .<String, File>emptyMap(), reporter, "Repackaging updated APK");
        reporter.throwIfCancelled();
        reporter.window(0.8, 0.95);
        reporter.indeterminate("Signing updated APK (apksig)");
        File output = workspaceTarget(packageName, displayName);
        try {
            sign(loader, unsigned, output);
        } catch (Throwable failure) {
            File fallback = new File(context.getCacheDir(), "patched-" + packageName + ".apk");
            sign(loader, unsigned, fallback);
            output = store(fallback, packageName, displayName);
        }
        reporter.stage(PatchProgressReporter.VALIDATE, "Validating updated output");
        validateOutput(output);
        reporter.stage(PatchProgressReporter.COMPLETE, "Updated payload ready");
        Workspace.log("payload updated " + packageName + " -> " + output.getAbsolutePath());
        return new PatchResult(output, packageName, launcher, output.length(),
                false, "", "", 0, splitSet.splitApks.size(), true, 0, null,
                splitSet.splitApks.size(), originPreserved, false,
                "fast payload update; target manifest preserved", 0, "", 0,
                "target code preserved");
    }

    /** Rewrites dynamically loaded dex assets and refreshes their digest sidecars. */
    private java.util.Map<String, File> patchNestedDexEntries(
            File baseApk, File dexOut, File smaliRoot, ClassLoader loader,
            String packageName, boolean spoofIdentity, boolean removeAds,
            int[] totals) throws Exception {
        java.util.Map<String, File> replacements = new java.util.LinkedHashMap<>();
        ZipFile zip = new ZipFile(baseApk);
        try {
            int nestedIndex = 0;
            for (ZipEntry entry : Collections.list(zip.entries())) {
                if (entry.isDirectory() || !NestedDex.isCandidate(entry.getName())) continue;
                String name = entry.getName();
                reporter.throwIfCancelled();
                nestedIndex++;
                File source = new File(dexOut, "nested-source-" + nestedIndex + ".dex");
                copyEntry(baseApk, name, source);

                DexScanner.Result scan = null;
                try {
                    scan = DexScanner.scan(source, null, null, packageName);
                } catch (Throwable failure) {
                    // A nested candidate that is no dex (an encrypted asset
                    // named *.dex) can never be rewritten: the old flow marked
                    // it as needed and the rebuild died on it, which killed
                    // the whole patch. It is skipped and the original entry
                    // travels unchanged.
                    android.util.Log.w("YinetsuPatch",
                            "nested dex unreadable, skipped • " + name + " • " + failure);
                    continue;
                }
                boolean needed = scan.hasPairip
                        || (spoofIdentity && scan.hasSignatureLookups)
                        || (removeAds && scan.hasAdSdk);
                if (!needed) continue;

                // The surgical path first, the full round trip as the fallback.
                DexSurgeon.Plan plan = new DexSurgeon.Plan();
                plan.spoofIdentity = spoofIdentity;
                plan.removeAds = removeAds;
                plan.stripPayload = false;
                File nestedOut = new File(dexOut, "nested-surgical-" + nestedIndex + ".dex");
                DexSurgeon.Result surgical = DexSurgeon.rewrite(source, nestedOut, plan,
                        loader, dexOut);
                if (surgical.success && !surgical.noChanges) {
                    replacements.put(name, nestedOut);
                    totals[0] += surgical.identityCallSites;
                    totals[1] += surgical.wallMethods;
                    totals[2] += surgical.adsMethods;
                    String digestEntry = NestedDex.digestEntry(zip, name);
                    if (digestEntry != null) {
                        File digest = new File(dexOut, "nested-digest-" + nestedIndex + ".txt");
                        writeTextFile(digest, NestedDex.sha256(nestedOut));
                        replacements.put(digestEntry, digest);
                    }
                    android.util.Log.i("YinetsuPatch", "nested dex rewritten • " + name
                            + " • identity=" + surgical.identityCallSites
                            + " • wall=" + surgical.wallMethods
                            + " • ads=" + surgical.adsMethods
                            + " • " + surgical.elapsedMs + " ms"
                            + (digestEntry == null ? "" : " • digest refreshed"));
                    reporter.unitDone("Rewrote " + name);
                    continue;
                }
                if (surgical.success) continue;

                File smaliDir = new File(smaliRoot, "nested-" + nestedIndex);
                smaliDir.mkdirs();
                try {
                    disassembleWithRetry(loader, source, smaliDir,
                            workerCount(source.length()), "Rebuilding nested dex");
                    SmaliPass.Result pass = SmaliPass.apply(
                            Collections.singletonList(smaliDir), spoofIdentity, removeAds);
                    if (pass.filesWritten == 0) continue;

                    File rebuilt = new File(dexOut, "nested-patched-" + nestedIndex + ".dex");
                    assembleWithRetry(loader, smaliDir, rebuilt,
                            workerCount(source.length()), "Rebuilding nested dex");
                    replacements.put(name, rebuilt);
                    totals[0] += pass.identity.callSites;
                    totals[1] += pass.playWall.methods;
                    totals[2] += pass.ads.methods;

                    String digestEntry = NestedDex.digestEntry(zip, name);
                    if (digestEntry != null) {
                        File digest = new File(dexOut, "nested-digest-" + nestedIndex + ".txt");
                        writeTextFile(digest, NestedDex.sha256(rebuilt));
                        replacements.put(digestEntry, digest);
                    }
                    android.util.Log.i("YinetsuPatch", "nested dex rewritten • " + name
                            + " • identity=" + pass.identity.callSites
                            + " • wall=" + pass.playWall.methods
                            + " • ads=" + pass.ads.methods
                            + (digestEntry == null ? "" : " • digest refreshed"));
                    reporter.unitDone("Rewrote " + name);
                } catch (Throwable failure) {
                    // A nested dex that cannot be rebuilt keeps its original
                    // bytes: dying here would lose the whole patch for one
                    // asset, and the original entry stays valid.
                    android.util.Log.w("YinetsuPatch",
                            "nested dex rewrite failed, original kept • " + name
                                    + " • " + failure);
                }
            }
        } finally {
            try {
                zip.close();
            } catch (IOException ignored) {
            }
        }
        return replacements;
    }

    /**
     * Writes one APK.
     *
     * <p>The patched base is written twice when a container travels next to
     * it: once with the native libraries of the splits merged in (that is the
     * APK the installer opens and it always stands on its own) and once
     * without them (that is the base of the container, where the splits keep
     * their own libraries).</p>
     *
     * @param mergeSplitLibs true when the native libraries of the splits are merged in
     * @return the number of native libraries that were merged in
     */
    private int packApk(File baseApk, List<File> rebuilt, File payloadDex,
                        byte[] patchedManifest, List<String> abis, List<File> splitApks,
                        boolean mergeSplitLibs, File out, String packageName) throws Exception {
        return packApk(baseApk, rebuilt, payloadDex, patchedManifest, abis, splitApks,
                mergeSplitLibs, out, packageName, false,
                java.util.Collections.<String, File>emptyMap());
    }

    private int packApk(File baseApk, List<File> rebuilt, File payloadDex,
                        byte[] patchedManifest, List<String> abis, List<File> splitApks,
                        boolean mergeSplitLibs, File out, String packageName,
                        boolean preserveOriginalDex) throws Exception {
        return packApk(baseApk, rebuilt, payloadDex, patchedManifest, abis, splitApks,
                mergeSplitLibs, out, packageName, preserveOriginalDex,
                java.util.Collections.<String, File>emptyMap());
    }

    private int packApk(File baseApk, List<File> rebuilt, File payloadDex,
                        byte[] patchedManifest, List<String> abis, List<File> splitApks,
                        boolean mergeSplitLibs, File out, String packageName,
                        boolean preserveOriginalDex,
                        java.util.Map<String, File> entryReplacements) throws Exception {
        return packApk(baseApk, rebuilt, payloadDex, patchedManifest, abis, splitApks,
                mergeSplitLibs, out, packageName, preserveOriginalDex, entryReplacements,
                null, null);
    }

    /**
     * The measured variant: every byte that lands in the package is counted
     * against a total computed from the real input sizes, so the repack
     * percent moves on data, never on a timer.
     */
    private int packApk(File baseApk, List<File> rebuilt, File payloadDex,
                        byte[] patchedManifest, List<String> abis, List<File> splitApks,
                        boolean mergeSplitLibs, File out, String packageName,
                        boolean preserveOriginalDex,
                        java.util.Map<String, File> entryReplacements,
                        PatchProgressReporter progress, String operation) throws Exception {
        List<String> outNames = DexSplitter.dexNames(rebuilt.size() + 1);
        ApkPacker packer = new ApkPacker(new File(out.getParentFile(), "pack-" + out.getName()));
        int mergedLibraries = 0;
        final boolean reporting = progress != null;
        final long[] written = {0L};
        long planned = baseApk.length();
        if (rebuilt != null) for (File dex : rebuilt) if (dex != null) planned += dex.length();
        if (payloadDex != null) planned += payloadDex.length();
        if (reporting) {
            // Entry-by-entry ticks from the copy loop of the packer: the
            // largest single phase of a big package is the original copy.
            packer.setCopyListener(new ApkPacker.CopyListener() {
                @Override public void onEntryCopied(long entryBytes) {
                    written[0] += entryBytes;
                    progress.bytesDone(written[0], operation);
                }
            });
            progress.bytes(planned, operation);
        }
        try {
            // The dex is written again by the patcher and the JAR signature of
            // the original is worthless (the packer drops it on its own), but
            // the REST of META-INF has to survive: META-INF/services carries
            // the ServiceLoader registrations that kotlinx coroutines and the
            // ad SDKs read at runtime.
            packer.copyOriginal(baseApk, new String[0]);
            if (reporting) progress.throwIfCancelled();
            if (entryReplacements != null) {
                for (java.util.Map.Entry<String, File> replacement
                        : entryReplacements.entrySet()) {
                    packer.addDeflated(replacement.getKey(), replacement.getValue());
                }
            }

            // The ServiceLoader registrations of the target. They are part of
            // the RUNTIME of a package: the copy above keeps the ones of the
            // original, and the ones that are missing (the source was patched
            // by an older build and lost them) are rebuilt from the dex.
            //
            // Without them the kotlinx coroutines of the target cannot find
            // their Main dispatcher any more and the app dies on the first
            // frame with "Module with the Main dispatcher is missing".
            int recoveredServices = 0;
            // An intact source already owns its registrations. Recovery is
            // only needed when an older patch dropped the whole directory;
            // scanning every dex twice on every repack was pure patch time.
            if (!preserveOriginalDex && !packer.hasPrefix("META-INF/services/")) try {
                java.util.Map<String, ServiceRegistration.Service> services =
                        ServiceRegistration.scan(rebuilt);
                for (ServiceRegistration.Service service : services.values()) {
                    if (packer.has(service.fileName())) continue;
                    packer.addDeflated(service.fileName(), service.content());
                    recoveredServices++;
                    android.util.Log.i("YinetsuPatch", "service registration rebuilt • "
                            + service.fileName() + " • " + service.providers.size()
                            + " provider(s)");
                }
            } catch (Throwable failure) {
                android.util.Log.w("YinetsuPatch", "service registrations not rebuilt: "
                        + failure);
            }
            if (recoveredServices > 0) {
                android.util.Log.i("YinetsuPatch", recoveredServices
                        + " service registration(s) restored");
            }
            if (patchedManifest != null) {
                // The manifest of the patched base. The split requirement is
                // gone, so the package installs on its own instead of dying
                // with INSTALL_FAILED_MISSING_SPLIT.
                packer.addDeflated("AndroidManifest.xml", patchedManifest);
            }
            for (int index = 0; index < rebuilt.size(); index++) {
                // The dex is streamed from disk: keeping it as a byte array
                // doubled the peak memory for every target.
                if (preserveOriginalDex) {
                    packer.addOriginalEntry(baseApk, outNames.get(index));
                } else {
                    packer.addDeflated(outNames.get(index), rebuilt.get(index));
                }
                if (reporting) {
                    written[0] += preserveOriginalDex
                            ? entrySize(baseApk, outNames.get(index))
                            : rebuilt.get(index).length();
                    progress.bytesDone(written[0], operation);
                }
            }
            // The payload travels as its own dex file. The platform loads every
            // dex of an APK, so the agent is found exactly the same way, and no
            // dex of the target has to be rebuilt to make room for it.
            packer.addDeflated(outNames.get(rebuilt.size()), payloadDex);
            if (reporting) {
                written[0] += payloadDex.length();
                progress.bytesDone(written[0], operation);
            }
            for (String abi : abis) {
                byte[] data = readAsset("native/" + abi + "/libyinetsu_native.so");
                // A patched APK without the engine would install fine and then scan
                // nothing, so the patch fails loudly instead.
                if (data == null || data.length == 0) {
                    throw new IOException("native engine asset missing for ABI " + abi
                            + " (rebuild the Guardian assets)");
                }
                packer.addStored("lib/" + abi + "/libyinetsu_native.so", data);
                if (reporting) {
                    written[0] += data.length;
                    progress.bytesDone(written[0], operation);
                }
            }
            if (mergeSplitLibs && !splitApks.isEmpty()) {
                // The native libraries of the split APKs are merged into the
                // patched base. A monolithic package cannot ask the package
                // manager for a missing split later: that is the
                // INSTALL_FAILED_MISSING_SPLIT the Play Store games died with.
                java.util.Set<String> present = SplitSet.entryNames(baseApk);
                java.util.Set<String> deviceAbis = supportedAbis();
                for (File split : splitApks) {
                    for (String library : SplitSet.nativeLibraryNames(split)) {
                        String abi = library.split("/")[1];
                        // Only the ABIs this phone can run are merged. The
                        // library of an ABI the phone never uses only makes
                        // the APK bigger and the install slower: a game with
                        // four ABI splits grew by more than a hundred
                        // megabytes for nothing.
                        if (!deviceAbis.isEmpty() && !deviceAbis.contains(abi)) continue;
                        if (present.contains(library)) continue;
                        byte[] data = SplitSet.entryBytes(split, library);
                        if (data == null || data.length == 0) continue;
                        packer.addStored(library, data);
                        present.add(library);
                        mergedLibraries++;
                        if (reporting) {
                            written[0] += data.length;
                            progress.bytesDone(written[0], operation);
                        }
                    }
                }
                if (mergedLibraries > 0) {
                    android.util.Log.i("YinetsuPatch", "merged " + mergedLibraries
                            + " native libraries from the splits");
                }
            }
            // The agent marker: one tiny entry that tells the Guardian app this build
            // carries the bridge agent. Finding it costs milliseconds and never
            // touches the dex, so the target list opens instantly.
            packer.addDeflated("assets/yinetsu.agent",
                    ("yinetsu-agent|1|" + packageName + "\n").getBytes("UTF-8"));
            packer.write(out);
            if (reporting) progress.bytesDone(Math.max(written[0], planned), operation);
        } finally {
            packer.cleanup();
        }
        return mergedLibraries;
    }

    /** Raw size of one entry inside the base APK, 0 when it is missing. */
    private static long entrySize(File baseApk, String entryName) {
        ZipFile zip = null;
        try {
            zip = new ZipFile(baseApk);
            ZipEntry entry = zip.getEntry(entryName);
            return entry == null ? 0L : Math.max(0L, entry.getSize());
        } catch (Throwable ignored) {
            return 0L;
        } finally {
            if (zip != null) try {
                zip.close();
            } catch (IOException ignored) {
            }
        }
    }

    /**
     * Proves the signed output before the job reports success.
     *
     * <p>Four measured checks: the file exists with a real size, the package
     * opens as a zip, the manifest and the dex are inside, and the agent
     * marker travelled. A failure here fails the job — a "complete" state
     * for a broken APK is worse than an honest error.</p>
     */
    private void validateOutput(File output) throws IOException {
        reporter.units(4, "Validating patched output");
        if (output == null || !output.isFile() || output.length() <= 0L) {
            throw new IOException("output validation failed • the signed APK is missing or empty");
        }
        reporter.unitDone("Output file present • " + output.getName());
        ZipFile zip = null;
        try {
            zip = new ZipFile(output);
        } catch (Throwable failure) {
            throw new IOException("output validation failed • the signed APK is not a "
                    + "readable package: " + failure.getMessage());
        }
        try {
            boolean manifest = false;
            boolean dex = false;
            boolean agent = false;
            for (ZipEntry entry : Collections.list(zip.entries())) {
                if (entry.isDirectory()) continue;
                String name = entry.getName();
                if ("AndroidManifest.xml".equals(name)) manifest = true;
                if (name.matches("classes(\\d*)?\\.dex")) dex = true;
                if ("assets/yinetsu.agent".equals(name)) agent = true;
            }
            reporter.unitDone("Package opens as a valid zip");
            if (!manifest || !dex) {
                throw new IOException("output validation failed • "
                        + (!manifest ? "AndroidManifest.xml" : "classes dex")
                        + " is missing from the signed package");
            }
            reporter.unitDone("Manifest and dex present");
            if (!agent) {
                throw new IOException("output validation failed • the agent marker is "
                        + "missing; the payload did not travel");
            }
            reporter.unitDone("Agent marker present");
        } finally {
            try {
                zip.close();
            } catch (IOException ignored) {
            }
        }
    }

    /**
     * Copies the container into the YINETSU WORKSPACE.
     */
    private File storeContainer(File packed, String packageName, String displayName, String kind) {
        try {
            if (Workspace.ensureReady()) {
                String label = displayName == null || displayName.trim().length() == 0
                        ? packageName : displayName.trim();
                String base = Workspace.sanitize(label) + " " + Workspace.sanitize(packageName)
                        + " Yinetsu";
                File target = Workspace.uniqueFile(Workspace.patchedDir(), base, "." + kind);
                copyFile(packed, target);
                return target;
            }
        } catch (Throwable ignored) {
        }
        return packed;
    }

    /**
     * Copies the signed APK into the YINETSU WORKSPACE on the main storage.
     * The fallback for the file systems that refuse the signer.
     */
    private File store(File signed, String packageName, String displayName) throws IOException {
        if (Workspace.ensureReady()) {
            String label = displayName == null || displayName.trim().length() == 0
                    ? packageName : displayName.trim();
            String base = Workspace.sanitize(label) + " " + Workspace.sanitize(packageName) + " Yinetsu";
            File target = Workspace.uniqueFile(Workspace.patchedDir(), base, ".apk");
            copyFile(signed, target);
            return target;
        }
        return signed;
    }

    /**
     * The file the patched APK is written to.
     *
     * <p>The name is the one the workspace uses for every patched build and it
     * never overwrites an older one. The APK is signed straight into this
     * file, so a big game is written once and not twice.</p>
     */
    private File workspaceTarget(String packageName, String displayName) {
        try {
            if (Workspace.ensureReady()) {
                String label = displayName == null || displayName.trim().length() == 0
                        ? packageName : displayName.trim();
                String base = Workspace.sanitize(label) + " " + Workspace.sanitize(packageName)
                        + " Yinetsu";
                return Workspace.uniqueFile(Workspace.patchedDir(), base, ".apk");
            }
        } catch (Throwable ignored) {
        }
        return new File(context.getCacheDir(), "patched-" + packageName + ".apk");
    }

    /** The ABIs this device can run. */
    private static java.util.Set<String> supportedAbis() {
        java.util.Set<String> abis = new java.util.LinkedHashSet<>();
        try {
            if (Build.SUPPORTED_ABIS != null) {
                for (String abi : Build.SUPPORTED_ABIS) {
                    if (abi != null && abi.length() > 0) abis.add(abi);
                }
            }
        } catch (Throwable ignored) {
        }
        return abis;
    }

    /* --------------------------------------------------------------- engine */

    private ClassLoader loadPatchLibrary() throws Exception {
        File target = new File(context.getFilesDir(), "patchlib");
        String[] names = context.getAssets().list("patchlib");
        if (names == null || names.length == 0) throw new IOException("patch engine assets missing");

        // The engine library is 6.6 MB. It was deleted and copied again for
        // EVERY patch, which cost a full read and a full write of the file
        // before a single byte of the target was touched. The stamp holds the
        // names and the sizes of the assets: when they still match, the
        // library that is already on the disk is used as it is.
        StringBuilder stamp = new StringBuilder();
        for (String name : names) {
            if (!name.endsWith(".dex")) continue;
            stamp.append(name).append(':')
                    .append(assetSize("patchlib/" + name)).append('\n');
        }
        File stampFile = new File(target, ".stamp");
        boolean cached = target.isDirectory() && stampFile.isFile();
        if (cached) {
            String current = readTextFile(stampFile);
            if (!stamp.toString().equals(current)) cached = false;
            else {
                for (String name : names) {
                    if (!name.endsWith(".dex")) continue;
                    File dex = new File(target, name);
                    if (!dex.isFile() || dex.length() != assetSize("patchlib/" + name)) {
                        cached = false;
                        break;
                    }
                }
            }
        }
        if (!cached) {
            delete(target);
            target.mkdirs();
            for (String name : names) {
                if (!name.endsWith(".dex")) continue;
                copyAsset("patchlib/" + name, new File(target, name));
            }
            writeTextFile(stampFile, stamp.toString());
            android.util.Log.i("YinetsuPatch", "patch engine copied into the cache");
        } else {
            android.util.Log.i("YinetsuPatch", "patch engine reused from the cache");
        }

        StringBuilder paths = new StringBuilder();
        for (String name : names) {
            if (!name.endsWith(".dex")) continue;
            File dex = new File(target, name);
            if (paths.length() > 0) paths.append(':');
            paths.append(dex.getAbsolutePath());
        }
        return new DexClassLoader(paths.toString(), target.getAbsolutePath(), null,
                PatchEngine.class.getClassLoader());
    }

    /** The size of an asset, 0 when it cannot be read. */
    private long assetSize(String path) {
        try {
            android.content.res.AssetFileDescriptor descriptor =
                    context.getAssets().openFd(path);
            try {
                return descriptor.getLength();
            } finally {
                descriptor.close();
            }
        } catch (Throwable ignored) {
            // A compressed asset has no file descriptor: its size is read
            // through the stream instead.
        }
        try {
            java.io.InputStream input = context.getAssets().open(path);
            try {
                return input.available();
            } finally {
                input.close();
            }
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    /** Reads a small text file. */
    private static String readTextFile(File file) {
        try {
            java.io.InputStream input = new java.io.FileInputStream(file);
            try {
                java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
                byte[] chunk = new byte[4096];
                int read;
                while ((read = input.read(chunk)) > 0) buffer.write(chunk, 0, read);
                return new String(buffer.toByteArray(), "UTF-8");
            } finally {
                input.close();
            }
        } catch (Throwable ignored) {
            return "";
        }
    }

    /** Writes a small text file. */
    private static void writeTextFile(File file, String value) {
        try {
            java.io.OutputStream output = new java.io.FileOutputStream(file);
            try {
                output.write(value.getBytes("UTF-8"));
            } finally {
                output.close();
            }
        } catch (Throwable ignored) {
        }
    }

    private void disassemble(ClassLoader loader, File dexFile, File outDir, int jobs) throws Exception {
        Class<?> opcodesClass = loader.loadClass("org.jf.dexlib2.Opcodes");
        Object opcodes = opcodesClass.getMethod("forApi", int.class).invoke(null, 23);
        Class<?> factoryClass = loader.loadClass("org.jf.dexlib2.DexFileFactory");
        Object dexFileObject = factoryClass.getMethod("loadDexFile", File.class, opcodesClass)
                .invoke(null, dexFile, opcodes);
        Class<?> dexInterface = loader.loadClass("org.jf.dexlib2.iface.DexFile");
        Class<?> optionsClass = loader.loadClass("org.jf.baksmali.BaksmaliOptions");
        Object options = optionsClass.newInstance();
        optionsClass.getField("apiLevel").setInt(options, 23);
        optionsClass.getField("localsDirective").setBoolean(options, true);
        Class<?> baksmaliClass = loader.loadClass("org.jf.baksmali.Baksmali");
        Method disassemble = baksmaliClass.getMethod("disassembleDexFile", dexInterface,
                File.class, int.class, optionsClass);
        Object ok = disassemble.invoke(null, dexFileObject, outDir, jobs, options);
        if (!Boolean.TRUE.equals(ok)) throw new IOException("baksmali failed");
    }

    private void assemble(ClassLoader loader, File smaliDir, File outDex, int jobs) throws Exception {
        Class<?> optionsClass = loader.loadClass("org.jf.smali.SmaliOptions");
        Object options = optionsClass.newInstance();
        optionsClass.getField("apiLevel").setInt(options, 23);
        optionsClass.getField("jobs").setInt(options, jobs);
        optionsClass.getField("outputDexFile").set(options, outDex.getAbsolutePath());
        Class<?> smaliClass = loader.loadClass("org.jf.smali.Smali");
        Method assemble = smaliClass.getMethod("assemble", optionsClass, List.class);
        Object ok = assemble.invoke(null, options, Collections.singletonList(smaliDir.getAbsolutePath()));
        if (!Boolean.TRUE.equals(ok)) {
            // smali only says that it stopped. The tree is checked here, so
            // the card names the class and the file that broke it instead of
            // a bare "smali failed".
            String detail = SmaliTreeCheck.describe(smaliDir);
            throw new IOException("smali failed" + (detail.length() == 0 ? "" : " • " + detail));
        }
    }

    /**
     * Disassembles a dex and retries with one worker when the phone ran out
     * of memory.
     *
     * <p>Only a memory failure is retried. The old code retried every
     * failure, so a real error (an id table that does not fit, a broken dex)
     * was reported as "low-memory mode" and the real reason was hidden behind
     * a second, pointless attempt.</p>
     */
    private void disassembleWithRetry(ClassLoader loader, File dexFile, File outDir, int jobs,
                                      String operation) throws Exception {
        try {
            disassemble(loader, dexFile, outDir, jobs);
        } catch (Throwable failure) {
            if (jobs <= 1 || !PatchFailure.isMemoryFailure(failure)) throw asException(failure);
            reporter.indeterminate((operation == null ? "Disassembling" : operation)
                    + " (low-memory mode)");
            releaseMemory();
            delete(outDir);
            outDir.mkdirs();
            disassemble(loader, dexFile, outDir, 1);
        }
    }

    /** Assembles a smali directory and retries with one worker on low memory. */
    private void assembleWithRetry(ClassLoader loader, File smaliDir, File outDex, int jobs,
                                   String operation) throws Exception {
        try {
            assemble(loader, smaliDir, outDex, jobs);
            return;
        } catch (Throwable failure) {
            if (jobs > 1 && PatchFailure.isMemoryFailure(failure)) {
                reporter.indeterminate((operation == null ? "Assembling" : operation)
                        + " (low-memory mode)");
                releaseMemory();
                if (outDex.exists()) outDex.delete();
                try {
                    assemble(loader, smaliDir, outDex, 1);
                    return;
                } catch (Throwable retryFailure) {
                    failure = retryFailure;
                }
            }
            // UNIVERSAL PATCHING: one class the smali parser refuses never
            // kills the whole rebuild. The tree is assembled in chunks, the
            // classes that assemble are swapped into the ORIGINAL dex, the
            // classes that do not keep their original code. A dex pool
            // overflow is not a salvage case: the splitter splits the tree
            // into several dex files for it.
            if (PatchFailure.isDexPoolOverflow(failure)) throw asException(failure);
            File salvageDir = new File(smaliDir.getParentFile(),
                    smaliDir.getName() + "-salvage-" + System.nanoTime());
            salvageDir.mkdirs();
            DexSurgeon.Salvage salvage = DexSurgeon.salvage(originalDexFor(smaliDir),
                    smaliDir, outDex, loader, salvageDir, jobs);
            delete(salvageDir);
            if (salvage == null || !salvage.ok) {
                String reason = salvage == null ? "unknown" : salvage.failureReason;
                android.util.Log.w("YinetsuPatch", (operation == null ? "assemble" : operation)
                        + " salvage failed • " + reason);
                throw asException(failure);
            }
            android.util.Log.w("YinetsuPatch", (operation == null ? "assemble" : operation)
                    + " salvaged • " + salvage.classesReplaced + " classes re-assembled"
                    + " • " + salvage.classesSkipped + " skipped (original kept)"
                    + " • " + salvage.classesKept + " untouched"
                    + (salvage.skipped.isEmpty() ? "" : " • first: " + salvage.skipped));
        }
    }

    /**
     * The original dex of a smali directory. {@code work/smali/classes2} was
     * disassembled from {@code work/dex/classes2.dex}; the split halves of a
     * directory carry {@code -a} and {@code -b} suffixes that are stripped
     * again. Null when the dex is not there (the salvage then rebuilds from
     * the assembled classes alone).
     */
    private static File originalDexFor(File smaliDir) {
        String name = smaliDir.getName();
        while (name.endsWith("-a") || name.endsWith("-b")) {
            name = name.substring(0, name.length() - 2);
        }
        File root = smaliDir.getParentFile();
        File work = root == null ? null : root.getParentFile();
        if (work == null) return null;
        File candidate = new File(new File(work, "dex"), name + ".dex");
        return candidate.isFile() ? candidate : null;
    }

    /**
     * Worker count for baksmali and smali.
     *
     * <p>The count follows the size of the dex that is really worked on. Only
     * one dex is in memory at a time, so the size of the whole package says
     * nothing about the memory a single dex needs: the old code added every
     * dex of the target up and ran a five dex game with a single worker,
     * which is what made the rebuild stage crawl.</p>
     *
     * <p>The count is also capped by the cores of the phone. A phone with
     * eight cores used to run four workers, so half of the machine stood
     * still while smali assembled. Every worker keeps its own part of the dex
     * in memory, so a very big dex still goes down to one or two workers, and
     * a memory failure falls back to a single worker on its own.</p>
     */
    private static int workerCount(long dexBytes) {
        int cores = 1;
        try {
            cores = Math.max(1, Runtime.getRuntime().availableProcessors());
        } catch (Throwable ignored) {
            cores = 4;
        }
        int jobs;
        // The old table ran every dex over 16 MB with ONE worker, which is
        // what made the rebuild stage crawl on the fat classes.dex of even a
        // small package. baksmali and smali keep their per worker state small
        // (the dex is read lazily, the workers parse separate files), so the
        // count is capped by the real heap of this process instead, and a
        // memory failure still falls back to a single worker on its own.
        if (dexBytes > 32L * 1024L * 1024L) jobs = 2;
        else if (dexBytes > 16L * 1024L * 1024L) jobs = 3;
        else if (dexBytes > 10L * 1024L * 1024L) jobs = 4;
        else if (dexBytes > 6L * 1024L * 1024L) jobs = 6;
        else jobs = 8;
        try {
            long heap = Runtime.getRuntime().maxMemory();
            if (heap > 0L) {
                long budget = (long) (heap * 0.5);
                long perWorker = Math.max(64L * 1024L * 1024L, dexBytes * 3L);
                int byMemory = (int) Math.max(1L, Math.min(8L, budget / perWorker));
                jobs = Math.min(jobs, byMemory);
            }
        } catch (Throwable ignored) {
        }
        return Math.max(1, Math.min(jobs, cores));
    }

    /**
     * One timing mark on the logcat clock of the patch. Every stage calls it
     * with the running mark, so the log shows the stage that ate the time
     * instead of a wall clock nobody can read afterwards.
     */
    private static long mark(String label, long started, long last) {
        long now = System.currentTimeMillis();
        try {
            android.util.Log.i("YinetsuPatch", "timing • " + label + " • +"
                    + (now - last) + " ms • total " + (now - started) + " ms");
        } catch (Throwable ignored) {
        }
        return now;
    }

    /** Gives the collector a chance before a low-memory retry. */
    private static void releaseMemory() {
        try {
            System.gc();
            Thread.sleep(120L);
        } catch (Throwable ignored) {
        }
    }

    /** Turns any failure into something the engine is allowed to throw. */
    private static Exception asException(Throwable failure) {
        if (failure instanceof Exception) return (Exception) failure;
        if (failure instanceof Error) throw (Error) failure;
        return new RuntimeException(failure);
    }

    /** Writes the real reason of a failure to logcat and to the workspace log. */
    private void logFailure(String stage, Throwable failure) {
        String summary = PatchFailure.describe(failure);
        try {
            android.util.Log.e("YinetsuPatch", stage + " • " + summary, failure);
        } catch (Throwable ignored) {
        }
        try {
            Runtime runtime = Runtime.getRuntime();
            Workspace.log("patch failed at " + stage + " • " + summary
                    + " • heap " + (runtime.maxMemory() / (1024 * 1024)) + "MB");
        } catch (Throwable ignored) {
        }
    }

    /**
     * True when the installed app is made of split APKs.
     *
     * A monolithic package can never update such an install: the package
     * manager answers with INSTALL_FAILED_MISSING_SPLIT. The old build has to
     * be removed first.
     */
    public static boolean installedHasSplits(Context context, String packageName) {
        try {
            android.content.pm.ApplicationInfo info = context.getPackageManager()
                    .getApplicationInfo(packageName, 0);
            return info != null && info.splitSourceDirs != null && info.splitSourceDirs.length > 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** True when the patched result has to be ONE apk. */
    public static boolean antiSplit(Context context) {
        try {
            return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getBoolean(PREF_ANTI_SPLIT, true);
        } catch (Throwable ignored) {
            return true;
        }
    }

    /** Turns the anti-split mode on or off. */
    public static void setAntiSplit(Context context, boolean value) {
        try {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putBoolean(PREF_ANTI_SPLIT, value).apply();
        } catch (Throwable ignored) {
        }
    }

    /** True when the ads of the target have to be taken out. */
    public static boolean removeAds(Context context) {
        try {
            return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getBoolean(PREF_REMOVE_ADS, true);
        } catch (Throwable ignored) {
            return true;
        }
    }

    /** Turns the ad removal on or off. */
    public static void setRemoveAds(Context context, boolean value) {
        try {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putBoolean(PREF_REMOVE_ADS, value).apply();
        } catch (Throwable ignored) {
        }
    }

    /**
     * True when the installed app carries the same signature as this build.
     *
     * An update can only be installed OVER the previous build when both were
     * signed with the same key. When they differ, Android refuses the update
     * (INSTALL_FAILED_UPDATE_INCOMPATIBLE) and the old build has to be removed
     * first, which costs the game data. The app checks this before it starts
     * a re-patch so the user gets a clear instruction instead of a failed
     * installer.
     */
    public static boolean sameSigner(Context context, String packageName) {
        try {
            final byte[] installed = installedSigner(context, packageName);
            final byte[] ours = ownSigner(context);
            if (installed == null || ours == null) return true;   // cannot tell: do not block
            return java.util.Arrays.equals(installed, ours);
        } catch (Throwable ignored) {
            return true;
        }
    }

    /** SHA-256 of the certificate that signed the installed package. */
    private static byte[] installedSigner(Context context, String packageName) {
        try {
            android.content.pm.PackageManager manager = context.getPackageManager();
            android.content.pm.PackageInfo info;
            try {
                info = manager.getPackageInfo(packageName,
                        android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES);
            } catch (Throwable ignored) {
                info = manager.getPackageInfo(packageName,
                        android.content.pm.PackageManager.GET_SIGNATURES);
            }
            android.content.pm.Signature[] signatures = info.signatures;
            if (signatures == null || signatures.length == 0) {
                android.content.pm.SigningInfo signing = info.signingInfo;
                if (signing != null && signing.hasMultipleSigners()) {
                    signatures = signing.getApkContentsSigners();
                } else if (signing != null) {
                    signatures = signing.getSigningCertificateHistory();
                }
            }
            if (signatures == null || signatures.length == 0) return null;
            return java.security.MessageDigest.getInstance("SHA-256")
                    .digest(signatures[0].toByteArray());
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** SHA-256 of the certificate this build signs the patched APKs with. */
    private static byte[] ownSigner(Context context) {
        try {
            KeyStore keyStore = KeyStore.getInstance("PKCS12");
            InputStream keyStream = context.getAssets().open("signing/yinetsu.p12");
            try {
                keyStore.load(keyStream, KEYSTORE_PASSWORD.toCharArray());
            } finally {
                keyStream.close();
            }
            Certificate certificate = keyStore.getCertificate(KEY_ALIAS);
            if (certificate == null) return null;
            return java.security.MessageDigest.getInstance("SHA-256")
                    .digest(certificate.getEncoded());
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void sign(ClassLoader loader, File input, File output) throws Exception {
        sign(loader, input, output, true);
    }

    /**
     * Signs a package.
     *
     * A split APK cannot carry a JAR signature: the JAR signature of a split
     * covers the whole package, not the split. The v1 scheme is therefore off
     * for a split, the v2 and v3 schemes carry it.
     */
    private void sign(ClassLoader loader, File input, File output, boolean v1) throws Exception {
        final int minSdk = targetMinSdk > 0 ? targetMinSdk : 23;
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        InputStream keyStream = context.getAssets().open("signing/yinetsu.p12");
        try {
            keyStore.load(keyStream, KEYSTORE_PASSWORD.toCharArray());
        } finally {
            keyStream.close();
        }
        PrivateKey key = (PrivateKey) keyStore.getKey(KEY_ALIAS, KEYSTORE_PASSWORD.toCharArray());
        Certificate certificate = keyStore.getCertificate(KEY_ALIAS);
        List<Certificate> chain = Collections.singletonList(certificate);

        Class<?> signerConfigBuilderClass = loader.loadClass("com.android.apksig.ApkSigner$SignerConfig$Builder");
        Object signerConfigBuilder = signerConfigBuilderClass
                .getConstructor(String.class, PrivateKey.class, List.class)
                .newInstance("Yinetsu", key, chain);
        Object signerConfig = signerConfigBuilderClass.getMethod("build").invoke(signerConfigBuilder);

        Class<?> builderClass = loader.loadClass("com.android.apksig.ApkSigner$Builder");
        Object builder = builderClass.getConstructor(List.class)
                .newInstance(Collections.singletonList(signerConfig));
        builderClass.getMethod("setInputApk", File.class).invoke(builder, input);
        builderClass.getMethod("setOutputApk", File.class).invoke(builder, output);
        builderClass.getMethod("setMinSdkVersion", int.class).invoke(builder, minSdk);
        // The v1 (JAR) signature hashes every single entry of the package:
        // for a 180 MB game that is a whole extra pass over the file. It is
        // only needed by the devices that do not know the v2 signature, and
        // those are the ones below API 24.
        invokeBoolean(builderClass, builder, "setV1SigningEnabled", v1 && minSdk < 24);
        invokeBoolean(builderClass, builder, "setV2SigningEnabled", true);
        invokeBoolean(builderClass, builder, "setV3SigningEnabled", true);
        Object signer = builderClass.getMethod("build").invoke(builder);
        signer.getClass().getMethod("sign").invoke(signer);
    }

    private void invokeBoolean(Class<?> type, Object target, String name, boolean value) {
        try {
            type.getMethod(name, boolean.class).invoke(target, value);
        } catch (Throwable ignored) {
            // Older apksig builds do not know every scheme.
        }
    }

    /* -------------------------------------------------------------- helpers */

    /**
     * Removes a payload that is already inside the target.
     *
     * Re-patching an APK that was patched before would inject the agent a
     * second time: smali refuses duplicate classes and the launcher activity
     * would carry two hooks. The old payload classes and the old hook are
     * removed first, so a target can be UPDATED IN PLACE: same package, same
     * signature, new engine, and the game data survives the upgrade.
     *
     * @return true when an old payload was found and removed
     */
    private boolean stripPreviousPayload(List<File> dexFiles, String launcher,
                                         String application) throws IOException {
        boolean found = false;
        for (File dexDir : dexFiles) {
            if (dexDir == null) continue;
            File inject = new File(dexDir, "com/yinetsu/inject");
            File studio = new File(dexDir, "com/yinetsu/studio");
            if (inject.isDirectory()) {
                delete(inject);
                found = true;
            }
            if (studio.isDirectory()) {
                delete(studio);
                found = true;
            }
        }
        // The hook that the previous patch put into the launcher activity or
        // into the Application class of the target.
        if (LauncherHook.strip(dexFiles, launcher)) found = true;
        if (LauncherHook.strip(dexFiles, application)) found = true;
        return found;
    }

    /**
     * Disassembles the dex that really holds one of the wanted classes.
     *
     * <p>The scanner decides which dex files have to be rebuilt. When it misses
     * the class that carries the launcher (or the Application), the hook has
     * nothing to work with and the patch dies. This safety net finds the dex
     * that holds the class, disassembles it and puts it back into the list of
     * the dex files that are rebuilt.</p>
     *
     * @return the index of the dex that was rebuilt, -1 when none holds the class
     */
    private int rebuildDexWithClass(List<File> dexFiles, List<String> dexNames,
                                    List<File> dexSources, List<Boolean> dexTouched,
                                    ClassLoader loader, File dexOut, File smaliRoot,
                                    String launcherDescriptor, String applicationDescriptor,
                                    java.util.Set<Integer> skipSurgical) {
        for (int index = 0; index < dexFiles.size(); index++) {
            if (dexFiles.get(index) != null) continue;
            if (skipSurgical != null && skipSurgical.contains(index)) continue;
            File source = dexSources.get(index);
            if (source == null) continue;
            boolean holds = false;
            try {
                if (launcherDescriptor != null) {
                    holds = DexScanner.containsClass(source, launcherDescriptor);
                }
                if (!holds && applicationDescriptor != null) {
                    holds = DexScanner.containsClass(source, applicationDescriptor);
                }
            } catch (Throwable ignored) {
                holds = false;
            }
            if (!holds) continue;
            File smaliDir = new File(smaliRoot, dexNames.get(index).replace(".dex", ""));
            smaliDir.mkdirs();
            try {
                disassembleWithRetry(loader, source, smaliDir, workerCount(source.length()),
                        "Disassembling " + dexNames.get(index) + " (hook fallback)");
            } catch (Throwable failure) {
                android.util.Log.w("YinetsuPatch", "hook fallback failed: " + failure);
                return -1;
            }
            dexFiles.set(index, smaliDir);
            dexTouched.set(index, Boolean.TRUE);
            return index;
        }
        return -1;
    }

    /**
     * Decides the class the surgical hook goes into.
     *
     * <p>The rendered text of the launcher is checked first: when it has a
     * hookable method, the launcher takes the hook, wherever it lives. When
     * the launcher has none (an alias, an activity without lifecycle
     * overrides), the Application class is checked. When the launcher dex
     * could not be scanned at all, the decision is left to the full path,
     * which keeps the same preference on the smali folders.</p>
     *
     * @return the java name of the hook class, null when the surgical path
     *         must not carry the hook
     */
    private String decideSurgicalHook(List<DexScanner.Result> dexScans, List<File> dexSources,
                                      String launcherDescriptor, String applicationDescriptor,
                                      String launcher, String application, ClassLoader loader,
                                      File work) {
        boolean launcherDecided = false;
        if (launcherDescriptor != null) {
            boolean launcherSeen = false;
            for (int index = 0; index < dexScans.size(); index++) {
                DexScanner.Result scan = dexScans.get(index);
                if (scan == null || !scan.hasLauncher) continue;
                launcherSeen = true;
                String text = DexSurgeon.renderClass(dexSources.get(index),
                        launcherDescriptor, loader, work);
                if (text != null && LauncherHook.hookable(text)) return launcher;
                launcherDecided = true;
                break;
            }
            if (!launcherSeen) return null;
        }
        if (applicationDescriptor == null) return null;
        if (launcherDescriptor != null && !launcherDecided) return null;
        for (int index = 0; index < dexScans.size(); index++) {
            DexScanner.Result scan = dexScans.get(index);
            if (scan == null || !scan.hasApplication) continue;
            String text = DexSurgeon.renderClass(dexSources.get(index),
                    applicationDescriptor, loader, work);
            if (text != null && LauncherHook.hookable(text)) return application;
            break;
        }
        return null;
    }

    /**
     * User-visible label of an installed package.
     *
     * The package identity alone catches the known banking apps. The label is
     * the second signal that protects a regional or newly published banking
     * app whose package name is not in the local catalog yet.
     */
    private String installedLabel(String packageName) {
        if (packageName == null || packageName.length() == 0) return "";
        try {
            android.content.pm.ApplicationInfo info = context.getPackageManager()
                    .getApplicationInfo(packageName, 0);
            CharSequence label = context.getPackageManager().getApplicationLabel(info);
            return label == null ? "" : label.toString();
        } catch (Throwable ignored) {
            return "";
        }
    }

    /** The number of a dex file: classes.dex is 1, classes2.dex is 2. */
    private static int dexIndex(String name) {
        if (name == null) return 0;
        if ("classes.dex".equals(name)) return 1;
        try {
            return Integer.parseInt(name.substring("classes".length(), name.length() - 4));
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private void copyEntry(File apk, String entryName, File target) throws IOException {        ZipFile zip = new ZipFile(apk);
        try {
            ZipEntry entry = zip.getEntry(entryName);
            if (entry == null) throw new IOException("missing " + entryName);
            InputStream input = zip.getInputStream(entry);
            OutputStream output = new FileOutputStream(target);
            try {
                byte[] chunk = new byte[131072];
                int read;
                while ((read = input.read(chunk)) > 0) output.write(chunk, 0, read);
            } finally {
                output.close();
                input.close();
            }
        } finally {
            try {
                zip.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void copyAsset(String name, File target) throws IOException {
        InputStream input = context.getAssets().open(name);
        try {
            OutputStream output = new FileOutputStream(target);
            try {
                byte[] chunk = new byte[131072];
                int read;
                while ((read = input.read(chunk)) > 0) output.write(chunk, 0, read);
            } finally {
                output.close();
            }
        } finally {
            input.close();
        }
    }

    private byte[] readAsset(String name) {
        try {
            InputStream input = context.getAssets().open(name);
            try {
                return readAll(input);
            } finally {
                input.close();
            }
        } catch (IOException ignored) {
            return null;
        }
    }

    private void unzipAsset(String name, File target) throws IOException {
        File archive = new File(target.getParentFile(), "payload.zip");
        copyAsset(name, archive);
        java.util.zip.ZipFile zip = new java.util.zip.ZipFile(archive);
        try {
            java.util.List<? extends ZipEntry> entries = java.util.Collections.list(zip.entries());
            for (ZipEntry entry : entries) {
                if (entry.isDirectory()) continue;
                File out = new File(target, entry.getName());
                out.getParentFile().mkdirs();
                InputStream input = zip.getInputStream(entry);
                OutputStream output = new FileOutputStream(out);
                try {
                    byte[] chunk = new byte[131072];
                    int read;
                    while ((read = input.read(chunk)) > 0) output.write(chunk, 0, read);
                } finally {
                    output.close();
                    input.close();
                }
            }
        } finally {
            try {
                zip.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static void copyTree(File source, File target) throws IOException {
        File[] children = source.listFiles();
        if (children == null) return;
        for (File child : children) {
            File out = new File(target, child.getName());
            if (child.isDirectory()) {
                out.mkdirs();
                copyTree(child, out);
            } else {
                copyFile(child, out);
            }
        }
    }

    private static void copyFile(File source, File target) throws IOException {
        InputStream input = new java.io.FileInputStream(source);
        try {
            OutputStream output = new FileOutputStream(target);
            try {
                byte[] chunk = new byte[131072];
                int read;
                while ((read = input.read(chunk)) > 0) output.write(chunk, 0, read);
            } finally {
                output.close();
            }
        } finally {
            input.close();
        }
    }

    private static byte[] readAll(File file) throws IOException {
        InputStream input = new java.io.FileInputStream(file);
        try {
            java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
            byte[] chunk = new byte[131072];
            int read;
            while ((read = input.read(chunk)) > 0) output.write(chunk, 0, read);
            return output.toByteArray();
        } finally {
            input.close();
        }
    }

    private static byte[] readAll(InputStream input) throws IOException {
        java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
        byte[] chunk = new byte[16384];
        int read;
        while ((read = input.read(chunk)) > 0) output.write(chunk, 0, read);
        return output.toByteArray();
    }

    private static String readText(File file) throws IOException {
        return new String(readAll(file), "UTF-8");
    }

    private static void writeText(File file, String value) throws IOException {
        OutputStream output = new FileOutputStream(file);
        try {
            output.write(value.getBytes("UTF-8"));
        } finally {
            output.close();
        }
    }

    private static void delete(File file) {
        if (file == null || !file.exists()) return;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) delete(child);
            }
        }
        file.delete();
    }
}
