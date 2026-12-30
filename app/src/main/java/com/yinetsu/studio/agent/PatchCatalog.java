package com.yinetsu.studio.agent;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.drawable.Drawable;

import com.yinetsu.studio.patch.AxmlReader;
import com.yinetsu.studio.workspace.Workspace;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The list of patched targets.
 *
 * Three sources are merged:
 *
 *   1. the APKs the patcher stored in the YINETSU WORKSPACE
 *   2. the packages a previous device scan already found
 *   3. the agents that are talking to the Guardian app right now
 *
 * An app is ACTIVE when its agent is connected, otherwise INACTIVE. A patched
 * APK that is not installed yet stays INACTIVE and offers the INSTALL button.
 *
 * load() is the fast path: it only opens the packages it already knows, so the
 * list appears instantly. scanInstalled() walks the whole device in the
 * background and feeds the cache for the next time.
 */
public final class PatchCatalog {

    public static final class Target {
        public String packageName = "";
        public String label = "";
        public Drawable icon;
        public boolean installed;
        public boolean connected;
        /** True when the build carries the agent marker, false for legacy builds. */
        public boolean agentBuild;
        /** Installed APK of the patched app, null when it is not installed yet. */
        public File installedApk;
        /** Patched APK parked in the YINETSU WORKSPACE, null when unknown. */
        public File workspaceApk;
        public long sizeBytes;
        /**
         * The split APKs the install is made of, empty for a monolithic
         * package. A Play Store game keeps its native libraries here, so the
         * engine needs the list to merge them into the patched base.
         */
        public final java.util.List<File> splitApks = new java.util.ArrayList<>();

        /** True when the installed build is a split install. */
        public boolean hasSplits() {
            return !splitApks.isEmpty();
        }

        /** True when a patched APK is waiting to be installed. */
        public boolean installable() {
            return workspaceApk != null && workspaceApk.isFile();
        }
    }

    private PatchCatalog() {
    }

    /**
     * Fast catalog. Opens only the packages the Guardian app already knows about,
     * so it returns in milliseconds.
     *
     * @param connected packages whose agent is currently talking to the Guardian app
     */
    public static List<Target> load(Context context, Set<String> connected) {
        long started = System.currentTimeMillis();
        Map<String, Target> byPackage = new LinkedHashMap<>();
        PackageManager manager = context.getPackageManager();
        final String self = context.getPackageName();

        // 1. Patched APKs parked in the workspace: these are the packages the
        //    Guardian patched itself, so they are the common case.
        Set<String> candidates = new LinkedHashSet<>();
        List<File> workspace = new ArrayList<>();
        try {
            workspace = Workspace.listPatchedApks();
        } catch (Throwable ignored) {
        }
        for (File apk : workspace) {
            String packageName = readPackage(apk);
            if (packageName == null || packageName.length() == 0) continue;
            if (packageName.equals(self)) continue;
            if (AgentProbe.classify(apk) == AgentProbe.NONE) continue;
            candidates.add(packageName);
            Target target = byPackage.get(packageName);
            if (target == null) {
                target = new Target();
                target.packageName = packageName;
                byPackage.put(packageName, target);
            }
            target.workspaceApk = apk;
            target.sizeBytes = apk.length();
            target.label = prettyName(apk.getName(), packageName);
            if (AgentProbe.classify(apk) == AgentProbe.AGENT) target.agentBuild = true;
        }

        // 2. Packages a previous device scan found.
        for (String packageName : TargetCache.load(context)) {
            if (!packageName.equals(self)) candidates.add(packageName);
        }

        // 3. Agents that are talking to the Guardian app right now.
        if (connected != null) {
            for (String packageName : connected) {
                if (packageName == null || packageName.length() == 0) continue;
                if (packageName.equals(self)) continue;
                candidates.add(packageName);
            }
        }

        // 4. Resolve the candidates against the installed packages.
        for (String packageName : candidates) {
            Target target = byPackage.get(packageName);
            if (target == null) {
                target = new Target();
                target.packageName = packageName;
                byPackage.put(packageName, target);
            }
            try {
                ApplicationInfo info = manager.getApplicationInfo(packageName, 0);
                int kind = AgentProbe.classify(new File(info.sourceDir));
                if (kind != AgentProbe.NONE) {
                    target.installed = true;
                    target.installedApk = new File(info.sourceDir);
                    target.sizeBytes = target.installedApk.length();
                    if (kind == AgentProbe.AGENT) target.agentBuild = true;
                    // A Play Store game is a base plus splits and the engine
                    // has to merge the native libraries of the splits into the
                    // patched base. The lookup is silent and forgettable, so
                    // the splits are collected here while the info is at hand.
                    collectSplits(target, info);
                    try {
                        target.label = manager.getApplicationLabel(info).toString();
                    } catch (Throwable ignored) {
                    }
                    try {
                        target.icon = manager.getApplicationIcon(info);
                    } catch (Throwable ignored) {
                    }
                }
            } catch (Throwable ignored) {
            }
            if (target.label == null || target.label.length() == 0) target.label = packageName;
            if (connected != null && connected.contains(packageName)) target.connected = true;
        }

        List<Target> result = new ArrayList<>(byPackage.values());
        android.util.Log.i("YinetsuCatalog", "fast targets=" + result.size()
                + " ms=" + (System.currentTimeMillis() - started));
        return sort(result);
    }

