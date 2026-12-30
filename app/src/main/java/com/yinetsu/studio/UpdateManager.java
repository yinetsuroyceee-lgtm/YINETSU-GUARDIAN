package com.yinetsu.studio;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.Locale;

/** Public GitHub Releases updater. All network and file work runs off the UI thread. */
public final class UpdateManager {
    public static final String OWNER = "yinetsuroyceee-lgtm";
    public static final String REPOSITORY = "YINETSU-GUARDIAN";
    private static final String RELEASES_API = "https://api.github.com/repos/" + OWNER + "/" + REPOSITORY + "/releases?per_page=10";
    private static final String USER_AGENT = "YinetsuGuardian-Updater/1.0";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private volatile boolean cancelled;
    private volatile Thread worker;

    public interface CheckCallback {
        void onUpdate(UpdateInfo info);
        void onCurrent(String message);
        void onError(String message);
    }
    public interface DownloadCallback {
        void onProgress(long downloaded, long total);
        void onComplete(File apk);
        void onError(String message);
    }

    public static final class UpdateInfo {
        public String versionName = "";
        public long versionCode;
        public String releaseDate = "";
        public String changelog = "";
        public String apkName = "";
        public String apkUrl = "";
        public String sha256 = "";
        public long apkSize;
        public int minSdk = 23;
        public boolean required;
        /** True when the version matches the installed one but the build (SHA-256) changed. */
        public boolean rebuild;
    }

    public void cancel() {
        cancelled = true;
        Thread t = worker;
        if (t != null) t.interrupt();
    }

