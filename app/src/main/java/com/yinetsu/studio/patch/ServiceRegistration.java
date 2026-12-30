package com.yinetsu.studio.patch;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Rebuilds the ServiceLoader registrations of a target.
 *
 * <p>A library that is loaded through the ServiceLoader announces itself in a
 * file under META-INF/services. The name of the file is the name of the
 * interface and the lines of the file are the classes that implement it. The
 * platform reads those files through the class loader of the app, so they are
 * part of the RUNTIME of a package and not part of its build.</p>
 *
 * <p>The repack of the patcher copies the whole package except the dex and the
 * JAR signature, so the registrations of a target survive. A target whose
 * registrations are gone anyway (it was patched by an older build, or the
 * source package never had them) gets them rebuilt here:</p>
 *
 * <ul>
 *   <li>every ServiceLoader.load(...) call names the interface it loads;</li>
 *   <li>every class that implements that interface and that can be built
 *       without arguments is a provider of it;</li>
 *   <li>the file of the interface is written with those providers.</li>
 * </ul>
 *
 * <p>The dex files are read directly: the tables of the dex are parsed, the
 * code of the methods is walked and the class definitions are read. No smali
 * is written and nothing is disassembled, so the recovery costs a fraction of
 * a second even for a hundred megabytes of dex.</p>
 *
 * <p>The class is pure Java on purpose: the recovery is a host test, so it can
 * be proven without a phone and without an app.</p>
 */
public final class ServiceRegistration {

    /** The class that loads the services. */
    private static final String SERVICE_LOADER = "Ljava/util/ServiceLoader;";
    /** The name of the method that loads the services. */
    private static final String LOAD = "load";
    /** The name of a constructor. */
    private static final String CONSTRUCTOR = "<init>";

    /** The flag of a public class. */
    private static final int ACC_PUBLIC = 0x1;
    /** The flag of an interface. */
    private static final int ACC_INTERFACE = 0x200;
    /** The flag of an abstract class. */
    private static final int ACC_ABSTRACT = 0x400;

    /** One service: the interface and the classes that implement it. */
    public static final class Service {
        /** The descriptor of the interface, for example Lba2;. */
        public final String interfaceDescriptor;
        /** The providers of the service, in the order they were found. */
        public final List<String> providers = new ArrayList<>();

        Service(String interfaceDescriptor) {
            this.interfaceDescriptor = interfaceDescriptor;
        }

        /** The name of the file of the service inside the APK. */
        public String fileName() {
            return "META-INF/services/" + binaryName(interfaceDescriptor);
        }

        /** The content of the file of the service. */
        public byte[] content() {
            StringBuilder builder = new StringBuilder();
            for (int index = 0; index < providers.size(); index++) {
                // The ServiceLoader reads the name of the class, not its
                // descriptor: Ldemo/AndroidFactory; is written as
                // demo.AndroidFactory.
                builder.append(binaryName(providers.get(index))).append('\n');
            }
            try {
                return builder.toString().getBytes("UTF-8");
            } catch (java.io.UnsupportedEncodingException impossible) {
                throw new IllegalStateException(impossible);
            }
        }
    }

    private ServiceRegistration() {
    }

