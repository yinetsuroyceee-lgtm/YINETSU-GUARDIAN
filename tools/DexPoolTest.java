import com.yinetsu.studio.patch.DexPoolStats;
import com.yinetsu.studio.patch.DexSplitter;
import com.yinetsu.studio.patch.PatchFailure;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Host regression test for the dex id tables and the dex splitter.
 *
 * <p>The patch died on a target whose dex id tables do not fit the 16 bit
 * index space: dexlib2 wrote "Unsigned short value out of range" while it
 * stored the id. The engine now reads the pool sizes from the dex header and
 * splits the classes over several dex files when a rebuild does not fit.</p>
 */
public final class DexPoolTest {

    private static int checks = 0;
    private static int failures = 0;

    public static void main(String[] args) throws Exception {
        File work = new File(System.getProperty("java.io.tmpdir"), "yinetsu-dex-pool-test");
        deleteTree(work);
        work.mkdirs();

        testHeaderRead(work);
        testAbsorbLogic();
        testOverflowDetection();
        testSplitNames();
        testSplitMovesClasses();
        testSplitKeepsSubDirectories();
        testSplitStopsOnRealFailure();
        testNoSplitWhenItFits();

        deleteTree(work);
        if (failures > 0) {
            System.out.println("DEX POOL FAILED " + failures + "/" + checks);
            System.exit(1);
        }
        System.out.println("DEX POOL OK " + checks + "/" + checks);
    }

    /** A dex header is read little endian, byte by byte. */
    private static void testHeaderRead(File work) throws Exception {
        File dex = new File(work, "header.dex");
        writeHeader(dex, 100, 200, 300, 400, 500, 12);
        DexPoolStats stats = DexPoolStats.read(dex);
        check("header strings", stats.strings == 100);
        check("header types", stats.types == 200);
        check("header protos", stats.protos == 300);
        check("header fields", stats.fields == 400);
        check("header methods", stats.methods == 500);
        check("header classes", stats.classes == 12);
        check("header free strings", stats.freeStrings() == DexPoolStats.LIMIT - 100);
        check("header tightest", "methods".equals(stats.tightest()));

        File broken = new File(work, "broken.dex");
        OutputStream output = new FileOutputStream(broken);
        try {
            output.write("not a dex at all".getBytes("UTF-8"));
        } finally {
            output.close();
        }
        boolean threw = false;
        try {
            DexPoolStats.read(broken);
        } catch (IOException expected) {
            threw = true;
        }
        check("broken dex is refused", threw);
    }

    /** The payload only fits when every table has room for it. */
    private static void testAbsorbLogic() {
        DexPoolStats payload = new DexPoolStats(598, 83, 134, 68, 320, 14);
        DexPoolStats roomy = new DexPoolStats(1000, 1000, 1000, 1000, 1000, 100);
        check("roomy dex absorbs the payload", roomy.canAbsorb(payload));

        DexPoolStats tightMethods = new DexPoolStats(1000, 1000, 1000, 1000,
                DexPoolStats.LIMIT - 10, 100);
        check("tight method table refuses the payload", !tightMethods.canAbsorb(payload));

        DexPoolStats tightStrings = new DexPoolStats(DexPoolStats.LIMIT - 5, 1000, 1000, 1000, 1000, 100);
        check("tight string table refuses the payload", !tightStrings.canAbsorb(payload));

        DexPoolStats full = new DexPoolStats(DexPoolStats.LIMIT, DexPoolStats.LIMIT,
                DexPoolStats.LIMIT, DexPoolStats.LIMIT, DexPoolStats.LIMIT, 1);
        check("full dex is over the limit", full.overLimit());
        check("full dex has no room", !full.hasRoomFor(1));
        check("roomy dex is under the limit", !roomy.overLimit());
        check("roomy dex has room", roomy.hasRoomFor(4));
    }

