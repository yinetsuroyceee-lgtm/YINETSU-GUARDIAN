package com.yinetsu.studio.patch;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Puts the Yinetsu hook into the entry point of the patched target.
 *
 * <p>The payload of Yinetsu starts the bridge agent inside the target process.
 * The call is put into the method of the launcher activity, so the agent is
 * listening before the game shows its first frame.</p>
 *
 * <p>The old code only knew six method signatures and only the exact spelling
 * of the modifiers, so a target that declared its launcher as an
 * {@code activity-alias}, or that overrode {@code onCreate} as
 * {@code public final}, or that did not override any of the lifecycle methods
 * at all, ended the patch with "could not hook the launcher activity". The
 * hook is therefore:</p>
 *
 * <ul>
 *   <li>resolved through the alias of the manifest (the target activity of an
 *       activity-alias is the real class);</li>
 *   <li>matched with any modifiers (public, final, protected, ...), as long as
 *       the method is an instance method (a static method has no "this");</li>
 *   <li>tried on the Application class of the target when the launcher itself
 *       has nothing to hook: the Application runs before every activity;</li>
 *   <li>reported with the reason when nothing could be hooked, so the patch
 *       says WHICH class was missing.</li>
 * </ul>
 *
 * <p>The class is pure Java on purpose: the hook is a host test, so it can be
 * proven without a phone and without a game.</p>
 */
public final class LauncherHook {

    /** The call that wakes the payload up. */
    public static final String CALL =
            "    invoke-static {p0}, Lcom/yinetsu/inject/ModBootstrap;->start(Landroid/content/Context;)V\n";

    /**
     * attachBaseContext is different: p0 is the Activity/Application whose
     * base context is not attached yet, while p1 is the real base Context.
     * Calling getApplicationContext(), getPackageName() or sendBroadcast() on
     * p0 before invoke-super can therefore fail and leave the agent offline.
     */
    public static final String ATTACH_BASE_CONTEXT_CALL =
            "    invoke-static {p1}, Lcom/yinetsu/inject/ModBootstrap;->start(Landroid/content/Context;)V\n";

    /**
     * The methods that are tried, in this order.
     *
     * <p>Every one of them is an instance method of an Activity or of an
     * Application, so p0 is the object itself and it is a Context.</p>
     */
    private static final String[] METHODS = {
            "onCreate(Landroid/os/Bundle;)V",
            "onCreate(Landroid/os/Bundle;Landroid/os/PersistableBundle;)V",
            "attachBaseContext(Landroid/content/Context;)V",
            "onStart()V",
            "onResume()V",
            "onPostCreate(Landroid/os/Bundle;)V",
            "onNewIntent(Landroid/content/Intent;)V",
            "onRestoreInstanceState(Landroid/os/Bundle;)V",
            "onWindowFocusChanged(Z)V"};

    private LauncherHook() {
    }

    /** The outcome of a hook. */
    public static final class Result {
        /** True when the hook is in the smali. */
        public final boolean hooked;
        /** The class that was hooked. */
        public final String className;
        /** The method that was hooked. */
        public final String method;
        /** Why nothing could be hooked. */
        public final String reason;

        Result(boolean hooked, String className, String method, String reason) {
            this.hooked = hooked;
            this.className = className;
            this.method = method;
            this.reason = reason;
        }

        @Override public String toString() {
            if (hooked) return "hooked " + className + "." + method;
            return "not hooked: " + reason;
        }
    }

    /** Where the call is put into the smali. */
    private static final class HookPoint {
        final int index;
        final String method;

        HookPoint(int index, String method) {
            this.index = index;
            this.method = method;
        }
    }

    /**
     * Hooks the launcher of the target, or the Application when the launcher
     * has nothing to hook.
     *
     * @param smaliDirs the rebuilt smali folders of the target
     * @param launcherClass the launcher activity, may be null
     * @param applicationClass the Application class, may be null
     */
    public static Result hook(List<File> smaliDirs, String launcherClass, String applicationClass)
            throws IOException {
        List<String> order = new ArrayList<String>();
        if (launcherClass != null && launcherClass.length() > 0) order.add(launcherClass);
        if (applicationClass != null && applicationClass.length() > 0
                && !order.contains(applicationClass)) {
            order.add(applicationClass);
        }
        StringBuilder reason = new StringBuilder();
        for (String className : order) {
            Result result = hookClass(smaliDirs, className);
            if (result.hooked) return result;
            if (reason.length() > 0) reason.append(" • ");
            reason.append(result.reason);
        }
        if (reason.length() == 0) {
            reason.append("the manifest has no launcher activity");
        }
        return new Result(false, null, null, reason.toString());
    }

    /**
     * Hooks one class.
     *
     * @return the result, with the reason when the class has no hookable
     *         method or is not part of the rebuilt dex files
     */
    public static Result hookClass(List<File> smaliDirs, String className) throws IOException {
        if (className == null || className.length() == 0) {
            return new Result(false, null, null, "no class to hook");
        }
        File file = find(smaliDirs, className);
        if (file == null) {
            return new Result(false, className, null,
                    className + " is not in the rebuilt dex files");
        }
        String source = readText(file);
        String hooked = hookSource(source);
        if (hooked == null) {
            return new Result(false, className, null,
                    className + " has no hookable method");
        }
        writeText(file, hooked);
        return new Result(true, className, pointName(source), null);
    }

