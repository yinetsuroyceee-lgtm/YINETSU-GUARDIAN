package com.yinetsu.studio;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.IBinder;

import com.yinetsu.studio.patch.PatchEngine;

import java.io.File;
import java.util.ArrayList;

/**
 * Owns the patch job independently of PatchActivity.  The foreground
 * notification keeps Android informed while the user switches apps or rotates
 * the device; progress is persisted so a recreated Activity can reattach.
 */
public final class PatchingService extends Service {
    public static final String ACTION_PROGRESS = "zenx.yinetsu.guardian.PATCH_PROGRESS";
    public static final String ACTION_FINISHED = "zenx.yinetsu.guardian.PATCH_FINISHED";

    private static final String ACTION_START = "zenx.yinetsu.guardian.START_PATCH";
    private static final String PREFS = "yinetsu_patch_runtime";
    private static final String CHANNEL_ID = "yinetsu_patch_jobs";
    private static final int NOTIFICATION_ID = 5406;

    public static final class Snapshot {
        public boolean running;
        public boolean finished;
        public boolean success;
        public int percent;
        /** Canonical stage key of the progress model (PREPARE..COMPLETE). */
        public String stageKey;
        public String stage;
        /** What the engine is doing right now, one measured line. */
        public String operation;
        /** False when the current stage cannot measure itself: the bar sweeps. */
        public boolean measurable;
        /** Files finished / planned, valid when measurable. */
        public int filesDone;
        public int filesTotal;
        /** Bytes written / planned, valid when measurable. */
        public long bytesDone;
        public long bytesTotal;
        /** Name of the APK file the job started from. */
        public String sourceName;
        /** True when the user pressed cancel and the job is winding down. */
        public boolean cancelling;
        public String target;
        public String packageName;
        public String outputPath;
        public String error;
        /** Full failure text for the result card, the short one stays in error. */
        public String detail;
        public String jobId;
        public long startedAt;
        /* The full result of the patch. The Activity cannot see the engine, so
         * every field the result card needs has to travel through here: a
         * four-argument rebuild would lose the Play Store identity and the
         * anti-split facts and the origin notice would never show up. */
        public String launcherActivity;
        public long sizeBytes;
        public boolean playStoreBuild;
        public String originalSigner;
        public String installerPackage;
        public int spoofedLookups;
        public int splitCount;
        public boolean antiSplit;
        public int mergedLibraries;
        public String containerPath;
        public int splitApkCount;
        public boolean identityArmed;
        public boolean manifestPatched;
        public String manifestNote;
        public int playWallGuards;
        public String playWallNote;
        /** Number of ad entry points that were taken out. */
        public int adsRemoved;
        /** What the ad removal did, for the result card. */
        public String adsNote;
    }

    public static void start(Context context, File source, String packageName, String target) {
        start(context, source, packageName, target, null);
    }

