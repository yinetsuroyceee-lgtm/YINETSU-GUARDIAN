package com.yinetsu.studio.patch;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Reads a dex file without turning it into smali.
 *
 * <p>The patcher used to disassemble every dex of the target and to rebuild
 * every one of them, even when only the dex that carries the launcher had to
 * change. On a big Play Store game that is ten dex files and several hundred
 * megabytes of smali: the rebuild stage sat at 55% for fourteen minutes.</p>
 *
 * <p>This scanner answers the only question that matters before the rebuild:
 * which dex files have to be touched at all? It reads the dex tables directly,
 * so a hundred megabytes of dex is a few hundred milliseconds of work and no
 * smali is written for the dex files that stay untouched.</p>
 *
 * <p>The signature lookup of the package manager is only interesting when it
 * belongs to the target itself: an ad SDK that asks the package manager who
 * installed the app has nothing to do with the identity of the patched game,
 * and rebuilding the dex that carries it cost minutes for nothing. The scanner
 * therefore reads the code of the dex and names the classes that really call
 * the package manager.</p>
 */
public final class DexScanner {

    /** The package manager of Android, owner of the signature lookups. */
    private static final String PACKAGE_MANAGER = "Landroid/content/pm/PackageManager;";
    /** The prefix of the payload classes. */
    private static final String PAYLOAD_PREFIX = "Lcom/yinetsu/";
    /** The license client of the Play App Integrity library (PAIRIP). */
    private static final String PAIRIP_CLIENT = "Lcom/pairip/licensecheck/LicenseClient;";
    /** The activity of the Play App Integrity library (PAIRIP). */
    private static final String PAIRIP_ACTIVITY = "Lcom/pairip/licensecheck/LicenseActivity;";
    /** PAIRIP's Application wrapper, whose superclass is the real application. */
    private static final String PAIRIP_APPLICATION = "Lcom/pairip/application/Application;";
    /** VM-encryption constants that name the original launch components. */
    private static final String KEY_IMPORT_CONSTANTS = "Lcom/pairip/vmencryption/KeyImportConstants;";

    /** What the dex holds. */
    public static final class Result {
        /** The launcher activity class is defined in this dex. */
        public final boolean hasLauncher;
        /** The Application class of the target is defined in this dex. */
        public final boolean hasApplication;
        /** A payload class of an earlier patch is defined in this dex. */
        public final boolean hasPayload;
        /** Every class is Yinetsu payload, so the dex can be replaced whole. */
        public final boolean payloadOnly;
        /** The dex calls the signature lookups of the package manager. */
        public final boolean hasSignatureLookups;
        /** The dex holds the Play App Integrity library (PAIRIP). */
        public final boolean hasPairip;
        /** The dex defines classes of the target package itself. */
        public final boolean hasOwnClasses;
        /** The dex holds the package name of the target as a string. */
        public final boolean hasTargetPackage;
        /** The dex calls the package manager from a class of the target. */
        public final boolean hasOwnIdentityCall;
        /** The dex defines a class of a known ad SDK. */
        public final boolean hasAdSdk;
        /** The classes that call the package manager. */
        public final List<String> signatureCallOwners;
        /** The scan knew the package name of the target. */
        public final boolean ownSignalKnown;
        /** Number of classes defined in the dex. */
        public final int classCount;
        /** Number of methods in the dex. */
        public final int methodCount;
        /** Real Application recovered from PAIRIP's shell, empty when absent. */
        public final String pairipOriginalApplication;
        /** Real AppComponentFactory recovered from KeyImportConstants. */
        public final String pairipOriginalAppComponentFactory;

        Result(boolean hasLauncher, boolean hasApplication, boolean hasPayload, boolean payloadOnly,
               boolean hasSignatureLookups, boolean hasPairip, boolean hasOwnClasses,
               boolean hasTargetPackage, boolean hasOwnIdentityCall, boolean hasAdSdk,
               List<String> signatureCallOwners, boolean ownSignalKnown,
               int classCount, int methodCount) {
            this(hasLauncher, hasApplication, hasPayload, payloadOnly, hasSignatureLookups,
                    hasPairip, hasOwnClasses, hasTargetPackage, hasOwnIdentityCall, hasAdSdk,
                    signatureCallOwners, ownSignalKnown, classCount, methodCount, "", "");
        }

