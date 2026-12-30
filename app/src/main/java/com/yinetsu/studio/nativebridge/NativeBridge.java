package com.yinetsu.studio.nativebridge;

import android.os.Build;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Typed Java facade for the C++ memory engine.
 *
 * A normal Android app is sandboxed by UID. This bridge never pretends that
 * loading a native library grants access to another app's memory: the native
 * backend still enforces Linux/SELinux access controls. Shared-UID or
 * virtual-space targets are the supported non-root path.
 */
public final class NativeBridge {
    public static final int STATUS_OK = 0;
    public static final int STATUS_INVALID_PID = 1;
    public static final int STATUS_INVALID_ADDRESS = 2;
    public static final int STATUS_INVALID_LENGTH = 3;
    public static final int STATUS_PERMISSION_DENIED = 4;
    public static final int STATUS_MAPS_UNAVAILABLE = 5;
    public static final int STATUS_READ_FAILED = 6;
    public static final int STATUS_WRITE_FAILED = 7;
    public static final int STATUS_NOT_FOUND = 8;

    private static final boolean LOADED;
    private static final String LOAD_ERROR;

    static {
        boolean loaded = false;
        String error = "";
        try {
            System.loadLibrary("yinetsu_native");
            loaded = true;
        } catch (Throwable failure) {
            error = failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();
        }
        LOADED = loaded;
        LOAD_ERROR = error;
    }

    private NativeBridge() {
    }

    public static final class Result {
        public final int status;
        public final String detail;

        Result(int status, String detail) {
            this.status = status;
            this.detail = detail == null ? "" : detail;
        }

        public boolean ok() {
            return status == STATUS_OK;
        }
    }

    public static final class ProcessInfo {
        public final int pid;
        public final int uid;
        public final boolean sameUid;
        public final boolean mapsVisible;
        public final String name;

        ProcessInfo(int pid, int uid, boolean sameUid, boolean mapsVisible, String name) {
            this.pid = pid;
            this.uid = uid;
            this.sameUid = sameUid;
            this.mapsVisible = mapsVisible;
            this.name = name == null ? "unknown" : name;
        }

        @Override public String toString() {
            return name + "  •  pid " + pid + (sameUid ? "  •  SAME UID" : "");
        }
    }

    public static boolean isLoaded() {
        return LOADED;
    }

    public static String loadError() {
        return LOAD_ERROR;
    }

    public static String supportedAbi() {
        String[] abis = Build.SUPPORTED_ABIS;
        return abis != null && abis.length > 0 ? abis[0] : "unknown";
    }

    public static String buildInfo() {
        if (!LOADED) return "Native core offline: " + LOAD_ERROR;
        return nativeBuildInfo();
    }

    public static int pid() {
        return LOADED ? nativePid() : -1;
    }

    public static Result selfTest() {
        if (!LOADED) return new Result(STATUS_NOT_FOUND, "Native core offline: " + LOAD_ERROR);
        return parse(nativeSelfTest());
    }

    public static Result probeProcess(int processId) {
        if (!LOADED) return new Result(STATUS_NOT_FOUND, "Native core offline: " + LOAD_ERROR);
        return parse(nativeProbeProcess(processId));
    }

    public static Result mapSummary(int processId) {
        if (!LOADED) return new Result(STATUS_NOT_FOUND, "Native core offline: " + LOAD_ERROR);
        return parse(nativeMapSummary(processId));
    }

    public static List<ProcessInfo> processSnapshot() {
        if (!LOADED) return Collections.emptyList();
        String[] rows = nativeProcessSnapshot();
        if (rows == null || rows.length == 0) return Collections.emptyList();

        ArrayList<ProcessInfo> output = new ArrayList<>(rows.length);
        for (String row : rows) {
            if (row == null) continue;
            String[] columns = row.split("\t", 5);
            if (columns.length < 5) continue;
            try {
                output.add(new ProcessInfo(
                        Integer.parseInt(columns[0]),
                        Integer.parseInt(columns[1]),
                        "1".equals(columns[2]),
                        "1".equals(columns[3]),
                        columns[4]));
            } catch (NumberFormatException ignored) {
                // Ignore a malformed /proc row; the rest of the snapshot remains useful.
            }
        }
        return output;
    }

