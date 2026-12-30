import com.yinetsu.studio.patch.LauncherHook;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Host regression test for the hook of the launcher.
 *
 * <p>The patch died with "could not hook the launcher activity" whenever the
 * target declared its launcher as an activity-alias, overrode onCreate with
 * other modifiers, or did not override a lifecycle method at all. The hook has
 * to survive all of that, and the Application class has to be the fallback.</p>
 */
public final class LauncherHookTest {

    private static int checks = 0;
    private static int failures = 0;

    public static void main(String[] args) throws Exception {
        File root = new File(args.length > 0 ? args[0] : "/tmp/yinetsu-hook");
        if (root.exists()) delete(root);
        root.mkdirs();

        // ---- case 1: the modifiers of onCreate do not matter -------------
        File dex = new File(root, "classes");
        File dir = new File(dex, "com/example");
        dir.mkdirs();
        write(new File(dir, "GameActivity.smali"), ""
                + ".class public Lcom/example/GameActivity;\n"
                + ".super Landroid/app/Activity;\n"
                + "\n"
                + ".method public final onCreate(Landroid/os/Bundle;)V\n"
                + "    .locals 1\n"
                + "\n"
                + "    invoke-super {p0, p1}, Landroid/app/Activity;->onCreate(Landroid/os/Bundle;)V\n"
                + "    return-void\n"
                + ".end method\n");
        List<File> dirs = new ArrayList<File>(Arrays.asList(dex));
        LauncherHook.Result result = LauncherHook.hook(dirs, "com.example.GameActivity", null);
        check("the launcher with 'public final' is hooked", result.hooked);
        check("the hook reports the class", "com.example.GameActivity".equals(result.className));
        check("the hook reports the method", "onCreate".equals(result.method));
        String hooked = read(new File(dir, "GameActivity.smali"));
        check("the call is in the smali", hooked.contains("Lcom/yinetsu/inject/ModBootstrap;->start"));
        check("the call sits behind the register line",
                hooked.indexOf(".locals 1") < hooked.indexOf("ModBootstrap")
                        && hooked.indexOf("ModBootstrap") < hooked.indexOf("invoke-super"));
        check("the call is in the method", hooked.contains("invoke-super {p0, p1}"));

        // ---- case 2: a static method is never hooked ---------------------
        File second = new File(root, "classes2");
        File secondDir = new File(second, "com/example");
        secondDir.mkdirs();
        write(new File(secondDir, "StaticActivity.smali"), ""
                + ".class public Lcom/example/StaticActivity;\n"
                + ".super Landroid/app/Activity;\n"
                + "\n"
                + ".method public static onCreate(Landroid/os/Bundle;)V\n"
                + "    .locals 0\n"
                + "    return-void\n"
                + ".end method\n"
                + "\n"
                + ".method protected onStart()V\n"
                + "    .registers 2\n"
                + "    invoke-super {p0}, Landroid/app/Activity;->onStart()V\n"
                + "    return-void\n"
                + ".end method\n");
        List<File> dirs2 = new ArrayList<File>(Arrays.asList(second));
        LauncherHook.Result secondResult = LauncherHook.hook(dirs2, "com.example.StaticActivity", null);
        check("a static onCreate is skipped", secondResult.hooked && "onStart".equals(secondResult.method));
        String secondText = read(new File(secondDir, "StaticActivity.smali"));
        int staticAt = secondText.indexOf("onCreate(Landroid/os/Bundle;)V");
        int callAt = secondText.indexOf("ModBootstrap");
        check("the call is not in the static method", staticAt < callAt);
        check("the call is in onStart",
                secondText.indexOf("onStart()V") < callAt
                        && callAt < secondText.indexOf("invoke-super {p0}, Landroid/app/Activity;->onStart"));

        // ---- case 3: the Application is the fallback ---------------------
        File third = new File(root, "classes3");
        File thirdDir = new File(third, "com/example");
        thirdDir.mkdirs();
        write(new File(thirdDir, "BareActivity.smali"), ""
                + ".class public Lcom/example/BareActivity;\n"
                + ".super Landroid/app/Activity;\n"
                + "\n"
                + ".method private helper()V\n"
                + "    .locals 0\n"
                + "    return-void\n"
                + ".end method\n");
        write(new File(thirdDir, "GameApp.smali"), ""
                + ".class public Lcom/example/GameApp;\n"
                + ".super Landroid/app/Application;\n"
                + "\n"
                + ".method protected attachBaseContext(Landroid/content/Context;)V\n"
                + "    .registers 2\n"
                + "    invoke-super {p0, p1}, Landroid/app/Application;->attachBaseContext(Landroid/content/Context;)V\n"
                + "    return-void\n"
                + ".end method\n");
        List<File> dirs3 = new ArrayList<File>(Arrays.asList(third));
        LauncherHook.Result thirdResult = LauncherHook.hook(dirs3, "com.example.BareActivity",
                "com.example.GameApp");
        check("the Application is hooked when the launcher has nothing",
                thirdResult.hooked && "com.example.GameApp".equals(thirdResult.className));
        check("the call is in the Application",
                read(new File(thirdDir, "GameApp.smali")).contains("ModBootstrap"));
        String applicationHook = read(new File(thirdDir, "GameApp.smali"));
        check("attachBaseContext receives the real base context p1",
                applicationHook.contains("invoke-static {p1}, "
                        + "Lcom/yinetsu/inject/ModBootstrap;->start(Landroid/content/Context;)V"));
        check("attachBaseContext never receives the unattached p0",
                !applicationHook.contains("invoke-static {p0}, "
                        + "Lcom/yinetsu/inject/ModBootstrap;->start(Landroid/content/Context;)V"));

        // ---- case 4: a class that is not there ---------------------------
        LauncherHook.Result missing = LauncherHook.hook(dirs3, "com.example.NotThere", null);
        check("a missing class is not hooked", !missing.hooked);
        check("the reason names the class", missing.reason.contains("com.example.NotThere"));

        // ---- case 5: the hook of an earlier patch is removed -------------
        File fourth = new File(root, "classes4");
        File fourthDir = new File(fourth, "com/example");
        fourthDir.mkdirs();
        write(new File(fourthDir, "AgainActivity.smali"), ""
                + ".class public Lcom/example/AgainActivity;\n"
                + ".super Landroid/app/Activity;\n"
                + "\n"
                + ".method public onCreate(Landroid/os/Bundle;)V\n"
                + "    .locals 1\n"
                + "    invoke-static {p0}, Lcom/yinetsu/inject/ModBootstrap;->start(Landroid/content/Context;)V\n"
                + "    return-void\n"
                + ".end method\n");
        List<File> dirs4 = new ArrayList<File>(Arrays.asList(fourth));
        check("the old hook is found", LauncherHook.strip(dirs4, "com.example.AgainActivity"));
        check("the old hook is gone",
                !read(new File(fourthDir, "AgainActivity.smali")).contains("ModBootstrap"));
        LauncherHook.Result again = LauncherHook.hook(dirs4, "com.example.AgainActivity", null);
        check("the class can be hooked again", again.hooked);
        String againText = read(new File(fourthDir, "AgainActivity.smali"));
        int first = againText.indexOf("ModBootstrap");
        check("the hook is there exactly once", first == againText.lastIndexOf("ModBootstrap"));

        // ---- case 6: a method without a register line --------------------
        File fifth = new File(root, "classes5");
        File fifthDir = new File(fifth, "com/example");
        fifthDir.mkdirs();
        write(new File(fifthDir, "NoRegisters.smali"), ""
                + ".class public Lcom/example/NoRegisters;\n"
                + ".super Landroid/app/Activity;\n"
                + "\n"
                + ".method public onCreate(Landroid/os/Bundle;)V\n"
                + "    return-void\n"
                + ".end method\n"
                + "\n"
                + ".method public onStart()V\n"
                + "    .registers 2\n"
                + "    return-void\n"
                + ".end method\n");
        List<File> dirs5 = new ArrayList<File>(Arrays.asList(fifth));
        LauncherHook.Result fifthResult = LauncherHook.hook(dirs5, "com.example.NoRegisters", null);
        check("the call does not land in the wrong method",
                fifthResult.hooked && "onStart".equals(fifthResult.method));
        String fifthText = read(new File(fifthDir, "NoRegisters.smali"));
        check("the call is behind onStart",
                fifthText.indexOf("onStart()V") < fifthText.indexOf("ModBootstrap"));

        // ---- case 7: Activity.attachBaseContext (the Pou offline regression)
        File sixth = new File(root, "classes6");
        File sixthDir = new File(sixth, "me/pou/app");
        sixthDir.mkdirs();
        File activity = new File(sixthDir, "App.smali");
        write(activity, ""
                + ".class public Lme/pou/app/App;\n"
                + ".super Landroid/app/Activity;\n"
                + "\n"
                + ".method public attachBaseContext(Landroid/content/Context;)V\n"
                + "    .registers 4\n"
                + "    invoke-super {p0, p1}, Landroid/app/Activity;->attachBaseContext(Landroid/content/Context;)V\n"
                + "    return-void\n"
                + ".end method\n");
        List<File> dirs6 = new ArrayList<File>(Arrays.asList(sixth));
        LauncherHook.Result sixthResult = LauncherHook.hook(dirs6, "me.pou.app.App", null);
        check("the attachBaseContext launcher is hooked", sixthResult.hooked
                && "attachBaseContext".equals(sixthResult.method));
        String attachText = read(activity);
        check("the launcher hook passes p1 to the bootstrap",
                attachText.contains("invoke-static {p1}, "
                        + "Lcom/yinetsu/inject/ModBootstrap;->start(Landroid/content/Context;)V"));
        check("the launcher hook has no unsafe p0 bootstrap call",
                !attachText.contains("invoke-static {p0}, "
                        + "Lcom/yinetsu/inject/ModBootstrap;->start(Landroid/content/Context;)V"));
        check("the p1 hook is removable when repatching", LauncherHook.strip(dirs6, "me.pou.app.App"));
        check("repatch cleanup removes every bootstrap call",
                !read(activity).contains("ModBootstrap"));
        LauncherHook.Result rehook = LauncherHook.hook(dirs6, "me.pou.app.App", null);
        check("the cleaned attachBaseContext can be hooked again", rehook.hooked
                && read(activity).contains("invoke-static {p1}, "
                        + "Lcom/yinetsu/inject/ModBootstrap;->start(Landroid/content/Context;)V"));

        System.out.println((failures == 0 ? "OK" : "FAILED") + " launcher hook: "
                + (checks - failures) + "/" + checks + " checks");
        if (failures > 0) System.exit(1);
    }

    private static void check(String what, boolean ok) {
        checks++;
        if (!ok) {
            failures++;
            System.out.println("FAIL: " + what);
        } else {
            System.out.println("ok: " + what);
        }
    }

    private static void write(File file, String text) throws Exception {
        OutputStream out = new FileOutputStream(file);
        try {
            out.write(text.getBytes("UTF-8"));
        } finally {
            out.close();
        }
    }

    private static String read(File file) throws Exception {
        java.io.InputStream in = new java.io.FileInputStream(file);
        try {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int count;
            while ((count = in.read(chunk)) > 0) out.write(chunk, 0, count);
            return new String(out.toByteArray(), "UTF-8");
        } finally {
            in.close();
        }
    }

    private static void delete(File file) {
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (int index = 0; index < children.length; index++) delete(children[index]);
            }
        }
        file.delete();
    }
}