        Result(boolean hasLauncher, boolean hasApplication, boolean hasPayload, boolean payloadOnly,
               boolean hasSignatureLookups, boolean hasPairip, boolean hasOwnClasses,
               boolean hasTargetPackage, boolean hasOwnIdentityCall, boolean hasAdSdk,
               List<String> signatureCallOwners, boolean ownSignalKnown,
               int classCount, int methodCount, String pairipOriginalApplication) {
            this(hasLauncher, hasApplication, hasPayload, payloadOnly, hasSignatureLookups,
                    hasPairip, hasOwnClasses, hasTargetPackage, hasOwnIdentityCall, hasAdSdk,
                    signatureCallOwners, ownSignalKnown, classCount, methodCount,
                    pairipOriginalApplication, "");
        }

        Result(boolean hasLauncher, boolean hasApplication, boolean hasPayload, boolean payloadOnly,
               boolean hasSignatureLookups, boolean hasPairip, boolean hasOwnClasses,
               boolean hasTargetPackage, boolean hasOwnIdentityCall, boolean hasAdSdk,
               List<String> signatureCallOwners, boolean ownSignalKnown,
               int classCount, int methodCount, String pairipOriginalApplication,
               String pairipOriginalAppComponentFactory) {
            this.hasLauncher = hasLauncher;
            this.hasApplication = hasApplication;
            this.hasPayload = hasPayload;
            this.payloadOnly = payloadOnly;
            this.hasSignatureLookups = hasSignatureLookups;
            this.hasPairip = hasPairip;
            this.hasOwnClasses = hasOwnClasses;
            this.hasTargetPackage = hasTargetPackage;
            this.hasOwnIdentityCall = hasOwnIdentityCall;
            this.hasAdSdk = hasAdSdk;
            this.signatureCallOwners = signatureCallOwners;
            this.ownSignalKnown = ownSignalKnown;
            this.classCount = classCount;
            this.methodCount = methodCount;
            this.pairipOriginalApplication = pairipOriginalApplication == null
                    ? "" : pairipOriginalApplication;
            this.pairipOriginalAppComponentFactory = pairipOriginalAppComponentFactory == null
                    ? "" : pairipOriginalAppComponentFactory;
        }

        /**
         * True when the dex has to be disassembled and rebuilt.
         *
         * @param spoofIdentity true when the identity of the app is spoofed
         * @param removeAds true when the ad entry points are taken out
         */
        public boolean needsRebuild(boolean spoofIdentity, boolean removeAds) {
            // The dex with the license client of the Play Store is always
            // rebuilt: the wall it puts up is taken out there, and the app
            // would never start without it.
            // The dex with the Application class is rebuilt as well: it is the
            // fallback of the hook when the launcher has no method to hook.
            // The dex with an ad SDK is rebuilt when the ads are removed: the
            // entry points of the SDK live there and nowhere else.
            return hasLauncher || hasApplication || hasPayload || hasPairip
                    || (removeAds && hasAdSdk)
                    || (spoofIdentity && hasSignatureLookups && identityRelevant());
        }

        /** True when the dex has to be disassembled and rebuilt. */
        public boolean needsRebuild(boolean spoofIdentity) {
            return needsRebuild(spoofIdentity, false);
        }

        /**
         * True when the signature lookup of this dex belongs to the target.
         *
         * <p>A dex that only asks the package manager for a third party (an ad
         * SDK, the androidx profile installer) is left alone: rewriting it
         * costs a full disassembly and changes nothing.</p>
         */
        public boolean identityRelevant() {
            // Without the package name of the target the old rule applies.
            if (!ownSignalKnown) return true;
            // The call comes out of a class of the target, or the dex carries
            // the package name of the target as a literal.
            return hasOwnIdentityCall || hasTargetPackage;
        }

