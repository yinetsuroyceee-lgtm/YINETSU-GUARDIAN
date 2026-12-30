package com.yinetsu.studio.patch;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.InvocationTargetException;

/**
 * Turns a raw patch failure into something a human can act on.
 *
 * <p>The patch engine calls baksmali, smali and apksig through reflection.
 * When one of those libraries throws, Java wraps it in an
 * {@link InvocationTargetException} whose own message is null. The old
 * behaviour showed that wrapper to the user, so every real failure looked
 * like the same useless word: "InvocationTargetException".</p>
 *
 * <p>This class peels the wrapper off, keeps the original cause and produces
 * one short line for the UI plus a full stack trace for the log file. It has
 * no Android dependency so the host regression tests can use it directly.</p>
 */
public final class PatchFailure {

    /** Longest root-cause text shown in the result card. */
    private static final int MAX_SUMMARY = 220;

    private PatchFailure() {
    }

    /**
     * Returns the exception that actually went wrong.
     *
     * <p>Reflection wrappers are unwrapped first, then the ordinary cause
     * chain. The chain walk is bounded so a self referencing cause can never
     * turn the error report into an endless loop.</p>
     */
    public static Throwable rootCause(Throwable failure) {
        if (failure == null) return null;
        Throwable current = failure;
        for (int guard = 0; guard < 16 && current != null; guard++) {
            if (current instanceof InvocationTargetException) {
                Throwable target = ((InvocationTargetException) current).getTargetException();
                if (target != null && target != current) {
                    current = target;
                    continue;
                }
            }
            if (current instanceof ExceptionInInitializerError) {
                Throwable target = current.getCause();
                if (target != null && target != current) {
                    current = target;
                    continue;
                }
            }
            Throwable cause = current.getCause();
            if (cause != null && cause != current) {
                current = cause;
                continue;
            }
            break;
        }
        return current == null ? failure : current;
    }

    /** True when the patch ran out of memory. */
    public static boolean isMemoryFailure(Throwable failure) {
        Throwable root = rootCause(failure);
        if (root == null) return false;
        if (root instanceof OutOfMemoryError) return true;
        String type = root.getClass().getName();
        String message = root.getMessage();
        if (type.contains("OutOfMemory")) return true;
        return message != null && message.toLowerCase().contains("outofmemory");
    }

    /**
     * True when a dex id table did not fit the 16 bit index space.
     *
     * <p>dexlib2 stores every id with a 16 bit index. When a table grows past
     * 65536 entries the writer throws "Unsigned short value out of range" and
     * the dex is never finished. The engine uses this to split the classes of
     * an oversized target over several dex files instead of dying.</p>
     */
    public static boolean isDexPoolOverflow(Throwable failure) {
        Throwable current = failure;
        for (int guard = 0; guard < 16 && current != null; guard++) {
            String message = current.getMessage();
            if (message != null) {
                String lower = message.toLowerCase();
                if (lower.contains("short value out of range")) return true;
            }
            Throwable cause = current.getCause();
            if (cause == null || cause == current) break;
            current = cause;
        }
        return false;
    }

    /** One line summary of the real cause, without the reflection noise. */
    public static String describe(Throwable failure) {
        Throwable root = rootCause(failure);
        if (root == null) return "Unknown patch failure";
        String type = root.getClass().getSimpleName();
        String message = root.getMessage();
        if (message == null || message.trim().length() == 0) return type;
        String text = type + ": " + message.trim().replace('\n', ' ');
        return text.length() <= MAX_SUMMARY ? text : text.substring(0, MAX_SUMMARY - 1) + "…";
    }

    /** One compact line for the progress dock. */
    public static String shortMessage(String stage, Throwable failure) {
        String where = stage == null || stage.trim().length() == 0
                ? "Patch engine" : stage.trim();
        if (isMemoryFailure(failure)) {
            return where + " ran out of memory • " + describe(failure);
        }
        return where + " failed • " + describe(failure);
    }

    /** The message shown in the failure card: where it broke and why. */
    public static String userMessage(String stage, Throwable failure) {
        String where = stage == null || stage.trim().length() == 0
                ? "Patch engine" : stage.trim();
        String cause = describe(failure);
        if (isMemoryFailure(failure)) {
            return where + " ran out of memory\n" + cause
                    + "\nGuardian already retried in low-memory mode.";
        }
        if (isDexPoolOverflow(failure)) {
            return where + " failed\n" + cause
                    + "\nThe target dex does not fit the 64K id limit and cannot be split further.";
        }
        return where + " failed\n" + cause;
    }

    /** Full stack trace of the original failure, for the workspace log. */
    public static String stackTrace(Throwable failure) {
        if (failure == null) return "";
        StringWriter writer = new StringWriter();
        PrintWriter printer = new PrintWriter(writer);
        failure.printStackTrace(printer);
        printer.flush();
        return writer.toString();
    }
}
