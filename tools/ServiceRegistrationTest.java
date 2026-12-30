// Host regression test for the ServiceLoader recovery of the patcher.
//
// A target whose kotlinx coroutines lost the registration of its Main
// dispatcher dies on the first frame with "Module with the Main dispatcher is
// missing". The recovery reads the dex of the target and writes the files
// under META-INF/services back.
//
// The test builds a REAL dex with d8 (the same tool the patcher uses), so the
// parser is proven against a real dex and not against a description of one.
import com.yinetsu.studio.patch.ServiceRegistration;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

public final class ServiceRegistrationTest {

    private static int checks = 0;
    private static int failures = 0;

    public static void main(String[] args) throws Exception {
        File work = new File(args.length > 0 ? args[0] : "service-registration-work");
        delete(work);
        work.mkdirs();

        // The source of the dex: an interface, a provider of it and a class
        // that loads the service through the ServiceLoader.
        File src = new File(work, "src/demo");
        File pkg = new File(src, "demo");
        pkg.mkdirs();
        write(new File(pkg, "MainFactory.java"), ""
                + "package demo;\n"
                + "public interface MainFactory {\n"
                + "    int loadPriority();\n"
                + "}\n");
        write(new File(pkg, "AndroidFactory.java"), ""
                + "package demo;\n"
                + "public class AndroidFactory implements MainFactory {\n"
                + "    public AndroidFactory() { }\n"
                + "    public int loadPriority() { return 10; }\n"
                + "}\n");
        write(new File(pkg, "Loader.java"), ""
                + "package demo;\n"
                + "import java.util.ServiceLoader;\n"
                + "public final class Loader {\n"
                + "    public static MainFactory load() {\n"
                + "        ServiceLoader<MainFactory> loader = ServiceLoader.load(MainFactory.class);\n"
                + "        return loader.iterator().next();\n"
                + "    }\n"
                + "}\n");

        File classes = new File(work, "classes");
        classes.mkdirs();
        String javac = System.getProperty("javac", "javac");
        run(new String[]{javac, "-source", "8", "-target", "8", "-nowarn", "-d",
                classes.getAbsolutePath(),
                new File(pkg, "MainFactory.java").getAbsolutePath(),
                new File(pkg, "AndroidFactory.java").getAbsolutePath(),
                new File(pkg, "Loader.java").getAbsolutePath()});

        File dexOut = new File(work, "dex");
        dexOut.mkdirs();
        run(new String[]{d8(), "--min-api", "23", "--output", dexOut.getAbsolutePath(),
                new File(classes, "demo/AndroidFactory.class").getAbsolutePath(),
                new File(classes, "demo/Loader.class").getAbsolutePath(),
                new File(classes, "demo/MainFactory.class").getAbsolutePath()});

        List<File> dexes = new ArrayList<>();
        File[] produced = dexOut.listFiles();
        Arrays.sort(produced);
        for (File dex : produced) dexes.add(dex);
        check("the dex was built", !dexes.isEmpty());

        Map<String, ServiceRegistration.Service> services = ServiceRegistration.scan(dexes);
        check("the service of the target was found", services.containsKey("Ldemo/MainFactory;"));

        ServiceRegistration.Service service = services.get("Ldemo/MainFactory;");
        if (service == null) {
            report("the service of the target was found");
        } else {
            check("the file of the service is named after the interface",
                    "META-INF/services/demo.MainFactory".equals(service.fileName()));
            check("the provider of the service was found",
                    service.providers.contains("Ldemo/AndroidFactory;"));
            check("the file of the service lists the provider",
                    new String(service.content(), "UTF-8").contains("demo.AndroidFactory"));
        }

        // The binary name of a class is the name the ServiceLoader expects.
        check("the name of a class is the name of the file",
                "demo.MainFactory".equals(ServiceRegistration.binaryName("Ldemo/MainFactory;")));
        check("the name of a class of the root package has no package",
                "ba2".equals(ServiceRegistration.binaryName("Lba2;")));

        System.out.println("SERVICE REGISTRATION OK " + (checks - failures) + "/" + checks);
        if (failures > 0) System.exit(1);
    }

    /** The d8 of the build tools, or the one of the PATH. */
    private static String d8() {
        String home = System.getProperty("user.home", "/root");
        java.io.File dir = new java.io.File("/usr/lib/android-sdk/build-tools");
        java.io.File[] children = dir.listFiles();
        if (children != null) {
            Arrays.sort(children);
            for (int index = children.length - 1; index >= 0; index--) {
                java.io.File candidate = new java.io.File(children[index], "d8");
                if (candidate.canExecute()) return candidate.getAbsolutePath();
            }
        }
        java.io.File candidate = new java.io.File(home, "android-sdk/build-tools/34.0.0/d8");
        if (candidate.canExecute()) return candidate.getAbsolutePath();
        return "d8";
    }

    private static void run(String[] command) throws Exception {
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.redirectErrorStream(true);
        Process process = builder.start();
        java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int read;
        while ((read = process.getInputStream().read(chunk)) > 0) output.write(chunk, 0, read);
        int code = process.waitFor();
        if (code != 0) {
            throw new IllegalStateException("command failed (" + code + "): "
                    + Arrays.toString(command) + "\n" + output.toString("UTF-8"));
        }
    }

    private static void delete(File file) {
        if (file == null || !file.exists()) return;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) for (File child : children) delete(child);
        }
        file.delete();
    }

    private static void write(File file, String text) throws Exception {
        file.getParentFile().mkdirs();
        OutputStream output = new FileOutputStream(file);
        try {
            output.write(text.getBytes("UTF-8"));
        } finally {
            output.close();
        }
    }

    private static void check(String what, boolean ok) {
        checks++;
        if (!ok) report(what);
    }

    private static void report(String what) {
        failures++;
        System.err.println("SERVICE REGISTRATION FAILED: " + what);
    }

    private static String read(File file) throws Exception {
        return new String(Files.readAllBytes(file.toPath()), "UTF-8");
    }
}