        @Override public String toString() {
            return "launcher=" + hasLauncher + " application=" + hasApplication
                    + " payload=" + hasPayload
                    + " payloadOnly=" + payloadOnly
                    + " signature=" + hasSignatureLookups + " pairip=" + hasPairip
                    + " own=" + hasOwnClasses + " package=" + hasTargetPackage
                    + " identity=" + hasOwnIdentityCall
                    + " classes=" + classCount
                    + " methods=" + methodCount;
        }
    }

    private DexScanner() {
    }

    /**
     * Scans one dex file without the knowledge of the target package.
     *
     * @param dex the dex file
     * @param launcherDescriptor descriptor of the launcher activity, may be null
     */
    public static Result scan(File dex, String launcherDescriptor) throws IOException {
        return scan(dex, launcherDescriptor, null);
    }

    /**
     * Scans one dex file.
     *
     * @param dex the dex file
     * @param launcherDescriptor descriptor of the launcher activity, may be null
     * @param targetPackage package name of the target, may be null
     */
    public static Result scan(File dex, String launcherDescriptor, String targetPackage)
            throws IOException {
        return scan(dex, launcherDescriptor, null, targetPackage);
    }

    /**
     * Scans one dex file.
     *
     * @param dex the dex file
     * @param launcherDescriptor descriptor of the launcher activity, may be null
     * @param applicationDescriptor descriptor of the Application class, may be null
     * @param targetPackage package name of the target, may be null
     */
    public static Result scan(File dex, String launcherDescriptor, String applicationDescriptor,
                              String targetPackage) throws IOException {
        byte[] data = readAll(dex);
        if (data.length < 112) throw new IOException("dex file is too small: " + dex.getName());
        if (data[0] != 'd' || data[1] != 'e' || data[2] != 'x') {
            throw new IOException("not a dex file: " + dex.getName());
        }
        final int stringIdsSize = readInt(data, 0x38);
        final int stringIdsOff = readInt(data, 0x3C);
        final int typeIdsSize = readInt(data, 0x40);
        final int typeIdsOff = readInt(data, 0x44);
        final int fieldIdsSize = readInt(data, 0x50);
        final int fieldIdsOff = readInt(data, 0x54);
        final int methodIdsSize = readInt(data, 0x58);
        final int methodIdsOff = readInt(data, 0x5C);
        final int classDefsSize = readInt(data, 0x60);
        final int classDefsOff = readInt(data, 0x64);

        final String ownPrefix = targetPackage == null ? null
                : "L" + targetPackage.replace('.', '/') + "/";

        boolean hasLauncher = false;
        boolean hasApplication = false;
        boolean hasPayload = false;
        boolean hasNonPayloadClasses = false;
        boolean hasPairip = false;
        String pairipOriginalApplication = "";
        String pairipOriginalAppComponentFactory = "";
        String directOriginalApplication = "";
        String constantOriginalApplication = "";
        java.util.Map<String, String> pairipSuperclasses = new java.util.HashMap<>();
        boolean hasOwnClasses = false;
        boolean hasAdSdk = false;
        if (classDefsSize > 0 && classDefsOff > 0) {
            for (int index = 0; index < classDefsSize; index++) {
                int base = classDefsOff + index * 32;
                if (base + 8 > data.length) break;
                int classIdx = readInt(data, base);
                String descriptor = typeDescriptor(data, stringIdsOff, typeIdsOff, typeIdsSize, classIdx);
                if (descriptor == null) continue;
                if (launcherDescriptor != null && launcherDescriptor.equals(descriptor)) hasLauncher = true;
                if (applicationDescriptor != null && applicationDescriptor.equals(descriptor)) {
                    hasApplication = true;
                }
                if (descriptor.startsWith(PAYLOAD_PREFIX)) hasPayload = true;
                else hasNonPayloadClasses = true;
                // PAIRIP is split differently by different R8/D8 versions. A
                // dex holding only SignatureCheck, KeyImportActivity or a
                // synthetic license lambda still needs the play-wall pass.
                if (descriptor.startsWith("Lcom/pairip/")) hasPairip = true;
                if (descriptor.startsWith("Lcom/pairip/") && base + 32 <= data.length) {
                    String superDescriptor = typeDescriptor(data, stringIdsOff, typeIdsOff,
                            typeIdsSize, readInt(data, base + 8));
                    if (superDescriptor != null) pairipSuperclasses.put(descriptor, superDescriptor);
                }
                if (PAIRIP_APPLICATION.equals(descriptor)) {
                    String superDescriptor = typeDescriptor(data, stringIdsOff, typeIdsOff,
                            typeIdsSize, readInt(data, base + 8));
                    if (superDescriptor != null && superDescriptor.length() > 2) {
                        directOriginalApplication = javaName(superDescriptor);
                    }
                }
                if (KEY_IMPORT_CONSTANTS.equals(descriptor)) {
                    String[] constants = readKeyImportConstants(data, stringIdsOff,
                            fieldIdsSize, fieldIdsOff, classIdx, readInt(data, base + 28));
                    constantOriginalApplication = constants[0];
                    pairipOriginalAppComponentFactory = constants[1];
                }
                if (ownPrefix != null && descriptor.startsWith(ownPrefix)) hasOwnClasses = true;
                // An ad SDK that lives in this dex has to be rebuilt when the
                // ads are removed: its entry points are the only place where
                // the ad can be stopped.
                if (!hasAdSdk && AdStripper.isAdSdkClass(descriptor)) hasAdSdk = true;
            }
        }

        if (constantOriginalApplication.length() > 0) {
            pairipOriginalApplication = javaName(PAIRIP_APPLICATION).equals(constantOriginalApplication)
                    ? directOriginalApplication : javaName(constantOriginalApplication);
        } else if (directOriginalApplication.length() > 0) {
            pairipOriginalApplication = directOriginalApplication;
        } else {
            String current = applicationDescriptor;
            for (int depth = 0; depth < 8 && current != null; depth++) {
                String superDescriptor = pairipSuperclasses.get(current);
                if (superDescriptor == null) break;
                if (!superDescriptor.startsWith("Lcom/pairip/")) {
                    pairipOriginalApplication = javaName(superDescriptor);
                    break;
                }
                current = superDescriptor;
            }
        }

        // The signature lookups of the package manager.
        //
        // The index of every method of the package manager that reads the
        // installer or the signature is collected: the code of the dex is then
        // read to find out WHICH class really calls it.
        List<Integer> pmMethods = new ArrayList<>();
        if (methodIdsSize > 0 && methodIdsOff > 0) {
            for (int index = 0; index < methodIdsSize; index++) {
                int base = methodIdsOff + index * 8;
                if (base + 8 > data.length) break;
                int classIdx = readShort(data, base);
                int nameIdx = readInt(data, base + 4);
                String owner = typeDescriptor(data, stringIdsOff, typeIdsOff, typeIdsSize, classIdx);
                if (owner == null || !PACKAGE_MANAGER.equals(owner)) continue;
                String name = stringAt(data, stringIdsOff, nameIdx);
                if (name == null) continue;
                if ("getPackageInfo".equals(name) || "getInstallerPackageName".equals(name)
                        || "getInstallSourceInfo".equals(name)) {
                    pmMethods.add(index);
                }
            }
        }
        boolean hasSignatureLookups = !pmMethods.isEmpty();

        // The classes that really call the package manager.
        List<String> callOwners = new ArrayList<>();
        boolean hasOwnIdentityCall = false;
        if (hasSignatureLookups && classDefsSize > 0 && classDefsOff > 0) {
            int[] pm = new int[pmMethods.size()];
            for (int index = 0; index < pm.length; index++) pm[index] = pmMethods.get(index);
            for (int index = 0; index < classDefsSize; index++) {
                int base = classDefsOff + index * 32;
                if (base + 32 > data.length) break;
                int classIdx = readInt(data, base);
                String descriptor = typeDescriptor(data, stringIdsOff, typeIdsOff, typeIdsSize, classIdx);
                if (descriptor == null) continue;
                int classDataOff = readInt(data, base + 24);
                scanClassCode(data, classDataOff, descriptor, pm, callOwners);
                if (ownPrefix != null && descriptor.startsWith(ownPrefix)
                        && callOwners.contains(descriptor)) {
                    hasOwnIdentityCall = true;
                }
            }
        }

        // The package name of the target as a literal: a dex that carries it
        // asks the package manager about this very package.
        boolean hasTargetPackage = false;
        if (targetPackage != null && stringIdsSize > 0 && stringIdsOff > 0) {
            for (int index = 0; index < stringIdsSize; index++) {
                if (stringEquals(data, stringIdsOff, index, targetPackage)) {
                    hasTargetPackage = true;
                    break;
                }
            }
        }

        return new Result(hasLauncher, hasApplication, hasPayload,
                hasPayload && !hasNonPayloadClasses, hasSignatureLookups,
                hasPairip, hasOwnClasses, hasTargetPackage, hasOwnIdentityCall, hasAdSdk,
                callOwners, targetPackage != null, classDefsSize, methodIdsSize,
                pairipOriginalApplication, pairipOriginalAppComponentFactory);
    }

