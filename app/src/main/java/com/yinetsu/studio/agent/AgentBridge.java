package com.yinetsu.studio.agent;

import android.content.Context;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The Yinetsu Guardian side of the bridge (protocol v2, JSON lines).
 *
 * The patched target app runs an agent inside its own process. The agent and
 * the Guardian app talk over the loopback interface, so Guardian can ask the agent
 * to scan, read or write that process memory.
 *
 * Two transports are supported:
 *
 *   TCP     the agent dials the Guardian app on 127.0.0.1, used when the target has
 *           the INTERNET permission
 *   LOCAL   the agent opens an abstract unix socket named after its package
 *           and the Guardian app dials it, used when the target has no INTERNET
 *           permission and cannot open a TCP socket
 *
 * After the plain text handshake every message is one JSON object per line.
 * No user interface lives inside the target app: the agent only answers
 * commands, every screen stays in the floating overlay.
 */
public final class AgentBridge {
    private static final int[] PORTS = {38999, 39000, 39001, 39002};
    private static final String HELLO_PREFIX = "YINETSU-AGENT|1|";
    private static final String LOCAL_PREFIX = "yinetsu.agent.";
    private static final long COMMAND_TIMEOUT_MS = 30000L;
    private static final long SCAN_TIMEOUT_MS = 180000L;
    /**
     * The rows the Guardian keeps in memory for one run.
     *
     * The engine holds every match (that is what the refine walks). The
     * panel draws a page and asks the engine for the next one, so the list in
     * the app stays bounded: a 200k result set must not eat the heap of the
     * Guardian, and the UI must not parse 200k rows to show 60.
     */
    private static final int SCAN_HIT_CAP = 4096;

    /**
     * Engine build this Guardian app ships (fallback).
     *
     * The agent inside the target reports the engine it really loaded. When
     * the two differ, the target still carries an OLD payload and every scan
     * runs on the slow engine, so the app says so instead of pretending.
     *
     * This constant drifted once: the app still expected "5.4.4-fast" after
     * the engine moved to "5.4.5-refine", so a target with the OLD engine was
     * labelled "FAST SCANNER READY" and the user waited a minute per refine
     * without ever being warned. The real value now travels WITH the engine
     * (assets/native/engine_version.txt, written by the build), so the app
     * can never expect a build that it does not inject.
     */
    public static final String EXPECTED_ENGINE = "5.4.16-per-type-budget";

    /** The engine build this build injects, read from the assets. */
    private static volatile String expectedEngine = "";

    /** The engine build this build really injects into a patched target. */
    public static String expectedEngine() {
        final String tag = expectedEngine;
        return tag.length() > 0 ? tag : EXPECTED_ENGINE;
    }

    /**
     * Reads the engine version from the assets.
     *
     * The file is written by the build from the engine that is really shipped,
     * so the comparison "target engine vs injected engine" is always right.
     */
    public static void loadExpectedEngine(Context context) {
        if (context == null) return;
        try {
            final java.io.InputStream stream =
                    context.getAssets().open("native/engine_version.txt");
            final byte[] buffer = new byte[64];
            int read = 0;
            while (read < buffer.length) {
                final int step = stream.read(buffer, read, buffer.length - read);
                if (step <= 0) break;
                read += step;
            }
            stream.close();
            final String tag = new String(buffer, 0, read, "UTF-8").trim();
            if (tag.length() > 0) expectedEngine = tag;
        } catch (Throwable ignored) {
        }
    }

    /**
     * One live agent connection.
     *
     * A single reader thread owns the stream and pushes every line into a
     * queue. Commands take their answer from that queue, so a command reply
     * can never be stolen by the liveness watcher.
     */
    public static final class Agent {
        public final String packageName;
        public final int pid;
        final Object socket;
        final OutputStream output;
        final LinkedBlockingQueue<String> inbox = new LinkedBlockingQueue<>();
        /** Serializes socket writes only; it never blocks command replies. */
        final Object writeLock = new Object();
        /** Heartbeat counter, independent from the command reply queue. */
        final AtomicLong pongCounter = new AtomicLong();
        /**
         * True when the agent answers with the LEGACY row format.
         *
         * A target that still carries an old payload speaks protocol v1: the
         * rows arrive as a JSON array instead of the packed text. The rows
         * still work (the Guardian reads both), but the engine inside that
         * payload is the slow one, so the UI tells the user to update it.
         */
        volatile boolean legacyRows = false;
        volatile boolean alive = true;

        Agent(String packageName, int pid, Object socket, OutputStream output) {
            this.packageName = packageName;
            this.pid = pid;
            this.socket = socket;
            this.output = output;
        }

        public boolean isAlive() {
            if (!alive) return false;
            if (socket instanceof Socket) {
                Socket value = (Socket) socket;
                return !value.isClosed() && value.isConnected();
            }
            if (socket instanceof LocalSocket) {
                LocalSocket value = (LocalSocket) socket;
                return value.isConnected();
            }
            return false;
        }

        void close() {
            alive = false;
            try {
                if (socket instanceof Socket) ((Socket) socket).close();
                else if (socket instanceof LocalSocket) ((LocalSocket) socket).close();
            } catch (Throwable ignored) {
            }
        }
    }

    /** A scan hit inside the target process. */
    public static final class Hit {
        public final long address;
        public final String value;
        public final String type;

        public Hit(long address, String value, String type) {
            this.address = address;
            this.value = value == null ? "" : value;
            this.type = type == null ? "dword" : type;
        }

        @Override public String toString() {
            return "0x" + Long.toHexString(address) + " " + value;
        }
    }

    /** The outcome of a memory dump written by the Guardian process. */
    public static final class DumpResult {
        public final boolean ok;
        public final long bytes;
        public final String path;
        public final String error;

        public DumpResult(boolean ok, long bytes, String path, String error) {
            this.ok = ok;
            this.bytes = bytes;
            this.path = path == null ? "" : path;
            this.error = error == null ? "" : error;
        }

        public static DumpResult failure(String path, String error) {
            return new DumpResult(false, 0L, path, error);
        }
    }

    /** The outcome of a scan or refine request. */
    public static final class ScanResult {
        public final List<Hit> hits;
        public final long bytes;
        public final boolean ok;
        public final String error;
        /**
         * Total number of matches the engine holds. The streamed rows are only
         * the first page, so the real count can be bigger than hits.size().
         */
        public final long total;
        /** Wall clock time of the engine run in milliseconds. */
        public final long engineMs;
        /** "direct" (in process) or "process_vm" (kernel copy). */
        public final String path;
        /** Worker threads that walked the memory. */
        public final int workers;
        /**
         * The number of matches of EVERY data type (5.4.16).
         *
         * <p>"byte=781,dword=1" — the AUTO search looks for the value in six
         * widths at once and the byte width produces a match for every byte
         * that equals the low byte of the value. The breakdown tells the user
         * which width really holds the value they are after.</p>
         */
        public final String types;
        /**
         * The telemetry of the run (the phase times, the dead and the cold
         * addresses). The engine writes it into the message of the run, so a
         * slow run is explained instead of guessed.
         */
        public final String detail;

        public ScanResult(List<Hit> hits, long bytes, boolean ok, String error) {
            this(hits, bytes, ok, error, -1L);
        }

        public ScanResult(List<Hit> hits, long bytes, boolean ok, String error, long total) {
            this(hits, bytes, ok, error, total, 0L, "", 0);
        }

        public ScanResult(List<Hit> hits, long bytes, boolean ok, String error, long total,
                          long engineMs, String path, int workers) {
            this(hits, bytes, ok, error, total, engineMs, path, workers, "");
        }

        public ScanResult(List<Hit> hits, long bytes, boolean ok, String error, long total,
                          long engineMs, String path, int workers, String detail) {
            this(hits, bytes, ok, error, total, engineMs, path, workers, detail, "");
        }

        public ScanResult(List<Hit> hits, long bytes, boolean ok, String error, long total,
                          long engineMs, String path, int workers, String detail, String types) {
            this.hits = hits == null ? Collections.<Hit>emptyList() : hits;
            this.bytes = bytes;
            this.ok = ok;
            this.error = error == null ? "" : error;
            this.total = total;
            this.engineMs = engineMs;
            this.path = path == null ? "" : path;
            this.workers = workers;
            this.detail = detail == null ? "" : detail;
            this.types = types == null ? "" : types;
        }

