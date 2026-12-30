package com.yinetsu.inject;

import com.yinetsu.studio.nativebridge.NativeBridge;

import android.content.Context;
import android.content.Intent;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The Yinetsu bridge agent.
 *
 * It is injected into the target app and runs INSIDE the target process, so it
 * can reach the whole memory of that app: the native engine reads and writes
 * /proc/self/maps of its own process, which no sandbox can block.
 *
 * The agent has NO user interface. It only opens a local socket to the Yinetsu
 * Guardian overlay and serves memory commands over JSON lines (protocol v2):
 *
 *   Handshake (unchanged):
 *     client -> "YINETSU-AGENT|1|<package>|<pid>"
 *     server -> "ACK..." line
 *   After the handshake both sides speak one JSON object per line.
 *
 * The Guardian app is the server and the agent dials it, so the agent only needs the
 * Guardian app to be alive. When the target has no INTERNET permission the agent
 * falls back to a local unix socket and announces itself with a broadcast.
 */
public final class YinetsuAgent {
    /** Ports the Guardian bridge listens on. The agent tries them in order. */
    private static final int[] BRIDGE_PORTS = {38999, 39000, 39001, 39002};
    private static final String HELLO = "YINETSU-AGENT|1|";
    private static final String ACTION_READY = "zenx.yinetsu.guardian.action.AGENT_READY";
    private static final String GUARDIAN_PACKAGE = "zenx.yinetsu.guardian";
    private static final long RETRY_MS = 2000L;

    /** Hits are shipped to the Guardian app in chunks of this many rows. */
    private static final int HIT_CHUNK = 200;
    /**
     * The rows that travel over the wire during ONE run.
     *
     * The engine keeps every match (that is what the next refine walks), but
     * shipping 200k rows as JSON costs the phone more than the engine needs
     * for the refine itself: the JSON build, the socket write and the parse
     * on the app side are the reason a refine looked like it was scanning
     * again. The stream is a PREVIEW: the panel asks the engine for the next
     * page when the user wants more.
     */
    private static final int MAX_STREAM_ROWS = 1024;
    /** Default freeze interval in milliseconds. */
    private static final long FREEZE_DEFAULT_INTERVAL_MS = 8L;
    /** Dump / memory block chunk size in bytes. */
    private static final int BLOCK_CHUNK = 65536;

    private static volatile boolean started = false;
    private static final Object START_LOCK = new Object();
    /** Guards the socket so a scan reply never interleaves with a pong. */
    private static final Object WRITE_LOCK = new Object();
    /** Process-wide scan lock: one native scan at a time, even after reconnect. */
    private static final AtomicBoolean SCAN_ACTIVE = new AtomicBoolean(false);

    /** Last scan result rows: {address(hex), value, type, flags}. Paged by `results`. */
    private static final List<String[]> RESULTS = new ArrayList<String[]>();
    private static final Object RESULTS_LOCK = new Object();

    /** Frozen slots, rewritten by the "yinetsu-freeze" daemon. */
    private static final List<FreezeSlot> FROZEN = new ArrayList<FreezeSlot>();
    private static final Object FROZEN_LOCK = new Object();

    /**
     * Cached map rows. The map of a process changes rarely, but the editor
     * asks for it on every open and the old code rebuilt AND re-serialized
     * the whole list every time.
     */
    private static final List<String[]> MAP_ROWS = new ArrayList<String[]>();
    private static final Object MAPS_LOCK = new Object();
    private static long mapsStamp = 0L;
    private static final long MAPS_TTL_MS = 1500L;

    private YinetsuAgent() {
    }