    /** Reads original launch-component names from KeyImportConstants static values. */
    private static String[] readKeyImportConstants(byte[] data, int stringIdsOff,
            int fieldIdsSize, int fieldIdsOff, int classIdx, int staticValuesOff) {
        String[] result = {"", ""};
        if (staticValuesOff <= 0 || staticValuesOff >= data.length) return result;
        java.util.List<String> fields = new ArrayList<>();
        for (int index = 0; index < fieldIdsSize; index++) {
            int base = fieldIdsOff + index * 8;
            if (base + 8 > data.length) return result;
            if (readShort(data, base) != classIdx) continue;
            fields.add(stringAt(data, stringIdsOff, readInt(data, base + 4)));
        }
        int[] count = new int[1];
        int cursor = readUleb(data, staticValuesOff, count);
        for (int index = 0; index < count[0] && index < fields.size(); index++) {
            String name = fields.get(index);
            boolean originalApp = "originalApplicationClassName".equals(name);
            boolean originalFactory = "originalAppComponentFactoryClassName".equals(name);
            if (originalApp || originalFactory) {
                int stringIndex = encodedStringIndex(data, cursor);
                String value = stringAt(data, stringIdsOff, stringIndex);
                if (value != null) {
                    if (originalApp) result[0] = value;
                    else result[1] = value;
                }
            }
            cursor = skipEncodedValue(data, cursor);
        }
        return result;
    }