    public static byte[] readMemory(int processId, long address, int length) {
        if (!LOADED || processId <= 0 || address <= 0 || length <= 0) return null;
        return nativeReadMemory(processId, address, length);
    }

    public static int writeMemory(int processId, long address, byte[] bytes) {
        if (!LOADED || processId <= 0 || address <= 0 || bytes == null || bytes.length == 0) {
            return STATUS_INVALID_ADDRESS;
        }
        return nativeWriteMemory(processId, address, bytes);
    }

    /**
     * Raw map rows, packed: "start-end\tperms\tpath" per line.
     * One java string per mapping was a lot of JNI traffic for a game with
     * thousands of mappings.
     */
    public static String mapList(int processId) {
        if (!LOADED || processId <= 0) return "";
        String rows = nativeMapList(processId);
        return rows == null ? "" : rows;
    }

    /**
     * Map rows with the engine's region class, packed:
     * "start-end\tperms\tpath\tclass" per line, where class is ca, da, an,
     * he, st, sy, js or as.
     */
    public static String mapClasses(int processId) {
        if (!LOADED || processId <= 0) return "";
        String rows = nativeMapClasses(processId);
        return rows == null ? "" : rows;
    }

    /** Scans the target for a little-endian value. Rows are "0xADDRESS\tDECIMAL". */
    public static List<String> scanValue(int processId, long value, int width, int limit) {
        if (!LOADED || processId <= 0) return Collections.emptyList();
        String[] rows = nativeScanValue(processId, value, width, limit);
        if (rows == null || rows.length == 0) return Collections.emptyList();
        ArrayList<String> output = new ArrayList<>(rows.length);
        for (String row : rows) if (row != null) output.add(row);
        return output;
    }

    /** Writes a little-endian value into the target at the given address. */
    public static int writeValue(int processId, long address, long value, int width) {
        if (!LOADED || processId <= 0 || address <= 0) return STATUS_INVALID_ADDRESS;
        return nativeWriteValue(processId, address, value, width);
    }

    /** Bytes read by the last scan, so Guardian can report the real work. */
    public static long lastScanBytes() {
        return LOADED ? nativeLastScanBytes() : 0L;
    }

    /**
     * Total number of matches the engine holds after the last scan or refine.
     * The rows streamed to Guardian are only the first page, so this is the
     * real count of the result set.
     */
    public static long lastResultCount() {
        return LOADED ? nativeLastResultCount() : -1L;
    }

    /**
     * The number of matches of EVERY data type after the last scan (5.4.16).
     *
     * <p>An AUTO search looks for the value in six widths at once and the
     * byte width produces a match for every byte that equals the low byte of
     * the value. The breakdown tells the user which width really holds the
     * value they are after: "byte=781,dword=1" means the DWORD is the one to
     * refine.</p>
     */
    public static String typeBreakdown() {
        return LOADED ? nativeTypeBreakdown() : "";
    }

    /**
     * Message of the last failed native call. The native layer never returns a
     * bare null without a reason, so the agent can report the real error.
     */
    public static String lastError() {
        if (!LOADED) return "native core offline: " + LOAD_ERROR;
        String message = nativeLastError();
        return message == null ? "" : message;
    }

    /**
     * Scans with a key=value spec string.
     *
     * The rows come back PACKED: "0xADDR\tVALUE\tTYPE" per line, one java
     * string for the whole page. The old code built one java string per row
     * and every row was rebuilt again as a JSON object on the way out.
     * Returns null when the native library is not loaded.
     */
    public static String scanSpec(int processId, String spec, long limit) {
        if (!LOADED || processId <= 0) return null;
        return nativeScanSpec(processId, spec, limit);
    }

    /** Refines the last scan with a key=value spec string. Null when the native library is not loaded. */
    public static String refineSpec(int processId, String spec) {
        if (!LOADED || processId <= 0) return null;
        return nativeRefineSpec(processId, spec);
    }

    /**
     * A page of the FULL result set of the last scan or refine.
     *
     * The wire carries one page, the engine keeps every match. Without this
     * the user saw a result that "disappeared" after a refine: it was simply
     * outside the first page that travelled over the wire.
     */
    public static String resultRows(long offset, int max) {
        if (!LOADED || offset < 0L || max <= 0) return "";
        return nativeResultRows(offset, max);
    }

