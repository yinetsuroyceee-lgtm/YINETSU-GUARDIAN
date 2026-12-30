package com.yinetsu.studio.patch;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.zip.ZipFile;

/** Naming and digest helpers for code loaded from the APK's asset tree. */
public final class NestedDex {

    private NestedDex() {
    }

    /** Secondary code is loaded dynamically and never matches classesN.dex. */
    public static boolean isCandidate(String name) {
        return name != null && name.startsWith("assets/")
                && name.length() > "assets/".length() && name.endsWith(".dex");
    }

    /**
     * Returns the checksum sidecar carried by the package, when one exists.
     * Both sdk_core_sha256.txt and sdk_core.dex.sha256 are accepted.
     */
    public static String digestEntry(ZipFile zip, String dexName) {
        if (zip == null || !isCandidate(dexName)) return null;
        String base = dexName.substring(0, dexName.length() - 4);
        String underscore = base + "_sha256.txt";
        if (zip.getEntry(underscore) != null) return underscore;
        String suffix = dexName + ".sha256";
        if (zip.getEntry(suffix) != null) return suffix;
        String plain = base + ".sha256";
        if (zip.getEntry(plain) != null) return plain;
        return null;
    }

    /** Streams a patched asset through SHA-256 without holding it in memory. */
    public static String sha256(File file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            InputStream input = new FileInputStream(file);
            try {
                byte[] chunk = new byte[16384];
                int read;
                while ((read = input.read(chunk)) > 0) digest.update(chunk, 0, read);
            } finally {
                input.close();
            }
            StringBuilder hex = new StringBuilder(64);
            for (byte value : digest.digest()) {
                hex.append(Character.forDigit((value >>> 4) & 0xf, 16));
                hex.append(Character.forDigit(value & 0xf, 16));
            }
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IOException("SHA-256 unavailable", impossible);
        }
    }
}