    /** Returns a string index when the encoded value is a DEX string. */
    private static int encodedStringIndex(byte[] data, int offset) {
        if (offset < 0 || offset >= data.length) return -1;
        int header = data[offset] & 0xff;
        if ((header & 0x1f) != 0x17) return -1;
        int bytes = (header >> 5) + 1;
        int value = 0;
        for (int index = 0; index < bytes && offset + 1 + index < data.length; index++) {
            value |= (data[offset + 1 + index] & 0xff) << (index * 8);
        }
        return value;
    }

    /** Skips one DEX encoded_value, including arrays and annotations. */
    private static int skipEncodedValue(byte[] data, int offset) {
        if (offset < 0 || offset >= data.length) return data.length;
        int header = data[offset] & 0xff;
        int type = header & 0x1f;
        int cursor = offset + 1;
        if (type == 0x1c) {
            int[] count = new int[1];
            cursor = readUleb(data, cursor, count);
            for (int index = 0; index < count[0]; index++) {
                cursor = skipEncodedValue(data, cursor);
            }
            return cursor;
        }
        if (type == 0x1d) {
            int[] ignored = new int[1];
            cursor = readUleb(data, cursor, ignored);
            int[] count = new int[1];
            cursor = readUleb(data, cursor, count);
            for (int index = 0; index < count[0]; index++) {
                cursor = readUleb(data, cursor, ignored);
                cursor = skipEncodedValue(data, cursor);
            }
            return cursor;
        }
        if (type == 0x1e || type == 0x1f) return cursor;
        return cursor + (header >> 5);
    }

    private static String javaName(String descriptor) {
        if (descriptor == null) return "";
        String body = descriptor;
        if (body.startsWith("L") && body.endsWith(";") && body.length() > 2) {
            body = body.substring(1, body.length() - 1);
        }
        return body.replace('/', '.');
    }

