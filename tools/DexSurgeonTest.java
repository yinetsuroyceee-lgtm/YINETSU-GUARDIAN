import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import com.yinetsu.studio.patch.DexSurgeon;

/**
 * Host regression test for the surgical dex rewriter.
 *
 * Real dex files are built with the real smali tool and then rewritten through
 * the exact reflection surface the phone uses (the patch library class
 * loader): hook insert, identity redirect, ad strip, payload strip and the
 * no-change fast path.
 */
public class DexSurgeonTest {

    private static int failures = 0;

    public static void main(String[] args) throws Exception {
        File work = new File(args[0]).getAbsoluteFile();
        File dex1 = new File(work, "dex/classes.dex");      // Plain + old payload
        File dex2 = new File(work, "dex/classes2.dex");     // Launcher (hook + identity)
        File dex3 = new File(work, "dex/classes3.dex");     // Checker (identity)
        File dex4 = new File(work, "dex/classes4.dex");     // UnityAds (ads)

        URLClassLoader loader = patchLoader();

        // ---- 1. the hook and the identity rewrite on the launcher dex ----
        DexSurgeon.Plan plan = new DexSurgeon.Plan();
        plan.spoofIdentity = true;
        plan.hookInsertClass = "com.example.Launcher";
        plan.hookStripClasses.add("com.example.Launcher");
        File out2 = new File(work, "surgical-classes2.dex");
        long started = System.currentTimeMillis();
        DexSurgeon.Result result = DexSurgeon.rewrite(dex2, out2, plan, loader, work);
        long surgicalMs = System.currentTimeMillis() - started;
        check("launcher dex rewrite succeeds", result.success, String.valueOf(result.failureReason));
        check("hook went into the launcher", "com.example.Launcher".equals(result.hookClass),
                String.valueOf(result.hookClass));
        check("hook went into onCreate", "onCreate".equals(result.hookMethod),
                String.valueOf(result.hookMethod));
        check("identity call was redirected", result.identityCallSites >= 1,
                String.valueOf(result.identityCallSites));
        String launcherText = DexSurgeon.renderClass(out2, "Lcom/example/Launcher;",
                loader, work);
        check("rendered launcher holds the hook", launcherText != null
                && launcherText.contains("invoke-static {p0}, "
                        + "Lcom/yinetsu/inject/ModBootstrap;->start"), "hook text");
        check("rendered launcher holds the spoof", launcherText != null
                && launcherText.contains("Lcom/yinetsu/inject/PlayStoreSpoof;"), "spoof text");
        check("rewritten dex opens", opensAsDex(out2, loader), "load");

        // ---- 2. the payload strip on the plain dex ----
        DexSurgeon.Plan strip = new DexSurgeon.Plan();
        strip.stripPayload = true;
        File out1 = new File(work, "surgical-classes.dex");
        DexSurgeon.Result stripped = DexSurgeon.rewrite(dex1, out1, strip, loader, work);
        check("payload strip succeeds", stripped.success, String.valueOf(stripped.failureReason));
        check("one payload class was dropped", stripped.classesStripped == 1,
                String.valueOf(stripped.classesStripped));
        check("plain class survived", classPresent(out1, "Lcom/example/Plain;", loader),
                "Plain");
        check("payload class is gone", !classPresent(out1, "Lcom/yinetsu/inject/Old;", loader),
                "Old removed");

        // ---- 3. the identity rewrite on its own dex ----
        DexSurgeon.Plan identity = new DexSurgeon.Plan();
        identity.spoofIdentity = true;
        File out3 = new File(work, "surgical-classes3.dex");
        DexSurgeon.Result redirected = DexSurgeon.rewrite(dex3, out3, identity, loader, work);
        check("checker dex rewrite succeeds", redirected.success,
                String.valueOf(redirected.failureReason));
        check("installer lookup was redirected", redirected.identityCallSites >= 1,
                String.valueOf(redirected.identityCallSites));

        // ---- 4. the ad strip ----
        DexSurgeon.Plan ads = new DexSurgeon.Plan();
        ads.removeAds = true;
        File out4 = new File(work, "surgical-classes4.dex");
        DexSurgeon.Result adResult = DexSurgeon.rewrite(dex4, out4, ads, loader, work);
        check("ad dex rewrite succeeds", adResult.success, String.valueOf(adResult.failureReason));
        check("ad entry point was taken out", adResult.adsMethods >= 1,
                String.valueOf(adResult.adsMethods));

        // ---- 5. the no-change fast path ----
        DexSurgeon.Plan nothing = new DexSurgeon.Plan();
        File untouched = new File(work, "surgical-plain.dex");
        DexSurgeon.Result noChange = DexSurgeon.rewrite(dex1, untouched, nothing, loader, work);
        check("empty plan reports no changes", noChange.success && noChange.noChanges,
                "success=" + noChange.success + " noChanges=" + noChange.noChanges);
        check("no-change rewrite writes no output", !untouched.exists(), "output");

        // ---- 6. a broken file is a contained failure, not a crash ----
        File garbage = new File(work, "garbage.bin");
        write(garbage, "this is not a dex file at all");
        DexSurgeon.Result broken = DexSurgeon.rewrite(garbage,
                new File(work, "surgical-garbage.dex"), nothing, loader, work);
        check("garbage input is a contained failure", !broken.success,
                String.valueOf(broken.failureReason));

        // ---- 7. timing against the full smali round trip ----
        started = System.currentTimeMillis();
        fullRoundTrip(dex2, work);
        long fullMs = System.currentTimeMillis() - started;
        System.out.println("  time surgical " + surgicalMs + " ms • full smali round trip "
                + fullMs + " ms (tiny dexes, big dexes scale by classes)");

        if (failures == 0) {
            System.out.println("DEX SURGEON OK 18/18");
        } else {
            System.out.println("DEX SURGEON FAILED " + failures + " check(s)");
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
                DexSurgeonTest.class.getClassLoader());
    }

