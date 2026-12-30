import com.yinetsu.studio.patch.PatchFailure;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;

/**
 * Host regression test for the patch failure reporter.
 *
 * <p>The old code showed "InvocationTargetException" for every broken patch.
 * The wrapper has to be peeled off so the user sees the real cause.</p>
 */
public final class PatchFailureTest {

    private static int checks = 0;

    public static void main(String[] args) {
        // 1. Reflection wrapper around an OutOfMemoryError.
        OutOfMemoryError oom = new OutOfMemoryError("Failed to allocate a 12582912 byte allocation");
        InvocationTargetException wrapped = new InvocationTargetException(oom);
        String text = PatchFailure.describe(wrapped);
        expect(text.contains("OutOfMemoryError"), "OOM type is reported: " + text);
        expect(text.contains("12582912"), "OOM message is reported: " + text);
        expect(PatchFailure.isMemoryFailure(wrapped), "OOM is detected through the wrapper");
        expect(PatchFailure.rootCause(wrapped) == oom, "root cause is the OOM itself");
        String memoryMessage = PatchFailure.userMessage("Disassembling target dex", wrapped);
        expect(memoryMessage.contains("out of memory"), "memory hint is shown: " + memoryMessage);
        expect(memoryMessage.contains("Disassembling target dex"), "stage is shown: " + memoryMessage);

        // 2. Reflection wrapper around a normal exception.
        InvocationTargetException io = new InvocationTargetException(new IOException("disk is full"));
        String ioText = PatchFailure.describe(io);
        expect(ioText.contains("IOException"), "exception type is reported: " + ioText);
        expect(ioText.contains("disk is full"), "exception message is reported: " + ioText);
        expect(!PatchFailure.isMemoryFailure(io), "a disk error is not a memory error");
        expect(PatchFailure.userMessage("Signing patched APK", io).contains("Signing patched APK"),
                "stage is kept for non memory failures");

        // 3. Plain exception without a wrapper.
        String plain = PatchFailure.describe(new IllegalStateException("smali failed"));
        expect(plain.contains("IllegalStateException") && plain.contains("smali failed"),
                "plain exception is described: " + plain);

        // 4. Plain exception without a message.
        expect(PatchFailure.describe(new RuntimeException()).contains("RuntimeException"),
                "a message-less exception still gets its type");

        // 5. Nested cause chain.
        Throwable nested = new RuntimeException("outer", new IOException("inner cause"));
        expect(PatchFailure.describe(nested).contains("inner cause"),
                "the innermost cause is used: " + PatchFailure.describe(nested));

        // 6. ExceptionInInitializerError wrapper.
        ExceptionInInitializerError init = new ExceptionInInitializerError(new IOException("bad dex"));
        expect(PatchFailure.describe(init).contains("bad dex"),
                "initializer error is unwrapped: " + PatchFailure.describe(init));

        // 7. A cause that points at itself must not loop forever.
        Throwable self = new RuntimeException("self") {
            @Override public synchronized Throwable getCause() { return this; }
        };
        expect(PatchFailure.describe(self).contains("self"), "self referencing cause is safe");

        // 8. Null input.
        expect(PatchFailure.describe(null).length() > 0, "null failure still gets a message");
        expect(!PatchFailure.isMemoryFailure(null), "null failure is not a memory failure");

        // 9. The stack trace is available for the log file.
        expect(PatchFailure.stackTrace(wrapped).contains("InvocationTargetException"),
                "stack trace keeps the original wrapper");

        // 10. The compact dock line is one line and keeps the stage.
        String shortLine = PatchFailure.shortMessage("Disassembling target dex", wrapped);
        expect(!shortLine.contains("\n"), "the short message stays on one line: " + shortLine);
        expect(shortLine.contains("Disassembling target dex") && shortLine.contains("memory"),
                "the short message keeps the stage: " + shortLine);
        expect(!PatchFailure.shortMessage("Signing patched APK", io).contains("\n"),
                "a normal failure is one line too");

        System.out.println("PATCH FAILURE OK " + checks + "/" + checks);
    }

    private static void expect(boolean condition, String label) {
        checks++;
        if (!condition) {
            throw new AssertionError("FAILED: " + label);
        }
    }
}