    /**
     * Finds every service of the given dex files.
     *
     * @param dexFiles the dex files of the target
     * @return the services by the descriptor of their interface
     */
    public static Map<String, Service> scan(List<File> dexFiles) throws IOException {
        Map<String, Service> services = new LinkedHashMap<>();
        if (dexFiles == null) return services;

        // The interfaces that the code loads through the ServiceLoader.
        //
        // The dex files are read one after the other and released again: a
        // target with a hundred megabytes of dex must not be held in memory.
        Set<String> loaded = new LinkedHashSet<>();
        for (File dex : dexFiles) {
            if (dex == null || !dex.isFile()) continue;
            byte[] data = readAll(dex);
            if (data.length < 112) continue;
            collectLoadedInterfaces(data, loaded);
        }
        if (loaded.isEmpty()) return services;

        // The classes that implement those interfaces.
        Map<String, List<String>> implementers = new LinkedHashMap<>();
        Map<String, String> superclass = new HashMap<>();
        Set<String> eligible = new LinkedHashSet<>();
        for (File dex : dexFiles) {
            if (dex == null || !dex.isFile()) continue;
            byte[] data = readAll(dex);
            if (data.length < 112) continue;
            collectClasses(data, loaded, implementers, superclass, eligible);
        }
        if (implementers.isEmpty()) return services;

        for (String descriptor : loaded) {
            List<String> direct = implementers.get(descriptor);
            if (direct == null || direct.isEmpty()) continue;
            Service service = new Service(descriptor);
            // The provider of a service lives in the same package as the
            // interface most of the time: the classes of the other packages
            // that implement the interface by accident are left out.
            List<String> samePackage = new ArrayList<>();
            List<String> others = new ArrayList<>();
            for (int index = 0; index < direct.size(); index++) {
                String candidate = direct.get(index);
                if (!eligible.contains(candidate)) continue;
                if (packageOf(candidate).equals(packageOf(descriptor))) {
                    samePackage.add(candidate);
                } else {
                    others.add(candidate);
                }
            }
            if (!samePackage.isEmpty()) {
                service.providers.addAll(samePackage);
            } else {
                service.providers.addAll(others);
            }
            if (service.providers.isEmpty()) continue;
            // A subclass of a provider can serve the service as well.
            List<String> children = childrenOf(superclass, service.providers);
            for (int index = 0; index < children.size(); index++) {
                if (eligible.contains(children.get(index))
                        && !service.providers.contains(children.get(index))) {
                    service.providers.add(children.get(index));
                }
            }
            services.put(descriptor, service);
        }
        return services;
    }

    /**
     * The subclasses of the given classes.
     *
     * @param superclass the superclass of every class of the dex
     * @param roots the classes whose subclasses are looked for
     */
    private static List<String> childrenOf(Map<String, String> superclass, List<String> roots) {
        List<String> children = new ArrayList<>();
        for (Map.Entry<String, String> entry : superclass.entrySet()) {
            if (roots.contains(entry.getValue())) children.add(entry.getKey());
        }
        return children;
    }

    /* --------------------------------------------------------- the dex tables */

    /** The tables of one dex file. */
    private static final class Dex {
        final byte[] data;
        final int stringIdsOff;
        final int typeIdsSize;
        final int typeIdsOff;
        final int protoIdsOff;
        final int methodIdsSize;
        final int methodIdsOff;
        final int classDefsSize;
        final int classDefsOff;

        Dex(byte[] data) {
            this.data = data;
            this.stringIdsOff = readInt(data, 0x3C);
            this.typeIdsSize = readInt(data, 0x40);
            this.typeIdsOff = readInt(data, 0x44);
            this.protoIdsOff = readInt(data, 0x4C);
            this.methodIdsSize = readInt(data, 0x58);
            this.methodIdsOff = readInt(data, 0x5C);
            this.classDefsSize = readInt(data, 0x60);
            this.classDefsOff = readInt(data, 0x64);
        }

        /** The descriptor of a type index, null when the index is broken. */
        String typeDescriptor(int typeIdx) {
            if (typeIdx < 0 || typeIdx >= typeIdsSize) return null;
            int base = typeIdsOff + typeIdx * 4;
            if (base < 0 || base + 4 > data.length) return null;
            return stringAt(readInt(data, base));
        }

