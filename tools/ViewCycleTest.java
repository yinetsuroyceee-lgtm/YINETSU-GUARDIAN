import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Host regression test for the view tree of the overlay.
 *
 * <p>Release 5.7.14 died with a StackOverflowError the moment the panel was
 * laid out: {@code ViewGroup.resetResolvedLayoutDirection} called itself until
 * the stack was gone. The cause was a row that was added to itself, so the
 * children of the row contained the row and the direction of the tree could
 * never be resolved.</p>
 *
 * <p>The test reads the sources and refuses a container that is added to
 * itself, two containers that hold each other, and a child that is added to the
 * same parent twice on one line (that throws at runtime).</p>
 */
public final class ViewCycleTest {

    private static int checks = 0;
    private static int failures = 0;

    /**
     * The child has to be a variable: the name is followed by a comma or by the
     * closing bracket. A factory call such as {@code addView(fit(text(..)))}
     * is a fresh view every time and can never close a cycle.
     */
    private static final Pattern ADD_VIEW = Pattern.compile(
            "\\b([A-Za-z_][A-Za-z0-9_]*)\\s*\\.\\s*addView\\s*\\(\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*[,)]");

    /** A method header, used to give every block its own scope. */
    private static final Pattern METHOD = Pattern.compile(
            "^\\s*(?:(?:public|private|protected|static|final|synchronized|native|abstract)\\s+)*"
                    + "[\\w<>\\[\\].$]+\\s+(\\w+)\\s*\\([^;]*\\)\\s*(?:throws[\\w., ]+)?\\{?\\s*$");

    private static final Pattern CONSTRUCTOR = Pattern.compile(
            "^\\s*(?:(?:public|private|protected)\\s+)*(\\w+)\\s*\\([^;]*\\)\\s*(?:throws[\\w., ]+)?\\{?\\s*$");

    public static void main(String[] args) throws IOException {
        File root = new File(args.length > 0 ? args[0] : "app/src/main/java");
        if (!root.isDirectory()) {
            fail("the source root exists", root.getAbsolutePath());
            report();
            return;
        }
        List<File> sources = new ArrayList<File>();
        collect(root, sources);
        check("the sources were found", !sources.isEmpty());
        check("the panel is part of the sources", contains(sources, "FloatingMenuService.java"));

        int totalAdds = 0;
        for (File file : sources) {
            List<String> lines = Files.readAllLines(file.toPath(), StandardCharsets.UTF_8);
            Map<String, Integer> pairSeen = new HashMap<String, Integer>();
            List<String[]> pairs = new ArrayList<String[]>();
            String scope = "file";
            int depth = 0;
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i);
                Matcher method = METHOD.matcher(line);
                Matcher constructor = CONSTRUCTOR.matcher(line);
                if (method.find()) {
                    scope = method.group(1) + "@" + (i + 1);
                } else if (constructor.find()) {
                    scope = constructor.group(1) + "@" + (i + 1);
                }
                if (line.indexOf("addView") >= 0) {
                    Matcher matcher = ADD_VIEW.matcher(line);
                    while (matcher.find()) {
                        String parent = matcher.group(1);
                        String child = matcher.group(2);
                        totalAdds++;
                        if (parent.equals(child)) {
                            fail("no container holds itself",
                                    file.getName() + ":" + (i + 1) + "  " + parent + ".addView(" + child + ")");
                        }
                        String key = scope + "#" + depth + "#" + parent + ">" + child;
                        Integer first = pairSeen.get(key);
                        if (first == null) {
                            pairSeen.put(key, Integer.valueOf(i + 1));
                        } else if (!alternative(lines, first.intValue(), i)) {
                            // the same child twice in the same parent of the same
                            // block throws at runtime, so it is reported.
                            fail("a child is added to the same parent twice",
                                    file.getName() + ":" + (i + 1) + "  " + parent + ">" + child);
                        }
                        pairs.add(new String[] { parent, child, String.valueOf(i + 1) });
                    }
                }
                depth += braces(line);
            }
            for (String[] a : pairs) {
                for (String[] b : pairs) {
                    if (a[0].equals(b[1]) && a[1].equals(b[0])) {
                        fail("two containers hold each other",
                                file.getName() + ":" + a[2] + "  " + a[0] + " <-> " + a[1]);
                    }
                }
            }
        }
        check("the panel really adds views", totalAdds > 100);

        report();
    }

    /**
     * True when the second add belongs to another branch of the same block.
     * The same child may sit in a portrait and in a landscape branch: only
     * one of them runs, so it is not a double add.
     */
    private static boolean alternative(List<String> lines, int from, int to) {
        for (int i = from; i < to && i < lines.size(); i++) {
            String trimmed = lines.get(i).trim();
            String compact = trimmed.replaceAll("\\s+", "");
            if (compact.contains("else{") || compact.equals("else")
                    || compact.startsWith("elseif(") || compact.startsWith("if(")) {
                return true;
            }
            if (trimmed.startsWith("return ") || trimmed.equals("return;")) return true;
        }
        return false;
    }

    /** Net number of braces on a line, so a block can be told apart. */
    private static int braces(String line) {
        String trimmed = line.trim();
        if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) return 0;
        int net = 0;
        boolean inString = false;
        char quote = 0;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (inString) {
                if (c == '\\') {
                    i++;
                } else if (c == quote) {
                    inString = false;
                }
                continue;
            }
            if (c == '"' || c == '\'') {
                inString = true;
                quote = c;
                continue;
            }
            if (c == '{') net++;
            else if (c == '}') net--;
        }
        return net;
    }

    private static boolean contains(List<File> files, String name) {        for (File file : files) {
            if (file.getName().equals(name)) return true;
        }
        return false;
    }

    private static void collect(File dir, List<File> out) {
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (child.isDirectory()) {
                collect(child, out);
            } else if (child.getName().endsWith(".java")) {
                out.add(child);
            }
        }
    }

    private static void check(String what, boolean ok) {
        checks++;
        if (!ok) failures++;
        System.out.println((ok ? "  PASS  " : "  FAIL  ") + what);
    }

    private static void fail(String what, String detail) {
        checks++;
        failures++;
        System.out.println("  FAIL  " + what + "  ->  " + detail);
    }

    private static void report() {
        System.out.println("");
        System.out.println(failures == 0
                ? "VIEW CYCLE TEST PASSED (" + checks + " checks)"
                : "VIEW CYCLE TEST FAILED (" + failures + " of " + checks + " checks)");
        if (failures != 0) System.exit(1);
    }
}
