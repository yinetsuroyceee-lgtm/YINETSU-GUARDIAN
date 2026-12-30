package com.yinetsu.studio.patch;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Builds dex files out of a smali directory and splits it when it does not fit.
 *
 * <p>A dex id table is addressed with a 16 bit index, so a table can hold at
 * most 65536 entries. Big targets (protected games, apps with one giant
 * classes.dex) are already over that limit, and dexlib2 then aborts the write
 * with "Unsigned short value out of range". The only way out is to give the
 * classes more room: the classes are moved into two halves, each half is
 * assembled on its own and the halves become classes.dex and classes2.dex.
 * The platform loads every dex of an APK, so the app keeps working.</p>
 *
 * <p>The split is not guessed: the assembler is asked for the whole directory
 * first and the split only happens when the real write failed with an id
 * overflow. A normal target pays nothing for it. This class has no Android
 * dependency, the host regression tests drive it with a fake assembler.</p>
 */
public final class DexSplitter {

    /** Assembles one smali directory into one dex file. */
    public interface Assembler {
        void assemble(File smaliDir, File outDex, int jobs) throws Exception;
    }

    /** Told when a dex had to be split over several files. */
    public interface Listener {
        void onSplit(File smaliDir, int parts);
    }

    /**
     * Gets the chance to fix a rebuild that did not fit before it is split.
     *
     * <p>Returns the dex files to use, or null when the dex really has to be
     * split over several files.</p>
     */
    public interface OverflowHandler {
        List<File> onOverflow(File smaliDir, Throwable failure, File outDex) throws Exception;
    }

    private DexSplitter() {
    }

    /**
     * Assembles a smali directory into one or more dex files.
     *
     * @return the dex files in the order they have to be written into the APK
     */
    public static List<File> assemble(Assembler assembler, File smaliDir, File outDir,
                                      String label, int jobs) throws Exception {
        return assemble(assembler, smaliDir, outDir, label, jobs, null, null);
    }

    /**
     * Assembles a smali directory into one or more dex files.
     *
     * @return the dex files in the order they have to be written into the APK
     */
    public static List<File> assemble(Assembler assembler, File smaliDir, File outDir,
                                      String label, int jobs, Listener listener) throws Exception {
        return assemble(assembler, smaliDir, outDir, label, jobs, listener, null);
    }

    /**
     * Assembles a smali directory into one or more dex files.
     *
     * @return the dex files in the order they have to be written into the APK
     */
    public static List<File> assemble(Assembler assembler, File smaliDir, File outDir,
                                      String label, int jobs, Listener listener,
                                      OverflowHandler handler) throws Exception {
        File dex = new File(outDir, label + ".dex");
        try {
            assembler.assemble(smaliDir, dex, jobs);
            List<File> single = new ArrayList<>();
            single.add(dex);
            return single;
        } catch (Throwable failure) {
            if (!PatchFailure.isDexPoolOverflow(failure)) throw asException(failure);
            if (handler != null) {
                List<File> replacement = handler.onOverflow(smaliDir, failure, dex);
                if (replacement != null) return replacement;
            }
            List<File> classes = listClasses(smaliDir);
            if (classes.size() < 2) throw asException(failure);
            int middle = classes.size() / 2;
            File left = new File(smaliDir.getParentFile(), smaliDir.getName() + "-a");
            File right = new File(smaliDir.getParentFile(), smaliDir.getName() + "-b");
            move(classes.subList(0, middle), left);
            move(classes.subList(middle, classes.size()), right);
            // Sub directories carry classes too: the injected payload lives in
            // com/yinetsu and must not be dropped by the split.
            moveSubDirectories(smaliDir, left);
            if (listener != null) listener.onSplit(smaliDir, 2);
            List<File> parts = new ArrayList<>();
            parts.addAll(assemble(assembler, left, outDir, label + "-a", jobs, listener, handler));
            parts.addAll(assemble(assembler, right, outDir, label + "-b", jobs, listener, handler));
            return parts;
        }
    }

    /** The smali files of a directory, sorted by name. */
    public static List<File> listClasses(File dir) {
        List<File> classes = new ArrayList<>();
        File[] children = dir == null ? null : dir.listFiles();
        if (children == null) return classes;
        for (File child : children) {
            if (child.isFile() && child.getName().endsWith(".smali")) classes.add(child);
        }
        java.util.Collections.sort(classes);
        return classes;
    }

    /** True when the directory still holds at least one class. */
    public static boolean hasClasses(File dir) {
        if (dir == null || !dir.isDirectory()) return false;
        if (!listClasses(dir).isEmpty()) return true;
        File[] children = dir.listFiles();
        if (children == null) return false;
        for (File child : children) {
            if (child.isDirectory() && hasClasses(child)) return true;
        }
        return false;
    }

    /** Moves the given class files into a directory, without copying them. */
    private static void move(List<File> files, File target) {
        if (!target.isDirectory()) target.mkdirs();
        for (File file : files) {
            File out = new File(target, file.getName());
            if (!file.renameTo(out)) {
                // Rename can fail when the two paths live on different volumes.
                // Copying is slower but keeps the split working.
                copy(file, out);
                file.delete();
            }
        }
    }

    /** Moves every sub directory of a smali directory into another one. */
    private static void moveSubDirectories(File dir, File target) {
        File[] children = dir == null ? null : dir.listFiles();
        if (children == null) return;
        if (!target.isDirectory()) target.mkdirs();
        for (File child : children) {
            if (!child.isDirectory()) continue;
            File out = new File(target, child.getName());
            if (!child.renameTo(out)) {
                copyTree(child, out);
                deleteTree(child);
            }
        }
    }

    private static void copyTree(File source, File target) {
        if (!target.isDirectory()) target.mkdirs();
        File[] children = source.listFiles();
        if (children == null) return;
        for (File child : children) {
            File out = new File(target, child.getName());
            if (child.isDirectory()) {
                copyTree(child, out);
            } else {
                copy(child, out);
            }
        }
    }

    private static void deleteTree(File file) {
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) deleteTree(child);
        }
        file.delete();
    }

    private static void copy(File source, File target) {
        try {
            java.io.InputStream input = new java.io.FileInputStream(source);
            try {
                java.io.OutputStream output = new java.io.FileOutputStream(target);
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
        } catch (Exception ignored) {
        }
    }

    /** The APK entry name of the n-th dex: classes.dex, classes2.dex, ... */
    public static String dexName(int index) {
        return index <= 0 ? "classes.dex" : "classes" + (index + 1) + ".dex";
    }

    /** The list of entry names for a given number of dex files. */
    public static List<String> dexNames(int count) {
        List<String> names = new ArrayList<>();
        for (int index = 0; index < count; index++) names.add(dexName(index));
        return names;
    }

    private static Exception asException(Throwable failure) {
        if (failure instanceof Exception) return (Exception) failure;
        if (failure instanceof Error) throw (Error) failure;
        return new RuntimeException(failure);
    }

    /** The class names of a smali directory, for the log. */
    public static List<String> classNames(File dir) {
        List<String> names = new ArrayList<>();
        for (File file : listClasses(dir)) names.add(file.getName());
        return names;
    }

    /** Sorted copy of a list, used by the tests. */
    public static List<String> sorted(List<String> values) {
        List<String> copy = new ArrayList<>(Arrays.asList(values.toArray(new String[0])));
        java.util.Collections.sort(copy);
        return copy;
    }
}