        /** The match count to show: the engine total when known, else the rows. */
        public long matchCount() {
            return total >= 0 ? total : hits.size();
        }

        /** Megabytes per second, the number that shows if the engine is fast. */
        public double megabytesPerSecond() {
            if (engineMs <= 0L || bytes <= 0L) return 0.0;
            return (bytes / (1024.0 * 1024.0)) / (engineMs / 1000.0);
        }

        public static ScanResult failure(String message) {
            return new ScanResult(Collections.<Hit>emptyList(), 0L, false, message, -1L);
        }
    }

    public interface Listener {
        void onAgentConnected(String packageName, int pid);

        void onAgentLost(String packageName);
    }

    /**
     * Called while a scan or a refine is still running.
     *
     * The engine streams the rows while it walks the memory, so the panel can
     * show the matches that are already found instead of waiting for the end
     * of the run.
     *
     * The callback runs on the bridge worker thread, never on the UI thread:
     * the panel has to hop to the main thread itself. The list is a fresh
     * snapshot of the rows of one frame, the caller can keep it.
     */
    public interface ScanListener {
        void onPartial(List<Hit> rows, long total, long bytes);
    }

    private static AgentBridge instance;

    /** App context used to resolve the label of a connecting package. */
    private final Context appContext;

    /**
     * The package the floating overlay is currently working with. The tab
     * panels use the short overloads, the service keeps this in sync with the
     * selected target.
     */
    private volatile String activePackage = "";

    private final Map<String, Agent> agents = new LinkedHashMap<>();
    /** Engine build reported by every connected agent. */
    private final Map<String, String> engineTags = new LinkedHashMap<>();
    private final Handler main = new Handler(Looper.getMainLooper());
    private ServerSocket server;
    private Thread acceptThread;
    private volatile boolean running;
    private volatile int boundPort = -1;
    private Listener listener;

    private AgentBridge(Context context) {
        appContext = context == null ? null : context.getApplicationContext();
    }

