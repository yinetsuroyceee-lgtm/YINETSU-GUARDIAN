package com.yinetsu.studio.workspace;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Environment;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * YINETSU WORKSPACE.
 *
 * A real folder on the main storage (not Android/data, not app private storage):
 *
 *   /storage/emulated/0/YINETSU WORKSPACE/
 *      PATCHED/   every APK the patcher produced
 *      LOGS/      patch logs
 *      BACKUPS/   untouched copies of the originals
 *
 * The patched builds live here so they can be shared, installed later or
 * inspected with any file manager.
 */
public final class Workspace {
    public static final String NAME = "YINETSU WORKSPACE";
    public static final String PATCHED = "PATCHED";
    public static final String LOGS = "LOGS";
    public static final String BACKUPS = "BACKUPS";

    private Workspace() {
    }

    /** Root of the workspace on the main storage. */
    public static File root() {
        return new File(Environment.getExternalStorageDirectory(), NAME);
    }

    public static File patchedDir() {
        return new File(root(), PATCHED);
    }

    public static File logsDir() {
        return new File(root(), LOGS);
    }

    public static File backupsDir() {
        return new File(root(), BACKUPS);
    }

    /** Creates every folder and verifies the main storage really accepts writes. */
    public static boolean ensureReady() {
        File[] folders = {root(), patchedDir(), logsDir(), backupsDir()};
        for (File folder : folders) {
            if (!folder.exists() && !folder.mkdirs()) return false;
        }
        File probe = new File(root(), ".write-probe");
        try {
            OutputStream output = new FileOutputStream(probe);
            try {
                output.write(1);
            } finally {
                output.close();
            }
            probe.delete();
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean hasStoragePermission(Context context) {
        if (Build.VERSION.SDK_INT < 23) return true;
        return context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED
                && context.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    /** Strips characters that are illegal or ugly in a file name. */
    public static String sanitize(String value) {
        if (value == null) return "app";
        StringBuilder builder = new StringBuilder();
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            boolean allowed = Character.isLetterOrDigit(character) || character == '-' || character == '_'
                    || character == '.' || character == ' ';
            builder.append(allowed ? character : '_');
        }
        String result = builder.toString().trim();
        while (result.startsWith(".")) result = result.substring(1);
        return result.length() == 0 ? "app" : result;
    }

    /**
     * Never overwrites: appends a counter when the name is already taken.
     *
     * <p>The name is RESERVED with an atomic create, not just checked with
     * {@code exists()}. Two patch jobs that finish together used to resolve
     * the same path and the second one overwrote the first APK.</p>
     */
    public static File uniqueFile(File folder, String base, String extension) {
        String safeBase = (base == null || base.trim().length() == 0) ? "app" : base;
        for (int index = 1; index < 1000; index++) {
            String name = index == 1
                    ? safeBase + extension
                    : safeBase + " (" + index + ")" + extension;
            File candidate = new File(folder, name);
            try {
                // Reservations are written into the same folder, which exists by
                // the time a patch is stored; mkdirs covers a first-run race.
                File parent = candidate.getParentFile();
                if (parent != null && !parent.isDirectory()) parent.mkdirs();
                if (candidate.createNewFile()) return candidate;
            } catch (java.io.IOException ignored) {
            }
        }
        // A thousand colliding names means the folder is broken, not busy.
        return new File(folder, safeBase + " " + System.currentTimeMillis() + extension);
    }

    /** Every patched APK stored in the workspace, newest first. */
    public static List<File> listPatchedApks() {
        List<File> result = new ArrayList<>();
        File[] children = patchedDir().listFiles();
        if (children == null) return result;
        for (File child : children) {
            if (!child.isFile()) continue;
            String name = child.getName().toLowerCase(Locale.US);
            // A split container travels next to the APK and is a deliverable
            // too: the split installer needs the whole set, not just the base.
            if (name.endsWith(".apk") || name.endsWith(".xapk")
                    || name.endsWith(".apks") || name.endsWith(".apkm")) {
                result.add(child);
            }
        }
        Collections.sort(result, (left, right) -> Long.compare(right.lastModified(), left.lastModified()));
        return result;
    }

    /** Appends one line to the workspace patch log. */    public static void log(String line) {
        try {
            if (!logsDir().isDirectory() && !logsDir().mkdirs()) return;
            File file = new File(logsDir(), "patch.log");
            String stamp = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date());
            OutputStream output = new FileOutputStream(file, true);
            try {
                output.write((stamp + "  " + line + "\n").getBytes("UTF-8"));
            } finally {
                output.close();
            }
        } catch (Throwable ignored) {
        }
    }
}
