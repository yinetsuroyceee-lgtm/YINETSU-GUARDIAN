package com.yinetsu.studio.patch;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;

/**
 * Writes the ad switch of the target into the payload.
 *
 * <p>The payload is shared by every patched app, so the REMOVE ADS option
 * cannot live in the payload itself. The patcher writes this class into the
 * payload of the target instead:</p>
 *
 * <pre>
 *   com/yinetsu/inject/AdConfig.smali
 *       public static boolean enabled() { return true; }
 * </pre>
 *
 * <p>The runtime ad killer of the payload asks the class before it hides
 * anything, so a target that was patched without the option keeps its ads.</p>
 */
public final class AdConfigWriter {

    /** The file that carries the switch inside the payload. */
    private static final String FILE_NAME = "AdConfig.smali";

    private AdConfigWriter() {
    }

    /**
     * Writes the switch into the payload tree.
     *
     * @param payloadClasses the folder that holds the payload classes
     * @param enabled true when the ads of this target have to be removed
     * @return the file that was written, null when it could not be written
     */
    public static File write(File payloadClasses, boolean enabled) {
        if (payloadClasses == null) return null;
        File directory = injectDirectory(payloadClasses);
        if (directory == null) return null;
        if (!directory.isDirectory() && !directory.mkdirs()) return null;
        File out = new File(directory, FILE_NAME);
        try {
            writeText(out, buildAdConfigSmali(enabled));
            return out;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * The smali of the generated switch.
     *
     * <p>The class keeps the shape of the fallback in the payload: a final
     * class with a private constructor and a static method.</p>
     */
    public static String buildAdConfigSmali(boolean enabled) {
        StringBuilder builder = new StringBuilder();
        builder.append(".class public final Lcom/yinetsu/inject/AdConfig;\n");
        builder.append(".super Ljava/lang/Object;\n\n");
        builder.append(".method public constructor <init>()V\n");
        builder.append("    .registers 1\n");
        builder.append("    invoke-direct {p0}, Ljava/lang/Object;-><init>()V\n");
        builder.append("    return-void\n");
        builder.append(".end method\n\n");
        builder.append(".method public static enabled()Z\n");
        builder.append("    .registers 1\n");
        builder.append("    const/4 v0, 0x").append(enabled ? '1' : '0').append('\n');
        builder.append("    return v0\n");
        builder.append(".end method\n");
        return builder.toString();
    }

    /**
     * The folder the generated class has to live in.
     *
     * <p>The caller passes the com/yinetsu folder of the extracted payload.
     * The root of the payload is accepted too, so the class always lands next
     * to the placeholder it replaces.</p>
     */
    static File injectDirectory(File payloadClasses) {
        if (payloadClasses == null) return null;
        File direct = new File(payloadClasses, "inject");
        if (direct.isDirectory()) return direct;
        File nested = new File(payloadClasses, "com/yinetsu/inject");
        if (nested.isDirectory()) return nested;
        return direct;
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