    /** The dexlib2 overflow message is recognised as a pool problem. */
    private static void testOverflowDetection() {
        Exception overflow = new IllegalArgumentException("Unsigned short value out of range: 65670");
        check("overflow is detected", PatchFailure.isDexPoolOverflow(overflow));

        Exception wrapped = new IllegalArgumentException("smali failed", overflow);
        check("wrapped overflow is detected", PatchFailure.isDexPoolOverflow(wrapped));

        Exception other = new IllegalArgumentException("APK Signing Block offset out of range: 12");
        check("other failure is not an overflow", !PatchFailure.isDexPoolOverflow(other));

        OutOfMemoryError memory = new OutOfMemoryError("Java heap space");
        check("memory failure is not an overflow", !PatchFailure.isDexPoolOverflow(memory));
        check("memory failure is memory", PatchFailure.isMemoryFailure(memory));
    }

    /** The dex names of an APK are classes.dex, classes2.dex, ... */
    private static void testSplitNames() {
        check("first dex name", "classes.dex".equals(DexSplitter.dexName(0)));
        check("second dex name", "classes2.dex".equals(DexSplitter.dexName(1)));
        check("third dex name", "classes3.dex".equals(DexSplitter.dexName(2)));
        List<String> names = DexSplitter.dexNames(3);
        check("dex name list size", names.size() == 3);
        check("dex name list", "classes.dex".equals(names.get(0))
                && "classes2.dex".equals(names.get(1))
                && "classes3.dex".equals(names.get(2)));
    }

    /** A dex that does not fit is split in two halves. */
    private static void testSplitMovesClasses() throws Exception {
        File work = new File(System.getProperty("java.io.tmpdir"), "yinetsu-dex-pool-test");
        File smali = new File(work, "split");
        smali.mkdirs();
        for (int index = 0; index < 6; index++) {
            writeText(new File(smali, "Class" + index + ".smali"), ".class public LClass" + index + ";");
        }
        final List<File> assembled = new ArrayList<>();
        List<File> parts = DexSplitter.assemble(new DexSplitter.Assembler() {
            @Override
            public void assemble(File smaliDir, File outDex, int jobs) throws Exception {
                if (DexSplitter.listClasses(smaliDir).size() > 3) {
                    throw new IllegalArgumentException("Unsigned short value out of range: 65670");
                }
                writeText(outDex, "dex");
                assembled.add(outDex);
            }
        }, smali, work, "new-classes", 1);

        check("split produced two dex files", parts.size() == 2);
        check("split assembled both parts", assembled.size() == 2);
        check("split part one exists", parts.get(0).isFile());
        check("split part two exists", parts.get(1).isFile());
        check("source dir was emptied", DexSplitter.listClasses(smali).isEmpty());
        int moved = DexSplitter.listClasses(new File(smali.getParentFile(), "split-a")).size()
                + DexSplitter.listClasses(new File(smali.getParentFile(), "split-b")).size();
        check("every class was moved", moved == 6);
    }

    /** The injected payload lives in a sub directory and survives the split. */
    private static void testSplitKeepsSubDirectories() throws Exception {
        File work = new File(System.getProperty("java.io.tmpdir"), "yinetsu-dex-pool-test");
        File smali = new File(work, "split-sub");
        smali.mkdirs();
        for (int index = 0; index < 4; index++) {
            writeText(new File(smali, "Host" + index + ".smali"), ".class public LHost" + index + ";");
        }
        File payload = new File(smali, "com/yinetsu/inject");
        payload.mkdirs();
        writeText(new File(payload, "ModBootstrap.smali"), ".class public Lcom/yinetsu/inject/ModBootstrap;");
        writeText(new File(payload, "YinetsuAgent.smali"), ".class public Lcom/yinetsu/inject/YinetsuAgent;");

        List<File> parts = DexSplitter.assemble(new DexSplitter.Assembler() {
            @Override
            public void assemble(File smaliDir, File outDex, int jobs) throws Exception {
                if (DexSplitter.listClasses(smaliDir).size() > 2) {
                    throw new IllegalArgumentException("Unsigned short value out of range: 65670");
                }
                writeText(outDex, "dex");
            }
        }, smali, work, "new-sub", 1);

        check("sub directory split produced two dex files", parts.size() == 2);
        boolean found = false;
        for (File part : new File(smali.getParentFile(), "split-sub-a").listFiles()) {
            if (part.isDirectory() && "com".equals(part.getName())) found = true;
        }
        check("payload sub directory was moved", found);
        check("payload classes survived", new File(smali.getParentFile(),
                "split-sub-a/com/yinetsu/inject/ModBootstrap.smali").isFile());
    }

