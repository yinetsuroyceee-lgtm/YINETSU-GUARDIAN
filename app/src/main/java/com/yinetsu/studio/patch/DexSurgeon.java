package com.yinetsu.studio.patch;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Surgical dex rewrite: dexlib2 in, dexlib2 out, only the classes that really
 * change are rendered to smali and parsed back.
 *
 * <p>The full path disassembles every class of a touched dex into smali text,
 * walks every file with the rewriters and reassembles the whole dex with the
 * smali parser. On a phone that is the stage the patch spends most of its time
 * in: a 20 MB classes.dex means thirty thousand smali files, one ANTLR parse
 * per file and a full re-intern of every class, all of it for a rewrite that
 * touches a handful of classes.</p>
 *
 * <p>This class answers which classes the rewriters can possibly touch from
 * the raw dex tables (the same tables {@link DexScanner} reads) and renders
 * ONLY those classes. The rendered text goes through the exact same rewriters
 * the full path uses — {@link SignatureCallRewriter}, {@link PlayWallGuard},
 * {@link AdStripper} and {@link LauncherHook} — so the result is the same text
 * the full path would have written, minus the thirty thousand untouched
 * files. The dex is then written back with dexlib2 directly.</p>
 *
 * <p>The flag sets are supersets of what the rewriters can change:</p>
 * <ul>
 *   <li>identity — every class whose code invokes a PackageManager signature
 *       lookup (getPackageInfo, getInstallerPackageName, getInstallSourceInfo);
 *       the same call sites {@link SignatureCallRewriter} matches;</li>
 *   <li>play wall — every class that is or references {@code com/pairip/}
 *       code (method, field, type or const-string); PlayWallGuard only
 *       changes files whose text mentions pairip;</li>
 *   <li>ads — every class of a known ad SDK; AdStripper rewrites nothing
 *       outside of them;</li>
 *   <li>hook — the launcher/Application classes passed in by the engine,
 *       plus the strip of an old hook from a previous patch;</li>
 *   <li>payload strip — every {@code com/yinetsu/**} class of an earlier
 *       patch is dropped from the dex on request.</li>
 * </ul>
 *
 * <p>Every failure is contained: any reflection, parse or write problem makes
 * the rewrite report failure and the engine falls back to the full smali
 * path, so this class can never make a patch worse than it was.</p>
 *
 * <p>The class is pure Java on purpose: the host regression tests drive it
 * through the same reflection surface the phone uses.</p>
 */
public final class DexSurgeon {

    /** What the engine asks this rewrite to do. */
    public static final class Plan {
        /** Redirect the PackageManager signature lookups to the spoof. */
        public boolean spoofIdentity;
        /** Take the ad entry points out. */
        public boolean removeAds;
        /** Drop the {@code com/yinetsu/**} classes of an earlier patch. */
        public boolean stripPayload;
        /** Java names whose old hook text is removed first (launcher, application). */
        public final Set<String> hookStripClasses = new HashSet<>();
        /** Java name that receives the hook, null when this dex is not the hook dex. */
        public String hookInsertClass;
    }

    /** What the rewrite did. */
    public static final class Result {
        /** True when the dex was written to the output file. */
        public boolean success;
        /** Why the rewrite failed, null on success. The engine falls back. */
        public String failureReason;
        /** True when no class changed and no class was stripped: the engine
         *  can reuse the original dex instead of the rewritten one. */
        public boolean noChanges;
        /** Classes rendered to smali and parsed back. */
        public int classesRewritten;
        /** {@code com/yinetsu/**} classes dropped from the dex. */
        public int classesStripped;
        /** Classes that stayed byte identical. */
        public int classCount;
        /** Classes whose rewrite was skipped: render or parse failed. The
         *  original class stays, the rest of the dex is still rewritten. */
        public int classesSkipped;
        /** The first skip reason, null when nothing was skipped. */
        public String firstSkip;
        /** Redirected signature call sites. */
        public int identityCallSites;
        /** Taken out Play Store wall methods. */
        public int wallMethods;
        /** Taken out ad entry points. */
        public int adsMethods;
        /** The class the hook went into, null when this dex carries no hook. */
        public String hookClass;
        /** The method the hook went into. */
        public String hookMethod;
        /** Measured wall time of the rewrite, milliseconds. */
        public long elapsedMs;

        Result fail(String reason) {
            success = false;
            failureReason = reason;
            return this;
        }
    }

    private static final String PAIRIP_PREFIX = "Lcom/pairip/";
    private static final String PAYLOAD_PREFIX = "Lcom/yinetsu/";
    private static final String PACKAGE_MANAGER = "Landroid/content/pm/PackageManager;";

    private DexSurgeon() {
    }

    /**
     * Renders the smali text of one class of a dex.
     *
     * <p>The engine uses it for the hook precheck: the hook target is decided
     * from the REAL rendered text of the launcher and the Application, so the
     * preference (launcher first, then Application) is kept without guessing.</p>
     *
     * @return the smali text, null when the class is missing or unreadable
     */
    public static String renderClass(File dex, String descriptor, ClassLoader loader,
                                     File workDir) {
        try {
            Object opcodes = opcodes(loader);
            Object dexFile = loadDex(loader, opcodes, dex);
            Object classDef = findClass(dexFile, descriptor);
            if (classDef == null) return null;
            File renderDir = new File(workDir, "render-" + System.nanoTime());
            renderDir.mkdirs();
            try {
                render(loader, opcodes, classDef, renderDir);
                File smali = singleSmali(renderDir);
                if (smali == null) return null;
                return readText(smali);
            } finally {
                deleteTree(renderDir);
            }
        } catch (Throwable failure) {
            return null;
        }
    }

    /**
     * Rewrites one dex with the surgical path.
     *
     * @param in the dex of the target
     * @param out the rewritten dex; only written when something changed
     * @param plan what the engine asks for
     * @param loader the patch library class loader (dexlib2, baksmali, smali)
     * @param workDir folder for the temporary render and assemble files
     */
    public static Result rewrite(File in, File out, Plan plan, ClassLoader loader,
                                 File workDir) {
        long started = System.currentTimeMillis();
        Result result = new Result();
        try {
            byte[] data = DexScanner.readAll(in);
            if (data.length < 112 || data[0] != 'd' || data[1] != 'e' || data[2] != 'x') {
                return result.fail("not a dex file");
            }
            Flags flags = scanFlags(data, plan);
            Object opcodes = opcodes(loader);
            Object dexFile = loadDex(loader, opcodes, in);

            Class<?> dexInterface = loader.loadClass("org.jf.dexlib2.iface.DexFile");
            Class<?> classDefInterface = loader.loadClass("org.jf.dexlib2.iface.ClassDef");
            Method getType = classDefInterface.getMethod("getType");

            java.util.Collection<Object> classes = classesOf(dexFile);
            List<Object> kept = new ArrayList<>();
            SignatureCallRewriter.Result identity = new SignatureCallRewriter.Result();
            PlayWallGuard.Result wall = new PlayWallGuard.Result();
            AdStripper.Result ads = new AdStripper.Result();
            String hookDescriptor = plan.hookInsertClass == null ? null
                    : "L" + plan.hookInsertClass.replace('.', '/') + ";";
            Set<String> hookStrip = new HashSet<>();
            for (String name : plan.hookStripClasses) {
                hookStrip.add("L" + name.replace('.', '/') + ";");
            }

            for (Object classDef : classes) {
                String descriptor = (String) getType.invoke(classDef);
                if (plan.stripPayload && descriptor.startsWith(PAYLOAD_PREFIX)) {
                    result.classesStripped++;
                    continue;
                }
                boolean wanted = flags.pairip.contains(descriptor)
                        || flags.adClasses.contains(descriptor)
                        || hookStrip.contains(descriptor)
                        || descriptor.equals(hookDescriptor)
                        || (plan.spoofIdentity && flags.identity.contains(descriptor));
                if (!wanted) {
                    kept.add(classDef);
                    result.classCount++;
                    continue;
                }
                String rendered = renderText(loader, opcodes, classDef, workDir);
                if (rendered == null) {
                    if (descriptor.equals(hookDescriptor)) {
                        return result.fail("render failed for " + descriptor);
                    }
                    // One class the renderer cannot carry must not throw the
                    // whole dex back to the full path: the class stays as it
                    // is, everything around it is still rewritten.
                    result.classesSkipped++;
                    if (result.firstSkip == null) {
                        result.firstSkip = "render failed for " + descriptor;
                    }
                    kept.add(classDef);
                    result.classCount++;
                    continue;
                }
                String text = rendered;
                if (hookStrip.contains(descriptor)) {
                    String stripped = LauncherHook.stripSource(text);
                    if (stripped != null) text = stripped;
                }
                if (plan.spoofIdentity) {
                    text = SignatureCallRewriter.rewriteSource(text, identity);
                }
                text = PlayWallGuard.rewriteSource(text, wall);
                if (plan.removeAds) {
                    text = AdStripper.rewriteSource(text, ads);
                }
                if (descriptor.equals(hookDescriptor)) {
                    String hooked = LauncherHook.hookSource(text);
                    if (hooked != null) {
                        text = hooked;
                        result.hookClass = plan.hookInsertClass;
                        result.hookMethod = LauncherHook.hookMethodName(rendered);
                    }
                }
                if (text.equals(rendered)) {
                    kept.add(classDef);
                    result.classCount++;
                    continue;
                }
                Object reparsed = parseClass(loader, opcodes, descriptor, text, workDir);
                if (reparsed == null) {
                    if (descriptor.equals(hookDescriptor)) {
                        return result.fail("parse failed for " + descriptor);
                    }
                    result.classesSkipped++;
                    if (result.firstSkip == null) {
                        result.firstSkip = "parse failed for " + descriptor;
                    }
                    kept.add(classDef);
                    result.classCount++;
                    continue;
                }
                kept.add(reparsed);
                result.classCount++;
                result.classesRewritten++;
            }

            boolean hookDone = result.hookClass != null;
            boolean nothing = result.classesRewritten == 0 && result.classesStripped == 0
                    && !hookDone && identity.callSites == 0 && wall.methods == 0
                    && ads.methods == 0;
            if (nothing) {
                result.noChanges = true;
                result.success = true;
                result.elapsedMs = System.currentTimeMillis() - started;
                return result;
            }
            if (hookDescriptor != null && !hookDone) {
                // The engine relies on the hook: a dex that was chosen as the
                // hook dex must not silently end without one.
                return result.fail("hook class was rendered but not hooked");
            }

            Class<?> immutableDex = loader.loadClass("org.jf.dexlib2.immutable.ImmutableDexFile");
            Object rewritten = immutableDex
                    .getConstructor(loader.loadClass("org.jf.dexlib2.Opcodes"),
                            java.util.Collection.class)
                    .newInstance(opcodes, kept);
            Class<?> factory = loader.loadClass("org.jf.dexlib2.DexFileFactory");
            factory.getMethod("writeDexFile", String.class, dexInterface)
                    .invoke(null, out.getAbsolutePath(), rewritten);

            result.identityCallSites = identity.callSites;
            result.wallMethods = wall.methods;
            result.adsMethods = ads.methods;
            result.success = true;
            result.elapsedMs = System.currentTimeMillis() - started;
            return result;
        } catch (Throwable failure) {
            return result.fail(String.valueOf(failure));
        }
    }

    /* ------------------------------------------------------------ flags */

    /* --------------------------------------------------- assemble salvage */

    /** What the universal assemble salvage did. */
    public static final class Salvage {
        /** True when the dex was written to the output file. */
        public boolean ok;
        /** Why the salvage failed, null on success. */
        public String failureReason;
        /** Classes re-assembled from the smali tree and swapped into the dex. */
        public int classesReplaced;
        /** Classes whose smali text does not assemble: the original stays. */
        public int classesSkipped;
        /** Classes that never left the original dex. */
        public int classesKept;
        /** The first skipped classes, for the log. */
        public final List<String> skipped = new ArrayList<>();

        Salvage fail(String reason) {
            ok = false;
            failureReason = reason;
            return this;
        }
    }

    /**
     * The universal assemble fallback: a smali tree one class kills.
     *
     * <p>The full path renders a whole dex to smali and assembles the tree
     * with the smali parser. One class whose text the parser refuses (a
     * construct the round trip lost, a pathological register wide jump) used
     * to abort the whole patch with "smali failed". This class rebuilds the
     * dex anyway: the tree is assembled in chunks, a chunk that fails is
     * split again down to single classes, and every class that assembles is
     * swapped into the ORIGINAL dex with dexlib2 — exactly the operation the
     * surgical path performs. The classes that do not assemble keep their
     * original code, so the app installs and runs; only their rewrite is
     * missing.</p>
     *
     * @param originalDex the untouched dex the smali tree came from, null
     *                    when unknown (the output is then built from the
     *                    assembled classes alone)
     * @param smaliDir the disassembled (and rewritten) tree of that dex
     * @param outDex the rebuilt dex; written on success
     * @param loader the patch library class loader (dexlib2, smali)
     * @param workDir folder for the temporary chunk dexes, deleted afterwards
     * @param jobs smali worker count per chunk
     */
    public static Salvage salvage(File originalDex, File smaliDir, File outDex,
                                  ClassLoader loader, File workDir, int jobs) {
        Salvage salvage = new Salvage();
        try {
            List<File> files = new ArrayList<>();
            collect(smaliDir, files);
            if (files.isEmpty()) return salvage.fail("the smali tree holds no class");
            Collections.sort(files);

            File chunkDir = new File(workDir, "chunks-" + System.nanoTime());
            chunkDir.mkdirs();
            List<File> goodDexes = new ArrayList<>();
            List<File> skippedFiles = new ArrayList<>();
            // A bounded budget: a tree where almost nothing assembles is not
            // a salvage case any more, it is a broken input. The budget keeps
            // the worst case a few seconds instead of minutes of single class
            // attempts.
            int[] budget = {256};
            int chunkSize = Math.max(64, (files.size() + 15) / 16);
            try {
                bisectAssemble(loader, new ArrayList<>(files), chunkSize, chunkDir,
                        jobs, goodDexes, skippedFiles, budget);
            } finally {
                // The chunk dexes have to live until the swap below read them,
                // the folder itself is deleted after the write.
            }
            if (goodDexes.isEmpty()) {
                deleteTree(chunkDir);
                return salvage.fail("no class of the tree assembles");
            }

            Object opcodes = opcodes(loader);
            Class<?> classDefInterface = loader.loadClass("org.jf.dexlib2.iface.ClassDef");
            Method getType = classDefInterface.getMethod("getType");
            Map<String, Object> replacements = new LinkedHashMap<>();
            for (File good : goodDexes) {
                Object dex = loadDex(loader, opcodes, good);
                for (Object classDef : classesOf(dex)) {
                    replacements.put((String) getType.invoke(classDef), classDef);
                }
            }
            if (replacements.isEmpty()) {
                deleteTree(chunkDir);
                return salvage.fail("the assembled chunks hold no class");
            }

            List<Object> kept = new ArrayList<>();
            Object original = null;
            if (originalDex != null && originalDex.isFile()) {
                try {
                    original = loadDex(loader, opcodes, originalDex);
                } catch (Throwable ignored) {
                    original = null;
                }
            }
            if (original != null) {
                for (Object classDef : classesOf(original)) {
                    String descriptor = (String) getType.invoke(classDef);
                    Object replacement = replacements.remove(descriptor);
                    if (replacement != null) {
                        kept.add(replacement);
                        salvage.classesReplaced++;
                    } else {
                        kept.add(classDef);
                        salvage.classesKept++;
                    }
                }
            }
            // Classes the smali tree holds and the original dex does not
            // (brand new classes of a rewrite) join at the end.
            for (Object classDef : replacements.values()) {
                kept.add(classDef);
                salvage.classesReplaced++;
            }
            salvage.classesSkipped = skippedFiles.size();
            for (File skipped : skippedFiles) {
                if (salvage.skipped.size() >= 8) break;
                salvage.skipped.add(descriptorOf(smaliDir, skipped));
            }

            Class<?> immutableDex = loader.loadClass("org.jf.dexlib2.immutable.ImmutableDexFile");
            Object rewritten = immutableDex
                    .getConstructor(loader.loadClass("org.jf.dexlib2.Opcodes"),
                            java.util.Collection.class)
                    .newInstance(opcodes, kept);
            Class<?> dexInterface = loader.loadClass("org.jf.dexlib2.iface.DexFile");
            Class<?> factory = loader.loadClass("org.jf.dexlib2.DexFileFactory");
            try {
                factory.getMethod("writeDexFile", String.class, dexInterface)
                        .invoke(null, outDex.getAbsolutePath(), rewritten);
            } finally {
                deleteTree(chunkDir);
            }
            if (!outDex.isFile() || outDex.length() == 0) {
                return salvage.fail("the salvaged dex was not written");
            }
            salvage.ok = true;
            return salvage;
        } catch (Throwable failure) {
            return salvage.fail(String.valueOf(failure));
        }
    }

    /**
     * Assembles the file list in chunks; a failing chunk is split again down
     * to single classes, a single class that fails is dropped.
     */
    private static void bisectAssemble(ClassLoader loader, List<File> files, int chunkSize,
                                       File chunkDir, int jobs, List<File> goodDexes,
                                       List<File> skippedFiles, int[] budget) {
        if (files.isEmpty()) return;
        if (files.size() == 1) {
            File dex = assembleOne(loader, files, new File(chunkDir,
                    "chunk-" + System.nanoTime() + ".dex"), jobs);
            if (dex != null) {
                goodDexes.add(dex);
            } else {
                skippedFiles.add(files.get(0));
                budget[0]--;
            }
            return;
        }
        if (files.size() <= chunkSize) {
            File dex = assembleOne(loader, files, new File(chunkDir,
                    "chunk-" + System.nanoTime() + ".dex"), jobs);
            if (dex != null) {
                goodDexes.add(dex);
                return;
            }
        }
        if (budget[0] <= 0) return;
        int middle = files.size() / 2;
        bisectAssemble(loader, new ArrayList<>(files.subList(0, middle)), chunkSize,
                chunkDir, jobs, goodDexes, skippedFiles, budget);
        bisectAssemble(loader, new ArrayList<>(files.subList(middle, files.size())), chunkSize,
                chunkDir, jobs, goodDexes, skippedFiles, budget);
    }

    /** Assembles the given smali files into one dex, null when it fails. */
    private static File assembleOne(ClassLoader loader, List<File> files, File outDex,
                                    int jobs) {
        try {
            Class<?> optionsClass = loader.loadClass("org.jf.smali.SmaliOptions");
            Object options = optionsClass.newInstance();
            optionsClass.getField("apiLevel").setInt(options, 23);
            optionsClass.getField("jobs").setInt(options, Math.max(1, jobs));
            optionsClass.getField("outputDexFile").set(options, outDex.getAbsolutePath());
            if (outDex.exists()) outDex.delete();
            List<String> inputs = new ArrayList<>();
            for (File file : files) inputs.add(file.getAbsolutePath());
            Class<?> smaliClass = loader.loadClass("org.jf.smali.Smali");
            Method assemble = smaliClass.getMethod("assemble", optionsClass, List.class);
            Object ok = assemble.invoke(null, options, inputs);
            if (!Boolean.TRUE.equals(ok) || !outDex.isFile()) return null;
            return outDex;
        } catch (Throwable failure) {
            if (outDex.exists()) outDex.delete();
            return null;
        }
    }

    /** The descriptor of a smali file inside the tree, for the log. */
    private static String descriptorOf(File smaliDir, File file) {
        String base = smaliDir.getAbsolutePath();
        String path = file.getAbsolutePath();
        String relative = path.startsWith(base) && path.length() > base.length()
                ? path.substring(base.length() + 1) : file.getName();
        if (relative.endsWith(".smali")) relative = relative.substring(0,
                relative.length() - ".smali".length());
        return "L" + relative.replace(File.separatorChar, '/') + ";";
    }

    /** The per class rewrite flags, read from the raw dex tables. */
    private static final class Flags {
        final Set<String> identity = new HashSet<>();
        final Set<String> pairip = new HashSet<>();
        final Set<String> adClasses = new HashSet<>();
    }

    /**
     * Walks the raw tables and names the classes the rewriters can change.
     *
     * <p>The walk mirrors {@link DexScanner}: method, field, string and type
     * ids are resolved from the header offsets and the code of every class is
     * read for the references that matter. A hundred megabytes of dex is a few
     * hundred milliseconds here.</p>
     */
    private static Flags scanFlags(byte[] data, Plan plan) {
        Flags flags = new Flags();
        final int stringIdsSize = DexScanner.readInt(data, 0x38);
        final int stringIdsOff = DexScanner.readInt(data, 0x3C);
        final int typeIdsSize = DexScanner.readInt(data, 0x40);
        final int typeIdsOff = DexScanner.readInt(data, 0x44);
        final int fieldIdsSize = DexScanner.readInt(data, 0x50);
        final int fieldIdsOff = DexScanner.readInt(data, 0x54);
        final int methodIdsSize = DexScanner.readInt(data, 0x58);
        final int methodIdsOff = DexScanner.readInt(data, 0x5C);
        final int classDefsSize = DexScanner.readInt(data, 0x60);
        final int classDefsOff = DexScanner.readInt(data, 0x64);

        // The method ids of the signature lookups and of the pairip code.
        Set<Integer> pmMethods = new HashSet<>();
        Set<Integer> pairipMethods = new HashSet<>();
        for (int index = 0; index < methodIdsSize; index++) {
            int base = methodIdsOff + index * 8;
            if (base + 8 > data.length) break;
            String owner = DexScanner.typeDescriptor(data, stringIdsOff, typeIdsOff, typeIdsSize,
                    DexScanner.readShort(data, base));
            if (owner == null) continue;
            if (PACKAGE_MANAGER.equals(owner)) {
                String name = DexScanner.stringAt(data, stringIdsOff,
                        DexScanner.readInt(data, base + 4));
                if ("getPackageInfo".equals(name) || "getInstallerPackageName".equals(name)
                        || "getInstallSourceInfo".equals(name)) {
                    pmMethods.add(index);
                }
            } else if (owner.startsWith(PAIRIP_PREFIX)) {
                pairipMethods.add(index);
            }
        }
        // The field ids of the pairip code.
        Set<Integer> pairipFields = new HashSet<>();
        for (int index = 0; index < fieldIdsSize; index++) {
            int base = fieldIdsOff + index * 8;
            if (base + 8 > data.length) break;
            String owner = DexScanner.typeDescriptor(data, stringIdsOff, typeIdsOff, typeIdsSize,
                    DexScanner.readShort(data, base));
            if (owner != null && owner.startsWith(PAIRIP_PREFIX)) pairipFields.add(index);
        }
        // The type ids of the pairip code.
        Set<Integer> pairipTypes = new HashSet<>();
        for (int index = 0; index < typeIdsSize; index++) {
            String descriptor = DexScanner.typeDescriptor(data, stringIdsOff, typeIdsOff,
                    typeIdsSize, index);
            if (descriptor != null && descriptor.startsWith(PAIRIP_PREFIX)) {
                pairipTypes.add(index);
            }
        }
        // The string ids that mention pairip.
        Set<Integer> pairipStrings = new HashSet<>();
        for (int index = 0; index < stringIdsSize; index++) {
            String value = DexScanner.stringAt(data, stringIdsOff, index);
            if (value != null && value.contains("com/pairip/")) pairipStrings.add(index);
        }

        // One walk over the classes: descriptor, super class, interfaces, code.
        for (int index = 0; index < classDefsSize; index++) {
            int base = classDefsOff + index * 32;
            if (base + 32 > data.length) break;
            String descriptor = DexScanner.typeDescriptor(data, stringIdsOff, typeIdsOff,
                    typeIdsSize, DexScanner.readInt(data, base));
            if (descriptor == null) continue;
            if (descriptor.startsWith(PAIRIP_PREFIX)) flags.pairip.add(descriptor);
            if (AdStripper.isAdSdkClass(descriptor)) flags.adClasses.add(descriptor);
            String superClass = DexScanner.typeDescriptor(data, stringIdsOff, typeIdsOff,
                    typeIdsSize, DexScanner.readInt(data, base + 8));
            if (superClass != null && superClass.startsWith(PAIRIP_PREFIX)) {
                flags.pairip.add(descriptor);
            }
            int interfacesOff = DexScanner.readInt(data, base + 12);
            if (collectInterfaces(data, interfacesOff, pairipTypes) && interfacesOff > 0
                    && interfacesOff < data.length) {
                flags.pairip.add(descriptor);
            }
            int classDataOff = DexScanner.readInt(data, base + 24);
            scanClassCode(data, classDataOff, descriptor, pmMethods, pairipMethods,
                    pairipFields, pairipTypes, pairipStrings, flags);
        }
        return flags;
    }

    /** True when the type list at the offset holds a pairip type. */
    private static boolean collectInterfaces(byte[] data, int offset, Set<Integer> pairipTypes) {
        if (offset <= 0 || offset + 4 > data.length) return false;
        int size = DexScanner.readInt(data, offset);
        if (size < 0 || offset + 4 + size * 2 > data.length) return false;
        for (int index = 0; index < size; index++) {
            int typeIdx = DexScanner.readShort(data, offset + 4 + index * 2);
            if (pairipTypes.contains(typeIdx)) return true;
        }
        return false;
    }

    /** Reads the methods of one class and collects its reference flags. */
    private static void scanClassCode(byte[] data, int classDataOff, String descriptor,
                                      Set<Integer> pmMethods, Set<Integer> pairipMethods,
                                      Set<Integer> pairipFields, Set<Integer> pairipTypes,
                                      Set<Integer> pairipStrings, Flags flags) {
        if (classDataOff <= 0 || classDataOff >= data.length) return;
        int cursor = classDataOff;
        int[] sizes = new int[4];
        for (int index = 0; index < 4; index++) {
            int[] value = new int[1];
            cursor = DexScanner.readUleb(data, cursor, value);
            if (cursor > data.length) return;
            sizes[index] = value[0];
        }
        int fieldIdx = 0;
        for (int index = 0; index < sizes[0] + sizes[1]; index++) {
            int[] value = new int[1];
            cursor = DexScanner.readUleb(data, cursor, value);
            fieldIdx += value[0];
            cursor = DexScanner.readUleb(data, cursor, value);
            if (cursor > data.length) return;
        }
        int methodIdx = 0;
        for (int index = 0; index < sizes[2] + sizes[3]; index++) {
            int[] diff = new int[1];
            cursor = DexScanner.readUleb(data, cursor, diff);
            methodIdx += diff[0];
            int[] access = new int[1];
            cursor = DexScanner.readUleb(data, cursor, access);
            int[] codeOff = new int[1];
            cursor = DexScanner.readUleb(data, cursor, codeOff);
            if (cursor > data.length) return;
            if (codeOff[0] != 0) {
                scanCode(data, codeOff[0], descriptor, pmMethods, pairipMethods,
                        pairipFields, pairipTypes, pairipStrings, flags);
            }
        }
    }

    /** Walks the instructions of one method and collects the references. */
    private static void scanCode(byte[] data, int codeOff, String descriptor,
                                 Set<Integer> pmMethods, Set<Integer> pairipMethods,
                                 Set<Integer> pairipFields, Set<Integer> pairipTypes,
                                 Set<Integer> pairipStrings, Flags flags) {
        if (codeOff + 16 > data.length) return;
        int insnsSize = DexScanner.readInt(data, codeOff + 12);
        int start = codeOff + 16;
        int end = start + insnsSize * 2;
        if (end > data.length || insnsSize <= 0) return;
        int pos = start;
        while (pos + 1 < end) {
            int unit = DexScanner.readShort(data, pos);
            int opcode = unit & 0xFF;
            if (opcode == 0x00) {
                int payload = unit >> 8;
                if (payload != 0) {
                    pos += payload * 2;
                    continue;
                }
                pos += 2;
                continue;
            }
            int size = DexScanner.instructionSize(opcode);
            if (size <= 0) {
                // An opcode the table does not know: the position sync is gone,
                // so this method is abandoned. The class is flagged for every
                // rewrite: the rewriters self-gate, so a superfluous render
                // costs a little time and nothing else.
                flags.pairip.add(descriptor);
                flags.identity.add(descriptor);
                return;
            }
            int ref = pos + 2 <= end - 1 ? DexScanner.readShort(data, pos + 2) : -1;
            if ((opcode >= 0x6E && opcode <= 0x72) || (opcode >= 0x74 && opcode <= 0x78)) {
                if (pmMethods.contains(ref)) flags.identity.add(descriptor);
                if (pairipMethods.contains(ref)) flags.pairip.add(descriptor);
            } else if (opcode >= 0x52 && opcode <= 0x6D) {
                if (pairipFields.contains(ref)) flags.pairip.add(descriptor);
            } else if (opcode == 0x1A) {
                if (pairipStrings.contains(ref)) flags.pairip.add(descriptor);
            } else if (opcode == 0x1B) {
                if (pos + 5 < end) {
                    int jumbo = (DexScanner.readShort(data, pos + 2) & 0xFFFF)
                            | (DexScanner.readShort(data, pos + 4) << 16);
                    if (pairipStrings.contains(jumbo)) flags.pairip.add(descriptor);
                }
            } else if (opcode == 0x1C || opcode == 0x1F || opcode == 0x20
                    || opcode == 0x22 || opcode == 0x23 || opcode == 0x24 || opcode == 0x25) {
                if (pairipTypes.contains(ref)) flags.pairip.add(descriptor);
            }
            pos += size * 2;
        }
    }

    /* ------------------------------------------------------- reflection */

    private static Object opcodes(ClassLoader loader) throws Exception {
        Class<?> opcodesClass = loader.loadClass("org.jf.dexlib2.Opcodes");
        return opcodesClass.getMethod("forApi", int.class).invoke(null, 23);
    }

    private static Object loadDex(ClassLoader loader, Object opcodes, File file)
            throws Exception {
        Class<?> factory = loader.loadClass("org.jf.dexlib2.DexFileFactory");
        Class<?> opcodesClass = loader.loadClass("org.jf.dexlib2.Opcodes");
        return factory.getMethod("loadDexFile", File.class, opcodesClass)
                .invoke(null, file, opcodes);
    }

    private static java.util.Collection<Object> classesOf(Object dexFile) throws Exception {
        Object classes = dexFile.getClass()
                .getMethod("getClasses").invoke(dexFile);
        @SuppressWarnings("unchecked")
        java.util.Collection<Object> collection = (java.util.Collection<Object>) classes;
        return collection;
    }

    private static Object findClass(Object dexFile, String descriptor) throws Exception {
        Class<?> classDefInterface = Class.forName("org.jf.dexlib2.iface.ClassDef",
                true, dexFile.getClass().getClassLoader());
        Method getType = classDefInterface.getMethod("getType");
        for (Object classDef : classesOf(dexFile)) {
            if (descriptor.equals(getType.invoke(classDef))) return classDef;
        }
        return null;
    }

    /** The BaksmaliOptions the full path uses, for identical render output. */
    private static Object renderOptions(ClassLoader loader) throws Exception {
        Class<?> optionsClass = loader.loadClass("org.jf.baksmali.BaksmaliOptions");
        Object options = optionsClass.newInstance();
        optionsClass.getField("apiLevel").setInt(options, 23);
        optionsClass.getField("localsDirective").setBoolean(options, true);
        return options;
    }

    /** Renders one class into the folder, like baksmali does. */
    private static void render(ClassLoader loader, Object opcodes, Object classDef,
                               File outDir) throws Exception {
        Class<?> immutableDex = loader.loadClass("org.jf.dexlib2.immutable.ImmutableDexFile");
        Class<?> opcodesClass = loader.loadClass("org.jf.dexlib2.Opcodes");
        Object subDex = immutableDex
                .getConstructor(opcodesClass, java.util.Collection.class)
                .newInstance(opcodes, Collections.singletonList(classDef));
        Class<?> baksmaliClass = loader.loadClass("org.jf.baksmali.Baksmali");
        Class<?> dexInterface = loader.loadClass("org.jf.dexlib2.iface.DexFile");
        Class<?> optionsClass = loader.loadClass("org.jf.baksmali.BaksmaliOptions");
        Method disassemble = baksmaliClass.getMethod("disassembleDexFile", dexInterface,
                File.class, int.class, optionsClass);
        Object ok = disassemble.invoke(null, subDex, outDir, 1, renderOptions(loader));
        if (!Boolean.TRUE.equals(ok)) throw new IOException("baksmali render failed");
    }

    /** The single smali file of a render folder, null when there is none. */
    private static File singleSmali(File dir) {
        List<File> files = new ArrayList<>();
        collect(dir, files);
        return files.size() == 1 ? files.get(0) : (files.isEmpty() ? null : files.get(0));
    }

    private static void collect(File dir, List<File> out) {
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (child.isDirectory()) collect(child, out);
            else if (child.getName().endsWith(".smali")) out.add(child);
        }
    }

    /** Renders one class to text; null when the render failed. */
    private static String renderText(ClassLoader loader, Object opcodes, Object classDef,
                                     File workDir) {
        File renderDir = new File(workDir, "render-" + System.nanoTime());
        renderDir.mkdirs();
        try {
            render(loader, opcodes, classDef, renderDir);
            File smali = singleSmali(renderDir);
            if (smali == null) return null;
            return readText(smali);
        } catch (Throwable failure) {
            return null;
        } finally {
            deleteTree(renderDir);
        }
    }

    /** Parses one smali text back into a ClassDef. */
    private static Object parseClass(ClassLoader loader, Object opcodes, String descriptor,
                                     String text, File workDir) {
        File classDir = new File(workDir, "parse-" + System.nanoTime());
        File smaliFile = smaliPath(classDir, descriptor);
        File tmpDex = new File(workDir, "parse-" + System.nanoTime() + ".dex");
        try {
            smaliFile.getParentFile().mkdirs();
            writeText(smaliFile, text);
            Class<?> optionsClass = loader.loadClass("org.jf.smali.SmaliOptions");
            Object options = optionsClass.newInstance();
            optionsClass.getField("apiLevel").setInt(options, 23);
            optionsClass.getField("jobs").setInt(options, 1);
            optionsClass.getField("outputDexFile").set(options, tmpDex.getAbsolutePath());
            if (tmpDex.exists()) tmpDex.delete();
            Class<?> smaliClass = loader.loadClass("org.jf.smali.Smali");
            Method assemble = smaliClass.getMethod("assemble", optionsClass, List.class);
            Object ok = assemble.invoke(null, options,
                    Collections.singletonList(smaliFile.getAbsolutePath()));
            if (!Boolean.TRUE.equals(ok) || !tmpDex.isFile()) return null;
            Object parsed = loadDex(loader, opcodes, tmpDex);
            Object found = findClass(parsed, descriptor);
            return found;
        } catch (Throwable failure) {
            return null;
        } finally {
            deleteTree(classDir);
            if (tmpDex.exists()) tmpDex.delete();
        }
    }

    /** The smali path baksmali would have written for the class. */
    private static File smaliPath(File root, String descriptor) {
        String body = descriptor;
        if (body.startsWith("L") && body.endsWith(";")) body = body.substring(1, body.length() - 1);
        return new File(root, body.replace('/', File.separatorChar) + ".smali");
    }

    /* ------------------------------------------------------------ io */

    private static String readText(File file) throws IOException {
        InputStream input = new FileInputStream(file);
        try {
            java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream(
                    (int) Math.max(64L, file.length()));
            byte[] chunk = new byte[131072];
            int read;
            while ((read = input.read(chunk)) > 0) buffer.write(chunk, 0, read);
            return new String(buffer.toByteArray(), "UTF-8");
        } finally {
            input.close();
        }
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
        if (file == null || !file.exists()) return;
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) deleteTree(child);
        }
        file.delete();
    }
}