    /**
     * The message of the last scan or refine.
     *
     * It carries the telemetry of the run (the phase times, the dead and the
     * cold addresses), so the log explains a slow run instead of guessing.
     */
    public static String lastMessage() {
        if (!LOADED) return "";
        String message = nativeLastMessage();
        return message == null ? "" : message;
    }

    /** Progress of the scan that runs right now. */
    public static final class ScanProgress {
        public final int rows;
        public final long total;
        public final long bytes;
        public final boolean done;
        public final String error;
        /** Wall clock time of the run in milliseconds. */
        public final double elapsedMs;
        /** Worker threads that walked the memory. */
        public final int workers;
        /** "direct" (in process) or "process_vm" (kernel copy). */
        public final String path;
        /** Legacy telemetry: zero because the full-coverage engine skips no cold pages. */
        public final long coldBytesSkipped;
        /** File-backed bytes that were really walked (5.4.3). */
        public final long fileBytesWalked;

        ScanProgress(int rows, long total, long bytes, boolean done, String error,
                     double elapsedMs, int workers, String path) {
            this(rows, total, bytes, done, error, elapsedMs, workers, path, 0L, 0L);
        }

        ScanProgress(int rows, long total, long bytes, boolean done, String error,
                     double elapsedMs, int workers, String path,
                     long coldBytesSkipped, long fileBytesWalked) {
            this.rows = rows;
            this.total = total;
            this.bytes = bytes;
            this.done = done;
            this.error = error == null ? "" : error;
            this.elapsedMs = elapsedMs;
            this.workers = workers;
            this.path = path == null ? "" : path;
            this.coldBytesSkipped = coldBytesSkipped;
            this.fileBytesWalked = fileBytesWalked;
        }
    }

    /** Reads the live progress of the running scan. Never blocks. */
    public static ScanProgress scanProgress() {
        if (!LOADED) return new ScanProgress(0, 0L, 0L, true, "native core offline", 0.0, 0, "");
        String encoded = nativeScanProgress();
        if (encoded == null) return new ScanProgress(0, 0L, 0L, true, "no progress", 0.0, 0, "");
        // The cold page fields of 5.4.3 are appended at the end, so the limit
        // is 10: an old engine (8 fields) still parses fine.
        String[] columns = encoded.split("\t", 10);
        if (columns.length < 4) return new ScanProgress(0, 0L, 0L, true, "bad progress", 0.0, 0, "");
        try {
            double elapsed = 0.0;
            int workers = 0;
            String path = "";
            long coldBytes = 0L;
            long fileBytes = 0L;
            if (columns.length > 5) {
                try {
                    elapsed = Double.parseDouble(columns[5]);
                } catch (NumberFormatException ignored) {
                }
            }
            if (columns.length > 6) {
                try {
                    workers = Integer.parseInt(columns[6]);
                } catch (NumberFormatException ignored) {
                }
            }
            if (columns.length > 7) path = columns[7];
            if (columns.length > 8) {
                try {
                    coldBytes = Long.parseLong(columns[8]);
                } catch (NumberFormatException ignored) {
                }
            }
            if (columns.length > 9) {
                try {
                    fileBytes = Long.parseLong(columns[9]);
                } catch (NumberFormatException ignored) {
                }
            }
            return new ScanProgress(
                    Integer.parseInt(columns[0]),
                    Long.parseLong(columns[1]),
                    Long.parseLong(columns[2]),
                    "1".equals(columns[3]),
                    columns.length > 4 ? columns[4] : "",
                    elapsed,
                    workers,
                    path,
                    coldBytes,
                    fileBytes);
        } catch (NumberFormatException failure) {
            return new ScanProgress(0, 0L, 0L, true, "bad progress", 0.0, 0, "");
        }
    }

    /** Legacy skipped-cold counter; full coverage keeps it at zero. */
    public static long coldBytesSkipped() {
        if (!LOADED) return 0L;
        return nativeColdBytesSkipped();
    }

    /**
     * File-backed bytes that were really walked by the last scan (5.4.3).
     * Zero when the native core is not loaded.
     */
    public static long fileBytesWalked() {
        if (!LOADED) return 0L;
        return nativeFileBytesWalked();
    }

