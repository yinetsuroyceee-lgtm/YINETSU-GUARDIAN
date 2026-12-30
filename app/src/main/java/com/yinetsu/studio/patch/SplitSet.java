package com.yinetsu.studio.patch;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * The Android package formats that are more than one file.
 *
 * <p>A Play Store game is not one APK: it is a base APK plus a few split APKs
 * (the native libraries, the density, the language) and sometimes an OBB. The
 * same shape is shipped as a container: XAPK, APKS (the Split APKs Installer
 * format) and APKM (the APKMirror format). All of them are ZIP files that hold
 * the base and the splits.</p>
 *
 * <p>Two things have to be true before a patched package installs:</p>
 * <ul>
 *   <li>the base APK is the one that is patched, never a split;</li>
 *   <li>the splits that carry the native libraries are merged into the patched
 *       base, because a monolithic APK cannot ask the package manager for the
 *       missing split later (that is the INSTALL_FAILED_MISSING_SPLIT the
 *       Play Store games died with).</li>
 * </ul>
 */
public final class SplitSet {

    /** A plain APK. */
    public static final String KIND_APK = "apk";
    /** The XAPK container. */
    public static final String KIND_XAPK = "xapk";
    /** The APKS container of the Split APKs Installer. */
    public static final String KIND_APKS = "apks";
    /** The APKM container of APKMirror. */
    public static final String KIND_APKM = "apkm";

    /** The file the user picked. */
    public final File source;
    /** The base APK: the one without a split name. */
    public final File baseApk;
    /** The split APKs. */
    public final List<File> splitApks = new ArrayList<>();
    /** The OBB file, when the container carries one. */
    public final File obb;
    /** The kind of the package: apk, xapk, apks or apkm. */
    public final String kind;

    private SplitSet(File source, File baseApk, File obb, String kind) {
        this.source = source;
        this.baseApk = baseApk;
        this.obb = obb;
        this.kind = kind;
    }

    /** True when the package is more than one APK. */
    public boolean isSplit() {
        return !splitApks.isEmpty();
    }