    /**
     * Starts a patch job, optionally telling the engine where the split APKs of
     * the target already are. The catalog resolved them, so the engine does not
     * have to trust the silent package manager lookup.
     */
    public static void start(Context context, File source, String packageName, String target,
                             java.util.List<File> splits) {
        if (context == null || source == null || !source.isFile()) {
            throw new IllegalArgumentException("Patch source is missing or unavailable");
        }
        Snapshot current = snapshot(context);
        if (current.running) throw new IllegalStateException("A patch job is already running");
        String jobId = System.currentTimeMillis() + "-" + android.os.Process.myPid();
        Intent intent = new Intent(context, PatchingService.class);
        intent.setAction(ACTION_START);
        intent.putExtra("source", source.getAbsolutePath());
        intent.putExtra("source_name", source.getName());
        intent.putExtra("package", packageName);
        intent.putExtra("target", target == null ? source.getName() : target);
        intent.putExtra("job", jobId);
        if (splits != null && !splits.isEmpty()) {
            ArrayList<String> paths = new ArrayList<>();
            for (File split : splits) {
                if (split != null && split.isFile()) paths.add(split.getAbsolutePath());
            }
            // Written in path form: a File cannot travel through an Intent.
            intent.putStringArrayListExtra("splits", paths);
        }
        if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent);
        else context.startService(intent);
    }

    /**
     * Asks the running job to stop. The engine checks the flag at every
     * measured checkpoint and finishes the job with a clean cancellation.
     */
    public static void cancel(Context context) {
        if (context == null) return;
        PatchEngine.requestCancel();
        context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean("cancelling", true).apply();
    }

    public static Snapshot snapshot(Context context) {
        SharedPreferences p = context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        Snapshot s = new Snapshot();
        s.running = p.getBoolean("running", false);
        s.finished = p.getBoolean("finished", false);
        s.success = p.getBoolean("success", false);
        s.percent = p.getInt("percent", 0);
        s.stageKey = p.getString("stage_key",
                com.yinetsu.studio.patch.PatchProgressReporter.PREPARE);
        s.stage = p.getString("stage", "Preparing patch engine…");
        s.operation = p.getString("operation", s.stage);
        s.measurable = p.getBoolean("measurable", false);
        s.filesDone = p.getInt("files_done", 0);
        s.filesTotal = p.getInt("files_total", 0);
        s.bytesDone = p.getLong("bytes_done", 0L);
        s.bytesTotal = p.getLong("bytes_total", 0L);
        s.sourceName = p.getString("source_name", null);
        s.cancelling = p.getBoolean("cancelling", false);
        s.target = p.getString("target", "Application");
        s.packageName = p.getString("package", null);
        s.outputPath = p.getString("output", null);
        s.error = p.getString("error", null);
        s.detail = p.getString("detail", null);
        s.jobId = p.getString("job", "");
        s.startedAt = p.getLong("started", System.currentTimeMillis());
        s.launcherActivity = p.getString("launcher", "");
        s.sizeBytes = p.getLong("size", 0L);
        s.playStoreBuild = p.getBoolean("play_store", false);
        s.originalSigner = p.getString("signer", "");
        s.installerPackage = p.getString("installer", "");
        s.spoofedLookups = p.getInt("spoofed", 0);
        s.splitCount = p.getInt("splits", 0);
        s.antiSplit = p.getBoolean("anti_split_done", false);
        s.mergedLibraries = p.getInt("merged_libs", 0);
        s.containerPath = p.getString("container", null);
        s.splitApkCount = p.getInt("split_apks", 0);
        s.identityArmed = p.getBoolean("identity_armed", false);
        s.manifestPatched = p.getBoolean("manifest_patched", false);
        s.manifestNote = p.getString("manifest_note", "");
        s.playWallGuards = p.getInt("play_wall_guards", 0);
        s.playWallNote = p.getString("play_wall_note", "");
        s.adsRemoved = p.getInt("ads_removed", 0);
        s.adsNote = p.getString("ads_note", "");
        int ownerPid = p.getInt("pid", -1);
        if (s.running && ownerPid != android.os.Process.myPid()) {
            s.running = false;
            s.finished = true;
            s.success = false;
            s.error = "Patching was interrupted because Android stopped the background process. Start the patch again.";
            /* The detail belongs to the job that died: keeping it would show
             * the old failure text instead of the interruption message. */
            s.detail = null;
            p.edit().putBoolean("running", false).putBoolean("finished", true)
                    .putBoolean("success", false).putString("error", s.error)
                    .putBoolean("cancelling", false)
                    .remove("detail").apply();
        }
        return s;
    }

    @Override public void onCreate() {
        super.onCreate();
        createChannel();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || !ACTION_START.equals(intent.getAction())) {
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        String sourcePath = intent.getStringExtra("source");
        final File source = sourcePath == null ? null : new File(sourcePath);
        final String packageName = intent.getStringExtra("package");
        final String target = intent.getStringExtra("target");
        final String jobId = intent.getStringExtra("job");
        if (source == null || !source.isFile() || jobId == null) {
            stopSelf(startId);
            return START_NOT_STICKY;
        }

        Snapshot existing = snapshot(this);
        if (existing.running) return START_NOT_STICKY;
        // The split APKs of the target, when the caller already resolved them.
        // A missing list is fine: the engine falls back to the package manager.
        ArrayList<File> knownSplits = new ArrayList<>();
        try {
            ArrayList<String> splitPaths = intent.getStringArrayListExtra("splits");
            if (splitPaths != null) {
                for (String path : splitPaths) {
                    if (path == null || path.length() == 0) continue;
                    File split = new File(path);
                    if (split.isFile()) knownSplits.add(split);
                }
            }
        } catch (Throwable ignored) {
        }
        long now = System.currentTimeMillis();
        saveState(true, false, false, 1, "Preparing patch engine…", target,
                packageName, null, null, jobId, now);
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putString("source_name", source.getName())
                .putBoolean("cancelling", false)
                .putString("operation", "Preparing patch engine…")
                .putBoolean("measurable", false)
                .putInt("files_done", 0).putInt("files_total", 0)
                .putLong("bytes_done", 0L).putLong("bytes_total", 0L)
                .putString("stage_key", com.yinetsu.studio.patch.PatchProgressReporter.PREPARE)
                .apply();
        startForeground(NOTIFICATION_ID, buildNotification(true, target,
                "Preparing patch engine…", 1, false, false));
        broadcast(ACTION_PROGRESS);

        new PatchEngine(getApplicationContext()).withSplits(knownSplits).patch(source, packageName, target,
                new PatchEngine.Callback() {
            @Override public void onStage(String stage, int percent) {
                // The measured stream below owns the persisted state now;
                // this legacy line only keeps very old callers alive.
            }

            @Override public void onProgress(com.yinetsu.studio.patch.PatchProgressReporter.Snap snap) {
                if (snap == null) return;
                String label = snap.stageLabel == null ? "Working…" : snap.stageLabel;
                String op = snap.operation == null || snap.operation.trim().isEmpty()
                        ? label : snap.operation.trim();
                saveState(true, false, false, snap.percent, label, target,
                        packageName, null, null, jobId, now);
                SharedPreferences.Editor editor = getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                        .putString("stage_key", snap.stageKey)
                        .putString("operation", op)
                        .putBoolean("measurable", snap.measurable)
                        .putInt("files_done", snap.unitsDone)
                        .putInt("files_total", snap.unitsTotal)
                        .putLong("bytes_done", snap.bytesDone)
                        .putLong("bytes_total", snap.bytesTotal);
                if (snap.cancelRequested) editor.putBoolean("cancelling", true);
                editor.apply();
                String notificationLine = op;
                if (getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean("cancelling", false)) {
                    notificationLine = "Cancelling… " + op;
                }
                updateNotification(true, target, notificationLine, snap.percent,
                        false, snap.measurable);
                broadcast(ACTION_PROGRESS);
            }

            @Override public void onSuccess(PatchEngine.PatchResult result) {
                saveState(false, true, true, 100, "Patch complete", target,
                        result.packageName, result.output.getAbsolutePath(), null, jobId, now);
                /* The result card lives in the Activity and the engine is gone
                 * by the time it reads this, so the whole result is persisted. */
                getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                        .putString("launcher", result.launcherActivity)
                        .putLong("size", result.sizeBytes)
                        .putBoolean("play_store", result.playStoreBuild)
                        .putString("signer", result.originalSigner)
                        .putString("installer", result.installerPackage)
                        .putInt("spoofed", result.spoofedLookups)
                        .putInt("splits", result.splitCount)
                        .putBoolean("anti_split_done", result.antiSplit)
                        .putInt("merged_libs", result.mergedLibraries)
                        .putString("container", result.containerOutput == null
                                ? null : result.containerOutput.getAbsolutePath())
                        .putInt("split_apks", result.splitApkCount)
                        .putBoolean("identity_armed", result.identityArmed)
                        .putBoolean("manifest_patched", result.manifestPatched)
                        .putString("manifest_note", result.manifestNote)
                        .putInt("play_wall_guards", result.playWallGuards)
                        .putString("play_wall_note", result.playWallNote)
                        .putInt("ads_removed", result.adsRemoved)
                        .putString("ads_note", result.adsNote)
                        .apply();
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("cancelling", false).apply();
                updateNotification(false, target,
                        "PATCH COMPLETE • Ready for install confirmation", 100, true, true);
                broadcast(ACTION_FINISHED);
                stopForeground(false);
                stopSelf();
            }

            @Override public void onFailure(String message) {
                String failure = message == null ? "Patch failed" : message;
                // The progress dock gets one compact line, the result card gets
                // the full text with the stage and the real cause.
                String shortLine = failure;
                int newline = failure.indexOf('\n');
                if (newline > 0) shortLine = failure.substring(0, newline);
                saveState(false, true, false, 0, "Patch failed", target,
                        packageName, null, shortLine, jobId, now);
                getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                        .putString("detail", failure).apply();
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("cancelling", false).apply();
                updateNotification(false, target, shortLine, 0, true, true);
                broadcast(ACTION_FINISHED);
                stopForeground(false);
                stopSelf();
            }
        });
        return START_NOT_STICKY;
    }

    private void saveState(boolean running, boolean finished, boolean success, int percent,
                           String stage, String target, String packageName, String output,
                           String error, String jobId, long started) {
        SharedPreferences.Editor editor = getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putBoolean("running", running)
                .putBoolean("finished", finished)
                .putBoolean("success", success)
                .putInt("percent", percent)
                .putString("stage", stage)
                .putString("target", target)
                .putString("package", packageName)
                .putString("output", output)
                .putString("error", error)
                .putString("job", jobId)
                .putLong("started", started)
                .putInt("pid", android.os.Process.myPid());
        /* A new state invalidates the detail of the previous job. onFailure
         * writes it back right after this call, so nothing is lost. */
        editor.remove("detail");
        if (running) {
            /* Every job starts with a clean result card. */
            editor.remove("launcher").remove("signer").remove("installer")
                    .remove("container").remove("manifest_note").remove("play_wall_note")
                    .putLong("size", 0L).putBoolean("play_store", false)
                    .putInt("spoofed", 0).putInt("splits", 0)
                    .putBoolean("anti_split_done", false).putInt("merged_libs", 0)
                    .putInt("split_apks", 0).putBoolean("identity_armed", false)
                    .putBoolean("manifest_patched", false).putInt("play_wall_guards", 0);
        }
        editor.apply();
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager == null) return;
        NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
                "Yinetsu patching", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("Visible progress and completion status for active patch jobs.");
        channel.setShowBadge(false);
        manager.createNotificationChannel(channel);
    }

    private void updateNotification(boolean running, String target, String stage,
                                    int percent, boolean terminal, boolean measurable) {
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager != null) manager.notify(NOTIFICATION_ID,
                buildNotification(running, target, stage, percent, terminal, measurable));
    }

    private Notification buildNotification(boolean running, String target, String stage,
                                            int percent, boolean terminal,
                                            boolean measurable) {
        Intent open = new Intent(this, PatchActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent content = PendingIntent.getActivity(this, 5407, open, flags);
        String title = running ? "PATCHING • " + safe(target) : (terminal && percent == 0
                ? "PATCH FAILED" : "PATCH COMPLETE");
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID) : new Notification.Builder(this);
        builder.setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentTitle(title)
                .setContentText(safe(stage) + (running ? " • " + percent + "%" : ""))
                .setContentIntent(content)
                .setOnlyAlertOnce(true)
                .setOngoing(running)
                .setAutoCancel(!running)
                .setCategory(Notification.CATEGORY_PROGRESS)
                .setVisibility(Notification.VISIBILITY_PRIVATE);
        if (running) {
            // A stage that cannot measure itself sweeps instead of showing a
            // percentage that would be invented.
            builder.setProgress(100, measurable
                    ? Math.max(0, Math.min(100, percent)) : 0, !measurable);
        }
        return builder.build();
    }

    private String safe(String value) {
        return value == null || value.trim().isEmpty() ? "Yinetsu Patcher" : value.trim();
    }

    private void broadcast(String action) {
        Intent event = new Intent(action);
        event.setPackage(getPackageName());
        sendBroadcast(event);
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
