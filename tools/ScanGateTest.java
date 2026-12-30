import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

/** Regression checks for the initial-scan gate and default memory coverage. */
public final class ScanGateTest {
    private static int checks;

    private static void check(String label, boolean condition) {
        checks++;
        System.out.println((condition ? "  PASS  " : "  FAIL  ") + label);
        if (!condition) throw new AssertionError(label);
    }

    private static String method(String source, String signature) {
        int start = source.indexOf(signature);
        check("method exists: " + signature, start >= 0);
        int open = source.indexOf('{', start);
        check("method body exists: " + signature, open >= 0);
        int depth = 0;
        for (int index = open; index < source.length(); index++) {
            char c = source.charAt(index);
            if (c == '{') depth++;
            else if (c == '}' && --depth == 0) return source.substring(start, index + 1);
        }
        throw new AssertionError("unclosed method: " + signature);
    }

    public static void main(String[] args) throws Exception {
        String path = args.length > 0 ? args[0]
                : "app/src/main/java/com/yinetsu/studio/FloatingMenuService.java";
        String source = new String(Files.readAllBytes(Paths.get(path)), StandardCharsets.UTF_8);
        String scan = method(source, "private void runScan(");
        String refine = method(source, "private void runRefine(");

        // A full scan is meaningful on every engine. Only an old engine's
        // refine contract is incompatible with the fast baseline workflow.
        check("initial SCAN is not rejected for an old target engine",
                !scan.contains("refuseStaleTarget(target,status)"));
        check("REFINE still rejects an incompatible old target engine",
                refine.contains("if(refuseStaleTarget(target,status))return;"));
        check("initial SCAN still builds and executes the native request",
                scan.contains("executeScan(target,scanMode"));
        check("zero initial matches do not advertise a usable baseline",
                scan.contains("&&total>0L"));
        check("zero initial matches offer a new-search path",
                scan.contains("0 MATCHES  •  CHANGE VALUE/TYPE OR RUN UNKNOWN"));
        check("empty refine result disables another empty refine",
                refine.contains("setRefineState(total>0L,total>0L"));

        int defaultsStart = source.indexOf("private final java.util.LinkedHashSet<String> scannerRegions=");
        int defaultsEnd = source.indexOf(";", defaultsStart);
        check("default region declaration exists", defaultsStart >= 0 && defaultsEnd > defaultsStart);
        String defaults = source.substring(defaultsStart, defaultsEnd);
        for (String region : new String[]{"ca", "da", "an", "he", "st", "js", "as"}) {
            check("default regions include " + region, defaults.contains("\"" + region + "\""));
        }
        check("SYSTEM remains an explicit opt-in", !defaults.contains("\"sy\""));

        System.out.println("SCAN GATE TEST PASSED (" + checks + " checks)");
    }
}
