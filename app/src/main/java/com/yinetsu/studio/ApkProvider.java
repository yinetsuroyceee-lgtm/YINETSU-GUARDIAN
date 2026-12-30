package com.yinetsu.studio;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.InputStream;

/**
 * Serves the freshly patched APK to the system package installer.
 *
 * The installer needs a content URI. The patched file itself lives in the
 * YINETSU WORKSPACE on the external storage, and that storage is mounted
 * through FUSE: the package installer (system_server) is not allowed to read
 * a FUSE file that belongs to an app, the read dies with an AVC denial and
 * the install fails with no visible screen.
 *
 * So the APK is copied into the private cache of the app and THIS copy is
 * served. Internal storage is not FUSE, the installer can read it through the
 * granted file descriptor, and the install finally opens.
 */
public final class ApkProvider extends ContentProvider {
    public static final String AUTHORITY = "zenx.yinetsu.guardian.apk";

    /** The file that is served right now (a copy inside the app cache). */
    private static File pending;

    public static Uri uri() {
        return new Uri.Builder().scheme("content").authority(AUTHORITY).path("patched.apk").build();
    }

    /**
     * Stores the APK that has to be served.
     *
     * Kept for the callers that already have a file inside the app storage.
     */
    public static void setPending(File file) {
        pending = file;
    }

    /**
     * Copies the APK into the private cache of the app and serves that copy.
     *
     * The workspace copy stays on the external storage for the silent install
     * (the Shizuku shell stages it itself), but the system installer always
     * gets the internal copy, because it cannot read the FUSE one.
     *
     * The workspace file is NEVER served: a failed copy stops the install
     * instead of handing a FUSE file to system_server again.
     *
     * @return the file that is really served, null when the copy failed.
     */
    public static File setPending(Context context, File apk) {
        return setPending(context, apk, "pending.apk");
    }

    /**
     * Same as {@link #setPending(Context, File)} but with a chosen file name.
     *
     * <p>The share sheet shows the name of the served copy, so a split
     * container has to keep its own extension: a receiver that gets
     * "pending.apk" cannot tell an XAPK from a plain APK.</p>
     */
    public static File setPending(Context context, File apk, String name) {
        pending = null;
        if (context == null || apk == null || !apk.isFile()) return null;
        try {
            File dir = new File(context.getCacheDir(), "install");
            if (!dir.exists() && !dir.mkdirs()) return null;
            String clean = name == null || name.trim().length() == 0
                    ? "pending.apk" : name.trim();
            File copy = new File(dir, clean);
            copyFile(apk, copy);
            long expected = apk.length();
            long actual = copy.length();
            if (expected <= 0 || actual != expected) {
                // A truncated copy would break the install in a much worse way.
                try { copy.delete(); } catch (Throwable ignored) { }
                return null;
            }
            pending = copy;
            return copy;
        } catch (Throwable ignored) {
            // A copy that fails is never served: the caller reports the error.
            return null;
        }
    }

    /** The file that is served right now, for the status lines. */
    public static File pendingFile() {
        return pending;
    }

    /** Copies a file with a small buffer, the APK can be more than 100 MB. */
    private static void copyFile(File from, File to) throws Exception {
        FileOutputStream out = new FileOutputStream(to);
        InputStream in = new FileInputStream(from);
        try {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
            out.flush();
        } finally {
            try { in.close(); } catch (Throwable ignored) { }
            try { out.close(); } catch (Throwable ignored) { }
        }
    }

    @Override public boolean onCreate() {
        return true;
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        File file = pending;
        if (file == null || !file.isFile()) throw new FileNotFoundException("no patched APK ready");
        if (mode != null && !mode.startsWith("r")) {
            throw new FileNotFoundException("this provider is read only");
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection,
                                  String[] selectionArgs, String sortOrder) {
        File file = pending;
        if (file == null || !file.isFile()) return null;
        /* The share sheet and every receiver read the display name from these
         * columns. With no cursor the served file shows up as "patched.apk"
         * whatever it really is. */
        String[] columns = projection == null
                ? new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}
                : projection;
        MatrixCursor cursor = new MatrixCursor(columns, 1);
        Object[] row = new Object[columns.length];
        for (int i = 0; i < columns.length; i++) {
            if (OpenableColumns.DISPLAY_NAME.equals(columns[i])) row[i] = file.getName();
            else if (OpenableColumns.SIZE.equals(columns[i])) row[i] = file.length();
            else row[i] = null;
        }
        cursor.addRow(row);
        return cursor;
    }

    @Override public String getType(Uri uri) {
        File file = pending;
        String name = file == null ? "" : file.getName().toLowerCase(java.util.Locale.US);
        if (name.endsWith(".xapk") || name.endsWith(".apks") || name.endsWith(".apkm")
                || name.endsWith(".zip")) {
            // A split container is an archive: an APK receiver would try to
            // parse it as a package and refuse it.
            return "application/octet-stream";
        }
        return "application/vnd.android.package-archive";
    }

    @Override public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override public int update(Uri uri, ContentValues values, String selection,
                                String[] selectionArgs) {
        return 0;
    }
}
