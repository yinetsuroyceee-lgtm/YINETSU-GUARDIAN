package com.yinetsu.studio.patch;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * One walk over the smali tree for every rewrite.
 *
 * <p>The patcher used to walk the whole disassembled tree three times: once
 * for the identity rewrite, once for the Play Store wall and once for the ads.
 * Every walk read EVERY smali file of the target from the disk and threw the
 * text away again, and a big game has tens of thousands of those files: the
 * rewrite stage spent minutes reading the same tree three times.</p>
 *
 * <p>This class reads every file ONCE and applies every rewrite to the same
 * text:</p>
 *
 * <ul>
 *   <li>the signature lookups of the target are redirected to the spoof;</li>
 *   <li>the Play Store licensing wall is taken out;</li>
 *   <li>the ad entry points are taken out (only when the ads are removed).</li>
 * </ul>
 *
 * <p>The file is written back only when one of the rewrites really changed
 * it, so a target without ads and without a Play Store wall is not written at
 * all.</p>
 */
public final class SmaliPass {

    /** The folder of the injected payload inside a target. */
    private static final String PAYLOAD_PATH = File.separator + "com" + File.separator + "yinetsu";

    /** What the pass found and changed. */
    public static final class Result {
        /** The identity rewrite. */
        public final SignatureCallRewriter.Result identity = new SignatureCallRewriter.Result();
        /** The Play Store wall rewrite. */
        public final PlayWallGuard.Result playWall = new PlayWallGuard.Result();
        /** The ad rewrite. */
        public final AdStripper.Result ads = new AdStripper.Result();
        /** Number of files that were read. */
        public int filesRead;
        /** Number of files that were written back. */
        public int filesWritten;
    }

    private SmaliPass() {
    }

    /**
     * Rewrites every smali file of the given trees.
     *
     * @param smaliDirs the disassembled dex folders of the target
     * @param removeAds true when the ad entry points are taken out
     */
    public static Result apply(List<File> smaliDirs, boolean removeAds) throws IOException {
        return apply(smaliDirs, false, removeAds);
    }

    /**
     * Rewrites every smali file of the given trees.
     *
     * @param smaliDirs the disassembled dex folders of the target
     * @param spoofIdentity true when the signature lookups are redirected
     * @param removeAds true when the ad entry points are taken out
     */
    public static Result apply(List<File> smaliDirs, boolean spoofIdentity, boolean removeAds)
            throws IOException {
        Result result = new Result();
        if (smaliDirs == null) return result;
        List<File> files = new ArrayList<>();
        for (File dir : smaliDirs) {
            if (dir == null) continue;
            collect(dir, files);
        }
        if (files.isEmpty()) return result;
        int threads = 1;
        try {
            threads = Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors() - 1));
        } catch (Throwable ignored) {
        }
        // A big tree is read file by file, which is pure I/O and string work:
        // it splits cleanly over a few workers. Small trees stay sequential,
        // the pool would cost more than it saves.
        if (threads <= 1 || files.size() < 512) {
            for (File file : files) rewriteFile(file, result, spoofIdentity, removeAds);
            return result;
        }
        final List<LocalResult> locals = new ArrayList<>();
        java.util.concurrent.atomic.AtomicReference<IOException> failure =
                new java.util.concurrent.atomic.AtomicReference<IOException>();
        java.util.concurrent.ExecutorService pool =
                java.util.concurrent.Executors.newFixedThreadPool(threads);
        try {
            int chunk = Math.max(64, files.size() / (threads * 4) + 1);
            for (int start = 0; start < files.size(); start += chunk) {
                final List<File> part =
                        new ArrayList<>(files.subList(start, Math.min(files.size(), start + chunk)));
                final LocalResult local = new LocalResult();
                locals.add(local);
                pool.submit(new Runnable() {
                    @Override public void run() {
                        try {
                            for (File file : part) {
                                rewriteFile(file, local.result, spoofIdentity, removeAds);
                            }
                        } catch (IOException e) {
                            failure.compareAndSet(null, e);
                        }
                    }
                });
            }
            pool.shutdown();
            try {
                pool.awaitTermination(30L, java.util.concurrent.TimeUnit.MINUTES);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("rewrite pass interrupted", e);
            }
        } finally {
            pool.shutdownNow();
        }
        if (failure.get() != null) throw failure.get();
        for (LocalResult local : locals) merge(result, local.result);
        return result;
    }

    /** The counters of one worker, merged into the shared result at the end. */
    private static final class LocalResult {
        final Result result = new Result();
    }

    /** Sums the counters of a worker into the shared result. */
    private static void merge(Result into, Result from) {
        into.filesRead += from.filesRead;
        into.filesWritten += from.filesWritten;
        into.identity.callSites += from.identity.callSites;
        into.identity.files += from.identity.files;
        into.identity.kinds.addAll(from.identity.kinds);
        into.playWall.methods += from.playWall.methods;
        into.playWall.files += from.playWall.files;
        into.playWall.notes.addAll(from.playWall.notes);
        into.ads.methods += from.ads.methods;
        into.ads.files += from.ads.files;
        into.ads.notes.addAll(from.ads.notes);
    }

    /** Collects the smali files of one tree, skipping the payload folder. */
    private static void collect(File directory, List<File> out) {
        File[] children = directory.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (child.isDirectory()) {
                // The payload of the target is not rewritten: the classes of
                // the Yinetsu agent are not the code of the app.
                if (child.getAbsolutePath().contains(PAYLOAD_PATH)) continue;
                collect(child, out);
                continue;
            }
            if (!child.getName().endsWith(".smali")) continue;
            out.add(child);
        }
    }

    /** Reads one file, applies every rewrite and writes it back when needed. */
    private static void rewriteFile(File file, Result result, boolean spoofIdentity, boolean removeAds)
            throws IOException {
        String source = readText(file);
        result.filesRead++;

        int identityBefore = result.identity.callSites;
        int wallBefore = result.playWall.methods;
        int adsBefore = result.ads.methods;

        String rewritten = source;
        if (spoofIdentity) {
            rewritten = SignatureCallRewriter.rewriteSource(rewritten, result.identity);
        }
        rewritten = PlayWallGuard.rewriteSource(rewritten, result.playWall);
        if (removeAds) {
            rewritten = AdStripper.rewriteSource(rewritten, result.ads);
        }
        if (rewritten == null || rewritten.equals(source)) return;

        writeText(file, rewritten);
        result.filesWritten++;
        // The old rewriters counted a file when they wrote it back. The single
        // pass writes the file itself, so the count is raised here for the
        // rewrite that really changed it.
        if (result.identity.callSites != identityBefore) result.identity.files++;
        if (result.playWall.methods != wallBefore) result.playWall.files++;
        if (result.ads.methods != adsBefore) result.ads.files++;
    }

    private static String readText(File file) throws IOException {
        InputStream input = new FileInputStream(file);
        try {
            java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream(
                    (int) Math.max(64L, file.length()));
            byte[] chunk = new byte[131072];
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
