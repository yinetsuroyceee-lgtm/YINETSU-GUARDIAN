import com.yinetsu.studio.patch.DexPoolStats;
import com.yinetsu.studio.patch.DexSplitter;
import com.yinetsu.studio.patch.PatchFailure;

import org.jf.dexlib2.DexFileFactory;
import org.jf.dexlib2.Opcodes;
import org.jf.dexlib2.iface.DexFile;
import org.jf.smali.Smali;
import org.jf.smali.SmaliOptions;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Real end to end reproduction of the "Unsigned short value out of range"
 * failure and of the split that fixes it.
 *
 * <p>A dex id table is addressed with a 16 bit index, so a table can hold at
 * most 65536 entries. This build writes a smali tree with more methods than
 * that and asks the real smali to assemble it: the write dies with the same
 * error the phone showed. The splitter then moves the classes over two dex
 * files and both of them are assembled and loaded again.</p>
 */
public final class DexOverflowRepro {

    private static final int CLASSES = 660;
    private static final int METHODS = 100;

    public static void main(String[] args) throws Exception {
        File work = new File(System.getProperty("java.io.tmpdir"), "yinetsu-dex-overflow");
        deleteTree(work);
        File smali = new File(work, "smali");
        smali.mkdirs();

        System.out.println("generating " + (CLASSES * METHODS) + " methods in " + CLASSES + " classes");
        generate(smali);

        File full = new File(work, "full.dex");
        boolean overflowed = false;
        String message = "";
        try {
            assemble(smali, full, 1);
        } catch (Throwable failure) {
            overflowed = PatchFailure.isDexPoolOverflow(failure);
            message = String.valueOf(failure.getMessage());
            System.out.println("full assembly failed: " + failure.getClass().getName() + ": " + message);
        }
        if (!overflowed) {
            System.out.println("DEX OVERFLOW REPRO FAILED: the oversize dex did not overflow");
            System.exit(1);
        }
        System.out.println("reproduced the id overflow: " + message);

        File out = new File(work, "out");
        out.mkdirs();
        List<File> parts = DexSplitter.assemble(new DexSplitter.Assembler() {
            @Override
            public void assemble(File smaliDir, File outDex, int jobs) throws Exception {
                DexOverflowRepro.assemble(smaliDir, outDex, jobs);
            }
        }, smali, out, "classes", 1, new DexSplitter.Listener() {
            @Override
            public void onSplit(File smaliDir, int parts) {
                System.out.println("split " + smaliDir.getName() + " into " + parts + " dex files");
            }
        });

        System.out.println("split produced " + parts.size() + " dex files");
        if (parts.size() < 2) {
            System.out.println("DEX OVERFLOW REPRO FAILED: the dex was not split");
            System.exit(1);
        }

        Opcodes opcodes = Opcodes.forApi(23);
        int totalClasses = 0;
        for (File part : parts) {
            DexPoolStats stats = DexPoolStats.read(part);
            System.out.println("  " + part.getName() + " -> " + stats.describe());
            if (!stats.hasRoomFor(2)) {
                System.out.println("DEX OVERFLOW REPRO FAILED: " + part.getName() + " is still full");
                System.exit(1);
            }
            DexFile loaded = DexFileFactory.loadDexFile(part, opcodes);
            int count = 0;
            for (org.jf.dexlib2.iface.ClassDef ignored : loaded.getClasses()) count++;
            totalClasses += count;
        }
        System.out.println("all dex files load, classes in total: " + totalClasses);
        if (totalClasses != CLASSES) {
            System.out.println("DEX OVERFLOW REPRO FAILED: class count changed");
            System.exit(1);
        }
        System.out.println("DEX OVERFLOW REPRO OK");
    }

    /** Writes a smali tree whose method table cannot fit into 16 bits. */
    private static void generate(File smali) throws IOException {
        String target = "Lcom/test/C" + (CLASSES - 1) + ";->m" + (METHODS - 1) + "()V";
        for (int classIndex = 0; classIndex < CLASSES; classIndex++) {
            StringBuilder text = new StringBuilder();
            text.append(".class public final Lcom/test/C").append(classIndex).append(";\n");
            text.append(".super Ljava/lang/Object;\n");
            text.append(".method public constructor <init>()V\n");
            text.append("    .registers 1\n");
            text.append("    invoke-direct {p0}, Ljava/lang/Object;-><init>()V\n");
            text.append("    return-void\n");
            text.append(".end method\n");
            for (int method = 0; method < METHODS; method++) {
                text.append(".method public static m").append(method).append("()V\n");
                text.append("    .registers 1\n");
                text.append("    invoke-static {v0}, ").append(target).append("\n");
                text.append("    return-void\n");
                text.append(".end method\n");
            }
            File file = new File(smali, "C" + classIndex + ".smali");
            OutputStream output = new FileOutputStream(file);
            try {
                output.write(text.toString().getBytes("UTF-8"));
            } finally {
                output.close();
            }
        }
    }

    /** Assembles a smali directory with the real smali. */
    private static void assemble(File smaliDir, File outDex, int jobs) throws IOException {
        SmaliOptions options = new SmaliOptions();
        options.apiLevel = 23;
        options.jobs = jobs;
        options.outputDexFile = outDex.getAbsolutePath();
        Smali.assemble(options, Collections.singletonList(smaliDir.getAbsolutePath()));
    }

    private static void deleteTree(File file) {
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) deleteTree(child);
        }
        file.delete();
    }
}