    /** Starts the shared bridge, safe to call from any component. */
    public static synchronized AgentBridge get(Context context) {
        loadExpectedEngine(context);
        if (instance == null) instance = new AgentBridge(context);
        return instance;
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    /** Remembers the target the overlay is working with. */
    public void setActivePackage(String packageName) {
        this.activePackage = packageName == null ? "" : packageName;
    }

    /** The target the overlay is working with. */
    public String activePackage() {
        return activePackage;
    }

    /**
     * Asks the agent which engine it really loaded and remembers the answer.
     *
     * Returns "" when the target does not answer (an old agent without the
     * info command), which the UI reads as "unknown build".
     */
    public String engineTag(String packageName) {
        return engineTag(packageName, 4000L);
    }

    /**
     * Same as engineTag but with a caller owned timeout.
     *
     * The refine asks for the stamp right before it runs: an old engine
     * answers a refine with a FULL re-scan, so the run has to be refused
     * instead of burning a minute. The check runs on a worker thread, so the
     * timeout is short: a target that does not answer the "info" command is
     * not blocked from refining.
     */
    public String engineTag(String packageName, long timeoutMs) {
        if (packageName == null || packageName.length() == 0) return "";
        final String cached = engineTags.get(packageName);
        final Agent agent = agentFor(packageName);
        if (agent == null || !agent.isAlive()) return cached == null ? "" : cached;
        try {
            final JSONObject request = new JSONObject();
            request.put("cmd", "info");
            final JSONObject response = exchangeRaw(agent, request, timeoutMs <= 0L ? 800L : timeoutMs);
            if (response != null) {
                final String tag = response.optString("engineTag", "");
                if (tag.length() > 0) {
                    engineTags.put(packageName, tag);
                    return tag;
                }
                // No "engineTag": the agent is an OLD payload. It reports the
                // build in the "engine" field only, and that build is never
                // the fast one, so the UI must say "old payload" instead of
                // pretending everything is fine.
                final String engine = response.optString("engine", "");
                if (engine.length() > 0) {
                    agent.legacyRows = true;
                    engineTags.put(packageName, engine);
                    return engine;
                }
            }
        } catch (Throwable ignored) {
        }
        return cached == null ? "" : cached;
    }

    /**
     * True when the target still runs the OLD payload.
     *
     * The rows are read in both formats, so the app works, but the engine
     * inside the target is the slow one: the scanner card says so and offers
     * the "UPDATE PAYLOAD" action.
     */
    public boolean legacyAgent(String packageName) {
        final Agent agent = agentFor(packageName);
        return agent != null && agent.legacyRows;
    }

    /**
     * True when the target runs an engine that is NOT the one this app ships.
     *
     * A stale target is the reason why "the new build feels exactly like the
     * old one": the optimizations live inside the engine, and the engine lives
     * inside the patched game, not inside the Guardian app.
     */
    public boolean staleEngine(String packageName) {
        final String tag = engineTag(packageName);
        if (tag.length() == 0) return false;   // unknown build: no claim
        return !expectedEngine().equals(tag);
    }

    /** Cached engine build of a target without asking the agent again. */
    public String cachedEngineTag(String packageName) {
        if (packageName == null) return "";
        final String tag = engineTags.get(packageName);
        return tag == null ? "" : tag;
    }

    /** Binds the local TCP server. Returns the port that was opened, or -1. */
    public synchronized int start() {
        if (running) return boundPort;
        for (int port : PORTS) {
            try {
                server = new ServerSocket(port, 8, InetAddress.getByName("127.0.0.1"));
                boundPort = port;
                running = true;
                acceptThread = new Thread(new Runnable() {
                    @Override public void run() {
                        acceptLoop();
                    }
                }, "yinetsu-bridge");
                acceptThread.setDaemon(true);
                acceptThread.start();
                return port;
            } catch (Throwable ignored) {
            }
        }
        server = null;
        return -1;
    }

    public int port() {
        return boundPort;
    }

    /** True when the TCP server is still bound and can accept agents. */
    public boolean isServerAlive() {
        return running && server != null && !server.isClosed();
    }

    public synchronized void stop() {
        running = false;
        for (Agent agent : agents.values()) agent.close();
        agents.clear();
        try {
            if (server != null) server.close();
        } catch (Throwable ignored) {
        }
        server = null;
    }

    private void acceptLoop() {
        while (running) {
            Socket client;
            try {
                client = server.accept();
            } catch (Throwable ignored) {
                if (!running) return;
                continue;
            }
            try {
                client.setTcpNoDelay(true);
                // A peer that connects without sending HELLO must not stall
                // every later agent behind the single accept loop.
                client.setSoTimeout(4000);
                BufferedReader reader = new BufferedReader(new InputStreamReader(client.getInputStream(), "UTF-8"));
                String hello = reader.readLine();
                if (hello == null || !hello.startsWith(HELLO_PREFIX)) {
                    client.close();
                    continue;
                }
                client.setSoTimeout(0);
                register(hello.substring(HELLO_PREFIX.length()), client, reader, client.getOutputStream());
            } catch (Throwable ignored) {
                try {
                    client.close();
                } catch (Throwable ignoredAgain) {
                }
            }
        }
    }

    /**
     * Dials the local unix socket of a target that cannot open TCP sockets.
     * The socket name is derived from the package, so no handshake is needed.
     */
    public boolean dialLocal(final String packageName) {
        LocalSocket socket = new LocalSocket();
        try {
            socket.connect(new LocalSocketAddress(LOCAL_PREFIX + packageName,
                    LocalSocketAddress.Namespace.ABSTRACT));
            socket.setSoTimeout(3000);
            BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), "UTF-8"));
            String hello = reader.readLine();
            if (hello == null || !hello.startsWith(HELLO_PREFIX)) {
                socket.close();
                return false;
            }
            socket.setSoTimeout(0);
            register(hello.substring(HELLO_PREFIX.length()), socket, reader, socket.getOutputStream());
            return true;
        } catch (Throwable failure) {
            try {
                socket.close();
            } catch (Throwable ignored) {
            }
            return false;
        }
    }

    /**
     * Tries every known transport for a package: the TCP channel first, then
     * the local unix socket.
     */
    public boolean connect(String packageName) {
        if (isConnected(packageName)) return true;
        if (dialLocal(packageName)) return true;
        // TCP agents dial the Guardian; give the inbound handshake a moment.
        final long deadline = System.currentTimeMillis() + 2500L;
        while (System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(100L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
                break;
            }
            if (isConnected(packageName)) return true;
        }
        return false;
    }

    private void register(String payload, Object socket, BufferedReader reader, OutputStream output) {
        String[] parts = payload.split("\\|");
        String packageName = parts.length > 0 ? parts[0] : "unknown";
        int pid = 0;
        if (parts.length > 1) {
            try {
                pid = Integer.parseInt(parts[1].trim());
            } catch (NumberFormatException ignored) {
            }
        }
        // Every package is served: the patcher is universal, so the bridge
        // does not refuse a handshake because of the name of the app.
        final Agent agent = new Agent(packageName, pid, socket, output);
        // Acknowledge first: a half-open socket must never evict a healthy agent.
        try {
            synchronized (agent.writeLock) {
                output.write("ACK\n".getBytes("UTF-8"));
                output.flush();
            }
        } catch (Throwable failure) {
            agent.close();
            return;
        }
        synchronized (this) {
            Agent previous = agents.put(packageName, agent);
            if (previous != null && previous != agent) previous.close();
        }
        final String connectedPackage = packageName;
        final int connectedPid = pid;
        main.post(new Runnable() {
            @Override public void run() {
                if (listener != null) listener.onAgentConnected(connectedPackage, connectedPid);
            }
        });
        watch(agent, reader);
    }

    /**
     * The only thread that reads from an agent. Everything it reads goes into
     * the inbox queue, commands pick their answer from there.
     */
    private void watch(final Agent agent, final BufferedReader reader) {
        Thread watcher = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        // Raw heartbeats never enter the command queue, so a
                        // liveness check can run while a scan owns the inbox.
                        if (line.startsWith("PONG|")) {
                            agent.pongCounter.incrementAndGet();
                            continue;
                        }
                        agent.inbox.offer(line);
                    }
                } catch (Throwable ignored) {
                }
                agent.alive = false;
                synchronized (AgentBridge.this) {
                    Agent current = agents.get(agent.packageName);
                    if (current == agent) agents.remove(agent.packageName);
                }
                agent.close();
                final String lost = agent.packageName;
                main.post(new Runnable() {
                    @Override public void run() {
                        if (listener != null) listener.onAgentLost(lost);
                    }
                });
            }
        }, "yinetsu-agent-watch");
        watcher.setDaemon(true);
        watcher.start();
    }

    /* --------------------------------------------------------------- queries */

    public List<Agent> agents() {
        synchronized (this) {
            return new ArrayList<>(agents.values());
        }
    }

    public boolean isConnected(String packageName) {
        synchronized (this) {
            Agent agent = agents.get(packageName);
            return agent != null && agent.isAlive();
        }
    }

    /**
     * Drops one target connection and its remembered engine stamp.
     *
     * A payload update or an explicit RELAUNCH must not reuse the previous
     * process's socket: its native baseline belongs to the old process and its
     * cached engine tag would keep the OLD ENGINE state stuck on screen.
     */
    public void disconnect(String packageName) {
        if (packageName == null || packageName.length() == 0) return;
        Agent removed;
        synchronized (this) {
            removed = agents.remove(packageName);
            engineTags.remove(packageName);
        }
        if (removed != null) removed.close();
    }

    public int pidOf(String packageName) {
        synchronized (this) {
            Agent agent = agents.get(packageName);
            return agent == null ? 0 : agent.pid;
        }
    }

    /* ------------------------------------------------------------ json plumbing */

    private Agent agentFor(String packageName) {
        synchronized (this) {
            return agents.get(packageName);
        }
    }

    private static void send(Agent agent, String line) throws IOException {
        synchronized (agent.writeLock) {
            agent.output.write((line + "\n").getBytes("UTF-8"));
            agent.output.flush();
        }
    }

    private static String take(Agent agent) {
        return take(agent, COMMAND_TIMEOUT_MS);
    }

    private static String take(Agent agent, long timeoutMs) {
        try {
            return agent.inbox.poll(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /**
     * Sends one request and collects the answer. Scan style answers stream
     * their hits in "hits" chunks and finish with "end".
     */
    private ScanResult exchange(final Agent agent, final JSONObject request, long timeoutMs) {
        return exchange(agent, request, timeoutMs, null);
    }

    private ScanResult exchange(final Agent agent, final JSONObject request, long timeoutMs,
                                 final ScanListener listener) {
        final List<Hit> hits = new ArrayList<>();
        final long[] bytes = {0L};
        final long[] total = {-1L};
        final boolean[] ok = {false};
        final String[] error = {""};
        final long[] engineMs = {0L};
        final String[] path = {""};
        final int[] workers = {0};
        final String[] detail = {""};
        final String[] types = {""};
        try {
            synchronized (agent) {
                drainInbox(agent);
                send(agent, request.toString());
                long lastActivity = System.currentTimeMillis();
                long lastPong = agent.pongCounter.get();
                boolean sawBegin = false;
                while (true) {
                    final long now = System.currentTimeMillis();
                    final long pong = agent.pongCounter.get();
                    if (pong != lastPong) {
                        lastPong = pong;
                        lastActivity = now;
                    }
                    final long remaining = timeoutMs - (now - lastActivity);
                    if (remaining <= 0) {
                        error[0] = "timeout";
                        break;
                    }
                    // A full memory walk may exceed the old absolute 180 s cap.
                    // Progress frames and heartbeats prove that it is alive;
                    // only an unresponsive target reaches this inactivity cap.
                    final String line = take(agent, Math.min(1000L, remaining));
                    if (line == null) {
                        if (!agent.isAlive()) {
                            error[0] = "agent closed the connection";
                            break;
                        }
                        continue;
                    }
                    lastActivity = System.currentTimeMillis();
                    final String trimmed = line.trim();
                    if (trimmed.length() == 0) continue;
                    JSONObject response;
                    try {
                        response = new JSONObject(trimmed);
                    } catch (Throwable ignored) {
                        continue;
                    }
                    final String type = response.optString("t", "");
                    if ("progress".equals(type)) {
                        if (listener != null) {
                            listener.onPartial(Collections.<Hit>emptyList(),
                                    response.optLong("total", -1L),
                                    response.optLong("bytes", -1L));
                        }
                        continue;
                    }
                    if ("hits".equals(type) || "rows".equals(type)) {
                        // The rows travel packed: "0xADDR\tVALUE\tTYPE" per line.
                        // A target with an OLD payload answers with the legacy
                        // JSON array, so the raw value decides the format.
                        final Object rawRows = response.opt("rows");
                        if (rawRows instanceof JSONArray) agent.legacyRows = true;
                        final List<Hit> fresh = new ArrayList<>();
                        appendRows(fresh, rawRows);
                        if (!fresh.isEmpty()) {
                            // The panel shows a page, not the whole set: the
                            // list is capped so a huge result set cannot flood
                            // the heap of the Guardian.
                            for (int i = 0; i < fresh.size() && hits.size() < SCAN_HIT_CAP; i++) {
                                hits.add(fresh.get(i));
                            }
                            if (listener != null) {
                                final long liveTotal = response.optLong("total", -1L);
                                final long liveBytes = response.optLong("bytes", -1L);
                                listener.onPartial(fresh, liveTotal, liveBytes);
                            }
                        }
                        continue;
                    }
                    if ("begin".equals(type)) {
                        // A stream marker, never the end of the scan.
                        sawBegin = true;
                        continue;
                    }
                    if ("end".equals(type)) {
                        // Ignore a stale terminal frame from an older request.
                        if (!sawBegin) continue;
                        ok[0] = true;
                        bytes[0] = response.optLong("bytes", 0L);
                        final long reported = response.optLong("total", -1L);
                        if (reported >= 0) total[0] = reported;
                        // Telemetry of the run: how long the engine really took
                        // and which read path it used.
                        engineMs[0] = response.optLong("ms", 0L);
                        path[0] = response.optString("path", "");
                        workers[0] = response.optInt("workers", 0);
                        detail[0] = response.optString("detail", "");
                        // The breakdown per data type (5.4.16).
                        types[0] = response.optString("types", "");
                        // The end frame carries ONE PAGE of the result set.
                        // The streamed rows are the WHOLE set that the engine
                        // kept (it holds every survivor for the next refine).
                        // 5.4.7: replacing the list with the page is what made
                        // the addresses VANISH after a refine, so the page only
                        // wins when it really carries more rows than the
                        // stream. An empty page is a real answer too, but it
                        // never throws away the rows that were streamed.
                        final Object finalRows = response.opt("rows");
                        if (finalRows instanceof JSONArray) agent.legacyRows = true;
                        if (finalRows != null) {
                            final List<Hit> authoritative = new ArrayList<>();
                            appendRows(authoritative, finalRows);
                            if (authoritative.size() > hits.size()) {
                                hits.clear();
                                hits.addAll(authoritative);
                            }
                        }
                        break;
                    }
                    if ("err".equals(type)) {
                        error[0] = response.optString("msg", "agent error");
                        break;
                    }
                    // Every other frame belongs to another command; keep waiting
                    // for this scan's own "end" frame.
                }
            }
        } catch (Throwable failure) {
            error[0] = failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();
        }
        if (!ok[0] && error[0].length() == 0) error[0] = "scan failed";
        if (!ok[0]) {
            synchronized (agent) {
                drainInbox(agent);
            }
        }
        return new ScanResult(hits, bytes[0], ok[0], error[0], total[0],
                engineMs[0], path[0], workers[0], detail[0], types[0]);
    }

    /** Sends one request and returns the raw answer object. */
    private JSONObject exchangeRaw(final Agent agent, final JSONObject request, long timeoutMs) {
        try {
            synchronized (agent) {
                drainInbox(agent);
                send(agent, request.toString());
                final long deadline = System.currentTimeMillis() + timeoutMs;
                while (true) {
                    final long remaining = deadline - System.currentTimeMillis();
                    if (remaining <= 0) {
                        drainInbox(agent);
                        return null;
                    }
                    final String line = take(agent, remaining);
                    if (line == null) {
                        drainInbox(agent);
                        return null;
                    }
                    final String trimmed = line.trim();
                    if (trimmed.length() == 0) continue;
                    try {
                        final JSONObject response = new JSONObject(trimmed);
                        final String type = response.optString("t", "");
                        if ("begin".equals(type) || "hits".equals(type) || "end".equals(type)) continue;
                        // "rows" is the terminal reply for results/maps/freezes.
                        return response;
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Removes stale frames left by an earlier timed-out command. */
    private static void drainInbox(Agent agent) {
        if (agent == null) return;
        while (agent.inbox.poll() != null) {
            // discard
        }
    }

    /**
     * Appends the rows of a frame, whatever format they arrive in.
     *
     * Two formats live on the wire:
     * <ul>
     *   <li>packed (protocol v2): "0xADDR\tVALUE\tTYPE" per line - fast, one
     *       string for the whole page;</li>
     *   <li>legacy (protocol v1): a JSON array of [addr,value,type] arrays -
     *       what a target with an OLD payload still answers with.</li>
     * </ul>
     *
     * The raw JSON value decides which one it is. Reading the legacy array
     * with optString() turns it into its JSON TEXT, so every row was
     * silently dropped and the panel showed "0 results" although the engine
     * had found matches. That was the bug: an updated Guardian app talked to
     * a game that still carried the previous payload.
     */
    private static void appendRows(List<Hit> hits, Object raw) {
        if (raw == null || hits == null) return;
        if (raw instanceof JSONArray) {
            appendLegacyRows(hits, (JSONArray) raw);
            return;
        }
        if (!(raw instanceof String)) return;
        final String packed = (String) raw;
        if (packed.length() == 0) return;
        if (packed.charAt(0) == '[') {
            // A legacy frame that arrived as text: read it as JSON.
            try {
                appendLegacyRows(hits, new JSONArray(packed));
                return;
            } catch (Throwable ignored) {
            }
        }
        appendPackedRows(hits, packed);
    }

    /** Appends legacy rows: a JSON array of [addr,value,type] arrays. */
    private static void appendLegacyRows(List<Hit> hits, JSONArray rows) {
        if (rows == null) return;
        for (int index = 0; index < rows.length(); index++) {
            final JSONArray row = rows.optJSONArray(index);
            if (row == null) {
                // Some agents sent the rows as plain strings.
                final String plain = rows.optString(index, "");
                if (plain.length() > 0) appendPackedRows(hits, plain);
                continue;
            }
            final String address = row.optString(0, "");
            final String value = row.optString(1, "0");
            final String rowType = row.optString(2, "dword");
            try {
                hits.add(new Hit(Long.parseLong(address.replace("0x", "").trim(), 16), value, rowType));
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * Appends the packed rows: "0xADDRESS\tVALUE\tTYPE" per line.
     * Splitting the text is a lot cheaper than building a JSON object per
     * row, and the agent sends the same text.
     */
    private static void appendPackedRows(List<Hit> hits, String packed) {
        if (packed == null || packed.length() == 0) return;
        int start = 0;
        final int length = packed.length();
        while (start <= length) {
            int end = packed.indexOf('\n', start);
            if (end < 0) end = length;
            if (end > start) {
                final String line = packed.substring(start, end);
                final int first = line.indexOf('\t');
                final int second = first < 0 ? -1 : line.indexOf('\t', first + 1);
                if (first > 0) {
                    final String address = line.substring(0, first);
                    final String value = second < 0 ? "" : line.substring(first + 1, second);
                    final String rowType = second < 0 ? "dword" : line.substring(second + 1);
                    try {
                        hits.add(new Hit(Long.parseLong(address.replace("0x", "").trim(), 16),
                                value, rowType));
                    } catch (Throwable ignored) {
                    }
                }
            }
            if (end >= length) break;
            start = end + 1;
        }
    }

    private JSONObject command(String packageName, JSONObject request, long timeoutMs) {
        final Agent agent = agentFor(packageName);
        if (agent == null || !agent.isAlive()) return null;
        return exchangeRaw(agent, request, timeoutMs);
    }

    /**
     * Runs one command and returns "" on success, otherwise the real reason
     * the agent refused it. The UI shows this instead of a vague failure.
     */
    private String commandMessage(String packageName, JSONObject request, long timeoutMs) {
        final JSONObject response = command(packageName, request, timeoutMs);
        if (response == null) return "target did not answer";
        if (!"err".equals(response.optString("t", ""))) return "";
        final String message = response.optString("msg", "");
        return message.length() == 0 ? "agent error" : message;
    }

    /* ------------------------------------------------------------------- v5 */

    /** Runs any scan request built by the caller. */
    public ScanResult search(String packageName, JSONObject request, long timeoutMs) {
        return search(packageName, request, timeoutMs, null);
    }

    /**
     * Runs any scan request built by the caller. The listener is called with
     * the rows that the engine found while it was still walking the memory.
     */
    public ScanResult search(String packageName, JSONObject request, long timeoutMs,
                             ScanListener listener) {
        final Agent agent = agentFor(packageName);
        if (agent == null || !agent.isAlive()) return ScanResult.failure("target is not connected");
        try {
            request.put("cmd", "scan");
        } catch (Throwable ignored) {
        }
        return exchange(agent, request, timeoutMs <= 0 ? SCAN_TIMEOUT_MS : timeoutMs, listener);
    }

    /** Runs any refine request built by the caller. */
    public ScanResult refine(String packageName, JSONObject request, long timeoutMs) {
        return refine(packageName, request, timeoutMs, null);
    }

    /** Runs any refine request built by the caller, with a live listener. */
    public ScanResult refine(String packageName, JSONObject request, long timeoutMs,
                             ScanListener listener) {
        final Agent agent = agentFor(packageName);
        if (agent == null || !agent.isAlive()) return ScanResult.failure("target is not connected");
        try {
            request.put("cmd", "refine");
        } catch (Throwable ignored) {
        }
        return exchange(agent, request, timeoutMs <= 0 ? SCAN_TIMEOUT_MS : timeoutMs, listener);
    }

    /** Exact scan helper. */
    public ScanResult searchExact(String packageName, String type, String value, int limit,
                                  String[] regions, long timeoutMs) {
        final JSONObject request = new JSONObject();
        try {
            request.put("mode", "exact");
            request.put("type", type);
            request.put("value", value);
            request.put("limit", limit);
            if (regions != null && regions.length > 0) {
                request.put("regions", new JSONArray(regions));
            }
        } catch (Throwable ignored) {
        }
        return search(packageName, request, timeoutMs);
    }

    /** Range scan helper: min/max, optionally outside the range. */
    public ScanResult searchRange(String packageName, String type, double min, double max,
                                  boolean outside, int limit, String[] regions, long timeoutMs) {
        final JSONObject request = new JSONObject();
        try {
            request.put("mode", "range");
            request.put("type", type);
            request.put("min", min);
            request.put("max", max);
            request.put("outside", outside);
            request.put("limit", limit);
            if (regions != null && regions.length > 0) {
                request.put("regions", new JSONArray(regions));
            }
        } catch (Throwable ignored) {
        }
        return search(packageName, request, timeoutMs);
    }

    /** Group scan helper: several values that live close to each other. */
    public ScanResult searchGroup(String packageName, String type, String[] values, int groupSize,
                                  boolean ordered, int limit, String[] regions, long timeoutMs) {
        final JSONObject request = new JSONObject();
        try {
            request.put("mode", "group");
            request.put("type", type);
            request.put("values", new JSONArray(values));
            request.put("groupSize", groupSize);
            request.put("ordered", ordered);
            request.put("limit", limit);
            if (regions != null && regions.length > 0) {
                request.put("regions", new JSONArray(regions));
            }
        } catch (Throwable ignored) {
        }
        return search(packageName, request, timeoutMs);
    }

    /** Unknown (fuzzy first pass) scan helper. */
    public ScanResult searchUnknown(String packageName, String type, int limit, String[] regions,
                                    long timeoutMs) {
        final JSONObject request = new JSONObject();
        try {
            request.put("mode", "unknown");
            request.put("type", type);
            request.put("limit", limit);
            if (regions != null && regions.length > 0) {
                request.put("regions", new JSONArray(regions));
            }
        } catch (Throwable ignored) {
        }
        return search(packageName, request, timeoutMs);
    }

    /** AoB / HEX pattern scan helper. */
    public ScanResult searchPattern(String packageName, String pattern, int limit, String[] regions,
                                    long timeoutMs) {
        final JSONObject request = new JSONObject();
        try {
            request.put("mode", "aob");
            request.put("pattern", pattern);
            request.put("limit", limit);
            if (regions != null && regions.length > 0) {
                request.put("regions", new JSONArray(regions));
            }
        } catch (Throwable ignored) {
        }
        return search(packageName, request, timeoutMs);
    }

    /** Text scan helper (utf8 or utf16le). */
    public ScanResult searchText(String packageName, String text, String encoding, int limit,
                                 String[] regions, long timeoutMs) {
        final JSONObject request = new JSONObject();
        try {
            request.put("mode", "text");
            request.put("text", text);
            request.put("encoding", encoding);
            request.put("limit", limit);
            if (regions != null && regions.length > 0) {
                request.put("regions", new JSONArray(regions));
            }
        } catch (Throwable ignored) {
        }
        return search(packageName, request, timeoutMs);
    }

    /** Address mask filter for the current result list. */
    public ScanResult filterAddress(String packageName, String address, String mask, long timeoutMs) {
        final JSONObject request = new JSONObject();
        try {
            request.put("mode", "addr");
            request.put("address", address);
            request.put("mask", mask);
        } catch (Throwable ignored) {
        }
        return search(packageName, request, timeoutMs);
    }

    /** Pointer scan: finds values that point into the current result set. */
    public ScanResult searchPointer(String packageName, long[] targets, int maxOffset, int limit,
                                    String[] regions, long timeoutMs) {
        final JSONObject request = new JSONObject();
        try {
            request.put("mode", "pointer");
            final JSONArray array = new JSONArray();
            if (targets != null) {
                for (final long target : targets) array.put("0x" + Long.toHexString(target));
            }
            request.put("targets", array);
            request.put("maxOffset", maxOffset);
            request.put("limit", limit);
            if (regions != null && regions.length > 0) {
                request.put("regions", new JSONArray(regions));
            }
        } catch (Throwable ignored) {
        }
        return search(packageName, request, timeoutMs);
    }

    /** Fuzzy refine helper: changed, unchanged, increased, decreased... */
    public ScanResult refineMode(String packageName, String mode, String type, String value,
                                 long timeoutMs) {
        return refineMode(packageName, mode, type, value, timeoutMs, null, false);
    }

    /** Fuzzy refine helper with a live listener for the survivors. */
    public ScanResult refineMode(String packageName, String mode, String type, String value,
                                 long timeoutMs, ScanListener listener) {
        return refineMode(packageName, mode, type, value, timeoutMs, listener, false);
    }

    /**
     * Fuzzy refine helper with the legacy coverage flag. Current engines
     * always read every page; the flag remains for older payloads.
     */
    public ScanResult refineMode(String packageName, String mode, String type, String value,
                                 long timeoutMs, ScanListener listener, boolean deep) {
        return refineMode(packageName, mode, type, value, 0.0, 0.0,
                timeoutMs, listener, deep);
    }

    /**
     * Fuzzy refine helper with a live listener, the DEEP flag and a value
     * window (the GameGuardian "value inside [min..max]" filter).
     *
     * The window travels with every request: the engine keeps the candidates
     * whose LIVE value sits inside it, exactly like GG.
     */
    public ScanResult refineMode(String packageName, String mode, String type, String value,
                                 double min, double max,
                                 long timeoutMs, ScanListener listener, boolean deep) {
        final JSONObject request = new JSONObject();
        try {
            request.put("mode", mode);
            request.put("type", type);
            request.put("value", value);
            // The window only matters for the range filters.
            if (mode != null && mode.toLowerCase(java.util.Locale.US).contains("range")) {
                request.put("min", min);
                request.put("max", max);
            }
            // The engine keeps every survivor; this caps the streamed rows.
            // The panel draws 60 rows, so a small page is enough and the JSON
            // traffic stays light.
            request.put("limit", 512);
            // Compatibility flag for older payloads; current engines read all pages.
            if (deep) request.put("cold", 1);
        } catch (Throwable ignored) {
        }
        return refine(packageName, request, timeoutMs, listener);
    }

    /** Paged result list kept by the agent. */
    public List<Hit> results(String packageName, int offset, int count) {
        final List<Hit> hits = new ArrayList<>();
        final JSONObject request = new JSONObject();
        try {
            request.put("cmd", "results");
            request.put("offset", offset);
            request.put("count", count);
        } catch (Throwable ignored) {
        }
        final JSONObject response = command(packageName, request, COMMAND_TIMEOUT_MS);
        if (response == null) return hits;
        final Object raw = response.opt("rows");
        if (raw instanceof JSONArray) {
            final Agent agent = agentFor(packageName);
            if (agent != null) agent.legacyRows = true;
        }
        appendRows(hits, raw);
        return hits;
    }

    /**
     * One more page of the result set the engine keeps.
     *
     * The wire carries one page, the engine holds every match. This is what
     * makes a result that is outside the first page reachable instead of
     * looking like a result that disappeared.
     */
    public List<Hit> resultPage(String packageName, long offset, int count) {
        final List<Hit> hits = new ArrayList<>();
        final JSONObject request = new JSONObject();
        try {
            request.put("cmd", "resultPage");
            request.put("offset", offset);
            request.put("count", count);
        } catch (Throwable ignored) {
        }
        final JSONObject response = command(packageName, request, COMMAND_TIMEOUT_MS);
        if (response == null) return hits;
        appendRows(hits, response.opt("rows"));
        return hits;
    }

    /** Sends an out-of-band cancellation without waiting for the scan reply lock. */
    public boolean cancelScan(String packageName) {
        final Agent agent = agentFor(packageName);
        if (agent == null || !agent.isAlive()) return false;
        try {
            send(agent, "CANCEL");
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public boolean clearResults(String packageName) {
        final JSONObject request = new JSONObject();
        try {
            request.put("cmd", "clear");
        } catch (Throwable ignored) {
        }
        final JSONObject response = command(packageName, request, COMMAND_TIMEOUT_MS);
        return response != null && !"err".equals(response.optString("t", ""));
    }

    /** Writes a typed value inside the target process. */
    public boolean writeValue(String packageName, long address, String value, String type) {
        return writeValueMessage(packageName, address, value, type).length() == 0;
    }

    /** Writes a typed value and returns the agent's error message ("" on success). */
    public String writeValueMessage(String packageName, long address, String value, String type) {
        final JSONObject request = new JSONObject();
        try {
            request.put("cmd", "write");
            request.put("addr", "0x" + Long.toHexString(address));
            request.put("value", value);
            request.put("type", type);
        } catch (Throwable ignored) {
        }
        return commandMessage(packageName, request, COMMAND_TIMEOUT_MS);
    }

    /** Writes a value inside the target process (legacy width based call). */
    public boolean write(String packageName, long address, long value, int width, StringBuilder error) {
        final String type = typeForWidth(width);
        final boolean written = writeValue(packageName, address, Long.toString(value), type);
        if (!written && error != null) error.append("write failed");
        return written;
    }

    /** Writes the same value into every current result. */
    public boolean editAll(String packageName, String value, String type) {
        return editAllMessage(packageName, value, type).length() == 0;
    }

    /** Writes the same value into every current result; returns the error text. */
    public String editAllMessage(String packageName, String value, String type) {
        final JSONObject request = new JSONObject();
        try {
            request.put("cmd", "editAll");
            request.put("value", value);
            request.put("type", type);
        } catch (Throwable ignored) {
        }
        return commandMessage(packageName, request, COMMAND_TIMEOUT_MS);
    }

    /**
     * Writes the same value into every current result and returns how many
     * addresses were REALLY written.
     *
     * The count matters: the old UI said "ALL RESULTS EDITED" even when the
     * engine wrote nothing, so a failed edit looked like a success.
     */
    public int editAllCount(String packageName, String value, String type) {
        final JSONObject request = new JSONObject();
        try {
            request.put("cmd", "editAll");
            request.put("value", value);
            request.put("type", type);
        } catch (Throwable ignored) {
        }
        final JSONObject response = command(packageName, request, COMMAND_TIMEOUT_MS);
        if (response == null) return -1;
        if ("err".equals(response.optString("t", ""))) return -1;
        return response.optInt("count", 0);
    }

    /** Adds an increment (or sets a value) on the given addresses. */
    public boolean fill(String packageName, long[] addresses, String value, String increment,
                        String type) {
        return fillMessage(packageName, addresses, value, increment, type).length() == 0;
    }

    /** Adds an increment on the given addresses; returns the error text. */
    public String fillMessage(String packageName, long[] addresses, String value, String increment,
                              String type) {
        final JSONObject request = new JSONObject();
        try {
            request.put("cmd", "fill");
            // An empty list means "every stored result". The key is only sent
            // when there really are addresses, otherwise the engine would find
            // no target at all.
            if (addresses != null && addresses.length > 0) {
                final JSONArray array = new JSONArray();
                for (final long address : addresses) array.put("0x" + Long.toHexString(address));
                request.put("addrs", array);
            }
            if (value != null) request.put("value", value);
            if (increment != null) request.put("increment", increment);
            request.put("type", type);
        } catch (Throwable ignored) {
        }
        return commandMessage(packageName, request, COMMAND_TIMEOUT_MS);
    }

    /** Restores the original values captured by the last scan. */
    public boolean revert(String packageName) {
        return revertMessage(packageName).length() == 0;
    }

    /** Restores the original values; returns the error text. */
    public String revertMessage(String packageName) {
        final JSONObject request = new JSONObject();
        try {
            request.put("cmd", "revert");
        } catch (Throwable ignored) {
        }
        return commandMessage(packageName, request, COMMAND_TIMEOUT_MS);
    }

    /** Locks a value inside the target process so the game cannot change it. */
    public boolean freeze(String packageName, long address, String value, String type, int intervalMs) {
        return freezeMessage(packageName, address, value, type, intervalMs).length() == 0;
    }

    /**
     * Locks a value inside the target process; returns the error text.
     *
     * The interval is 8 ms: a game writes its own value every frame (16 ms at
     * 60 FPS), so the old 80 ms freeze lost that race every single time. The
     * engine writes the value immediately when the freeze is created.
     */
    public String freezeMessage(String packageName, long address, String value, String type,
                                int intervalMs) {
        final JSONObject request = new JSONObject();
        try {
            request.put("cmd", "freeze");
            request.put("addr", "0x" + Long.toHexString(address));
            request.put("value", value);
            request.put("type", type);
            request.put("intervalMs", intervalMs <= 0 ? 8 : intervalMs);
        } catch (Throwable ignored) {
        }
        return commandMessage(packageName, request, COMMAND_TIMEOUT_MS);
    }

    /** Legacy width based freeze call. */
    public boolean freeze(String packageName, long address, long value, int width, StringBuilder error) {
        final boolean frozen = freeze(packageName, address, Long.toString(value), typeForWidth(width), 8);
        if (!frozen && error != null) error.append("freeze failed");
        return frozen;
    }

    public boolean unfreeze(String packageName, long address) {
        final JSONObject request = new JSONObject();
        try {
            request.put("cmd", "unfreeze");
            request.put("addr", "0x" + Long.toHexString(address));
        } catch (Throwable ignored) {
        }
        final JSONObject response = command(packageName, request, COMMAND_TIMEOUT_MS);
        return response != null && !"err".equals(response.optString("t", ""));
    }

    public boolean unfreezeAll(String packageName) {
        final JSONObject request = new JSONObject();
        try {
            request.put("cmd", "unfreezeAll");
        } catch (Throwable ignored) {
        }
        final JSONObject response = command(packageName, request, COMMAND_TIMEOUT_MS);
        return response != null && !"err".equals(response.optString("t", ""));
    }

    /** The list of frozen slots held by the agent. */
    public List<Hit> freezes(String packageName) {
        final List<Hit> hits = new ArrayList<>();
        final JSONObject request = new JSONObject();
        try {
            request.put("cmd", "freezes");
        } catch (Throwable ignored) {
        }
        final JSONObject response = command(packageName, request, COMMAND_TIMEOUT_MS);
        if (response == null) return hits;
        final JSONArray rows = response.optJSONArray("rows");
        if (rows == null) return hits;
        for (int index = 0; index < rows.length(); index++) {
            final JSONArray row = rows.optJSONArray(index);
            if (row == null) continue;
            try {
                hits.add(new Hit(Long.parseLong(row.optString(0, "0").replace("0x", "").trim(), 16),
                        row.optString(1, "0"), row.optString(2, "dword")));
            } catch (Throwable ignored) {
            }
        }
        return hits;
    }

    /* -------------------------------------------------------------- time tools */

    public boolean setSpeed(String packageName, double multiplier) {
        return speedError(packageName, multiplier).length() == 0;
    }

    /**
     * The error text of a failed time command ("" when the target accepted it).
     *
     * The TOOLS status used to say a bare "SET SPEED FAILED", which told
     * nothing. The target knows the real reason ("ERR|time hooks
     * unavailable", "native engine unavailable", ...) and the status now shows
     * it, so a broken hook can be told apart from a broken connection.
     */
    public String speedError(String packageName, double multiplier) {
        final JSONObject extra = new JSONObject();
        try {
            extra.put("value", multiplier);
        } catch (Throwable ignored) {
        }
        return errorText(timeCommand(packageName, "speed", extra));
    }

    /** The error text of a failed time jump ("" when the target accepted it). */
    public String jumpError(String packageName, double seconds) {
        final JSONObject extra = new JSONObject();
        try {
            extra.put("seconds", seconds);
        } catch (Throwable ignored) {
        }
        return errorText(timeCommand(packageName, "timeJump", extra));
    }

    /** The error text of a failed clock freeze ("" when the target accepted it). */
    public String freezeError(String packageName, boolean on) {
        final JSONObject extra = new JSONObject();
        try {
            extra.put("on", on);
        } catch (Throwable ignored) {
        }
        return errorText(timeCommand(packageName, "clockFreeze", extra));
    }

    /** The error text of a failed audio clock command ("" when it worked). */
    public String audioSyncError(String packageName, Boolean on) {
        final JSONObject extra = new JSONObject();
        try {
            if (on != null) extra.put("on", on.booleanValue());
        } catch (Throwable ignored) {
        }
        return errorText(timeCommand(packageName, "audioSync", extra));
    }

    /** Runs one time command and returns the raw reply of the target. */
    private JSONObject timeCommand(String packageName, String cmd, JSONObject extra) {
        final JSONObject request = new JSONObject();
        try {
            request.put("cmd", cmd);
            if (extra != null) {
                final java.util.Iterator<String> keys = extra.keys();
                while (keys.hasNext()) {
                    final String key = keys.next();
                    request.put(key, extra.get(key));
                }
            }
        } catch (Throwable ignored) {
        }
        return command(packageName, request, COMMAND_TIMEOUT_MS);
    }

    /** "" when the reply is a success, the reason when it is an error. */
    private static String errorText(JSONObject response) {
        if (response == null) return "no answer from target";
        if (!"err".equals(response.optString("t", ""))) return "";
        final String message = response.optString("msg", "").trim();
        return message.length() > 0 ? message : "target refused the command";
    }

    public double getSpeed(String packageName) {
        final JSONObject request = new JSONObject();
        try {
            request.put("cmd", "speedGet");
        } catch (Throwable ignored) {
        }
        final JSONObject response = command(packageName, request, COMMAND_TIMEOUT_MS);
        if (response == null) return 1.0;
        return response.optDouble("speed", 1.0);
    }

    public boolean jumpTime(String packageName, double seconds) {
        return jumpError(packageName, seconds).length() == 0;
    }

    public boolean freezeClock(String packageName, boolean on) {
        return freezeError(packageName, on).length() == 0;
    }

    /** Reads the real clock-freeze state from the target. */
    public boolean isClockFrozen(String packageName) {
        return clockState(packageName) == 1;
    }

    /**
     * Returns 1 when frozen, 0 when running, and -1 when the target does not
     * support the state query or did not answer.
     */
    public int clockState(String packageName) {
        final JSONObject request = new JSONObject();
        try {
            request.put("cmd", "clockGet");
        } catch (Throwable ignored) {
        }
        final JSONObject response = command(packageName, request, COMMAND_TIMEOUT_MS);
        if (response == null || "err".equals(response.optString("t", ""))) return -1;
        return response.optBoolean("frozen", false) ? 1 : 0;
    }

    /**
     * Audio clock state.
     *
     * The sound follows the speed hack: the mixer reads the same libc clocks
     * as the game logic, so a scaled clock speeds the sound up as well. With
     * on=false a dedicated audio library goes back to the real clock while the
     * game logic keeps running fast.
     *
     * @param on the wanted state, or null to only read the current state
     * @return "sync|modules" on success (sync is 1 or 0), null on failure
     */
    public String audioSync(String packageName, Boolean on) {
        final JSONObject extra = new JSONObject();
        try {
            if (on != null) extra.put("on", on.booleanValue());
        } catch (Throwable ignored) {
        }
        final JSONObject response = timeCommand(packageName, "audioSync", extra);
        if (response == null || "err".equals(response.optString("t", ""))) return null;
        return (response.optBoolean("sync", false) ? "1" : "0")
                + "|" + response.optInt("modules", 0)
                + "|" + (response.optBoolean("art", false) ? "1" : "0");
    }

    /* ----------------------------------------------------------- memory tools */

    /** Memory map rows: range, permissions, path, region class. */
    public String[] memoryMaps(String packageName, String filter) {
        return memoryMaps(packageName, filter, 0L, 0L);
    }

    /**
     * Memory map rows, optionally a slice of them.
     *
     * The rows travel packed: "range\tperms\tpath\tclass" per line. The old
     * code built one JSON array per mapping, and a game with thousands of
     * mappings made the editor wait for a huge JSON document.
     */
    public String[] memoryMaps(String packageName, String filter, long offset, long count) {
        final JSONObject request = new JSONObject();
        try {
            request.put("cmd", "maps");
            request.put("filter", filter == null ? "" : filter);
            request.put("offset", offset);
            request.put("count", count);
        } catch (Throwable ignored) {
        }
        final JSONObject response = command(packageName, request, COMMAND_TIMEOUT_MS);
        if (response == null) return new String[0];
        final Object raw = response.opt("rows");
        if (raw instanceof JSONArray) {
            final Agent agent = agentFor(packageName);
            if (agent != null) agent.legacyRows = true;
        }
        final List<String> output = new ArrayList<>();
        if (raw instanceof JSONArray) {
            // Legacy payload: one JSON array per mapping. That agent ignores
            // the offset and the count, so the page is cut HERE.
            final JSONArray rows = (JSONArray) raw;
            long index = 0L;
            for (int position = 0; position < rows.length(); position++) {
                final JSONArray row = rows.optJSONArray(position);
                final String line;
                if (row == null) {
                    final String plain = rows.optString(position, "");
                    if (plain.length() == 0) continue;
                    line = plain;
                } else {
                    final StringBuilder packedRow = new StringBuilder();
                    for (int field = 0; field < row.length(); field++) {
                        if (field > 0) packedRow.append('\t');
                        packedRow.append(row.optString(field, ""));
                    }
                    line = packedRow.toString();
                }
                if (index++ < offset) continue;
                if (count > 0L && output.size() >= count) break;
                output.add(line);
            }
            return output.toArray(new String[0]);
        }
        if (!(raw instanceof String)) return new String[0];
        final String packed = (String) raw;
        if (packed.length() == 0) return new String[0];
        int start = 0;
        final int length = packed.length();
        while (start <= length) {
            int end = packed.indexOf('\n', start);
            if (end < 0) end = length;
            if (end > start) output.add(packed.substring(start, end));
            if (end >= length) break;
            start = end + 1;
        }
        return output.toArray(new String[0]);
    }

    /** Reads a block of memory. */
    public byte[] readBlock(String packageName, long address, int length) {
        final JSONObject request = new JSONObject();
        try {
            request.put("cmd", "mem");
            request.put("addr", "0x" + Long.toHexString(address));
            request.put("length", length);
        } catch (Throwable ignored) {
        }
        final JSONObject response = command(packageName, request, COMMAND_TIMEOUT_MS);
        if (response == null) return null;
        final String hex = response.optString("hex", "");
        if (hex.length() < 2 || (hex.length() & 1) != 0) return null;
        final int count = hex.length() / 2;
        final byte[] bytes = new byte[count];
        // A manual decoder: one substring plus one parseInt per byte was the
        // slowest part of opening a memory block.
        for (int index = 0; index < count; index++) {
            final int high = hexDigit(hex.charAt(index * 2));
            final int low = hexDigit(hex.charAt(index * 2 + 1));
            if (high < 0 || low < 0) return null;
            bytes[index] = (byte) ((high << 4) | low);
        }
        return bytes;
    }

    /** One hex digit, or -1 when it is not a hex digit. */
    private static int hexDigit(char character) {
        if (character >= '0' && character <= '9') return character - '0';
        if (character >= 'a' && character <= 'f') return character - 'a' + 10;
        if (character >= 'A' && character <= 'F') return character - 'A' + 10;
        return -1;
    }

    /**
     * The typed slots around a base address (the neighbour capture).
     *
     * The engine reads the window in one call and decodes the slots there, so
     * the reply is one packed string. The list is empty when the target does
     * not know the command: the caller then falls back to the block read.
     */
    public List<Hit> neighbors(String packageName, long address, int span, String type, int align,
                               String wanted, String min, String max, boolean nonZero,
                               long timeoutMs) {
        final JSONObject request = new JSONObject();
        try {
            request.put("cmd", "neighbors");
            request.put("addr", "0x" + Long.toHexString(address));
            request.put("span", span);
            request.put("type", type == null ? "dword" : type);
            if (align > 0) request.put("align", align);
            if (wanted != null && wanted.length() > 0) request.put("value", wanted);
            if (min != null && min.length() > 0) request.put("min", min);
            if (max != null && max.length() > 0) request.put("max", max);
            if (nonZero) request.put("nonZero", true);
        } catch (Throwable ignored) {
        }
        final JSONObject response = command(packageName, request, timeoutMs);
        if (response == null) return null;
        if ("err".equals(response.optString("t", ""))) return null;
        final List<Hit> hits = new ArrayList<Hit>();
        appendRows(hits, response.opt("rows"));
        return hits;
    }

    /**
     * Freezes a whole group of addresses with one command.
     *
     * The values are parallel to the addresses: a captured group holds a
     * different value on every member. When the array is null the single
     * value is used for every address.
     *
     * Returns the error text, or an empty string when the group is frozen.
     */
    public String freezeMany(String packageName, long[] addresses, String[] values, String value,
                             String type, int intervalMs, long timeoutMs) {
        if (addresses == null || addresses.length == 0) return "no addresses";
        final JSONObject request = new JSONObject();
        try {
            request.put("cmd", "freezeMany");
            final JSONArray array = new JSONArray();
            for (final long address : addresses) array.put("0x" + Long.toHexString(address));
            request.put("addrs", array);
            if (values != null) {
                final JSONArray valueArray = new JSONArray();
                for (int index = 0; index < addresses.length; index++) {
                    valueArray.put(index < values.length && values[index] != null
                            ? values[index] : (value == null ? "0" : value));
                }
                request.put("values", valueArray);
            }
            request.put("value", value == null ? "0" : value);
            request.put("type", type == null ? "dword" : type);
            request.put("intervalMs", intervalMs);
        } catch (Throwable ignored) {
        }
        final JSONObject response = command(packageName, request, timeoutMs);
        if (response == null) return "target did not answer";
        if ("err".equals(response.optString("t", ""))) {
            return response.optString("msg", "freeze failed");
        }
        return "";
    }

    /** Writes a block of memory. */
    public boolean writeBlock(String packageName, long address, byte[] data) {
        if (data == null || data.length == 0) return false;
        final JSONObject request = new JSONObject();
        try {
            request.put("cmd", "writeBlock");
            request.put("addr", "0x" + Long.toHexString(address));
            request.put("hex", toHex(data));
        } catch (Throwable ignored) {
        }
        final JSONObject response = command(packageName, request, COMMAND_TIMEOUT_MS);
        return response != null && !"err".equals(response.optString("t", ""));
    }

    /** Fills a memory range with one byte value. */
    public boolean fillMemory(String packageName, long from, long to, int byteValue) {
        final JSONObject request = new JSONObject();
        try {
            request.put("cmd", "fillMem");
            request.put("from", "0x" + Long.toHexString(from));
            request.put("to", "0x" + Long.toHexString(to));
            request.put("byte", byteValue);
        } catch (Throwable ignored) {
        }
        final JSONObject response = command(packageName, request, COMMAND_TIMEOUT_MS);
        return response != null && !"err".equals(response.optString("t", ""));
    }

    /** Copies a memory block to another address. */
    public boolean copyMemory(String packageName, long from, long to) {
        return copyMemory(packageName, from, to, 4096);
    }

    /** Copies an exact number of bytes to another address. */
    public boolean copyMemory(String packageName, long from, long to, int length) {
        final JSONObject request = new JSONObject();
        try {
            request.put("cmd", "copyMem");
            request.put("from", "0x" + Long.toHexString(from));
            request.put("to", "0x" + Long.toHexString(to));
            request.put("length", length);
        } catch (Throwable ignored) {
        }
        final JSONObject response = command(packageName, request, COMMAND_TIMEOUT_MS);
        return response != null && !"err".equals(response.optString("t", ""));
    }

    /**
     * Legacy target-side dump.
     *
     * <p>Old agents answer with the path in either {@code path} or {@code ok};
     * an error answer has neither. The UI uses the Guardian-side streaming
     * method below, but this stays compatible with older clients.</p>
     */
    public String dumpMemory(String packageName, long from, long to, String path) {
        final JSONObject request = new JSONObject();
        try {
            request.put("cmd", "dump");
            request.put("from", "0x" + Long.toHexString(from));
            request.put("to", "0x" + Long.toHexString(to));
            request.put("path", path);
        } catch (Throwable ignored) {
        }
        final JSONObject response = command(packageName, request, COMMAND_TIMEOUT_MS);
        if (response == null || "err".equals(response.optString("t", ""))) return null;
        String result = response.optString("path", "");
        if (result.length() == 0) result = response.optString("ok", "");
        return result.length() == 0 ? null : result;
    }

    /**
     * Streams a target memory range into a file owned by the Guardian app.
     *
     * <p>The old command let the TARGET process write the file. A normal game
     * has no permission to create {@code /sdcard/YINETSU GUARDIAN}, so the
     * button could fail even though the memory read worked. The Guardian reads
     * the target in 64 KiB blocks and owns the output file itself.</p>
     */
    public DumpResult dumpMemoryToFile(String packageName, long from, long to, File file) {
        if (file == null) return DumpResult.failure("", "no output file");
        final String path = file.getAbsolutePath();
        if (packageName == null || packageName.length() == 0) {
            return DumpResult.failure(path, "no target");
        }
        if (from <= 0L || to <= from) {
            return DumpResult.failure(path, "bad range");
        }
        if (!isConnected(packageName)) {
            return DumpResult.failure(path, "target is not connected");
        }
        final File parent = file.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            return DumpResult.failure(path, "cannot create output folder");
        }
        OutputStream output = null;
        long written = 0L;
        try {
            output = new BufferedOutputStream(new FileOutputStream(file, false));
            long address = from;
            while (address < to) {
                final int length = (int) Math.min(64L * 1024L, to - address);
                final byte[] block = readBlock(packageName, address, length);
                if (block == null || block.length == 0) {
                    throw new IOException("read failed at 0x" + Long.toHexString(address));
                }
                output.write(block);
                written += block.length;
                address += block.length;
            }
            output.flush();
            return new DumpResult(true, written, path, "");
        } catch (Throwable failure) {
            try {
                if (output != null) output.close();
            } catch (Throwable ignored) {
            }
            try {
                if (file.exists()) file.delete();
            } catch (Throwable ignored) {
            }
            final String message = failure.getMessage();
            return DumpResult.failure(path, message == null || message.length() == 0
                    ? "dump failed" : message);
        } finally {
            try {
                if (output != null) output.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /* -------------------------------------------------------------- liveness */

    /**
     * Checks that the agent of a target still answers.
     *
     * The socket can stay half open after the target process died, so the
     * Guardian pings it and treats a missing PONG as a lost target.
     */
    public boolean ping(String packageName) {
        return ping(packageName, 2000L);
    }

    /** Checks that the agent of a target still answers within the timeout. */
    public boolean ping(String packageName, long timeoutMs) {
        final Agent agent = agentFor(packageName);
        if (agent == null || !agent.isAlive()) return false;
        final long before = agent.pongCounter.get();
        try {
            // Raw heartbeat: it bypasses the command queue, so liveness stays
            // alive even while a long scan owns the inbox.
            send(agent, "PING");
        } catch (Throwable failure) {
            return false;
        }
        final long limit = timeoutMs <= 0L ? 2000L : timeoutMs;
        final long deadline = System.currentTimeMillis() + limit;
        while (System.currentTimeMillis() < deadline) {
            if (agent.pongCounter.get() > before) return true;
            try {
                Thread.sleep(25L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return agent.pongCounter.get() > before;
    }

    /* ------------------------------------------------- short form overloads */

    /** Memory map rows for the active target. */
    public String[] memoryMaps(String filter) {
        return memoryMaps(activePackage, filter);
    }

    /** A slice of the memory map rows of the active target. */
    public String[] memoryMaps(String filter, long offset, long count) {
        return memoryMaps(activePackage, filter, offset, count);
    }

    /** Reads a block of memory in the active target. */
    public byte[] readBlock(long address, int length) {
        return readBlock(activePackage, address, length);
    }

    /** Writes a block of memory in the active target. */
    public boolean writeBlock(long address, byte[] data) {
        return writeBlock(activePackage, address, data);
    }

    /** Fills a memory range in the active target. */
    public boolean fillMemory(long from, long to, int byteValue) {
        return fillMemory(activePackage, from, to, byteValue);
    }

    /** Copies a memory block inside the active target. */
    public boolean copyMemory(long from, long to) {
        return copyMemory(activePackage, from, to);
    }

    /** Copies an exact number of bytes inside the active target. */
    public boolean copyMemory(long from, long to, int length) {
        return copyMemory(activePackage, from, to, length);
    }

    /** Dumps a memory range of the active target to a file. */
    public String dumpMemory(long from, long to, String path) {
        return dumpMemory(activePackage, from, to, path);
    }

    /** Sets the game speed of the active target. */
    public boolean setSpeed(double multiplier) {
        return setSpeed(activePackage, multiplier);
    }

    /** Reads the game speed of the active target. */
    public double getSpeed() {
        return getSpeed(activePackage);
    }

    /** Jumps the clock of the active target forward. */
    public boolean jumpTime(double seconds) {
        return jumpTime(activePackage, seconds);
    }

    /** Freezes or releases the clock of the active target. */
    public boolean freezeClock(boolean on) {
        return freezeClock(activePackage, on);
    }

    /** Releases every frozen value of the active target. */
    public boolean unfreezeAll() {
        return unfreezeAll(activePackage);
    }

    /* --------------------------------------------------------------- helpers */

    private static String typeForWidth(int width) {        switch (width) {
            case 1: return "byte";
            case 2: return "word";
            case 8: return "qword";
            default: return "dword";
        }
    }

    private static String toHex(byte[] data) {
        final StringBuilder builder = new StringBuilder(data.length * 2);
        for (final byte value : data) {
            final int unsigned = value & 0xff;
            if (unsigned < 0x10) builder.append('0');
            builder.append(Integer.toHexString(unsigned));
        }
        return builder.toString();
    }
}