    /**
     * Inserts the hook into already rendered smali text.
     *
     * <p>The surgical dex rewriter renders single classes and needs the same
     * insert the file based hook does. Returns the hooked text, or null when
     * the class has no hookable method.</p>
     */
    public static String hookSource(String source) {
        HookPoint point = findHookPoint(source);
        if (point == null) return null;
        String call = "attachBaseContext".equals(point.method)
                ? ATTACH_BASE_CONTEXT_CALL : CALL;
        return source.substring(0, point.index) + call + source.substring(point.index);
    }

    /** True when the rendered text of a class has a hookable method. */
    public static boolean hookable(String source) {
        return findHookPoint(source) != null;
    }

    /** The method the hook went into, null when the text has none. */
    public static String hookMethodName(String source) {
        HookPoint point = findHookPoint(source);
        return point == null ? null : point.method;
    }

    /** The name of the first hookable method of the text, null when none. */
    private static String pointName(String source) {
        HookPoint point = findHookPoint(source);
        return point == null ? null : point.method;
    }

    /**
     * Removes the hook of an earlier patch.
     *
     * <p>A target that is patched again carries the old call, and smali refuses
     * a class with the same call twice: the old hook has to go before the new
     * one is put in.</p>
     *
     * @return true when a hook was removed
     */
    public static boolean strip(List<File> smaliDirs, String className) throws IOException {
        if (className == null || className.length() == 0) return false;
        File file = find(smaliDirs, className);
        if (file == null) return false;
        String stripped = stripSource(readText(file));
        if (stripped == null) return false;
        writeText(file, stripped);
        return true;
    }

    /**
     * Removes the hook of an earlier patch from rendered smali text.
     *
     * <p>Removes both the legacy p0 hook and the attachBaseContext-safe p1
     * hook. Returns the stripped text, or null when nothing changed.</p>
     */
    public static String stripSource(String source) {
        if (source == null || !source.contains("Lcom/yinetsu/inject/")) return null;
        String stripped = source.replaceAll(
                "(?m)^[ \\t]*invoke-static \\{p[01]\\}, "
                        + "Lcom/yinetsu/inject/ModBootstrap;->start"
                        + "\\(Landroid/content/Context;\\)V\\r?\\n", "");
        return stripped.equals(source) ? null : stripped;
    }

    /** The smali file of a class, null when it is not in the rebuilt dex. */
    private static File find(List<File> smaliDirs, String className) {
        if (smaliDirs == null || className == null) return null;
        String relative = className.replace('.', '/') + ".smali";
        for (File dir : smaliDirs) {
            if (dir == null) continue;
            File file = new File(dir, relative);
            if (file.isFile()) return file;
        }
        return null;
    }

    /**
     * Finds the place where the call is put into the smali.
     *
     * <p>The search walks the methods of the class and takes the first one
     * that is an instance method of the list. The call goes right behind the
     * register line of that method, so the registers of the method are already
     * known and p0 is the object itself.</p>
     */
    private static HookPoint findHookPoint(String source) {
        if (source == null) return null;
        String[] lines = source.split("\n", -1);
        int[] starts = new int[lines.length + 1];
        for (int index = 0; index < lines.length; index++) {
            starts[index + 1] = starts[index] + lines[index].length() + 1;
        }
        for (int index = 0; index < lines.length; index++) {
            String trimmed = lines[index].trim();
            if (!trimmed.startsWith(".method ")) continue;
            String signature = trimmed.substring(".method ".length()).trim();
            if (!isHookable(signature)) continue;
            // The body of the method ends at its ".end method".
            int end = lines.length;
            for (int scan = index + 1; scan < lines.length; scan++) {
                if (lines[scan].trim().startsWith(".end method")) {
                    end = scan;
                    break;
                }
            }
            for (int scan = index; scan < end; scan++) {
                String candidate = lines[scan].trim();
                if (candidate.startsWith(".registers ") || candidate.startsWith(".locals ")) {
                    int insert = starts[scan + 1];
                    if (insert > source.length()) insert = source.length();
                    return new HookPoint(insert, methodName(signature));
                }
            }
        }
        return null;
    }

    /**
     * True when the signature of a method is one of the hookable ones.
     *
     * <p>A static method has no "this": p0 would be its first argument and the
     * payload would get the wrong object, so a static method is never hooked.</p>
     */
    private static boolean isHookable(String signature) {
        if (signature == null || signature.length() == 0) return false;
        String[] parts = signature.split("\\s+");
        if (parts.length == 0) return false;
        for (int index = 0; index < parts.length - 1; index++) {
            if ("static".equals(parts[index])) return false;
        }
        String head = parts[parts.length - 1];
        for (int index = 0; index < METHODS.length; index++) {
            if (METHODS[index].equals(head)) return true;
        }
        return false;
    }

    /** The name of the method of a signature. */
    private static String methodName(String signature) {
        String[] parts = signature.split("\\s+");
        if (parts.length == 0) return signature;
        String head = parts[parts.length - 1];
        int bracket = head.indexOf('(');
        return bracket < 0 ? head : head.substring(0, bracket);
    }

    /** Reads a text file. */
    static String readText(File file) throws IOException {
        InputStream input = new FileInputStream(file);
        try {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream((int) Math.max(64L, file.length()));
            byte[] chunk = new byte[16384];
            int read;
            while ((read = input.read(chunk)) > 0) buffer.write(chunk, 0, read);
            return new String(buffer.toByteArray(), "UTF-8");
        } finally {
            input.close();
        }
    }

    /** Writes a text file. */
    static void writeText(File file, String text) throws IOException {
        OutputStream output = new FileOutputStream(file);
        try {
            output.write(text.getBytes("UTF-8"));
        } finally {
            output.close();
        }
    }
}