    /**
     * True when the dex defines the class with the wanted descriptor.
     *
     * <p>The patcher uses it as a safety net: when the launcher of the target
     * is not in the dex files that were rebuilt, the dex that really holds the
     * class is found and disassembled, instead of the patch dying with
     * "could not hook the launcher activity".</p>
     */
    public static boolean containsClass(File dex, String descriptor) throws IOException {
        if (dex == null || descriptor == null || descriptor.length() == 0) return false;
        byte[] data = readAll(dex);
        if (data.length < 112) return false;
        final int stringIdsOff = readInt(data, 0x3C);
        final int typeIdsSize = readInt(data, 0x40);
        final int typeIdsOff = readInt(data, 0x44);
        final int classDefsSize = readInt(data, 0x60);
        final int classDefsOff = readInt(data, 0x64);
        if (classDefsSize <= 0 || classDefsOff <= 0) return false;
        for (int index = 0; index < classDefsSize; index++) {
            int base = classDefsOff + index * 32;
            if (base + 8 > data.length) break;
            int classIdx = readInt(data, base);
            String found = typeDescriptor(data, stringIdsOff, typeIdsOff, typeIdsSize, classIdx);
            if (descriptor.equals(found)) return true;
        }
        return false;
    }

    /* --------------------------------------------------------------- the code */

    /**
     * Reads the methods of one class and names the classes that call the
     * package manager.
     *
     * @param classDataOff offset of the class data item
     * @param descriptor the descriptor of the class
     * @param pm the method indexes of the package manager
     * @param owners the classes that call the package manager, filled here
     */
    private static void scanClassCode(byte[] data, int classDataOff, String descriptor,
                                      int[] pm, List<String> owners) {
        if (classDataOff <= 0 || classDataOff >= data.length) return;
        int cursor = classDataOff;
        int[] sizes = new int[4];
        for (int index = 0; index < 4; index++) {
            int[] value = new int[1];
            cursor = readUleb(data, cursor, value);
            if (cursor > data.length) return;
            sizes[index] = value[0];
        }
        // The fields are skipped: they carry no code.
        int fieldIdx = 0;
        for (int index = 0; index < sizes[0] + sizes[1]; index++) {
            int[] value = new int[1];
            cursor = readUleb(data, cursor, value);
            fieldIdx += value[0];
            cursor = readUleb(data, cursor, value);
            if (cursor > data.length) return;
        }
        int methodIdx = 0;
        for (int index = 0; index < sizes[2] + sizes[3]; index++) {
            int[] diff = new int[1];
            cursor = readUleb(data, cursor, diff);
            methodIdx += diff[0];
            int[] flags = new int[1];
            cursor = readUleb(data, cursor, flags);
            int[] codeOff = new int[1];
            cursor = readUleb(data, cursor, codeOff);
            if (cursor > data.length) return;
            if (codeOff[0] != 0) {
                scanCode(data, codeOff[0], pm, descriptor, owners);
            }
        }
    }

    /** Reads the instructions of one method and looks for the package manager. */
    private static void scanCode(byte[] data, int codeOff, int[] pm, String descriptor,
                                 List<String> owners) {
        if (codeOff + 16 > data.length) return;
        int insnsSize = readInt(data, codeOff + 12);
        int start = codeOff + 16;
        int end = start + insnsSize * 2;
        if (end > data.length || insnsSize <= 0) return;
        int pos = start;
        while (pos + 1 < end) {
            int unit = readShort(data, pos);
            int opcode = unit & 0xFF;
            if (opcode == 0x00) {
                // A payload (the data of a switch) is not an instruction.
                int payload = unit >> 8;
                if (payload != 0) {
                    pos += payload * 2;
                    continue;
                }
                pos += 2;
                continue;
            }
            int size = instructionSize(opcode);
            if (size <= 0) return;
            if ((opcode >= 0x6E && opcode <= 0x72) || (opcode >= 0x74 && opcode <= 0x78)) {
                if (pos + 3 < end) {
                    int target = readShort(data, pos + 2);
                    if (isPmMethod(pm, target) && !owners.contains(descriptor)) {
                        owners.add(descriptor);
                    }
                }
            }
            pos += size * 2;
        }
    }