    /**
     * Walks every installed package and remembers the patched ones. This is the
     * slow path: it opens the ZIP directory of every APK on the device, so it
     * only runs in the background.
     */
    public static List<String> scanInstalled(Context context) {
        long started = System.currentTimeMillis();
        List<String> found = new ArrayList<>();
        PackageManager manager = context.getPackageManager();
        String self = context.getPackageName();
        try {
            List<ApplicationInfo> installed = manager.getInstalledApplications(0);
            android.util.Log.i("YinetsuCatalog", "device packages=" + installed.size());
            for (ApplicationInfo info : installed) {
                if (info.packageName.equals(self)) continue;
                if (AgentProbe.classify(new File(info.sourceDir)) == AgentProbe.NONE) continue;
                found.add(info.packageName);
            }
        } catch (Throwable ignored) {
        }
        TargetCache.save(context, found);
        android.util.Log.i("YinetsuCatalog", "device scan patched=" + found.size()
                + " ms=" + (System.currentTimeMillis() - started));
        return found;
    }

    /**
     * Fills {@link Target#splitApks} from the installed package.
     *
     * <p>The base APK of a split install never carries the ABI libraries, so
     * without this list the engine patches the base alone and the patched
     * package dies on the missing native library at start.</p>
     */
    private static void collectSplits(Target target, ApplicationInfo info) {
        if (target == null || info == null) return;
        try {
            if (info.splitSourceDirs == null) return;
            for (String path : info.splitSourceDirs) {
                if (path == null || path.length() == 0) continue;
                File split = new File(path);
                if (split.isFile() && !target.splitApks.contains(split)) {
                    target.splitApks.add(split);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /** Connected targets first, then installed ones, then alphabetical. */
    private static List<Target> sort(List<Target> result) {        Collections.sort(result, (left, right) -> {
            if (left.connected != right.connected) return left.connected ? -1 : 1;
            if (left.installed != right.installed) return left.installed ? -1 : 1;
            return left.label.compareToIgnoreCase(right.label);
        });
        return result;
    }

    /** Reads the package name straight out of the binary manifest. */
    private static String readPackage(File apk) {
        try {
            AxmlReader manifest = AxmlReader.read(apk);
            return manifest.packageName();
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Turns "Retro World com.game Yinetsu.apk" into "Retro World". */
    private static String prettyName(String fileName, String packageName) {
        String name = fileName;
        if (name.toLowerCase(Locale.US).endsWith(".apk")) {
            name = name.substring(0, name.length() - 4);
        }
        int marker = name.lastIndexOf(" Yinetsu");
        if (marker > 0) name = name.substring(0, marker);
        if (packageName != null && packageName.length() > 0) {
            String suffix = " " + packageName;
            if (name.endsWith(suffix)) name = name.substring(0, name.length() - suffix.length());
        }
        name = name.trim();
        return name.length() == 0 ? packageName : name;
    }
}