    private static boolean opensAsDex(File dex, ClassLoader loader) {
        try {
            Class<?> factory = loader.loadClass("org.jf.dexlib2.DexFileFactory");
            Class<?> opcodesClass = loader.loadClass("org.jf.dexlib2.Opcodes");
            Object opcodes = opcodesClass.getMethod("forApi", int.class).invoke(null, 23);
            Object dexFile = factory.getMethod("loadDexFile", File.class, opcodesClass)
                    .invoke(null, dex, opcodes);
            Object classes = dexFile.getClass().getMethod("getClasses").invoke(dexFile);
            return classes instanceof java.util.Collection
                    && !((java.util.Collection<?>) classes).isEmpty();
        } catch (Throwable failure) {
            System.out.println("  (open failed: " + failure + ")");
            return false;
        }
    }

    private static boolean classPresent(File dex, String descriptor, ClassLoader loader) {
        try {
            Class<?> factory = loader.loadClass("org.jf.dexlib2.DexFileFactory");
            Class<?> opcodesClass = loader.loadClass("org.jf.dexlib2.Opcodes");
            Object opcodes = opcodesClass.getMethod("forApi", int.class).invoke(null, 23);
            Object dexFile = factory.getMethod("loadDexFile", File.class, opcodesClass)
                    .invoke(null, dex, opcodes);
            Class<?> classDefInterface = loader.loadClass("org.jf.dexlib2.iface.ClassDef");
            Method getType = classDefInterface.getMethod("getType");
            Object classes = dexFile.getClass().getMethod("getClasses").invoke(dexFile);
            for (Object classDef : (java.util.Collection<?>) classes) {
                if (descriptor.equals(getType.invoke(classDef))) return true;
            }
            return false;
        } catch (Throwable failure) {
            return false;
        }
    }

    /** The old path: full baksmali, sequential walk, full smali assemble. */
    private static void fullRoundTrip(File dex, File work) throws Exception {
        File smaliDir = new File(work, "full-round-trip");
        deleteTree(smaliDir);
        smaliDir.mkdirs();
        File roundDex = new File(work, "full-round-trip.dex");
        Process baksmali = new ProcessBuilder("java", "-jar", "/usr/share/java/baksmali.jar",
                "d", dex.getAbsolutePath(), "-o", smaliDir.getAbsolutePath())
                .redirectErrorStream(true).start();
        readAll(baksmali.getInputStream());
        baksmali.waitFor();
        Process smali = new ProcessBuilder("java", "-jar", "/usr/share/java/smali.jar",
                "assemble", smaliDir.getAbsolutePath(), "-o", roundDex.getAbsolutePath())
                .redirectErrorStream(true).start();
        readAll(smali.getInputStream());
        smali.waitFor();
    }

    private static void readAll(InputStream input) throws Exception {
        byte[] chunk = new byte[8192];
        while (input.read(chunk) > 0) { /* drain */ }
        input.close();
    }

    private static void check(String label, boolean ok, String detail) {
        if (ok) {
            System.out.println("ok   " + label);
        } else {
            failures++;
            System.out.println("FAIL " + label + " • " + detail);
        }
    }

    private static void write(File file, String value) throws Exception {
        java.io.FileOutputStream output = new java.io.FileOutputStream(file);
        try {
            output.write(value.getBytes("UTF-8"));
        } finally {
            output.close();
        }
    }

    private static void deleteTree(File file) {
        if (file == null || !file.exists()) return;
        File[] children = file.listFiles();
        if (children != null) for (File child : children) deleteTree(child);
        file.delete();
    }
}