    /** True when the method index is one of the package manager lookups. */
    private static boolean isPmMethod(int[] pm, int methodIdx) {
        for (int index = 0; index < pm.length; index++) {
            if (pm[index] == methodIdx) return true;
        }
        return false;
    }

    /**
     * The size of an instruction in 16 bit units.
     *
     * <p>The table follows the Dalvik instruction format: the first letter of
     * the name tells the width (10x, 12x, 11n, 22x, 32x, 21c, 31i, 35c,
     * 3rc, 51l).</p>
     */
    public static int instructionSize(int opcode) {
        if (opcode == 0x00) return 1;                                   // nop
        if (opcode <= 0x0D) return 1;                                   // move, move-result
        if (opcode <= 0x11) return 1;                                   // return
        if (opcode == 0x12) return 1;                                   // const/4
        if (opcode == 0x13) return 2;                                   // const/16
        if (opcode == 0x14) return 3;                                   // const
        if (opcode == 0x15) return 2;                                   // const/high16
        if (opcode == 0x16) return 2;                                   // const-wide/16
        if (opcode == 0x17) return 3;                                   // const-wide/32
        if (opcode == 0x18) return 5;                                   // const-wide
        if (opcode == 0x19) return 2;                                   // const-wide/high16
        if (opcode == 0x1A) return 2;                                   // const-string
        if (opcode == 0x1B) return 3;                                   // const-string/jumbo
        if (opcode == 0x1C) return 2;                                   // const-class
        if (opcode <= 0x1E) return 1;                                   // monitor
        if (opcode == 0x1F) return 2;                                   // check-cast
        if (opcode == 0x20) return 2;                                   // instance-of
        if (opcode == 0x21) return 1;                                   // array-length
        if (opcode == 0x22 || opcode == 0x23) return 2;                 // new-instance, new-array
        if (opcode == 0x24 || opcode == 0x25) return 3;                 // filled-new-array
        if (opcode == 0x26) return 3;                                   // fill-array-data
        if (opcode == 0x27) return 1;                                   // throw
        if (opcode == 0x28) return 1;                                   // goto
        if (opcode == 0x29) return 2;                                   // goto/16
        if (opcode == 0x2A) return 3;                                   // goto/32
        if (opcode == 0x2B || opcode == 0x2C) return 3;                 // switch
        if (opcode >= 0x2D && opcode <= 0x31) return 2;                 // cmp
        if (opcode >= 0x32 && opcode <= 0x3D) return 2;                 // if
        if (opcode >= 0x3E && opcode <= 0x43) return 1;                 // unused
        if (opcode >= 0x44 && opcode <= 0x51) return 2;                 // aget, aput
        if (opcode >= 0x52 && opcode <= 0x6D) return 2;                 // iget, iput, sget, sput
        if (opcode >= 0x6E && opcode <= 0x72) return 3;                 // invoke
        if (opcode == 0x73) return 1;                                   // unused
        if (opcode >= 0x74 && opcode <= 0x78) return 3;                 // invoke/range
        if (opcode == 0x79 || opcode == 0x7A) return 1;                 // unused
        if (opcode >= 0x7B && opcode <= 0x8F) return 1;                 // unary
        if (opcode >= 0x90 && opcode <= 0xAF) return 2;                 // binop
        if (opcode >= 0xB0 && opcode <= 0xCF) return 1;                 // binop/2addr
        if (opcode >= 0xD0 && opcode <= 0xD7) return 2;                 // binop/lit16
        if (opcode >= 0xD8 && opcode <= 0xE2) return 2;                 // binop/lit8
        if (opcode >= 0xE3 && opcode <= 0xF9) return 1;                 // unused
        if (opcode == 0xFA || opcode == 0xFB) return 4;                 // invoke-polymorphic
        if (opcode == 0xFC || opcode == 0xFD) return 3;                 // invoke-custom
        if (opcode == 0xFE || opcode == 0xFF) return 2;                 // const-method-handle
        return -1;
    }

