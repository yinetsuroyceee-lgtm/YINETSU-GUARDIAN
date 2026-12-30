// Host repair tool: puts the ServiceLoader registrations back into an APK
// that was patched by a build which dropped them.
//
// A target whose kotlinx coroutines lost the registration of its Main
// dispatcher dies on the first frame with "Module with the Main dispatcher is
// missing" (NoClassDefFoundError: ca2 -> ExceptionInInitializerError).
// The registrations are read out of the dex of the target and written into
// the package again.
//
// The tool only ADDS files: every entry of the original package is kept, the
// dex is not touched and the signature is removed (the caller signs the
// result). Usage:
//
//   java ServiceRepair <in.apk> <out.apk>
import com.yinetsu.studio.patch.ServiceRegistration;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

public final class ServiceRepair {

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.out.println("usage: ServiceRepair <in.apk> <out.apk>");
            System.exit(2);
            return;
        }
        File input = new File(args[0]);
        File output = new File(args[1]);

        File work = new File(System.getProperty("java.io.tmpdir"),
                "service-repair-" + System.nanoTime());
        work.mkdirs();

        // The dex of the package are pulled out and read.
        List<File> dexes = new ArrayList<>();
        ZipFile zip = new ZipFile(input);
        try {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (entry.isDirectory()) continue;
                if (!name.matches("classes(\\d*)?\\.dex")) continue;
                File dex = new File(work, name);
                InputStream source = zip.getInputStream(entry);
                try {
                    OutputStream target = new FileOutputStream(dex);
                    try {
                        byte[] chunk = new byte[65536];
                        int read;
                        while ((read = source.read(chunk)) > 0) target.write(chunk, 0, read);
                    } finally {
                        target.close();
                    }
                } finally {
                    source.close();
                }
                dexes.add(dex);
            }
        } finally {
            zip.close();
        }
        System.out.println("dex files: " + dexes.size());

        Map<String, ServiceRegistration.Service> services = ServiceRegistration.scan(dexes);
        System.out.println("services found: " + services.size());
        for (Map.Entry<String, ServiceRegistration.Service> entry : services.entrySet()) {
            System.out.println("  " + entry.getKey() + " -> " + entry.getValue().providers
                    + "  (" + entry.getValue().fileName() + ")");
        }
        if (services.isEmpty()) {
            System.err.println("no service registration found: nothing to repair");
            System.exit(1);
            return;
        }

        // The package is written again with the registrations added.
        ZipFile source = new ZipFile(input);
        ZipOutputStream out = new ZipOutputStream(new FileOutputStream(output));
        try {
            Enumeration<? extends ZipEntry> entries = source.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) continue;
                String name = entry.getName();
                // The old signature does not match the new package any more.
                if (isSignatureFile(name)) continue;
                // A registration that is written again is not written twice.
                if (isServiceFile(name) && services.containsKey(serviceOf(name))) continue;
                if (entry.getMethod() == ZipEntry.STORED) {
                    // A stored entry keeps its bytes: it is read first, so the
                    // size and the checksum are known before the header is
                    // written.
                    java.io.ByteArrayOutputStream buffer =
                            new java.io.ByteArrayOutputStream();
                    InputStream inputStream = source.getInputStream(entry);
                    try {
                        byte[] chunk = new byte[65536];
                        int read;
                        while ((read = inputStream.read(chunk)) > 0) {
                            buffer.write(chunk, 0, read);
                        }
                    } finally {
                        inputStream.close();
                    }
                    byte[] bytes = buffer.toByteArray();
                    java.util.zip.CRC32 crc = new java.util.zip.CRC32();
                    crc.update(bytes);
                    ZipEntry copy = new ZipEntry(name);
                    copy.setMethod(ZipEntry.STORED);
                    copy.setSize(bytes.length);
                    copy.setCompressedSize(bytes.length);
                    copy.setCrc(crc.getValue());
                    out.putNextEntry(copy);
                    out.write(bytes);
                } else {
                    out.putNextEntry(new ZipEntry(name));
                    out.setMethod(ZipEntry.DEFLATED);
                    out.setMethod(ZipEntry.DEFLATED);
                    InputStream inputStream = source.getInputStream(entry);
                    try {
                        byte[] chunk = new byte[65536];
                        int read;
                        while ((read = inputStream.read(chunk)) > 0) out.write(chunk, 0, read);
                    } finally {
                        inputStream.close();
                    }
                }
                out.closeEntry();
            }
            // The registrations go in.
            for (Map.Entry<String, ServiceRegistration.Service> entry : services.entrySet()) {
                ServiceRegistration.Service service = entry.getValue();
                byte[] content = service.content();
                out.putNextEntry(new ZipEntry(service.fileName()));
                out.setMethod(ZipEntry.DEFLATED);
                out.write(content);
                out.closeEntry();
                System.out.println("added " + service.fileName() + " ("
                        + content.length + " bytes)");
            }
        } finally {
            out.close();
            source.close();
            delete(work);
        }
        System.out.println("written: " + output.getAbsolutePath() + " ("
                + output.length() + " bytes)");
    }

    /** True when the entry is a file of the JAR signature. */
    private static boolean isSignatureFile(String name) {
        String upper = name.toUpperCase(java.util.Locale.US);
        if (!upper.startsWith("META-INF/")) return false;
        if (upper.equals("META-INF/MANIFEST.MF")) return true;
        if (upper.endsWith(".SF")) return true;
        if (upper.endsWith(".RSA")) return true;
        if (upper.endsWith(".DSA")) return true;
        if (upper.endsWith(".EC")) return true;
        if (upper.startsWith("META-INF/SIG-")) return true;
        return false;
    }

    /** True when the entry is a registration of a service. */
    private static boolean isServiceFile(String name) {
        return name.startsWith("META-INF/services/") && name.indexOf('/', 16) < 0;
    }

    /** The descriptor of the interface of a registration file. */
    private static String serviceOf(String name) {
        String binary = name.substring("META-INF/services/".length());
        return "L" + binary.replace('.', '/') + ";";
    }

    private static void delete(File file) {
        if (file == null || !file.exists()) return;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) for (File child : children) delete(child);
        }
        file.delete();
    }
}