    /** The name of the container without the extension. */
    public String baseName() {
        String name = source.getName();
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    /**
     * Opens a package file and works out what it really is.
     *
     * A plain APK is a ZIP with an AndroidManifest.xml in the root. Everything
     * else is a container that holds the base and the splits.
     */
    public static SplitSet open(File file) throws IOException {
        if (file == null || !file.isFile()) throw new IOException("package file not found");
        ZipFile zip = new ZipFile(file);
        try {
            boolean plain = zip.getEntry("AndroidManifest.xml") != null;
            if (plain) {
                return new SplitSet(file, file, null, KIND_APK);
            }
            String kind = kindOf(file, zip);
            File base = null;
            File obb = null;
            List<File> splits = new ArrayList<>();
            File work = new File(file.getParentFile(), ".yinetsu-split-" + file.getName());
            work.mkdirs();
            List<? extends ZipEntry> entries = Collections.list(zip.entries());
            for (ZipEntry entry : entries) {
                if (entry.isDirectory()) continue;
                String name = entry.getName();
                String lower = name.toLowerCase(Locale.US);
                if (lower.endsWith(".obb")) {
                    obb = extract(zip, entry, work, "obb");
                    continue;
                }
                if (!lower.endsWith(".apk")) continue;
                File out = extract(zip, entry, work, "part-" + splits.size() + ".apk");
                if (isBaseApk(out)) {
                    if (base == null) base = out;
                    else splits.add(out);
                } else {
                    splits.add(out);
                }
            }
            if (base == null) {
                // No manifest could be read: the first APK is the base.
                if (splits.isEmpty()) throw new IOException("container has no APK inside: " + file.getName());
                base = splits.remove(0);
            }
            SplitSet set = new SplitSet(file, base, obb, kind);
            set.splitApks.addAll(splits);
            return set;
        } finally {
            try {
                zip.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /** The kind of the container, by extension and by what is inside. */
    private static String kindOf(File file, ZipFile zip) {
        String name = file.getName().toLowerCase(Locale.US);
        if (name.endsWith(".xapk")) return KIND_XAPK;
        if (name.endsWith(".apks")) return KIND_APKS;
        if (name.endsWith(".apkm")) return KIND_APKM;
        boolean obb = false;
        for (ZipEntry entry : Collections.list(zip.entries())) {
            if (entry.getName().toLowerCase(Locale.US).endsWith(".obb")) {
                obb = true;
                break;
            }
        }
        return obb ? KIND_XAPK : KIND_APKS;
    }

    /** True when the APK is a base APK: its manifest carries no split name. */
    public static boolean isBaseApk(File apk) {
        try {
            AxmlReader manifest = AxmlReader.read(apk);
            String split = manifest.splitName();
            return split == null || split.length() == 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** The split name of an APK, empty when it is a base APK. */
    public static String splitNameOf(File apk) {
        try {
            AxmlReader manifest = AxmlReader.read(apk);
            String split = manifest.splitName();
            return split == null ? "" : split;
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static File extract(ZipFile zip, ZipEntry entry, File work, String name) throws IOException {
        File out = new File(work, name);
        InputStream input = zip.getInputStream(entry);
        try {
            java.io.OutputStream output = new java.io.FileOutputStream(out);
            try {
                byte[] chunk = new byte[65536];
                int read;
                while ((read = input.read(chunk)) > 0) output.write(chunk, 0, read);
            } finally {
                output.close();
            }
        } finally {
            input.close();
        }
        return out;
    }

    /**
     * The native libraries of an APK.
     *
     * A Play Store game keeps its engine in the ABI split, so a patched base
     * without them is an app that starts and dies.
     *
     * @return the entry names (lib/arm64-v8a/libfoo.so) and their bytes
     */
    public static List<String> nativeLibraryNames(File apk) {
        List<String> names = new ArrayList<>();
        ZipFile zip = null;
        try {
            zip = new ZipFile(apk);
            for (ZipEntry entry : Collections.list(zip.entries())) {
                if (entry.isDirectory()) continue;
                String name = entry.getName();
                if (name.startsWith("lib/") && name.endsWith(".so")) names.add(name);
            }
        } catch (Throwable ignored) {
        } finally {
            if (zip != null) {
                try {
                    zip.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return names;
    }

    /** The bytes of an entry of an APK. */
    public static byte[] entryBytes(File apk, String entryName) {
        ZipFile zip = null;
        try {
            zip = new ZipFile(apk);
            ZipEntry entry = zip.getEntry(entryName);
            if (entry == null) return null;
            InputStream input = zip.getInputStream(entry);
            try {
                java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
                byte[] chunk = new byte[65536];
                int read;
                while ((read = input.read(chunk)) > 0) output.write(chunk, 0, read);
                return output.toByteArray();
            } finally {
                input.close();
            }
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (zip != null) {
                try {
                    zip.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** Every entry name of an APK. */
    public static Set<String> entryNames(File apk) {
        Set<String> names = new LinkedHashSet<>();
        ZipFile zip = null;
        try {
            zip = new ZipFile(apk);
            for (ZipEntry entry : Collections.list(zip.entries())) {
                if (!entry.isDirectory()) names.add(entry.getName());
            }
        } catch (Throwable ignored) {
        } finally {
            if (zip != null) {
                try {
                    zip.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return names;
    }

    /**
     * Writes a container with a patched base and the re-signed splits.
     *
     * The splits have to carry the same signature as the base: a set with two
     * different keys is refused by the installer.
     *
     * @param out the container to write
     * @param baseApk the patched base APK
     * @param splits the re-signed split APKs
     * @param obb the OBB file, may be null
     */
    public static File writeContainer(File out, File baseApk, List<File> splits, File obb)
            throws IOException {
        java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(
                new java.io.FileOutputStream(out));
        try {
            put(zip, "base.apk", baseApk);
            for (int index = 0; index < splits.size(); index++) {
                File split = splits.get(index);
                String name = splitName(split);
                if (name == null || name.length() == 0) name = "split_" + index + ".apk";
                put(zip, name, split);
            }
            if (obb != null && obb.isFile()) put(zip, obb.getName(), obb);
        } finally {
            zip.close();
        }
        return out;
    }

    /** The file name a split gets inside a container. */
    public static String splitName(File split) {
        String name = splitNameOf(split);
        if (name == null || name.length() == 0) return "";
        return "split_" + name.replace('/', '_') + ".apk";
    }

    private static void put(java.util.zip.ZipOutputStream zip, String name, File file)
            throws IOException {
        java.util.zip.ZipEntry entry = new java.util.zip.ZipEntry(name);
        entry.setTime(file.lastModified());
        zip.putNextEntry(entry);
        InputStream input = new java.io.FileInputStream(file);
        try {
            byte[] chunk = new byte[65536];
            int read;
            while ((read = input.read(chunk)) > 0) zip.write(chunk, 0, read);
        } finally {
            input.close();
            zip.closeEntry();
        }
    }

    /** Removes the extracted parts again. */
    public void cleanup() {
        File work = new File(source.getParentFile(), ".yinetsu-split-" + source.getName());
        deleteTree(work);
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
