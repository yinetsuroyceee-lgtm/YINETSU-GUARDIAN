import java.io.File;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.List;

import com.yinetsu.studio.patch.DexSurgeon;

/**
 * Host regression test for the universal assemble salvage.
 *
 * A real dex is built with the real smali tool, disassembled with the real
 * baksmali, one class of the tree is corrupted and one class carries a
 * rewrite. The full assemble therefore fails — the exact "Rebuild Failed •
 * IOException • smali failed" the universal patcher used to die on — and the
 * salvage has to rebuild the dex anyway: every good class swapped in, the
 * broken class kept as its original code.
 */
public class DexSalvageTest {

    private static int failures = 0;

    public static void main(String[] args) throws Exception {
        File work = new File(args[0]).getAbsoluteFile();
        File original = new File(work, "dex/classes.dex");
        File smaliDir = new File(work, "smali/classes");
        URLClassLoader loader = patchLoader();

        // ---- 1. the salvage rebuilds the dex the full assemble could not ---
        File out = new File(work, "salvaged.dex");
        long started = System.currentTimeMillis();
        DexSurgeon.Salvage salvage = DexSurgeon.salvage(original, smaliDir, out,
                loader, work, 2);
        long salvageMs = System.currentTimeMillis() - started;
        check("salvage succeeds", salvage.ok, String.valueOf(salvage.failureReason));
        check("every good class was re-assembled", salvage.classesReplaced == 7,
                String.valueOf(salvage.classesReplaced));
        check("the broken class was skipped", salvage.classesSkipped == 1,
                String.valueOf(salvage.classesSkipped));
        check("the broken class kept its original code", salvage.classesKept == 1,
                String.valueOf(salvage.classesKept));
        check("the skipped class is named", salvage.skipped.size() == 1
                && salvage.skipped.get(0).contains("Bad"), String.valueOf(salvage.skipped));
        check("salvaged dex opens", opensAsDex(out, loader, 8), "load");

        // ---- 2. the rewrite survived and the broken class is the original --
        String good = DexSurgeon.renderClass(out, "Lcom/example/Good1;", loader, work);
        check("the rewrite of the good class survived", good != null
                && good.contains("extra()V"), "render");
        String bad = DexSurgeon.renderClass(out, "Lcom/example/Bad;", loader, work);
        check("the broken class still holds its original body", bad != null
                && bad.contains("bad-original"), "render");
        String plain = DexSurgeon.renderClass(out, "Lcom/example/Good7;", loader, work);
        check("an untouched good class is intact", plain != null
                && plain.contains("good-7-original"), "render");

        // ---- 3. merge-only mode: no original dex, the classes stand alone --
        File out2 = new File(work, "salvaged-merge-only.dex");
        DexSurgeon.Salvage alone = DexSurgeon.salvage(null, smaliDir, out2, loader, work, 2);
        check("merge-only salvage succeeds", alone.ok, String.valueOf(alone.failureReason));
        check("merge-only replaced every assembled class", alone.classesReplaced == 7,
                String.valueOf(alone.classesReplaced));
        check("merge-only kept nothing", alone.classesKept == 0,
                String.valueOf(alone.classesKept));
        check("merge-only dex opens", opensAsDex(out2, loader, 7), "load");

        // ---- 4. an empty tree and a broken tree are contained failures ----
        DexSurgeon.Salvage empty = DexSurgeon.salvage(original, new File(work, "empty"),
                new File(work, "salvaged-empty.dex"), loader, work, 2);
        check("an empty tree is a contained failure", !empty.ok, "ok");
        DexSurgeon.Salvage garbage = DexSurgeon.salvage(new File(work, "nope.dex"),
                smaliDir, new File(work, "salvaged-garbage.dex"), loader, work, 2);
        check("a missing original falls back to merge-only", garbage.ok
                && garbage.classesReplaced == 7, String.valueOf(garbage.failureReason));

        System.out.println("  salvage time " + salvageMs
                + " ms (9 classes; a real tree is bigger, the chunks scale)");
        if (failures == 0) {
            System.out.println("DEX SALVAGE OK 13/13");
        } else {
            System.out.println("DEX SALVAGE FAILED " + failures + " check(s)");
            System.exit(1);
        }
    }

    /* ------------------------------------------------------------ helpers */

    private static URLClassLoader patchLoader() throws Exception {
        String[] jars = {
                "/usr/share/java/dexlib2.jar", "/usr/share/java/baksmali.jar",
                "/usr/share/java/smali.jar", "/usr/share/java/smali-util.jar",
                "/usr/share/java/guava.jar", "/usr/share/java/antlr3-runtime.jar",
                "/usr/share/java/commons-cli.jar", "/usr/share/java/commons-io.jar",
                "/usr/share/java/commons-lang3.jar", "/usr/share/java/commons-text.jar",
                "/usr/share/java/jcommander.jar"};
        List<URL> urls = new ArrayList<>();
        for (String jar : jars) {
            File file = new File(jar);
            if (file.isFile()) urls.add(file.toURI().toURL());
        }
        return new URLClassLoader(urls.toArray(new URL[0]),
                DexSalvageTest.class.getClassLoader());
    }

    private static boolean opensAsDex(File dex, ClassLoader loader, int expectedClasses) {
        try {
            Class<?> factory = loader.loadClass("org.jf.dexlib2.DexFileFactory");
            Class<?> opcodesClass = loader.loadClass("org.jf.dexlib2.Opcodes");
            Object opcodes = opcodesClass.getMethod("forApi", int.class).invoke(null, 23);
            Object dexFile = factory.getMethod("loadDexFile", File.class, opcodesClass)
                    .invoke(null, dex, opcodes);
            Object classes = dexFile.getClass().getMethod("getClasses").invoke(dexFile);
            return classes instanceof java.util.Collection
                    && ((java.util.Collection<?>) classes).size() == expectedClasses;
        } catch (Throwable failure) {
            System.out.println("  (open failed: " + failure + ")");
            return false;
        }
    }

    private static void check(String label, boolean ok, String detail) {
        if (ok) {
            System.out.println("ok   " + label);
        } else {
            failures++;
            System.out.println("FAIL " + label + " • " + detail);
        }
    }
}