    /** A failure that is not an id overflow is never split. */
    private static void testSplitStopsOnRealFailure() throws Exception {
        File work = new File(System.getProperty("java.io.tmpdir"), "yinetsu-dex-pool-test");
        File smali = new File(work, "split-broken");
        smali.mkdirs();
        for (int index = 0; index < 4; index++) {
            writeText(new File(smali, "Broken" + index + ".smali"), ".class public LBroken" + index + ";");
        }
        boolean threw = false;
        try {
            DexSplitter.assemble(new DexSplitter.Assembler() {
                @Override
                public void assemble(File smaliDir, File outDex, int jobs) throws Exception {
                    throw new IOException("smali failed");
                }
            }, smali, work, "new-broken", 1);
        } catch (IOException expected) {
            threw = "smali failed".equals(expected.getMessage());
        }
        check("real failure is reported as is", threw);
        check("real failure did not split", DexSplitter.listClasses(smali).size() == 4);
    }

    /** A dex that fits is written once, without any split. */
    private static void testNoSplitWhenItFits() throws Exception {
        File work = new File(System.getProperty("java.io.tmpdir"), "yinetsu-dex-pool-test");
        File smali = new File(work, "split-ok");
        smali.mkdirs();
        writeText(new File(smali, "Fine.smali"), ".class public LFine;");
        final int[] calls = new int[1];
        List<File> parts = DexSplitter.assemble(new DexSplitter.Assembler() {
            @Override
            public void assemble(File smaliDir, File outDex, int jobs) throws Exception {
                calls[0]++;
                writeText(outDex, "dex");
            }
        }, smali, work, "new-ok", 1);
        check("fitting dex is written once", calls[0] == 1);
        check("fitting dex produced one file", parts.size() == 1);
        check("fitting dex kept its name", parts.get(0).getName().equals("new-ok.dex"));
    }

    /* ---------------------------------------------------------------- helpers */

    private static void writeHeader(File file, int strings, int types, int protos,
                                    int fields, int methods, int classes) throws IOException {
        byte[] header = new byte[0x70];
        header[0] = 'd';
        header[1] = 'e';
        header[2] = 'x';
        header[3] = '\n';
        header[4] = '0';
        header[5] = '3';
        header[6] = '5';
        header[7] = 0;
        put32(header, 0x38, strings);
        put32(header, 0x40, types);
        put32(header, 0x48, protos);
        put32(header, 0x50, fields);
        put32(header, 0x58, methods);
        put32(header, 0x60, classes);
        OutputStream output = new FileOutputStream(file);
        try {
            output.write(header);
        } finally {
            output.close();
        }
    }

    private static void put32(byte[] data, int offset, int value) {
        data[offset] = (byte) (value & 0xff);
        data[offset + 1] = (byte) ((value >> 8) & 0xff);
        data[offset + 2] = (byte) ((value >> 16) & 0xff);
        data[offset + 3] = (byte) ((value >> 24) & 0xff);
    }

    private static void writeText(File file, String value) throws IOException {
        OutputStream output = new FileOutputStream(file);
        try {
            output.write(value.getBytes("UTF-8"));
        } finally {
            output.close();
        }
    }

    private static void deleteTree(File file) {
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) deleteTree(child);
        }
        file.delete();
    }

    private static void check(String name, boolean ok) {
        checks++;
        if (!ok) {
            failures++;
            System.out.println("FAIL " + name);
        }
    }
}