        /** The name of a string index, null when the index is broken. */
        String stringAt(int stringIdx) {
            if (stringIdx < 0) return null;
            int base = stringIdsOff + stringIdx * 4;
            if (base < 0 || base + 4 > data.length) return null;
            int offset = readInt(data, base);
            if (offset <= 0 || offset >= data.length) return null;
            int cursor = offset;
            int[] length = new int[1];
            cursor = readUleb(data, cursor, length);
            int end = cursor;
            while (end < data.length && data[end] != 0) end++;
            try {
                return new String(data, cursor, end - cursor, "UTF-8");
            } catch (Throwable ignored) {
                return null;
            }
        }

        /** The number of parameters of a prototype. */
        int protoParameters(int protoIdx) {
            int base = protoIdsOff + protoIdx * 12;
            if (base + 12 > data.length) return -1;
            int parametersOff = readInt(data, base + 8);
            if (parametersOff <= 0 || parametersOff + 4 > data.length) return 0;
            return readInt(data, parametersOff);
        }
    }

    /**
     * The interfaces that the code of the dex loads through the ServiceLoader.
     */
    private static void collectLoadedInterfaces(byte[] data, Set<String> loaded) {
        Dex dex = new Dex(data);
        // The methods of the ServiceLoader that load a service.
        Set<Integer> loadMethods = new LinkedHashSet<>();
        for (int index = 0; index < dex.methodIdsSize; index++) {
            int base = dex.methodIdsOff + index * 8;
            if (base + 8 > data.length) break;
            int classIdx = readShort(data, base);
            int protoIdx = readShort(data, base + 2);
            int nameIdx = readInt(data, base + 4);
            String owner = dex.typeDescriptor(classIdx);
            if (!SERVICE_LOADER.equals(owner)) continue;
            if (!LOAD.equals(dex.stringAt(nameIdx))) continue;
            loadMethods.add(index);
        }
        if (loadMethods.isEmpty()) return;

        // The cheap gate: the code of a method that calls the ServiceLoader
        // carries the index of that method in its bytes. A method without
        // those two bytes cannot call it, so its instructions are not read.
        //
        // This is what keeps the recovery fast on a big target: the
        // instructions of EVERY method of a hundred megabytes of dex take
        // minutes on a phone, and the ServiceLoader is called by a handful of
        // methods.
        List<Integer> hits = new ArrayList<>();
        for (Integer index : loadMethods) {
            int value = index.intValue();
            int low = value & 0xFF;
            int high = (value >> 8) & 0xFF;
            for (int position = 0; position + 1 < data.length; position++) {
                if (data[position] == low && data[position + 1] == high) {
                    hits.add(position);
                }
            }
        }
        if (hits.isEmpty()) return;

        for (int index = 0; index < dex.classDefsSize; index++) {
            int base = dex.classDefsOff + index * 32;
            if (base + 32 > data.length) break;
            int classDataOff = readInt(data, base + 24);
            if (classDataOff <= 0 || classDataOff >= data.length) continue;
            scanClassCode(dex, classDataOff, loadMethods, hits, loaded);
        }
    }

    /** Reads the methods of one class and looks for the ServiceLoader calls. */
    private static void scanClassCode(Dex dex, int classDataOff, Set<Integer> loadMethods,
                                      List<Integer> hits, Set<String> loaded) {
        int cursor = classDataOff;
        int[] value = new int[1];
        int[] sizes = new int[4];
        for (int index = 0; index < 4; index++) {
            cursor = readUleb(dex.data, cursor, value);
            if (cursor > dex.data.length) return;
            sizes[index] = value[0];
        }
        for (int index = 0; index < sizes[0] + sizes[1]; index++) {
            cursor = readUleb(dex.data, cursor, value);
            cursor = readUleb(dex.data, cursor, value);
            if (cursor > dex.data.length) return;
        }
        for (int index = 0; index < sizes[2] + sizes[3]; index++) {
            // encoded_method: method_idx_diff, access_flags, code_off
            cursor = readUleb(dex.data, cursor, value);
            if (cursor > dex.data.length) return;
            cursor = readUleb(dex.data, cursor, value);
            if (cursor > dex.data.length) return;
            cursor = readUleb(dex.data, cursor, value);
            if (cursor > dex.data.length) return;
            int codeOff = value[0];
            if (codeOff != 0) scanCode(dex, codeOff, loadMethods, hits, loaded);
        }
    }