    /** Entry point called from the patched launcher activity. */
    public static void start(Context context) {
        if (context == null) return;
        synchronized (START_LOCK) {
            if (started) return;
            Context application = null;
            try {
                application = context.getApplicationContext();
            } catch (Throwable failure) {
                // A context reached before its base is attached can still be
                // useful for packageName and broadcasts. Never abort startup.
            }
            final Context app = application != null ? application : context;
            try {
                android.util.Log.i("YinetsuPerf", "agent start pkg=" + context.getPackageName()
                        + " pid=" + NativeBridge.pid()
                        + " engine=" + NativeBridge.buildInfo());
            } catch (Throwable failure) {
                try {
                    android.util.Log.w("YinetsuPerf", "agent engine probe failed", failure);
                } catch (Throwable ignored) {
                }
            }
            Thread worker = new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        serve(app);
                    } finally {
                        // A stopped worker must be restartable on the next hook.
                        // Taking START_LOCK also avoids racing the initial start.
                        synchronized (START_LOCK) {
                            started = false;
                        }
                    }
                }
            }, "yinetsu-agent");
            try {
                worker.setDaemon(true);
                worker.start();
                // Only a really running worker owns the one-shot guard. A
                // failed Thread.start() must be recoverable on the next hook.
                started = true;
            } catch (Throwable failure) {
                started = false;
                try {
                    android.util.Log.e("YinetsuPerf", "agent thread start failed", failure);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** Freeze slot: one address kept at a fixed value on its own interval. */
    private static final class FreezeSlot {
        long address;
        String value;
        String type;
        long intervalMs;
        long lastWrite;

        FreezeSlot(long address, String value, String type, long intervalMs) {
            this.address = address;
            this.value = value;
            this.type = type;
            this.intervalMs = intervalMs;
            this.lastWrite = 0L;
        }
    }

    /* ----------------------------------------------------------------- loop */

    private static void serve(Context context) {
        long lastFailureLog = 0L;
        while (true) {
            try {
                if (!connectTcp(context)) connectLocal(context);
            } catch (Throwable failure) {
                long now = System.currentTimeMillis();
                if (now - lastFailureLog >= 10000L) {
                    lastFailureLog = now;
                    try {
                        android.util.Log.w("YinetsuPerf", "agent connection failed: "
                                + safeMessage(failure));
                    } catch (Throwable ignored) {
                    }
                }
            }
            try {
                Thread.sleep(RETRY_MS);
            } catch (InterruptedException ignored) {
                // There is no shutdown path for an in-process agent. An
                // interruption is not a reason to leave the target offline.
            }
        }
    }

    /** Dials the Guardian bridge over TCP. Returns false when it is not reachable. */
    private static boolean connectTcp(Context context) {
        for (int port : BRIDGE_PORTS) {
            Socket socket = null;
            try {
                socket = new Socket();
                socket.connect(new java.net.InetSocketAddress(
                        InetAddress.getByName("127.0.0.1"), port), 1200);
                socket.setTcpNoDelay(true);
                socket.setSoTimeout(2000);
                BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), "UTF-8"));
                OutputStream output = socket.getOutputStream();
                send(output, HELLO + context.getPackageName() + "|" + NativeBridge.pid());
                String ack = reader.readLine();
                if (ack == null || !ack.startsWith("ACK")) {
                    socket.close();
                    continue;
                }
                socket.setSoTimeout(0);
                handle(context, reader, output);
                return true;
            } catch (Throwable failure) {
                try {
                    if (socket != null) socket.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return false;
    }

    /**
     * Fallback path for targets without the INTERNET permission: a local unix
     * socket Guardian can dial, announced through a broadcast.
     */
    private static boolean connectLocal(Context context) {
        LocalServerSocket server = null;
        try {
            // The Guardian app derives this name from the package, so no handshake is
            // needed and the target needs no INTERNET permission.
            String name = "yinetsu.agent." + context.getPackageName();
            server = new LocalServerSocket(name);
            announce(context, name);
            LocalSocket client = server.accept();
            client.setSoTimeout(2000);
            BufferedReader reader = new BufferedReader(new InputStreamReader(client.getInputStream(), "UTF-8"));
            OutputStream output = client.getOutputStream();
            send(output, HELLO + context.getPackageName() + "|" + NativeBridge.pid());
            String ack = reader.readLine();
            if (ack == null || !ack.startsWith("ACK")) return false;
            client.setSoTimeout(0);
            handle(context, reader, output);
            return true;
        } catch (Throwable failure) {
            return false;
        } finally {
            try {
                if (server != null) server.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /** Tells the Guardian app where the local socket lives. */
    private static void announce(Context context, String socketName) {
        try {
            Intent intent = new Intent(ACTION_READY);
            intent.setPackage(GUARDIAN_PACKAGE);
            intent.putExtra("package", context.getPackageName());
            intent.putExtra("pid", NativeBridge.pid());
            intent.putExtra("socket", socketName);
            context.sendBroadcast(intent);
        } catch (Throwable ignored) {
        }
    }

    /**
     * One command loop. The handshake already happened. After it, every line is
     * one JSON object (except PING, which is always answered immediately even
     * while a scan is running). A failure in one command never kills the loop:
     * it gets an {"t":"err",...} reply and we keep reading.
     */
    private static void handle(Context context, BufferedReader reader, OutputStream output) throws IOException {
        final String packageName = context.getPackageName();
        String line;
        while ((line = reader.readLine()) != null) {
            if (line.length() == 0) continue;
            if (line.startsWith("PING")) {
                // The heartbeat must always be answered, even while a scan is
                // running: a late pong would make the Guardian app call the target dead.
                send(output, "PONG|" + packageName + "|" + NativeBridge.pid());
                continue;
            }
            if ("CANCEL".equals(line)) {
                // Out-of-band like PING: the scan owns the JSON reply stream,
                // so cancellation must never wait for that stream's lock.
                NativeBridge.cancelScan();
                continue;
            }
            try {
                JSONObject request = new JSONObject(line);
                dispatch(output, packageName, request);
            } catch (Throwable failure) {
                try {
                    send(output, err("invalid json: " + safeMessage(failure)));
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static void dispatch(OutputStream output, String packageName, JSONObject request) throws Exception {
        String cmd = request.optString("cmd", null);
        if (cmd == null || cmd.length() == 0) {
            send(output, err("missing cmd"));
            return;
        }
        if ("ping".equals(cmd)) {
            ping(output, packageName);
        } else if ("info".equals(cmd)) {
            info(output);
        } else if ("scan".equals(cmd)) {
            scan(output, request);
        } else if ("refine".equals(cmd)) {
            refine(output, request);
        } else if ("results".equals(cmd)) {
            results(output, request);
        } else if ("resultPage".equals(cmd)) {
            resultPage(output, request);
        } else if ("clear".equals(cmd)) {
            clear(output);
        } else if ("read".equals(cmd)) {
            read(output, request);
        } else if ("write".equals(cmd)) {
            write(output, request);
        } else if ("writeBlock".equals(cmd)) {
            writeBlock(output, request);
        } else if ("editAll".equals(cmd)) {
            editAll(output, request);
        } else if ("fill".equals(cmd)) {
            fill(output, request);
        } else if ("revert".equals(cmd)) {
            revert(output);
        } else if ("freeze".equals(cmd)) {
            freeze(output, request);
        } else if ("unfreeze".equals(cmd)) {
            unfreeze(output, request);
        } else if ("unfreezeAll".equals(cmd)) {
            unfreezeAll(output);
        } else if ("freezes".equals(cmd)) {
            freezes(output);
        } else if ("speed".equals(cmd)) {
            speed(output, request);
        } else if ("speedGet".equals(cmd)) {
            speedGet(output);
        } else if ("timeJump".equals(cmd)) {
            timeJump(output, request);
        } else if ("clockFreeze".equals(cmd)) {
            clockFreeze(output, request);
        } else if ("clockGet".equals(cmd)) {
            clockGet(output);
        } else if ("audioSync".equals(cmd)) {
            audioSync(output, request);
        } else if ("maps".equals(cmd)) {
            maps(output, request);
        } else if ("mem".equals(cmd)) {
            mem(output, request);
        } else if ("fillMem".equals(cmd)) {
            fillMem(output, request);
        } else if ("copyMem".equals(cmd)) {
            copyMem(output, request);
        } else if ("dump".equals(cmd)) {
            dump(output, request);
        } else if ("neighbors".equals(cmd)) {
            neighbors(output, request);
        } else if ("freezeMany".equals(cmd)) {
            freezeMany(output, request);
        } else {
            send(output, err("unknown command: " + cmd));
        }
    }

    /* ---------------------------------------------------------------- senders */

    private static void send(OutputStream output, String line) throws IOException {
        synchronized (WRITE_LOCK) {
            output.write((line + "\n").getBytes("UTF-8"));
            output.flush();
        }
    }

    private static void send(OutputStream output, JSONObject object) throws IOException {
        send(output, object.toString());
    }

    private static JSONObject err(String message) {
        return obj("t", "err", "msg", message == null ? "" : message);
    }

    private static JSONObject ok() {
        return obj("t", "ok");
    }

    private static JSONObject pong(String packageName) {
        return obj("t", "pong", "pkg", packageName, "pid", NativeBridge.pid());
    }

    private static JSONObject obj(Object... pairs) {
        JSONObject object = new JSONObject();
        try {
            for (int i = 0; i + 1 < pairs.length; i += 2) {
                object.put(String.valueOf(pairs[i]), pairs[i + 1]);
            }
        } catch (Exception failure) {
            throw new RuntimeException(failure);
        }
        return object;
    }

    /* ------------------------------------------------------------- row packing */

    /** Appends one row to a packed buffer: fields separated by '\t'. */
    private static void packRow(StringBuilder out, String first, String second, String third) {
        if (out.length() > 0) out.append('\n');
        out.append(first);
        out.append('\t');
        out.append(second);
        out.append('\t');
        out.append(third);
    }

    /** Splits a packed buffer into its lines. */
    private static List<String> splitLines(String packed) {
        List<String> lines = new ArrayList<String>();
        if (packed == null || packed.length() == 0) return lines;
        int start = 0;
        final int length = packed.length();
        while (start <= length) {
            int end = packed.indexOf('\n', start);
            if (end < 0) end = length;
            if (end > start) lines.add(packed.substring(start, end));
            if (end >= length) break;
            start = end + 1;
        }
        return lines;
    }

    /** Number of rows inside a packed buffer. */
    private static int countPackedRows(String packed) {
        if (packed == null || packed.length() == 0) return 0;
        int rows = 1;
        for (int index = 0; index < packed.length(); index++) {
            if (packed.charAt(index) == '\n') rows++;
        }
        return rows;
    }

    /* -------------------------------------------------------------- commands */

    private static void ping(OutputStream output, String packageName) throws IOException {
        send(output, pong(packageName));
    }

    private static void info(OutputStream output) throws IOException {
        // The engine string is the REAL build stamp of the library that is
        // loaded inside the target. The Guardian app compares it with the
        // version it ships, so a target that still carries an old engine is
        // reported instead of silently running the slow scanner.
        send(output, obj("t", "info",
                "pid", NativeBridge.pid(),
                "engine", NativeBridge.isLoaded() ? NativeBridge.buildInfo() : "offline",
                "engineTag", NativeBridge.isLoaded() ? NativeBridge.engineVersion() : "offline",
                "maps", mapCount(),
                "speed", speedGetValue()));
    }

    private static int mapCount() {
        try {
            final String rows = NativeBridge.mapList(NativeBridge.pid());
            return rows == null ? 0 : countPackedRows(rows);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static double speedGetValue() {
        try {
            String resp = NativeBridge.timeSpec("mode=speedGet");
            if (resp != null && resp.startsWith("OK|")) {
                return Double.parseDouble(resp.substring(3));
            }
        } catch (Throwable ignored) {
        }
        return 1.0;
    }

    /** Starts a scan on the "yinetsu-scan" worker; PING keeps being answered inline. */
    private static void scan(final OutputStream output, final JSONObject request) throws IOException {
        if (!SCAN_ACTIVE.compareAndSet(false, true)) {
            send(output, err("scan already running"));
            return;
        }
        Thread worker = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    doScan(output, request);
                } catch (Throwable failure) {
                    try {
                        send(output, err("scan failed: " + safeMessage(failure)));
                    } catch (Throwable ignored) {
                    }
                } finally {
                    SCAN_ACTIVE.set(false);
                }
            }
        }, "yinetsu-scan");
        worker.setDaemon(true);
        worker.start();
    }

    private static void doScan(OutputStream output, JSONObject request) throws Exception {
        if (!NativeBridge.isLoaded()) {
            send(output, err("native engine unavailable"));
            return;
        }
        int pid = NativeBridge.pid();
        String mode = request.getString("mode");
        String spec = buildSpec(request, mode);
        long limit = optLong(request, "limit", 4096L);
        // Marker first so the Guardian knows the stream really started.
        send(output, obj("t", "begin", "count", 0));
        // The live feed is reset first: a streamer must never see the rows
        // of an older scan.
        NativeBridge.resetLiveFeed();
        final StreamState state = new StreamState();
        final Thread streamer = startStreamer(output, state);
        String packed = NativeBridge.scanSpec(pid, spec, limit);
        finishStream(state);
        waitForStreamer(streamer, state);
        if (packed == null) {
            send(output, err("scan failed: " + NativeBridge.lastError()));
            return;
        }
        List<String[]> collected = collectRows(packed);
        replaceResults(collected);
        NativeBridge.ScanProgress progress = NativeBridge.scanProgress();
        // The log shows the REAL match count of the engine, not only the page
        // that travelled over the wire.
        logPerf("scan", mode, progress, NativeBridge.lastResultCount());
        send(output, obj("t", "end", "count", collected.size(),
                "total", NativeBridge.lastResultCount(),
                // The breakdown per data type: the user needs to know WHICH
                // width really holds the value they are after.
                "types", NativeBridge.typeBreakdown(),
                "bytes", NativeBridge.lastScanBytes(),
                "ms", (long) progress.elapsedMs,
                "path", progress.path,
                "workers", progress.workers,
                // The telemetry of the run: the phase times, the dead and the
                // cold addresses. The panel shows it, the log keeps it.
                "detail", NativeBridge.lastMessage(),
                "rows", packed));
    }

    private static void refine(final OutputStream output, final JSONObject request) throws IOException {
        if (!SCAN_ACTIVE.compareAndSet(false, true)) {
            send(output, err("scan already running"));
            return;
        }
        Thread worker = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    doRefine(output, request);
                } catch (Throwable failure) {
                    try {
                        send(output, err("refine failed: " + safeMessage(failure)));
                    } catch (Throwable ignored) {
                    }
                } finally {
                    SCAN_ACTIVE.set(false);
                }
            }
        }, "yinetsu-scan");
        worker.setDaemon(true);
        worker.start();
    }

    private static void doRefine(OutputStream output, JSONObject request) throws Exception {
        if (!NativeBridge.isLoaded()) {
            send(output, err("native engine unavailable"));
            return;
        }
        int pid = NativeBridge.pid();
        String mode = request.getString("mode");
        // The refine spec carries its own row cap: the engine returns the
        // survivors it kept, the agent streams only the first page of them.
        String spec = buildSpec(request, mode)
                + ";limit=" + optLong(request, "limit", 4096L);
        send(output, obj("t", "begin", "count", 0));
        NativeBridge.resetLiveFeed();
        final StreamState state = new StreamState();
        final Thread streamer = startStreamer(output, state);
        String packed = NativeBridge.refineSpec(pid, spec);
        finishStream(state);
        waitForStreamer(streamer, state);
        if (packed == null) {
            send(output, err("refine failed: " + NativeBridge.lastError()));
            return;
        }
        List<String[]> collected = collectRows(packed);
        replaceResults(collected);
        NativeBridge.ScanProgress progress = NativeBridge.scanProgress();
        logPerf("refine", mode, progress, NativeBridge.lastResultCount());
        send(output, obj("t", "end", "count", collected.size(),
                "total", NativeBridge.lastResultCount(),
                // The breakdown per data type: the user needs to know WHICH
                // width really holds the value they are after.
                "types", NativeBridge.typeBreakdown(),
                "bytes", NativeBridge.lastScanBytes(),
                "ms", (long) progress.elapsedMs,
                "path", progress.path,
                "workers", progress.workers,
                // The telemetry of the run: the phase times, the dead and the
                // cold addresses. The panel shows it, the log keeps it.
                "detail", NativeBridge.lastMessage(),
                "rows", packed));
    }

    /**
     * Writes one line into the log of the TARGET process.
     *
     * "adb logcat -s YinetsuPerf" shows how long the engine really took, how
     * much memory it walked and which read path it used. That is the proof
     * that the fast engine is the one that is running.
     *
     * The 5.4.3 fields are appended: the cold bytes of the file-backed
     * mappings that were skipped and the file-backed bytes that were really
     * walked. A slow scan can be attributed instead of guessed.
     */
    private static void logPerf(String kind, String mode, NativeBridge.ScanProgress progress,
                                long rows) {
        try {
            double mb = progress.bytes / (1024.0 * 1024.0);
            double speed = progress.elapsedMs > 0.0 ? (mb / (progress.elapsedMs / 1000.0)) : 0.0;
            android.util.Log.i("YinetsuPerf", kind + " mode=" + mode
                    + " ms=" + Math.round(progress.elapsedMs)
                    + " mb=" + String.format(java.util.Locale.US, "%.1f", mb)
                    + " mbps=" + String.format(java.util.Locale.US, "%.0f", speed)
                    + " hits=" + rows
                    + " workers=" + progress.workers
                    + " path=" + progress.path
                    + " coldBytesSkipped=" + progress.coldBytesSkipped
                    + " fileBytesWalked=" + progress.fileBytesWalked
                    + " engine=" + NativeBridge.engineVersion()
                    + " detail=" + NativeBridge.lastMessage());
        } catch (Throwable ignored) {
        }
    }

    /** Converts the packed native rows into the shared result shape. */
    private static List<String[]> collectRows(String packed) {
        List<String[]> collected = new ArrayList<String[]>();
        if (packed == null || packed.length() == 0) return collected;
        int start = 0;
        final int length = packed.length();
        while (start <= length) {
            int end = packed.indexOf('\n', start);
            if (end < 0) end = length;
            if (end > start) {
                String[] parts = splitTab(packed.substring(start, end));
                String address = parts.length > 0 ? parts[0] : "";
                String value = parts.length > 1 ? parts[1] : "";
                String type = parts.length > 2 ? parts[2] : "";
                collected.add(new String[]{address, value, type, ""});
            }
            if (end >= length) break;
            start = end + 1;
        }
        return collected;
    }

    /** Publishes a complete result set in one atomic swap. */
    private static void replaceResults(List<String[]> collected) {
        synchronized (RESULTS_LOCK) {
            RESULTS.clear();
            RESULTS.addAll(collected);
        }
    }

    /**
     * Streams the rows to the Guardian WHILE the engine is still walking the
     * memory. The old agent waited for the whole scan and only then sent the
     * rows, so the panel stayed empty for the whole run.
     */
    private static final class StreamState {
        volatile boolean finished = false;
        volatile boolean done = false;
        volatile long rows = 0L;
        /** The preview is full: the engine keeps the rest of the matches. */
        volatile boolean capped = false;
    }

    private static Thread startStreamer(final OutputStream output, final StreamState state) {
        Thread thread = new Thread(new Runnable() {
            @Override public void run() {
                long offset = 0L;
                long lastProgress = 0L;
                try {
                    while (!state.finished) {
                        final long now = System.currentTimeMillis();
                        if (now - lastProgress >= 250L) {
                            final NativeBridge.ScanProgress progress = NativeBridge.scanProgress();
                            if (progress != null) {
                                send(output, obj("t", "progress",
                                        "total", progress.total, "bytes", progress.bytes));
                            }
                            lastProgress = now;
                        }
                        final String rows = NativeBridge.liveRows(offset, 256);
                        if (rows != null && rows.length() > 0) {
                            final int count = countPackedRows(rows);
                            offset += count;
                            state.rows += count;
                            send(output, obj("t", "hits", "rows", rows));
                            // The wire carries a page, not the whole set. The
                            // engine holds every match and the panel asks for
                            // the next page on demand.
                            if (state.rows >= MAX_STREAM_ROWS) {
                                state.capped = true;
                                break;
                            }
                            continue;
                        }
                        /* The sleep waits on the monitor, so the run that
                         * owns the engine can wake the streamer up at once
                         * when it is over. The old Thread.sleep(35) added up
                         * to 35 ms of dead time to EVERY run, and the wait
                         * after it added up to 80 ms more: the refine of the
                         * user was fast in the engine and slow on the wire. */
                        synchronized (state) {
                            if (!state.finished) {
                                try {
                                    state.wait(35L);
                                } catch (InterruptedException ignored) {
                                    break;
                                }
                            }
                        }
                    }
                    // The last rows of the feed are sent before the end frame.
                    if (!state.capped) {
                        final String rows = NativeBridge.liveRows(offset, 4096);
                        if (rows != null && rows.length() > 0) {
                            state.rows += countPackedRows(rows);
                            send(output, obj("t", "hits", "rows", rows));
                        }
                    }
                } catch (Throwable ignored) {
                } finally {
                    state.done = true;
                    synchronized (state) {
                        state.notifyAll();
                    }
                }
            }
        }, "yinetsu-stream");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    /** Wakes the streamer up: the run is over, the end frame follows. */
    private static void finishStream(StreamState state) {
        state.finished = true;
        synchronized (state) {
            state.notifyAll();
        }
    }

    /** Waits for the streamer so the end frame is always the last one. */
    private static void waitForStreamer(Thread streamer, StreamState state) {
        final long deadline = System.currentTimeMillis() + 4000L;
        synchronized (state) {
            while (!state.done && System.currentTimeMillis() < deadline) {
                try {
                    state.wait(20L);
                } catch (InterruptedException ignored) {
                    break;
                }
            }
        }
    }

    private static void results(OutputStream output, JSONObject request) throws Exception {
        long offset = optLong(request, "offset", 0L);
        long count = optLong(request, "count", 50L);
        /* The engine holds the FULL result set (every survivor of the last
         * scan or refine). The list of the agent only holds the page that
         * travelled over the wire, so the page comes from the engine: that is
         * what keeps "LOAD MORE" working after a refine, where the list of
         * the agent is one page long. */
        final long wanted = Math.min(Math.max(count, 1L), 1024L);
        final String engineRows = NativeBridge.resultRows(offset, (int) wanted);
        if (engineRows != null && engineRows.length() > 0) {
            send(output, obj("t", "rows", "rows", engineRows, "offset", offset,
                    "total", NativeBridge.lastResultCount()));
            return;
        }
        List<String[]> snapshot;
        synchronized (RESULTS_LOCK) {
            snapshot = new ArrayList<String[]>(RESULTS);
        }
        // Packed rows, one line per result.
        StringBuilder packed = new StringBuilder();
        int size = snapshot.size();
        int from = (int) Math.min(offset, size);
        int to = (int) Math.min(from + count, size);
        for (int i = from; i < to; i++) {
            String[] row = snapshot.get(i);
            packRow(packed,
                    row.length > 0 ? row[0] : "",
                    row.length > 1 ? row[1] : "",
                    row.length > 2 ? row[2] : "");
        }
        send(output, obj("t", "rows", "rows", packed.toString(), "total", size));
    }

    /**
     * One more page of the result set the ENGINE keeps.
     *
     * The wire carries one page of the result set, but the engine holds every
     * match. Without this the user saw a result that "disappeared" after a
     * refine: it was simply outside the first page. The panel asks for the
     * next page when the user wants to see more.
     */
    private static void resultPage(OutputStream output, JSONObject request) throws Exception {
        long offset = optLong(request, "offset", 0L);
        long count = optLong(request, "count", 256L);
        if (offset < 0L) offset = 0L;
        if (count < 1L) count = 1L;
        if (count > 1024L) count = 1024L;
        String packed = NativeBridge.resultRows(offset, (int) count);
        send(output, obj("t", "rows", "rows", packed == null ? "" : packed,
                "offset", offset, "total", NativeBridge.lastResultCount()));
    }

    private static void clear(OutputStream output) throws IOException {
        NativeBridge.clearResults();
        synchronized (RESULTS_LOCK) {
            RESULTS.clear();
        }
        send(output, ok());
    }

    private static void read(OutputStream output, JSONObject request) throws Exception {
        int pid = NativeBridge.pid();
        long address = parseAddr(request.getString("addr"));
        int width = (int) optLong(request, "width", 4);
        byte[] data = NativeBridge.readMemory(pid, address, width);
        if (data == null || data.length == 0) {
            send(output, err("read failed"));
            return;
        }
        send(output, obj("t", "val",
                "value", Long.toString(decode(data)),
                "type", typeName(width),
                "raw", hex(data)));
    }

    private static void write(OutputStream output, JSONObject request) throws Exception {
        int pid = NativeBridge.pid();
        long address = parseAddr(request.getString("addr"));
        String type = optString(request, "type", "dword");
        int width = typeWidth(type);
        long value = parseValue(request.getString("value"), type);
        int status = NativeBridge.writeValue(pid, address, value, width);
        if (status == NativeBridge.STATUS_OK) {
            send(output, ok());
        } else {
            send(output, err("write status " + status));
        }
    }

    /** Writes a raw byte block (hex payload) into the target process. */
    private static void writeBlock(OutputStream output, JSONObject request) throws Exception {
        int pid = NativeBridge.pid();
        long address = parseAddr(request.getString("addr"));
        String hex = optString(request, "hex", "");
        if (hex.length() < 2) {
            send(output, err("empty block"));
            return;
        }
        int count = hex.length() / 2;
        byte[] data = new byte[count];
        for (int index = 0; index < count; index++) {
            try {
                data[index] = (byte) Integer.parseInt(hex.substring(index * 2, index * 2 + 2), 16);
            } catch (Throwable failure) {
                send(output, err("bad hex"));
                return;
            }
        }
        int status = NativeBridge.writeMemory(pid, address, data);
        if (status == NativeBridge.STATUS_OK) {
            send(output, ok());
        } else {
            send(output, err("write status " + status));
        }
    }

    private static void editAll(OutputStream output, JSONObject request) throws Exception {
        int pid = NativeBridge.pid();
        String spec = "mode=editAll;" + kv("type", optString(request, "type", "dword"))
                + kv("value", optString(request, "value", "0"));
        String resp = NativeBridge.editSpec(pid, spec);
        if (resp == null) {
            send(output, err("native engine unavailable"));
            return;
        }
        if (resp.startsWith("OK|")) {
            // The count is the number of addresses that were REALLY written.
            // The panel shows it, so "0 of 50000" is never reported as
            // "all results edited".
            send(output, obj("t", "ok", "count", parseCount(resp)));
        } else {
            send(output, err(resp));
        }
    }

    private static void fill(OutputStream output, JSONObject request) throws Exception {
        int pid = NativeBridge.pid();
        StringBuilder spec = new StringBuilder("mode=fill;");
        spec.append(kv("addrs", joinArray(request, "addrs")));
        spec.append(kv("type", optString(request, "type", "dword")));
        if (request.has("value")) spec.append(kv("value", optString(request, "value", null)));
        if (request.has("increment")) spec.append(kv("increment", optString(request, "increment", null)));
        String resp = NativeBridge.editSpec(pid, spec.toString());
        if (resp == null) {
            send(output, err("native engine unavailable"));
            return;
        }
        if (resp.startsWith("OK|")) {
            send(output, obj("t", "ok", "count", parseCount(resp)));
        } else {
            send(output, err(resp));
        }
    }

    private static void revert(OutputStream output) throws Exception {
        int pid = NativeBridge.pid();
        String resp = NativeBridge.editSpec(pid, "mode=revert;");
        if (resp == null) {
            send(output, err("native engine unavailable"));
            return;
        }
        if (resp.startsWith("OK|")) {
            send(output, ok());
        } else {
            send(output, err(resp));
        }
    }

    /* ----------------------------------------------------------------- freeze */

    private static void freeze(OutputStream output, JSONObject request) throws Exception {
        long address = parseAddr(request.getString("addr"));
        String value = optString(request, "value", "0");
        String type = optString(request, "type", "dword");
        long intervalMs = optLong(request, "intervalMs", FREEZE_DEFAULT_INTERVAL_MS);
        if (intervalMs <= 0L) intervalMs = FREEZE_DEFAULT_INTERVAL_MS;
        // The value is written ONCE right now: the game rewrites its own value
        // every frame, so waiting for the first tick of the daemon would show
        // the old value for a whole frame.
        try {
            final int pid = NativeBridge.pid();
            final int width = typeWidth(type);
            final long parsed = parseValue(value, type);
            NativeBridge.writeValue(pid, address, parsed, width);
        } catch (Throwable ignored) {
        }
        synchronized (FROZEN_LOCK) {
            boolean found = false;
            for (int i = 0; i < FROZEN.size(); i++) {
                FreezeSlot slot = FROZEN.get(i);
                if (slot.address == address) {
                    slot.value = value;
                    slot.type = type;
                    slot.intervalMs = intervalMs;
                    slot.lastWrite = 0L;
                    found = true;
                    break;
                }
            }
            if (!found) {
                FROZEN.add(new FreezeSlot(address, value, type, intervalMs));
            }
        }
        send(output, ok());
    }

    private static void unfreeze(OutputStream output, JSONObject request) throws Exception {
        long address = parseAddr(request.getString("addr"));
        synchronized (FROZEN_LOCK) {
            for (int i = FROZEN.size() - 1; i >= 0; i--) {
                if (FROZEN.get(i).address == address) {
                    FROZEN.remove(i);
                    break;
                }
            }
        }
        send(output, ok());
    }

    private static void unfreezeAll(OutputStream output) throws IOException {
        synchronized (FROZEN_LOCK) {
            FROZEN.clear();
        }
        send(output, ok());
    }

    private static void freezes(OutputStream output) throws Exception {
        List<FreezeSlot> snapshot;
        synchronized (FROZEN_LOCK) {
            snapshot = new ArrayList<FreezeSlot>(FROZEN);
        }
        JSONArray rows = new JSONArray();
        for (int i = 0; i < snapshot.size(); i++) {
            FreezeSlot slot = snapshot.get(i);
            JSONArray r = new JSONArray();
            r.put("0x" + Long.toHexString(slot.address));
            r.put(slot.value);
            r.put(slot.type);
            rows.put(r);
        }
        send(output, obj("t", "rows", "rows", rows));
    }

    /**
     * The freeze daemon. Plain java Thread (not std::thread): rewrites every
     * frozen slot every slot-intervalMs (default 8 ms).
     *
     * The interval is short on purpose: a game rewrites its own value every
     * frame (16 ms at 60 FPS), so a freeze that waits 80 ms loses the race
     * every single time and the value in the game never changes. The first
     * write happens the moment the freeze is created, so the value shows up
     * immediately and not after the first interval.
     */
    static {
        Thread worker = new Thread(new Runnable() {
            @Override public void run() {
                while (true) {
                    try {
                        Thread.sleep(4L);
                    } catch (InterruptedException ignored) {
                        return;
                    }
                    List<FreezeSlot> snapshot;
                    synchronized (FROZEN_LOCK) {
                        if (FROZEN.isEmpty()) continue;
                        snapshot = new ArrayList<FreezeSlot>(FROZEN);
                    }
                    long now = System.currentTimeMillis();
                    for (int i = 0; i < snapshot.size(); i++) {
                        final FreezeSlot slot = snapshot.get(i);
                        try {
                            if (now - slot.lastWrite >= slot.intervalMs) {
                                int pid = NativeBridge.pid();
                                int width = typeWidth(slot.type);
                                long value = parseValue(slot.value, slot.type);
                                NativeBridge.writeValue(pid, slot.address, value, width);
                                slot.lastWrite = now;
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
        }, "yinetsu-freeze");
        worker.setDaemon(true);
        worker.start();
    }

    /* --------------------------------------------------------------- time */

    private static void speed(OutputStream output, JSONObject request) throws Exception {
        double value = optDouble(request, "value", 1.0);
        String spec = "mode=speed;value=" + Double.toString(value);
        String resp = timeCall(spec);
        if (resp == null) {
            send(output, err("native engine unavailable"));
            return;
        }
        if (resp.startsWith("OK|")) {
            double speed = parseSpeed(resp);
            send(output, obj("t", "ok", "msg", String.format("%.2f", speed), "speed", speed));
        } else {
            send(output, err(resp));
        }
    }

    private static void speedGet(OutputStream output) throws Exception {
        String resp = timeCall("mode=speedGet");
        if (resp == null) {
            send(output, err("native engine unavailable"));
            return;
        }
        if (resp.startsWith("OK|")) {
            send(output, obj("t", "ok", "speed", parseSpeed(resp)));
        } else {
            send(output, err(resp));
        }
    }

    private static void timeJump(OutputStream output, JSONObject request) throws Exception {
        double seconds = optDouble(request, "seconds", 0.0d);
        String resp = timeCall("mode=timeJump;seconds=" + Double.toString(seconds));
        replyTime(output, resp);
    }

    private static void clockFreeze(OutputStream output, JSONObject request) throws Exception {
        boolean on = request.optBoolean("on", false);
        String resp = timeCall("mode=clockFreeze;on=" + Boolean.toString(on));
        replyTime(output, resp);
    }

    private static void clockGet(OutputStream output) throws Exception {
        String resp = timeCall("mode=clockGet");
        if (resp == null) {
            send(output, err("native engine unavailable"));
            return;
        }
        if (resp.startsWith("OK|")) {
            boolean frozen = "1".equals(resp.substring(3).trim());
            send(output, obj("t", "ok", "frozen", frozen));
        } else {
            send(output, err(resp));
        }
    }

    /**
     * Audio clock state.
     *
     * The sound follows the speed hack: the mixer reads the same libc clocks
     * as the game logic, so a scaled clock speeds the sound up as well. With
     * "on=false" a dedicated audio library goes back to the real clock while
     * the game logic keeps running fast.
     *
     * The reply carries the current state and how many dedicated audio
     * libraries were hooked.
     */
    private static void audioSync(OutputStream output, JSONObject request) throws Exception {
        final boolean hasOn = request.has("on");
        final boolean on = request.optBoolean("on", true);
        final String spec = hasOn
                ? ("mode=audioSync;on=" + Boolean.toString(on))
                : "mode=audioSync";
        String resp = timeCall(spec);
        if (resp == null) {
            send(output, err("native engine unavailable"));
            return;
        }
        if (resp.startsWith("OK|")) {
            String[] parts = resp.substring(3).split("\\|");
            boolean sync = parts.length > 0 && "1".equals(parts[0].trim());
            int modules = 0;
            if (parts.length > 1) {
                try {
                    modules = Integer.parseInt(parts[1].trim());
                } catch (Throwable ignored) {
                    modules = 0;
                }
            }
            boolean art = parts.length > 2 && "1".equals(parts[2].trim());
            send(output, obj("t", "ok", "sync", sync, "modules", modules, "art", art));
        } else {
            send(output, err(resp));
        }
    }

    private static String timeCall(String spec) throws Exception {
        return NativeBridge.timeSpec(spec);
    }

    private static void replyTime(OutputStream output, String resp) throws IOException {
        if (resp == null) {
            send(output, err("native engine unavailable"));
        } else if (resp.startsWith("OK|")) {
            send(output, ok());
        } else {
            send(output, err(resp));
        }
    }

    private static double parseSpeed(String resp) {
        try {
            return Double.parseDouble(resp.substring(3));
        } catch (Throwable ignored) {
            return 1.0;
        }
    }

    /* ------------------------------------------------------------- maps/mem */

    private static void maps(OutputStream output, JSONObject request) throws Exception {
        int pid = NativeBridge.pid();
        String filter = optString(request, "filter", null);
        final boolean refresh = request.optBoolean("refresh", false);
        final long offset = optLong(request, "offset", 0L);
        final long count = optLong(request, "count", 0L);
        List<String[]> rows = mapRows(pid, refresh);

        // The rows travel PACKED: "range\tperms\tpath\tclass" per line.
        // One JSON object per mapping was the slowest part of the editor.
        StringBuilder packed = new StringBuilder();
        long index = 0L;
        long sent = 0L;
        for (String[] row : rows) {
            if (row == null || row.length < 2) continue;
            final String range = row[0];
            final String perms = row[1];
            final String path = row.length > 2 ? row[2] : "";
            final String regionClass = row.length > 3 ? row[3] : "";
            if (!passesFilter(range, path, regionClass, filter)) continue;
            if (index++ < offset) continue;
            if (count > 0L && sent >= count) break;
            packRow(packed, range, perms, path + "\t" + regionClass);
            sent++;
        }
        send(output, obj("t", "rows", "rows", packed.toString(), "total", rows.size()));
    }

    /** True when the mapping passes the region/path filter. */
    private static boolean passesFilter(String range, String path, String regionClass,
                                        String filter) {
        if (filter == null || filter.length() == 0) return true;
        return range.contains(filter) || path.contains(filter)
                || (regionClass != null && regionClass.equalsIgnoreCase(filter));
    }

    /**
     * The map rows of the target, cached for a moment. The engine classifies
     * every mapping, so the region filter and the maps view agree on what
     * CA/DA/AN/HE/ST/SY/JS/AS really mean.
     */
    private static List<String[]> mapRows(int pid, boolean refresh) {
        final long now = System.currentTimeMillis();
        synchronized (MAPS_LOCK) {
            if (!refresh && !MAP_ROWS.isEmpty() && now - mapsStamp < MAPS_TTL_MS) {
                return new ArrayList<String[]>(MAP_ROWS);
            }
        }
        List<String[]> rows = new ArrayList<String[]>();
        final String classified = NativeBridge.mapClasses(pid);
        if (classified != null && classified.length() > 0) {
            for (String line : splitLines(classified)) {
                String[] parts = line.split("\t", 4);
                if (parts.length < 2) continue;
                rows.add(new String[]{parts[0], parts[1],
                        parts.length > 2 ? parts[2] : "",
                        parts.length > 3 ? parts[3] : ""});
            }
        } else {
            final String raw = NativeBridge.mapList(pid);
            if (raw != null) {
                for (String line : splitLines(raw)) {
                    String[] parts = line.split("\t", 3);
                    if (parts.length < 2) continue;
                    rows.add(new String[]{parts[0], parts[1], parts.length > 2 ? parts[2] : "", ""});
                }
            }
        }
        synchronized (MAPS_LOCK) {
            MAP_ROWS.clear();
            MAP_ROWS.addAll(rows);
            mapsStamp = System.currentTimeMillis();
        }
        return rows;
    }

    private static void mem(OutputStream output, JSONObject request) throws Exception {
        int pid = NativeBridge.pid();
        long address = parseAddr(request.getString("addr"));
        int length = (int) optLong(request, "length", 256);
        if (length <= 0 || length > 16 * 1024 * 1024) {
            send(output, err("bad length"));
            return;
        }
        byte[] data = NativeBridge.readMemory(pid, address, length);
        if (data == null || data.length == 0) {
            send(output, err("read failed"));
            return;
        }
        // Only the hex travels: the ascii column was half the payload and
        // the editor never used it.
        send(output, obj("t", "mem", "hex", hex(data)));
    }

    private static void fillMem(OutputStream output, JSONObject request) throws Exception {
        int pid = NativeBridge.pid();
        long from = parseAddr(request.getString("from"));
        long to = parseAddr(request.getString("to"));
        long byteValue = optLong(request, "byte", 0L);
        String spec = "mode=fillMem;"
                + kv("from", "0x" + Long.toHexString(from))
                + kv("to", "0x" + Long.toHexString(to))
                + kv("byte", Long.toString(byteValue));
        String resp = NativeBridge.blockSpec(pid, spec);
        replyOk(output, resp);
    }

    private static void copyMem(OutputStream output, JSONObject request) throws Exception {
        int pid = NativeBridge.pid();
        long from = parseAddr(request.getString("from"));
        long to = parseAddr(request.getString("to"));
        long length = optLong(request, "length", 4096L);
        if (length <= 0L || length > 16L * 1024L * 1024L) {
            send(output, err("bad copy length"));
            return;
        }
        String spec = "mode=copyMem;"
                + kv("from", "0x" + Long.toHexString(from))
                + kv("to", "0x" + Long.toHexString(to))
                + kv("length", Long.toString(length));
        String resp = NativeBridge.blockSpec(pid, spec);
        replyOk(output, resp);
    }

    private static void dump(OutputStream output, JSONObject request) throws Exception {
        int pid = NativeBridge.pid();
        long from = parseAddr(request.getString("from"));
        long to = parseAddr(request.getString("to"));
        String path = request.getString("path");
        if (to <= from) {
            send(output, err("bad range"));
            return;
        }
        File file = new File(path);
        File parent = file.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        FileOutputStream stream = new FileOutputStream(file);
        long written = 0L;
        try {
            for (long addr = from; addr < to; ) {
                int chunk = (int) Math.min(BLOCK_CHUNK, to - addr);
                byte[] data = NativeBridge.readMemory(pid, addr, chunk);
                if (data == null || data.length == 0) {
                    break;
                }
                stream.write(data);
                written += data.length;
                addr += data.length;
            }
        } finally {
            try {
                stream.close();
            } catch (Throwable ignored) {
            }
        }
        if (written <= 0L || written < to - from) {
            try {
                if (file.exists()) file.delete();
            } catch (Throwable ignored) {
            }
            send(output, err("dump incomplete"));
            return;
        }
        send(output, obj("t", "ok", "path", path, "bytes", written));
    }

    private static void replyOk(OutputStream output, String resp) throws IOException {
        if (resp == null) {
            send(output, err("native engine unavailable"));
        } else if (resp.startsWith("OK|")) {
            send(output, ok());
        } else {
            send(output, err(resp));
        }
    }

    /* -------------------------------------------------------------- neighbours */

    /**
     * The typed slots around a base address.
     *
     * The window is read by the engine in one call and the slots are decoded
     * there, so the reply is one packed string: "0xADDR\tVALUE\tTYPE" per line.
     */
    private static void neighbors(OutputStream output, JSONObject request) throws Exception {
        final int pid = NativeBridge.pid();
        final long base = parseAddr(request.getString("addr"));
        final long span = optLong(request, "span", 256L);
        if (base == 0L || span <= 0L || span > 64L * 1024L) {
            send(output, err("bad window"));
            return;
        }
        final String type = optString(request, "type", "dword");
        final long align = optLong(request, "align", 0L);
        final String wanted = optString(request, "value", "");
        final String min = optString(request, "min", "");
        final String max = optString(request, "max", "");
        final boolean nonZero = request.optBoolean("nonZero", false);
        final StringBuilder spec = new StringBuilder();
        spec.append("mode=neighbors;");
        spec.append(kv("from", "0x" + Long.toHexString(base)));
        spec.append(kv("span", Long.toString(span)));
        spec.append(kv("type", type));
        if (align > 0L) spec.append(kv("align", Long.toString(align)));
        if (wanted.length() > 0) spec.append(kv("value", wanted));
        if (min.length() > 0) spec.append(kv("min", min));
        if (max.length() > 0) spec.append(kv("max", max));
        if (nonZero) spec.append(kv("nonZero", "1"));
        final String resp = NativeBridge.blockSpec(pid, spec.toString());
        if (resp == null) {
            send(output, err("native engine unavailable"));
            return;
        }
        if (!resp.startsWith("OK|")) {
            send(output, err(resp));
            return;
        }
        // The reply is "OK|<count>|<rows>".
        final int first = resp.indexOf('|');
        final int second = first < 0 ? -1 : resp.indexOf('|', first + 1);
        final String countText = second < 0 ? resp.substring(first + 1)
                : resp.substring(first + 1, second);
        final String rows = second < 0 ? "" : resp.substring(second + 1);
        send(output, obj("t", "rows", "rows", rows, "total", countText.trim()));
    }

    /**
     * Freezes a whole group of addresses with one command.
     *
     * The single freeze rewrites the value once and then hands the slot to
     * the daemon. A group does the same for every member, so one tap locks a
     * whole inventory instead of one address at a time.
     */
    private static void freezeMany(OutputStream output, JSONObject request) throws Exception {
        final JSONArray addresses = request.optJSONArray("addrs");
        if (addresses == null || addresses.length() == 0) {
            send(output, err("no addresses"));
            return;
        }
        // The values are parallel to the addresses: a captured group holds a
        // different value on every member. Without the array the single value
        // is used for all of them.
        final JSONArray values = request.optJSONArray("values");
        final String value = optString(request, "value", "0");
        final String type = optString(request, "type", "dword");
        final long intervalMs = optLong(request, "intervalMs", FREEZE_DEFAULT_INTERVAL_MS);
        final int width = typeWidth(type);
        int written = 0;
        for (int i = 0; i < addresses.length(); i++) {
            final long address = parseAddr(String.valueOf(addresses.opt(i)));
            if (address == 0L) continue;
            final String memberValue = (values != null && i < values.length())
                    ? String.valueOf(values.opt(i)) : value;
            try {
                // The value is written ONCE right now: the game rewrites its
                // own value every frame, so waiting for the first tick of the
                // daemon would show the old value for a whole frame.
                final int pid = NativeBridge.pid();
                final long parsed = parseValue(memberValue, type);
                NativeBridge.writeValue(pid, address, parsed, width);
            } catch (Throwable ignored) {
            }
            synchronized (FROZEN_LOCK) {
                boolean found = false;
                for (int slotIndex = 0; slotIndex < FROZEN.size(); slotIndex++) {
                    final FreezeSlot slot = FROZEN.get(slotIndex);
                    if (slot.address == address) {
                        slot.value = memberValue;
                        slot.type = type;
                        slot.intervalMs = intervalMs;
                        slot.lastWrite = 0L;
                        found = true;
                        break;
                    }
                }
                if (!found) {
                    FROZEN.add(new FreezeSlot(address, memberValue, type, intervalMs));
                }
            }
            ++written;
        }
        send(output, obj("t", "ok", "count", written));
    }

    /* ------------------------------------------------------------- helpers */

    private static String[] splitTab(String row) {
        List<String> parts = new ArrayList<String>();
        StringBuilder current = new StringBuilder();
        for (int i = 0; i < row.length(); i++) {
            char c = row.charAt(i);
            if (c == '\t') {
                parts.add(current.toString());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        parts.add(current.toString());
        return parts.toArray(new String[0]);
    }

    private static long parseAddr(String text) throws Exception {
        if (text == null) throw new Exception("missing address");
        String s = text.trim();
        if (s.startsWith("0x") || s.startsWith("0X")) {
            s = s.substring(2);
        }
        return Long.parseLong(s, 16);
    }

    private static int typeWidth(String type) {
        if (type == null) return 4;
        switch (type) {
            case "byte": return 1;
            case "word": return 2;
            case "dword": return 4;
            case "qword": return 8;
            case "float": return 4;
            case "double": return 8;
            case "xor": return 4;
            case "auto": return 8;
            default: return 4;
        }
    }

    private static String typeName(int width) {
        switch (width) {
            case 1: return "byte";
            case 2: return "word";
            case 8: return "qword";
            default: return "dword";
        }
    }

    private static long parseValue(String text, String type) throws Exception {
        if (type != null && ("float".equals(type) || "double".equals(type))) {
            if ("float".equals(type)) {
                return Float.floatToIntBits(Float.parseFloat(text));
            } else {
                return Double.doubleToLongBits(Double.parseDouble(text));
            }
        }
        String s = text.trim();
        if (s.startsWith("0x") || s.startsWith("0X")) {
            return Long.parseLong(s.substring(2), 16);
        }
        return Long.parseLong(s);
    }

    private static int parseCount(String response) {
        try {
            int separator = response.indexOf('|');
            if (separator < 0) return 0;
            // The reply is "OK|<written>" or "OK|<written>|<skipped>": only
            // the number of WRITTEN addresses is the count.
            String tail = response.substring(separator + 1);
            int next = tail.indexOf('|');
            if (next >= 0) tail = tail.substring(0, next);
            return Integer.parseInt(tail.trim());
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static String optString(JSONObject request, String key, String defaultValue) {
        return request.optString(key, defaultValue);
    }

    private static String optRawString(JSONObject request, String key) {
        if (!request.has(key)) return null;
        Object value = request.opt(key);
        return value == null ? null : String.valueOf(value);
    }

    private static long optLong(JSONObject request, String key, long defaultValue) {
        if (!request.has(key)) return defaultValue;
        Object value = request.opt(key);
        if (value instanceof Number) {
            return ((Number) value).longValue();
        }
        try {
            return Long.parseLong(String.valueOf(value));
        } catch (Throwable ignored) {
            return defaultValue;
        }
    }

    private static double optDouble(JSONObject request, String key, double defaultValue) {
        if (!request.has(key)) return defaultValue;
        Object value = request.opt(key);
        if (value instanceof Number) {
            return ((Number) value).doubleValue();
        }
        try {
            return Double.parseDouble(String.valueOf(value));
        } catch (Throwable ignored) {
            return defaultValue;
        }
    }

    private static String kv(String key, String value) {
        if (value == null || value.length() == 0) return "";
        return key + "=" + value + ";";
    }

    private static String joinArray(JSONObject request, String key) throws Exception {
        if (!request.has(key)) return "";
        Object value = request.opt(key);
        if (!(value instanceof JSONArray)) return String.valueOf(value);
        JSONArray array = (JSONArray) value;
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < array.length(); i++) {
            if (i > 0) out.append(',');
            out.append(String.valueOf(array.opt(i)));
        }
        return out.toString();
    }

    /** Builds the engine spec string: "key=value;key=value;...". */
    private static String buildSpec(JSONObject request, String mode) throws Exception {
        StringBuilder spec = new StringBuilder();
        spec.append("mode=").append(mode).append(';');
        spec.append(kv("type", optString(request, "type", null)));
        spec.append(kv("value", optString(request, "value", null)));
        spec.append(kv("xor", optString(request, "xor", null)));
        spec.append(kv("min", optRawString(request, "min")));
        spec.append(kv("max", optRawString(request, "max")));
        spec.append(kv("outside", optString(request, "outside", null)));
        spec.append(kv("values", joinArray(request, "values")));
        spec.append(kv("groupSize", optRawString(request, "groupSize")));
        spec.append(kv("ordered", optString(request, "ordered", null)));
        spec.append(kv("pattern", optString(request, "pattern", null)));
        spec.append(kv("text", optString(request, "text", null)));
        spec.append(kv("encoding", optString(request, "encoding", null)));
        spec.append(kv("address", optString(request, "address", null)));
        spec.append(kv("mask", optString(request, "mask", null)));
        spec.append(kv("targets", joinArray(request, "targets")));
        spec.append(kv("maxOffset", optRawString(request, "maxOffset")));
        spec.append(kv("width", optRawString(request, "width")));
        spec.append(kv("regions", joinArray(request, "regions")));
        spec.append(kv("from", optRawString(request, "from")));
        spec.append(kv("to", optRawString(request, "to")));
        spec.append(kv("baseline", optRawString(request, "baseline")));
        spec.append(kv("maxResults", optRawString(request, "maxResults")));
        // 5.4.3: "cold=1" asks for the DEEP path: the file-backed mappings are
        // walked completely, the cold pages are read too. It is off by
        // default, because reading a cold page of the APK is what made the
        // scan take 65 seconds.
        spec.append(kv("cold", optString(request, "cold", null)));
        return spec.toString();
    }

    private static long decode(byte[] data) {
        long value = 0;
        for (int index = 0; index < data.length && index < 8; index++) {
            value |= ((long) (data[index] & 0xff)) << (8 * index);
        }
        return value;
    }

    private static String hex(byte[] data) {
        StringBuilder out = new StringBuilder(data.length * 2);
        for (int i = 0; i < data.length; i++) {
            int b = data[i] & 0xff;
            if (b < 0x10) out.append('0');
            out.append(Integer.toHexString(b));
        }
        return out.toString();
    }

    private static String safeMessage(Throwable failure) {
        String message = failure.getMessage();
        return message == null ? failure.getClass().getSimpleName() : message;
    }
}
