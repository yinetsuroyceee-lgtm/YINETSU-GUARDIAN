import com.yinetsu.studio.patch.PlayWallGuard;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Collections;

/** Regression for the PAIRIP VM-encryption KeyImport wall. */
public final class PlayWallKeyImportTest {
    private static int checks;
    private static int failures;

    public static void main(String[] args) throws Exception {
        File decoded = new File(args[0]);
        File work = new File(args[1]);
        File activity = new File(work, "com/pairip/vmencryption/KeyImportActivity.smali");
        File startup = new File(work, "com/pairip/StartupLauncher.smali");
        copy(new File(decoded, "smali_classes2/com/pairip/vmencryption/KeyImportActivity.smali"), activity);
        copy(new File(decoded, "smali_classes2/com/pairip/StartupLauncher.smali"), startup);
        String startupBefore = readText(startup);

        PlayWallGuard.Result result = PlayWallGuard.apply(Collections.singletonList(work));
        String text = readText(activity);
        check("the KeyImport wall cannot send either PendingIntent overload",
                !text.contains("Landroid/app/PendingIntent;->send("));
        check("onCreate finishes before the key import client starts",
                methodBody(text, "onCreate").contains("Landroid/app/Activity;->finish()V")
                        && !methodBody(text, "onCreate").contains("importEncryptionKey"));
        check("the R8 pending-intent lambda is neutralized",
                onlyReturns(methodBody(text, "lambda$launchPendingIntent$0")));
        check("the KeyImport activity also closes itself onStart when present",
                !text.contains(".method public onStart()V")
                        || methodBody(text, "onStart").contains("Landroid/app/Activity;->finish()V"));
        check("the KeyImport closeApp path is neutralized",
                onlyReturns(methodBody(text, "closeApp")));
        check("the KeyImport scheduler cannot launch the store intent",
                onlyReturns(methodBody(text, "launchPendingIntent")));
        check("the KeyImport process exit is neutralized",
                onlyReturns(methodBody(text, "exitProcess")));
        check("the guard names both KeyImport kill paths",
                result.notes.contains("onCreate")
                        && result.notes.contains("lambda$launchPendingIntent$0"));
        check("the PAIRIP VM bootstrap remains byte-for-byte intact",
                startupBefore.equals(readText(startup)));

        System.out.println("PLAY WALL KEY IMPORT OK " + (checks - failures) + "/" + checks);
        if (failures > 0) System.exit(1);
    }

    private static String methodBody(String source, String name) {
        String[] lines = source.split("\n");
        StringBuilder body = new StringBuilder();
        boolean inside = false;
        for (String line : lines) {
            if (!inside) {
                int found = line.indexOf(name + "(");
                if (line.startsWith(".method") && found >= 0) {
                    char before = found > 0 ? line.charAt(found - 1) : ' ';
                    if (!Character.isLetterOrDigit(before) && before != '_' && before != '$') {
                        inside = true;
                    }
                }
                continue;
            }
            if (line.startsWith(".end method")) break;
            body.append(line).append('\n');
        }
        return body.toString();
    }

    private static boolean onlyReturns(String body) {
        return body.contains("return-void") && !body.contains("invoke-");
    }

    private static String readText(File file) throws IOException {
        InputStream input = new FileInputStream(file);
        try {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int read;
            while ((read = input.read(chunk)) > 0) out.write(chunk, 0, read);
            return new String(out.toByteArray(), "UTF-8");
        } finally {
            input.close();
        }
    }

    private static void copy(File source, File target) throws IOException {
        target.getParentFile().mkdirs();
        InputStream input = new FileInputStream(source);
        OutputStream output = new FileOutputStream(target);
        try {
            byte[] chunk = new byte[8192];
            int read;
            while ((read = input.read(chunk)) > 0) output.write(chunk, 0, read);
        } finally {
            input.close();
            output.close();
        }
    }

    private static void check(String name, boolean condition) {
        checks++;
        if (condition) {
            System.out.println("  ok   " + name);
        } else {
            failures++;
            System.out.println("  FAIL " + name);
        }
    }
}