    /** Reads the instructions of one method and looks for the ServiceLoader calls. */
    private static void scanCode(Dex dex, int codeOff, Set<Integer> loadMethods,
                                 List<Integer> hits, Set<String> loaded) {
        if (codeOff + 16 > dex.data.length) return;
        int insnsSize = readInt(dex.data, codeOff + 12);
        int start = codeOff + 16;
        int end = start + insnsSize * 2;
        if (end > dex.data.length || insnsSize <= 0) return;

        // The cheap gate: the code of a method that calls the ServiceLoader
        // carries the index of that method in its bytes. A method without
        // those two bytes cannot call it, so its instructions are not read.
        boolean possible = false;
        for (int index = 0; index < hits.size(); index++) {
            int hit = hits.get(index).intValue();
            if (hit >= start && hit < end) {
                possible = true;
                break;
            }
        }
        if (!possible) return;

        // The class that every register holds, -1 when the register holds
        // something else.
        int[] classes = new int[256];
        for (int index = 0; index < classes.length; index++) classes[index] = -1;
        int pos = start;
        while (pos + 1 < end) {
            int opcode = dex.data[pos] & 0xFF;
            if (opcode == 0x00) {
                int payload = dex.data[pos + 1];
                if (payload != 0) {
                    pos += payload * 2;
                    continue;
                }
                pos += 2;
                continue;
            }
            int size = instructionSize(opcode);
            if (size <= 0) return;
            if (opcode == 0x1C && pos + 4 <= end) {
                // const-class vAA, type@BBBB (format 21c: the register is the
                // second byte and the type is the two bytes that follow it).
                int register = dex.data[pos + 1] & 0xFF;
                int typeIdx = readShort(dex.data, pos + 2);
                classes[register] = typeIdx;
            } else if ((opcode == 0x71 || opcode == 0x77) && pos + 6 <= end) {
                // invoke-static {..}, method@BBBB
                //   format 35c: the arguments are in the high nibble of the
                //   second byte and the registers are in the two bytes that
                //   follow the method index.
                //   format 3rc: the arguments are a range that starts at the
                //   register of the last two bytes.
                int methodIdx = readShort(dex.data, pos + 2);
                if (loadMethods.contains(methodIdx)) {
                    int argCount;
                    int[] registers = new int[5];
                    if (opcode == 0x71) {
                        argCount = (dex.data[pos + 1] >> 4) & 0x0F;
                        int packed = dex.data[pos + 4] & 0xFFFF;
                        for (int arg = 0; arg < 4; arg++) {
                            registers[arg] = (packed >> (arg * 4)) & 0x0F;
                        }
                        registers[4] = (dex.data[pos + 5] >> 4) & 0x0F;
                    } else {
                        argCount = dex.data[pos + 1] & 0xFF;
                        int first = readShort(dex.data, pos + 4);
                        for (int arg = 0; arg < 5; arg++) registers[arg] = first + arg;
                    }
                    for (int arg = 0; arg < argCount && arg < 5; arg++) {
                        int register = registers[arg];
                        if (register < 0 || register >= classes.length) continue;
                        int typeIdx = classes[register];
                        if (typeIdx < 0) continue;
                        String descriptor = dex.typeDescriptor(typeIdx);
                        if (descriptor == null) continue;
                        if (!descriptor.startsWith("L") || !descriptor.endsWith(";")) continue;
                        loaded.add(descriptor);
                    }
                }
                // A call can write any register, so the class that a register
                // holds is not known after it.
                for (int index = 0; index < classes.length; index++) classes[index] = -1;
            } else if (opcode >= 0x0E && opcode <= 0x11) {
                // return, return-void, return-wide, return-object
                for (int index = 0; index < classes.length; index++) classes[index] = -1;
            } else if (opcode == 0x27) {
                // throw
                for (int index = 0; index < classes.length; index++) classes[index] = -1;
            } else if (opcode >= 0x28 && opcode <= 0x37) {
                // goto, goto/16, goto/32, packed-switch, sparse-switch, if-*
                for (int index = 0; index < classes.length; index++) classes[index] = -1;
            } else if (opcode >= 0x0A && opcode <= 0x0D) {
                // move-result, move-result-wide, move-result-object
                int register = dex.data[pos + 1] & 0xFF;
                if (register < classes.length) classes[register] = -1;
            } else if (opcode >= 0x01 && opcode <= 0x09) {
                // move, move/from16, move/16, move-wide, move-wide/from16,
                // move-wide/16, move-object, move-object/from16, move-object/16
                int register = dex.data[pos + 1] & 0x0F;
                if (register < classes.length) classes[register] = -1;
            } else if (opcode == 0x12) {
                // const/4
                int register = dex.data[pos + 1] & 0x0F;
                if (register < classes.length) classes[register] = -1;
            }
            pos += size * 2;
        }
    }