    public void check(final Context context, final CheckCallback callback) {
        cancelled = false;
        worker = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    final UpdateInfo info = findLatest(context);
                    if (info == null) {
                        postCurrent(callback, "No published APK release is available yet.");
                        return;
                    }
                    PackageInfo installed = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
                    long currentCode = versionCode(installed);
                    boolean newer = info.versionCode > 0 ? info.versionCode > currentCode
                            : !info.versionName.equals(installed.versionName);
                    boolean rebuild = false;
                    if (!newer && info.versionCode > 0 && info.versionCode == currentCode && info.sha256.length() == 64) {
                        // Same version but the published build changed: flag it when the
                        // installed APK's own SHA-256 no longer matches update.json.
                        String installedSha = installedApkSha256(context);
                        if (installedSha.length() > 0 && !installedSha.equalsIgnoreCase(info.sha256)) {
                            newer = true;
                            rebuild = true;
                        }
                    }
                    info.rebuild = rebuild;
                    if (!newer) postCurrent(callback, "You're using the latest available version.");
                    else if (Build.VERSION.SDK_INT < info.minSdk) postCurrent(callback, "This update requires Android API " + info.minSdk + " or newer.");
                    else MAIN.post(new Runnable() { @Override public void run() { if (callback != null) callback.onUpdate(info); } });
                } catch (final Exception e) {
                    postError(callback, message(e));
                }
            }
        }, "yinetsu-update-check");
        worker.setDaemon(true);
        worker.start();
    }

    private UpdateInfo findLatest(Context context) throws Exception {
        JSONArray releases = new JSONArray(readUrl(RELEASES_API, 1024 * 1024));
        JSONObject release = null;
        for (int i = 0; i < releases.length(); i++) {
            JSONObject candidate = releases.optJSONObject(i);
            if (candidate != null && !candidate.optBoolean("draft", false)) {
                release = candidate;
                break;
            }
        }
        if (release == null) return null;
        JSONArray assets = release.optJSONArray("assets");
        if (assets == null || assets.length() == 0) return null;
        JSONObject apkAsset = null;
        JSONObject metadataAsset = null;
        for (int i = 0; i < assets.length(); i++) {
            JSONObject asset = assets.optJSONObject(i);
            if (asset == null) continue;
            String name = asset.optString("name", "");
            if (name.toLowerCase(Locale.US).endsWith(".apk")) apkAsset = asset;
            if ("update.json".equalsIgnoreCase(name)) metadataAsset = asset;
        }
        if (apkAsset == null) return null;

        UpdateInfo info = new UpdateInfo();
        info.apkName = apkAsset.optString("name", "Yinetsu-Guardian.apk");
        info.apkUrl = apkAsset.optString("browser_download_url", "");
        info.apkSize = apkAsset.optLong("size", 0L);
        info.releaseDate = release.optString("published_at", "");
        info.changelog = release.optString("body", "");
        info.versionName = release.optString("tag_name", "").replaceFirst("^[vV]", "");
        String digest = apkAsset.optString("digest", "");
        if (digest.startsWith("sha256:")) digest = digest.substring(7);
        info.sha256 = digest;

        if (metadataAsset != null) {
            String metadataUrl = metadataAsset.optString("browser_download_url", "");
            if (metadataUrl.length() > 0) {
                JSONObject metadata = new JSONObject(readUrl(metadataUrl, 64 * 1024));
                info.versionName = metadata.optString("versionName", info.versionName);
                info.versionCode = metadata.optLong("versionCode", 0L);
                info.releaseDate = metadata.optString("releaseDate", info.releaseDate);
                info.changelog = metadata.optString("changelog", info.changelog);
                info.apkName = metadata.optString("apkFile", info.apkName);
                String expected = metadata.optString("sha256", info.sha256);
                if (expected.startsWith("sha256:")) expected = expected.substring(7);
                info.sha256 = expected;
                info.minSdk = metadata.optInt("minSdk", 23);
                info.required = metadata.optBoolean("required", false);
                // Match the declared APK name to a real asset in this release.
                boolean matched = false;
                for (int i = 0; i < assets.length(); i++) {
                    JSONObject asset = assets.optJSONObject(i);
                    if (asset != null && info.apkName.equals(asset.optString("name", ""))) {
                        info.apkUrl = asset.optString("browser_download_url", "");
                        info.apkSize = asset.optLong("size", info.apkSize);
                        String assetDigest = asset.optString("digest", "");
                        if (info.sha256.length() == 0 && assetDigest.startsWith("sha256:")) info.sha256 = assetDigest.substring(7);
                        matched = true;
                        break;
                    }
                }
                if (!matched) throw new IllegalStateException("update.json points to an APK that is not attached to this release");
            }
        }
        if (info.apkUrl.length() == 0) throw new IllegalStateException("The release has no downloadable APK asset");
        return info;
    }

    public void downloadAndVerify(final Context context, final UpdateInfo info, final DownloadCallback callback) {
        cancelled = false;
        worker = new Thread(new Runnable() {
            @Override public void run() {
                File destination = null;
                try {
                    if (info.sha256 == null || info.sha256.length() != 64) {
                        throw new IllegalStateException("Release is missing a valid SHA-256 checksum. Upload update.json with the APK checksum.");
                    }
                    destination = new File(context.getCacheDir(), "Yinetsu-Guardian-update.apk");
                    if (destination.exists()) destination.delete();
                    HttpURLConnection connection = open(new URL(info.apkUrl));
                    long total = connection.getContentLength();
                    if (total <= 0) total = info.apkSize;
                    MessageDigest digest = MessageDigest.getInstance("SHA-256");
                    InputStream in = new BufferedInputStream(connection.getInputStream());
                    FileOutputStream out = new FileOutputStream(destination);
                    try {
                        byte[] buffer = new byte[64 * 1024];
                        long done = 0;
                        int count;
                        while ((count = in.read(buffer)) != -1) {
                            if (cancelled || Thread.currentThread().isInterrupted()) throw new InterruptedException("Download cancelled");
                            out.write(buffer, 0, count);
                            digest.update(buffer, 0, count);
                            done += count;
                            final long progress = done;
                            final long expected = total;
                            MAIN.post(new Runnable() { @Override public void run() { if (callback != null) callback.onProgress(progress, expected); } });
                        }
                        out.flush();
                    } finally {
                        try { in.close(); } catch (Throwable ignored) { }
                        try { out.close(); } catch (Throwable ignored) { }
                        connection.disconnect();
                    }
                    String actualHash = hex(digest.digest());
                    if (!actualHash.equalsIgnoreCase(info.sha256)) throw new IllegalStateException("SHA-256 verification failed. The downloaded APK was rejected.");
                    PackageInfo archive = archiveInfo(context, destination);
                    if (archive == null || !context.getPackageName().equals(archive.packageName)) throw new IllegalStateException("The downloaded file is not a Yinetsu Guardian APK.");
                    long archiveCode = versionCode(archive);
                    if (info.versionCode > 0 && archiveCode != info.versionCode) throw new IllegalStateException("APK version code does not match update.json.");
                    PackageInfo installed = installedInfo(context);
                    if (!sameSigners(installed, archive)) throw new IllegalStateException("Signing certificate mismatch. Update blocked to protect the installed app.");
                    // Same versionCode is allowed: a rebuilt release (changed SHA-256,
                    // identical version) is a valid in-place reinstall. Only block downgrades.
                    if (archiveCode < versionCode(installed)) throw new IllegalStateException("The downloaded APK is older than the installed version.");
                    final File verified = destination;
                    MAIN.post(new Runnable() { @Override public void run() { if (callback != null) callback.onComplete(verified); } });
                } catch (final Exception e) {
                    if (destination != null) try { destination.delete(); } catch (Throwable ignored) { }
                    final String error = message(e);
                    MAIN.post(new Runnable() { @Override public void run() { if (callback != null) callback.onError(error); } });
                }
            }
        }, "yinetsu-update-download");
        worker.setDaemon(true);
        worker.start();
    }

    private static HttpURLConnection open(URL url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) url.openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", USER_AGENT);
        c.setRequestProperty("Accept", "application/vnd.github+json");
        return c;
    }

    private static String readUrl(String address, int maxBytes) throws Exception {
        HttpURLConnection c = open(new URL(address));
        try {
            int status = c.getResponseCode();
            if (status < 200 || status >= 300) throw new IllegalStateException("GitHub returned HTTP " + status);
            InputStream in = new BufferedInputStream(c.getInputStream());
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try {
                byte[] b = new byte[8192]; int n; int total = 0;
                while ((n = in.read(b)) != -1) {
                    total += n;
                    if (total > maxBytes) throw new IllegalStateException("GitHub response is unexpectedly large");
                    out.write(b, 0, n);
                }
            } finally { try { in.close(); } catch (Throwable ignored) { } }
            return new String(out.toByteArray(), "UTF-8");
        } finally { c.disconnect(); }
    }

    private static PackageInfo installedInfo(Context c) throws Exception {
        if (Build.VERSION.SDK_INT >= 28) return c.getPackageManager().getPackageInfo(c.getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES);
        return c.getPackageManager().getPackageInfo(c.getPackageName(), PackageManager.GET_SIGNATURES);
    }
    private static PackageInfo archiveInfo(Context c, File apk) {
        int flags = Build.VERSION.SDK_INT >= 28 ? PackageManager.GET_SIGNING_CERTIFICATES : PackageManager.GET_SIGNATURES;
        return c.getPackageManager().getPackageArchiveInfo(apk.getAbsolutePath(), flags);
    }
    private static Signature[] signatures(PackageInfo p) {
        if (p == null) return new Signature[0];
        if (Build.VERSION.SDK_INT >= 28 && p.signingInfo != null) {
            return p.signingInfo.hasMultipleSigners() ? p.signingInfo.getApkContentsSigners() : p.signingInfo.getSigningCertificateHistory();
        }
        return p.signatures == null ? new Signature[0] : p.signatures;
    }
    private static boolean sameSigners(PackageInfo a, PackageInfo b) throws Exception {
        Signature[] left = signatures(a), right = signatures(b);
        if (left.length == 0 || right.length == 0 || left.length != right.length) return false;
        java.util.ArrayList<String> x = new java.util.ArrayList<String>();
        java.util.ArrayList<String> y = new java.util.ArrayList<String>();
        for (Signature s : left) x.add(hex(MessageDigest.getInstance("SHA-256").digest(s.toByteArray())));
        for (Signature s : right) y.add(hex(MessageDigest.getInstance("SHA-256").digest(s.toByteArray())));
        java.util.Collections.sort(x); java.util.Collections.sort(y);
        return x.equals(y);
    }
    /** SHA-256 of the installed APK file, or "" when it cannot be read. */
    private static String installedApkSha256(Context context) {
        try {
            String path = context.getPackageManager().getApplicationInfo(context.getPackageName(), 0).sourceDir;
            if (path == null || path.length() == 0) return "";
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            InputStream in = new BufferedInputStream(new java.io.FileInputStream(path));
            try { byte[] b = new byte[65536]; int n; while ((n = in.read(b)) != -1) digest.update(b, 0, n); }
            finally { try { in.close(); } catch (Throwable ignored) { } }
            return hex(digest.digest());
        } catch (Throwable e) { return ""; }
    }
    private static long versionCode(PackageInfo p) { return Build.VERSION.SDK_INT >= 28 ? p.getLongVersionCode() : p.versionCode; }
    private static String hex(byte[] bytes) { StringBuilder s = new StringBuilder(); for (byte b : bytes) s.append(String.format(Locale.US, "%02x", b & 0xff)); return s.toString(); }
    private static String message(Exception e) { String m = e.getMessage(); return m == null || m.length() == 0 ? e.getClass().getSimpleName() : m; }
    private static void postCurrent(final CheckCallback cb, final String m) { MAIN.post(new Runnable() { @Override public void run() { if (cb != null) cb.onCurrent(m); } }); }
    private static void postError(final CheckCallback cb, final String m) { MAIN.post(new Runnable() { @Override public void run() { if (cb != null) cb.onError(m); } }); }
}
