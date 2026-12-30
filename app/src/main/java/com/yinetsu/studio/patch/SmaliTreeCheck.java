package com.yinetsu.studio.patch;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Checks a smali tree before smali assembles it.
 *
 * <p>smali keeps every class in one interning table. A tree that declares the
 * same class twice does not produce a dex at all: the assembler stops with
 * "Class Lcom/yinetsu/inject/PlayStoreOrigin; has already been interned" and
 * the patch dies with the useless "smali failed". The message names the class
 * but not the file, so the reason stayed invisible.</p>
 *
 * <p>This class reads the class descriptor of every smali file in a tree and
 * reports the descriptors that are declared more than once, with the files
 * that carry them. It has no Android dependency, so the host regression tests
 * can use it as well.</p>
 */
public final class SmaliTreeCheck {

    /** A class that is declared by more than one file. */
    public static final class Problem {
        /** The class descriptor, e.g. Lcom/yinetsu/inject/PlayStoreOrigin;. */
        public final String descriptor;
        /** The files that declare it, relative to the root of the tree. */
        public final List<String> files;

        Problem(String descriptor, List<String> files) {
            this.descriptor = descriptor;
            this.files = files;
        }

        /** One line for the failure card. */
        public String describe() {
            return "duplicate class " + descriptor + " • " + files;
        }
    }

    private SmaliTreeCheck() {
    }

    /**
     * Every class that is declared more than once in the tree.
     *
     * @param root the folder that is handed to smali
     */
    public static List<Problem> duplicates(File root) {
        List<Problem> problems = new ArrayList<>();
        if (root == null || !root.isDirectory()) return problems;
        Map<String, List<String>> seen = new HashMap<>();
        scan(root, root, seen);
        for (Map.Entry<String, List<String>> entry : seen.entrySet()) {
            if (entry.getValue().size() > 1) {
                problems.add(new Problem(entry.getKey(), entry.getValue()));
            }
        }
        return problems;
    }

    /** True when the tree can be assembled. */
    public static boolean isClean(File root) {
        return duplicates(root).isEmpty();
    }

    /**
     * One line about the first problem, empty when the tree is clean.
     *
     * <p>Used as the detail of a failed assembly: smali itself only says that
     * something went wrong, this says what.</p>
     */
    public static String describe(File root) {
        List<Problem> problems = duplicates(root);
        if (problems.isEmpty()) return "";
        return problems.get(0).describe();
    }

    /** The class descriptor a smali file declares, null when it has none. */
    public static String descriptorOf(File file) {
        BufferedReader reader = null;
        try {
            reader = new BufferedReader(new InputStreamReader(new FileInputStream(file), "UTF-8"));
            for (int line = 0; line < 40; line++) {
                String text = reader.readLine();
                if (text == null) break;
                String trimmed = text.trim();
                if (!trimmed.startsWith(".class")) continue;
                int end = trimmed.lastIndexOf(';');
                if (end < 0) continue;
                int start = trimmed.lastIndexOf(' ', end);
                if (start < 0) continue;
                String descriptor = trimmed.substring(start + 1, end + 1).trim();
                if (descriptor.startsWith("L") && descriptor.endsWith(";")) return descriptor;
            }
        } catch (Throwable ignored) {
        } finally {
            if (reader != null) {
                try {
                    reader.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    /** Walks the tree and collects the files of every class descriptor. */
    private static void scan(File root, File directory, Map<String, List<String>> seen) {
        File[] children = directory.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (child.isDirectory()) {
                scan(root, child, seen);
                continue;
            }
            if (!child.getName().endsWith(".smali")) continue;
            String descriptor = descriptorOf(child);
            if (descriptor == null) continue;
            List<String> files = seen.get(descriptor);
            if (files == null) {
                files = new ArrayList<>();
                seen.put(descriptor, files);
            }
            files.add(relative(root, child));
        }
    }

    /** The path of a file inside the tree. */
    private static String relative(File root, File file) {
        String rootPath = root.getAbsolutePath();
        String path = file.getAbsolutePath();
        if (path.startsWith(rootPath)) {
            path = path.substring(rootPath.length());
        }
        while (path.startsWith("/")) path = path.substring(1);
        return path.length() == 0 ? file.getName() : path;
    }
}