    /**
     * The classes of the dex that implement one of the wanted interfaces.
     *
     * @param implementers the implementers of every interface
     * @param superclass the superclass of every class of the dex
     * @param eligible the classes that can serve a service
     */
    private static void collectClasses(byte[] data, Set<String> loaded,
                                       Map<String, List<String>> implementers,
                                       Map<String, String> superclass, Set<String> eligible) {
        Dex dex = new Dex(data);
        for (int index = 0; index < dex.classDefsSize; index++) {
            int base = dex.classDefsOff + index * 32;
            if (base + 32 > data.length) break;
            int classIdx = readInt(data, base);
            int accessFlags = readInt(data, base + 4);
            int superIdx = readInt(data, base + 8);
            int interfacesOff = readInt(data, base + 12);
            int classDataOff = readInt(data, base + 24);
            String descriptor = dex.typeDescriptor(classIdx);
            if (descriptor == null) continue;
            String parent = superIdx == 0xFFFFFFFF ? null : dex.typeDescriptor(superIdx);
            if (parent != null) superclass.put(descriptor, parent);
            List<String> interfaces = readTypeList(dex, interfacesOff);
            for (int position = 0; position < interfaces.size(); position++) {
                String target = interfaces.get(position);
                if (!loaded.contains(target)) continue;
                List<String> list = implementers.get(target);
                if (list == null) {
                    list = new ArrayList<>();
                    implementers.put(target, list);
                }
                if (!list.contains(descriptor)) list.add(descriptor);
            }
            // A class that can be built without arguments can serve.
            if ((accessFlags & ACC_INTERFACE) == 0 && (accessFlags & ACC_ABSTRACT) == 0
                    && (accessFlags & ACC_PUBLIC) != 0
                    && hasDefaultConstructor(dex, classDataOff)) {
                eligible.add(descriptor);
            }
        }
    }

    /** The types of a type list, empty when the list is broken. */
    private static List<String> readTypeList(Dex dex, int offset) {
        List<String> types = new ArrayList<>();
        if (offset <= 0 || offset + 4 > dex.data.length) return types;
        int size = readInt(dex.data, offset);
        if (size < 0 || size > 4096) return types;
        for (int index = 0; index < size; index++) {
            int position = offset + 4 + index * 2;
            if (position + 2 > dex.data.length) break;
            int typeIdx = readShort(dex.data, position);
            String descriptor = dex.typeDescriptor(typeIdx);
            if (descriptor != null) types.add(descriptor);
        }
        return types;
    }

