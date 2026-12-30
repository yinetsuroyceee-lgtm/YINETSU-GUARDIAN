package com.yinetsu.studio.patch;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.FileOutputStream;
import java.security.MessageDigest;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Where the target app came from, and which certificate it really had.
 *
 * A Play Store app is signed by the Play App Signing key. The patcher signs
 * the rebuilt package with the Yinetsu key, so the app looks at itself and
 * sees a different certificate. Most apps do not care, but the ones that check
 * their own integrity answer with a wall: "install this from Play Store",
 * "signature mismatch", "this app was tampered with".
 *
 * This class captures the certificate the app really had BEFORE the rebuild
 * and writes it into the payload, so the patched app can be told the truth
 * about its own identity (see PlayStoreSpoof in the payload).
 */
public final class PlayStoreProvenance {

    /** The Play Store installer package. */
    public static final String PLAY_STORE = "com.android.vending";

    /** What the patcher learned about the target. */
    public static final class Origin {
        /** Package name of the target. */
        public final String packageName;
        /** Installer that really installed the app, empty when unknown. */
        public final String installerPackage;
        /** DER of the original signer certificate, null when it could not be read. */
        public final byte[] certificate;
        /** SHA-256 of the original signer certificate, hex. */
        public final String certSha256;
        /** True when the app was installed by the Play Store. */
        public final boolean fromPlayStore;
        /** Where the certificate came from: "installed", "apk" or empty. */
        public final String certSource;
        /** Number of split APKs the install is made of. */
        public final int splitCount;

        public Origin(String packageName, String installerPackage, byte[] certificate, String certSha256,
                      boolean fromPlayStore, String certSource, int splitCount) {
            this.packageName = packageName;
            this.installerPackage = installerPackage;
            this.certificate = certificate;
            this.certSha256 = certSha256;
            this.fromPlayStore = fromPlayStore;
            this.certSource = certSource;
            this.splitCount = splitCount;
        }

        public boolean hasCertificate() {
            return certificate != null && certificate.length > 0;
        }
    }

    private PlayStoreProvenance() {
    }

    /**
     * Reads the provenance of the target.
     *
     * The certificate of the INSTALLED app wins: that is the certificate the
     * app was built against and the one its own checks compare against. When
     * the app is not installed, the certificate is read from the APK itself.
     *
     * @param patchLibrary class loader of the apksig library, may be null
     */
    public static Origin inspect(Context context, File apk, String packageName,
                                  ClassLoader patchLibrary) {
        String installer = "";
        byte[] certificate = null;
        String source = "";
        int splits = 0;

        try {
            PackageManager manager = context.getApplicationContext().getPackageManager();
            // The installer: "com.android.vending" for a Play Store install.
            try {
                String found = manager.getInstallerPackageName(packageName);
                if (found != null) installer = found;
            } catch (Throwable ignored) {
            }
            // The split count: a Play Store install of a big app is a base APK
            // plus a few resource splits.
            try {
                ApplicationInfo info = manager.getApplicationInfo(packageName, 0);
                if (info != null && info.splitSourceDirs != null) {
                    splits = info.splitSourceDirs.length;
                }
            } catch (Throwable ignored) {
            }
            // The certificate of the installed app.
            try {
                PackageInfo installed = manager.getPackageInfo(packageName,
                        PackageManager.GET_SIGNATURES | PackageManager.GET_SIGNING_CERTIFICATES);
                Signature[] signatures = installed.signatures;
                if ((signatures == null || signatures.length == 0) && installed.signingInfo != null) {
                    signatures = installed.signingInfo.getApkContentsSigners();
                }
                if (signatures != null && signatures.length > 0) {
                    certificate = signatures[0].toByteArray();
                    source = "installed";
                }
            } catch (Throwable ignored) {
            }
        } catch (Throwable ignored) {
        }

        if (certificate == null && apk != null) {
            certificate = certificateFromApk(apk, patchLibrary);
            if (certificate != null) source = "apk";
        }

        String sha256 = certificate == null ? "" : sha256(certificate);
        boolean play = PLAY_STORE.equals(installer) || (installer.length() == 0 && looksLikePlay(certificate));
        return new Origin(packageName, installer, certificate, sha256, play, source, splits);
    }

    /**
     * Reads the signer certificate out of an APK.
     *
     * apksig knows every signing scheme (v1, v2, v3, v3.1 and the source
     * stamp), so it is used first. The JAR signature is the fallback.
     */
    public static byte[] certificateFromApk(File apk, ClassLoader patchLibrary) {
        byte[] certificate = certificateViaApkSig(apk, patchLibrary);
        if (certificate != null) return certificate;
        return certificateViaJarSignature(apk);
    }