    /** Reads an unsigned LEB128 value. */
    public static int readUleb(byte[] data, int offset, int[] value) {
        int result = 0;
        int shift = 0;
        int cursor = offset;
        while (cursor < data.length) {
            int current = data[cursor++] & 0xFF;
            result |= (current & 0x7F) << shift;
            if ((current & 0x80) == 0) {
                value[0] = result;
                return cursor;
            }
            shift += 7;
            if (shift > 28) break;
        }
        value[0] = result;
        return cursor;
    }

    /* --------------------------------------------------------------- the tables */

    /** The descriptor of a type index, null when the index is broken. */
    public static String typeDescriptor(byte[] data, int stringIdsOff, int typeIdsOff,
                                        int typeIdsSize, int typeIdx) {
        if (typeIdx < 0 || typeIdx >= typeIdsSize) return null;
        int base = typeIdsOff + typeIdx * 4;
        if (base + 4 > data.length) return null;
        return stringAt(data, stringIdsOff, readInt(data, base));
    }

    /** The string of a string index, null when the index is broken. */
    public static String stringAt(byte[] data, int stringIdsOff, int stringIdx) {
        if (stringIdx < 0) return null;
        int base = stringIdsOff + stringIdx * 4;
        if (base + 4 > data.length) return null;
        int offset = readInt(data, base);
        if (offset <= 0 || offset >= data.length) return null;
        // The string data item starts with the utf16 length in uleb128.
        int cursor = offset;
        int value = 0;
        int shift = 0;
        while (cursor < data.length) {
            int current = data[cursor++] & 0xFF;
            value |= (current & 0x7F) << shift;
            if ((current & 0x80) == 0) break;
            shift += 7;
            if (shift > 28) return null;
        }
        int end = cursor;
        while (end < data.length && data[end] != 0) end++;
        try {
            return new String(data, cursor, end - cursor, "UTF-8");
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * True when the string of a string index is exactly the wanted text.
     *
     * <p>The comparison runs on the raw bytes: the package name of a target
     * is ASCII, so the encoded string and the wanted text are the same bytes
     * and no string object is built for every id of the table.</p>
     */
    private static boolean stringEquals(byte[] data, int stringIdsOff, int stringIdx, String wanted) {
        if (stringIdx < 0) return false;
        int base = stringIdsOff + stringIdx * 4;
        if (base + 4 > data.length) return false;
        int offset = readInt(data, base);
        if (offset <= 0 || offset >= data.length) return false;
        int cursor = offset;
        int value = 0;
        int shift = 0;
        while (cursor < data.length) {
            int current = data[cursor++] & 0xFF;
            value |= (current & 0x7F) << shift;
            if ((current & 0x80) == 0) break;
            shift += 7;
            if (shift > 28) return false;
        }
        int end = cursor;
        while (end < data.length && data[end] != 0) end++;
        int length = end - cursor;
        if (length != wanted.length()) return false;
        for (int index = 0; index < length; index++) {
            if ((data[cursor + index] & 0xFF) != wanted.charAt(index)) return false;
        }
        return true;
    }

    public static int readShort(byte[] data, int offset) {
        return (data[offset] & 0xFF) | ((data[offset + 1] & 0xFF) << 8);
    }

    public static int readInt(byte[] data, int offset) {
        return (data[offset] & 0xFF)
                | ((data[offset + 1] & 0xFF) << 8)
                | ((data[offset + 2] & 0xFF) << 16)
                | ((data[offset + 3] & 0xFF) << 24);
    }

    /** Reads a file into memory. */
    public static byte[] readAll(File file) throws IOException {
        InputStream input = new FileInputStream(file);
        try {
            java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream(
                    (int) Math.max(1024L, Math.min(file.length(), 64L * 1024L * 1024L)));
            byte[] chunk = new byte[65536];
            int read;
            while ((read = input.read(chunk)) > 0) output.write(chunk, 0, read);
            return output.toByteArray();
        } finally {
            input.close();
        }
    }
}