    /**
     * Version of the engine that is loaded right now, for example
     * "5.4.0-fast". The Guardian app compares it with the version it ships,
     * so a target that still carries an OLD engine is reported instead of
     * silently running the slow scanner.
     */
    public static String engineVersion() {
        if (!LOADED) return "";
        String info = nativeBuildInfo();
        if (info == null) return "";
        // "Yinetsu Native 5.4.0-fast • arm64-v8a • 64-bit • API 34"
        String[] parts = info.split(" ");
        for (int index = 0; index + 1 < parts.length; index++) {
            if ("Native".equals(parts[index])) return parts[index + 1];
        }
        return "";
    }

    /**
     * Rows found by the running scan, starting at 'offset'. The rows are
     * packed the same way as scanSpec.
     */
    public static String liveRows(long offset, int max) {
        if (!LOADED || offset < 0L || max <= 0) return "";
        String rows = nativeLiveRows(offset, max);
        return rows == null ? "" : rows;
    }

    /**
     * Empties the live feed. It is called before every scan so the result
     * stream never mixes the rows of two different runs.
     */
    public static void resetLiveFeed() {
        if (!LOADED) return;
        nativeScanReset();
    }

    /** Cooperatively stops the running native scan or refine. */
    public static void cancelScan() {
        if (!LOADED) return;
        nativeScanCancel();
    }

    /** Clears paged rows and the refine baseline, not only the agent preview. */
    public static void clearResults() {
        if (!LOADED) return;
        nativeClearResults();
    }

    /** Block edit (mode=editAll/fill/revert in the spec). "OK|<count>" or "ERR|<message>". Null when not loaded. */
    public static String editSpec(int processId, String spec) {
        if (!LOADED || processId <= 0) return null;
        return nativeEditSpec(processId, spec);
    }

    /** Block operation (mode=write/fillMem/copyMem in the spec). "OK|<detail>" or "ERR|<message>". Null when not loaded. */
    public static String blockSpec(int processId, String spec) {
        if (!LOADED || processId <= 0) return null;
        return nativeBlockSpec(processId, spec);
    }

    /** Time hook (mode=speed/speedGet/timeJump/clockFreeze in the spec). "OK|<speed>" or "ERR|<message>". Null when not loaded. */
    public static String timeSpec(String spec) {
        if (!LOADED) return null;
        return nativeTimeSpec(spec);
    }

    private static Result parse(String encoded) {
        if (encoded == null) return new Result(STATUS_NOT_FOUND, "No native response");
        int separator = encoded.indexOf('\t');
        if (separator < 0) return new Result(STATUS_NOT_FOUND, encoded);
        try {
            int status = Integer.parseInt(encoded.substring(0, separator));
            return new Result(status, encoded.substring(separator + 1));
        } catch (NumberFormatException failure) {
            return new Result(STATUS_NOT_FOUND, encoded);
        }
    }

    private static native String nativeBuildInfo();
    private static native int nativePid();
    private static native String nativeSelfTest();
    private static native String nativeProbeProcess(int processId);
    private static native String[] nativeProcessSnapshot();
    private static native String nativeMapSummary(int processId);
    private static native byte[] nativeReadMemory(int processId, long address, int length);
    private static native int nativeWriteMemory(int processId, long address, byte[] bytes);
    private static native String nativeMapList(int processId);
    private static native String nativeMapClasses(int processId);
    private static native String[] nativeScanValue(int processId, long value, int width, int limit);
    private static native long nativeLastScanBytes();
    private static native long nativeLastResultCount();
    private static native int nativeWriteValue(int processId, long address, long value, int width);

    private static native String nativeScanSpec(int processId, String spec, long limit);
    private static native String nativeRefineSpec(int processId, String spec);
    private static native String nativeResultRows(long offset, int max);
    private static native String nativeLastMessage();
    private static native String nativeTypeBreakdown();
    private static native String nativeScanProgress();
    private static native long nativeColdBytesSkipped();
    private static native long nativeFileBytesWalked();
    private static native String nativeLiveRows(long offset, int max);
    private static native void nativeScanReset();
    private static native void nativeScanCancel();
    private static native void nativeClearResults();
    private static native String nativeLastError();
    private static native String nativeEditSpec(int processId, String spec);
    private static native String nativeBlockSpec(int processId, String spec);
    private static native String nativeTimeSpec(String spec);
}