    /** apksig: works for every scheme and for every modern Play build. */
    private static byte[] certificateViaApkSig(File apk, ClassLoader patchLibrary) {
        if (apk == null || patchLibrary == null) return null;
        try {
            Class<?> verifierClass = patchLibrary.loadClass("com.android.apksig.ApkVerifier");
            Object builder = verifierClass.getConstructor(File.class).newInstance(apk);
            builder = builder.getClass().getMethod("build").invoke(builder);
            Object result = builder.getClass().getMethod("verify").invoke(builder);
            Object certificates = result.getClass().getMethod("getSignerCertificates").invoke(result);
            if (certificates instanceof Collection) {
                for (Object item : (Collection<?>) certificates) {
                    if (item instanceof Certificate) return ((Certificate) item).getEncoded();
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * The JAR signature (META-INF/*.RSA).
     *
     * Android has no PKCS#7 certificate provider, so this path only works on
     * a desktop JVM. It is the fallback for hosts and for old APKs whose v1
     * signature is the only one there is.
     */
    private static byte[] certificateViaJarSignature(File apk) {
        ZipFile zip = null;
        try {
            zip = new ZipFile(apk);
            List<? extends ZipEntry> entries = java.util.Collections.list(zip.entries());
            for (ZipEntry entry : entries) {
                String name = entry.getName().toUpperCase(Locale.US);
                if (!name.startsWith("META-INF/")) continue;
                if (!name.endsWith(".RSA") && !name.endsWith(".DSA") && !name.endsWith(".EC")) continue;
                InputStream input = zip.getInputStream(entry);
                try {
                    CertificateFactory factory = CertificateFactory.getInstance("PKCS7");
                    Collection<? extends Certificate> certificates = factory.generateCertificates(input);
                    for (Certificate certificate : certificates) return certificate.getEncoded();
                } finally {
                    input.close();
                }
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
        return null;
    }

    /** True when the certificate is one of the Play App Signing certificates. */
    public static boolean looksLikePlay(byte[] certificate) {
        if (certificate == null || certificate.length == 0) return false;
        try {
            CertificateFactory factory = CertificateFactory.getInstance("X.509");
            Certificate parsed = factory.generateCertificate(new java.io.ByteArrayInputStream(certificate));
            String subject = "";
            if (parsed instanceof java.security.cert.X509Certificate) {
                javax.security.auth.x500.X500Principal principal =
                        ((java.security.cert.X509Certificate) parsed).getSubjectX500Principal();
                if (principal != null) subject = principal.getName();
            }
            String upper = subject.toUpperCase(Locale.US);
            return upper.contains("O=GOOGLE INC") || upper.contains("O=GOOGLE LLC")
                    || upper.contains("CN=ANDROID") || upper.contains("OU=ANDROID");
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** SHA-256 of a certificate, hex. */
    public static String sha256(byte[] data) {
        if (data == null) return "";
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
            StringBuilder builder = new StringBuilder(digest.length * 2);
            for (byte value : digest) {
                builder.append(Character.forDigit((value >> 4) & 0xF, 16));
                builder.append(Character.forDigit(value & 0xF, 16));
            }
            return builder.toString().toUpperCase(Locale.US);
        } catch (Throwable ignored) {
            return "";
        }
    }

    /**
     * Writes the origin block into the payload of the target.
     *
     * The certificate is different for every app, so it cannot live in the
     * Guardian APK: the patcher writes a real PlayStoreOrigin class into the
     * payload smali that is assembled into the patched package.
     *
     * <p>The class is {@code Lcom/yinetsu/inject/PlayStoreOrigin;}, so the file
     * belongs into the inject folder of the com/yinetsu package. The old code
     * appended the whole package path to a folder that already WAS the package,
     * and the generated class landed in
     * {@code com/yinetsu/com/yinetsu/inject/}. The tree then held the class
     * twice and smali refused the whole payload with "has already been
     * interned" - which is exactly how the patch died with "smali failed".</p>
     *
     * @param payloadClasses the folder that holds the payload classes, the
     *                       com/yinetsu folder of the extracted payload
     * @return true when the origin block was written
     */
    public static boolean writeOriginSmali(File payloadClasses, Origin origin) throws IOException {
        if (payloadClasses == null || origin == null || !origin.hasCertificate()) return false;
        File directory = originDirectory(payloadClasses);
        directory.mkdirs();
        File out = new File(directory, "PlayStoreOrigin.smali");
        // One class, one file. A second copy of the same descriptor breaks the
        // assembly, so every stray copy is dropped before the class is
        // written.
        removeStrays(payloadClasses, out);
        writeText(out, buildOriginSmali(origin));
        return true;
    }

    /**
     * The folder the generated class has to live in.
     *
     * The caller passes the com/yinetsu package folder. The root of the
     * payload is accepted too, so the class always ends up next to the
     * placeholder it replaces.
     */
    static File originDirectory(File payloadClasses) {
        File direct = new File(payloadClasses, "inject");
        if (direct.isDirectory()) return direct;
        File nested = new File(payloadClasses, "com/yinetsu/inject");
        if (nested.isDirectory()) return nested;
        return direct;
    }

    /** Deletes every other copy of the generated class in the tree. */
    private static void removeStrays(File root, File keep) {
        if (root == null || keep == null) return;
        List<File> strays = new ArrayList<>();
        collect(root, "PlayStoreOrigin.smali", strays);
        for (File stray : strays) {
            if (stray.getAbsolutePath().equals(keep.getAbsolutePath())) continue;
            try {
                stray.delete();
            } catch (Throwable ignored) {
            }
        }
    }

    /** Collects the files with a given name inside a tree. */
    private static void collect(File directory, String name, List<File> out) {
        File[] children = directory.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (child.isDirectory()) {
                collect(child, name, out);
            } else if (child.getName().equals(name)) {
                out.add(child);
            }
        }
    }

    /** Builds the smali of the generated PlayStoreOrigin class. */
    public static String buildOriginSmali(Origin origin) {
        StringBuilder builder = new StringBuilder();
        builder.append(".class public final Lcom/yinetsu/inject/PlayStoreOrigin;\n");
        builder.append(".super Ljava/lang/Object;\n\n");
        builder.append(".method public constructor <init>()V\n");
        builder.append("    .registers 1\n");
        builder.append("    invoke-direct {p0}, Ljava/lang/Object;-><init>()V\n");
        builder.append("    return-void\n");
        builder.append(".end method\n\n");
        builder.append(stringMethod("certHex", hex(origin.certificate)));
        builder.append(stringMethod("installer",
                origin.installerPackage == null || origin.installerPackage.length() == 0
                        ? PLAY_STORE : origin.installerPackage));
        builder.append(stringMethod("packageName", origin.packageName));
        builder.append(stringMethod("certSha256", origin.certSha256));
        return builder.toString();
    }

    /** Hex of the DER certificate. */
    public static String hex(byte[] data) {
        if (data == null) return "";
        StringBuilder builder = new StringBuilder(data.length * 2);
        for (byte value : data) {
            builder.append(Character.forDigit((value >> 4) & 0xF, 16));
            builder.append(Character.forDigit(value & 0xF, 16));
        }
        return builder.toString();
    }

    /**
     * One static method that returns a constant string.
     *
     * Long values are cut into pieces: a dex string is read as one piece of
     * data, and a certificate is bigger than a kilobyte.
     */
    private static String stringMethod(String name, String value) {
        String text = value == null ? "" : value;
        StringBuilder builder = new StringBuilder();
        builder.append(".method public static ").append(name).append("()Ljava/lang/String;\n");
        builder.append("    .registers 2\n");
        if (text.length() == 0) {
            builder.append("    const-string v0, \"\"\n");
            builder.append("    return-object v0\n");
            builder.append(".end method\n\n");
            return builder.toString();
        }
        final int chunk = 1024;
        int first = Math.min(chunk, text.length());
        builder.append("    const-string v0, \"").append(escape(text.substring(0, first))).append("\"\n");
        for (int index = first; index < text.length(); index += chunk) {
            int end = Math.min(text.length(), index + chunk);
            builder.append("    const-string v1, \"").append(escape(text.substring(index, end))).append("\"\n");
            // concat is an INSTANCE method: v0 is the receiver and v1 is its
            // argument. invoke-static makes smali declare outsSize=1, then ART
            // rejects certHex with "invalid argument count (2) exceeds
            // outsSize (1)" as soon as a certificate needs a second chunk.
            builder.append("    invoke-virtual {v0, v1}, Ljava/lang/String;->concat(Ljava/lang/String;)Ljava/lang/String;\n");
            builder.append("    move-result-object v0\n");
        }
        builder.append("    return-object v0\n");
        builder.append(".end method\n\n");
        return builder.toString();
    }

    /** Escapes a string for a smali literal. */
    private static String escape(String value) {
        StringBuilder builder = new StringBuilder(value.length() + 8);
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            if (character == '"' || character == '\\') builder.append('\\');
            if (character == '\n') {
                builder.append("\\n");
                continue;
            }
            if (character == '\r') continue;
            builder.append(character);
        }
        return builder.toString();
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