    /**
     * True when the class has a public constructor without arguments.
     *
     * <p>The ServiceLoader builds the provider with that constructor, so a
     * class without one cannot serve.</p>
     */
    private static boolean hasDefaultConstructor(Dex dex, int classDataOff) {
        if (classDataOff <= 0 || classDataOff >= dex.data.length) return false;
        int cursor = classDataOff;
        int[] value = new int[1];
        int[] sizes = new int[4];
        for (int index = 0; index < 4; index++) {
            cursor = readUleb(dex.data, cursor, value);
            if (cursor > dex.data.length) return false;
            sizes[index] = value[0];
        }
        for (int index = 0; index < sizes[0] + sizes[1]; index++) {
            cursor = readUleb(dex.data, cursor, value);
            cursor = readUleb(dex.data, cursor, value);
            if (cursor > dex.data.length) return false;
        }
        // The direct methods and the virtual methods are two lists: the
        // difference of the index starts again at the beginning of every
        // list, so the counter is reset between them.
        for (int list = 0; list < 2; list++) {
            int count = list == 0 ? sizes[2] : sizes[3];
            int methodIdx = 0;
            for (int index = 0; index < count; index++) {
                // encoded_method: method_idx_diff, access_flags, code_off
                int[] diff = new int[1];
                cursor = readUleb(dex.data, cursor, diff);
                if (cursor > dex.data.length) return false;
                methodIdx += diff[0];
                int[] flags = new int[1];
                cursor = readUleb(dex.data, cursor, flags);
                if (cursor > dex.data.length) return false;
                cursor = readUleb(dex.data, cursor, new int[1]);
                if (cursor > dex.data.length) return false;
                int base = dex.methodIdsOff + methodIdx * 8;
                if (base < 0 || base + 8 > dex.data.length) continue;
                int nameIdx = readInt(dex.data, base + 4);
                int protoIdx = readShort(dex.data, base + 2);
                if (!CONSTRUCTOR.equals(dex.stringAt(nameIdx))) continue;
                if ((flags[0] & ACC_PUBLIC) == 0) continue;
                if (dex.protoParameters(protoIdx) == 0) return true;
            }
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
    static int instructionSize(int opcode) {
        if (opcode == 0x00) return 1;                                   // nop
        if (opcode <= 0x0D) return 1;                                   // move, move-result
        if (opcode <= 0x11) return 1;                                   // return
        if (opcode == 0x12) return 1;                                   // const/4
        if (opcode == 0x13) return 2;                                   // const/16
        if (opcode == 0x14) return 3;                                   // const
        if (opcode == 0x15) return 2;                                   // const/high16
        if (opcode == 0x16) return 3;                                   // const-wide/16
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

    /** The name of a class as the ServiceLoader writes it. */
    public static String binaryName(String descriptor) {
        if (descriptor == null) return "";
        String name = descriptor;
        if (name.startsWith("L")) name = name.substring(1);
        if (name.endsWith(";")) name = name.substring(0, name.length() - 1);
        return name.replace('/', '.');
    }

    /** The package of a class. */
    static String packageOf(String descriptor) {
        if (descriptor == null) return "";
        String name = descriptor;
        if (name.startsWith("L")) name = name.substring(1);
        if (name.endsWith(";")) name = name.substring(0, name.length() - 1);
        int slash = name.lastIndexOf('/');
        return slash < 0 ? "" : name.substring(0, slash);
    }

    /** Reads an unsigned LEB128 value. */
    private static int readUleb(byte[] data, int offset, int[] value) {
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

    private static int readShort(byte[] data, int offset) {
        return (data[offset] & 0xFF) | ((data[offset + 1] & 0xFF) << 8);
    }

    private static int readInt(byte[] data, int offset) {
        return (data[offset] & 0xFF)
                | ((data[offset + 1] & 0xFF) << 8)
                | ((data[offset + 2] & 0xFF) << 16)
                | ((data[offset + 3] & 0xFF) << 24);
    }

    /** Reads a file into memory. */
    private static byte[] readAll(File file) throws IOException {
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
