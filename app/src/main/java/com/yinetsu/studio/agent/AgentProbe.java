package com.yinetsu.studio.agent;

import java.io.File;
import java.io.InputStream;
import java.util.Enumeration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Fast detection of a Yinetsu patched package.
 *
 * Every patched build carries a tiny marker entry, so recognising it costs
 * milliseconds: the Guardian app only reads the ZIP directory and never decompresses
 * a dex. The old detector streamed the dex of every installed app byte by
 * byte, which took minutes on a phone and blocked the whole target list.
 *
 * Builds patched before the marker existed are still recognised through the
 * native engine they carry, but they need one deep dex check. That check runs
 * at most once per file and the answer is remembered.
 */
public final class AgentProbe {
    /** The native engine that every patched build carries. */
    public static final String AGENT_LIB = "libyinetsu_native.so";
    /** The marker entry written into every patched build. */
    public static final String MARKER_ENTRY = "assets/yinetsu.agent";
    /** Class marker of the injected payload. */
    private static final String MARKER = "Lcom/yinetsu/inject/ModBootstrap;";

    /** Not a patched build. */
    public static final int NONE = 0;
    /** Patched before the marker existed, the dex still has to be checked. */
    public static final int LEGACY = 1;
    /** Patched with the agent marker, recognised instantly. */
    public static final int AGENT = 2;

    /** Remembers the deep check of legacy builds. */
    private static final ConcurrentHashMap<String, Boolean> DEEP_CACHE = new ConcurrentHashMap<>();

    private AgentProbe() {
    }

    /**
     * Classifies an APK without decompressing anything.
     *
     * @return NONE, LEGACY or AGENT
     */
    public static int classify(File apk) {
        if (apk == null || !apk.isFile()) return NONE;
        ZipFile zip = null;
        try {
            zip = new ZipFile(apk);
            boolean legacy = false;
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                String name = entries.nextElement().getName();
                if (MARKER_ENTRY.equals(name)) return AGENT;
                if (name.startsWith("lib/") && name.endsWith("/" + AGENT_LIB)) legacy = true;
            }
            return legacy ? LEGACY : NONE;
        } catch (Throwable ignored) {
            return NONE;
        } finally {
            try {
                if (zip != null) zip.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /** True when the APK was patched by Yinetsu. */
    public static boolean carriesAgent(File apk) {
        int kind = classify(apk);
        if (kind == AGENT) return true;
        if (kind != LEGACY) return false;
        if (apk == null) return false;
        String key = apk.getAbsolutePath() + ":" + apk.lastModified();
        Boolean cached = DEEP_CACHE.get(key);
        if (cached != null) return cached;
        boolean found = carriesAgentMarker(apk);
        DEEP_CACHE.put(key, found);
        return found;
    }

    /** True when the installed APK of a package was patched by Yinetsu. */
    public static boolean carriesAgent(String sourceDir) {
        return sourceDir != null && carriesAgent(new File(sourceDir));
    }

    /**
     * Deep check for a single APK: looks for the payload class inside the dex.
     * Only used for legacy builds, never for a full device scan.
     */
    public static boolean carriesAgentMarker(File apk) {
        if (apk == null || !apk.isFile()) return false;
        ZipFile zip = null;
        try {
            zip = new ZipFile(apk);
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (!entry.getName().matches("classes(\\d*)?\\.dex")) continue;
                InputStream input = zip.getInputStream(entry);
                try {
                    if (containsFast(input)) return true;
                } finally {
                    input.close();
                }
            }
        } catch (Throwable ignored) {
        } finally {
            try {
                if (zip != null) zip.close();
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    /** Streams a dex and looks for the payload marker with a fast string scan. */
    private static boolean containsFast(InputStream input) throws java.io.IOException {
        byte[] buffer = new byte[1 << 20];
        String carry = "";
        int read;
        while ((read = input.read(buffer)) > 0) {
            String chunk = carry + new String(buffer, 0, read,
                    java.nio.charset.StandardCharsets.ISO_8859_1);
            if (chunk.contains(MARKER)) return true;
            int keep = Math.min(chunk.length(), MARKER.length() - 1);
            carry = chunk.substring(chunk.length() - keep);
        }
        return false;
    }
}
