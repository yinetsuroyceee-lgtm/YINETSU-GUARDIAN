package com.yinetsu.studio.patch;

/**
 * Weighted, measured progress accumulator for one patch job.
 *
 * <p>The percent is never invented. Every stage owns a weight band of the
 * whole job; inside a band the percent only moves when the engine reports a
 * real, measured fact: a unit of work that finished (a dex that was scanned
 * or disassembled) or a byte count that was written (the repack). A stage
 * whose length cannot be measured (one smali walk, one signing call) keeps
 * the accumulated percent of everything already measured and reports itself
 * as indeterminate, so the interface shows motion without lying about a
 * percentage.</p>
 *
 * <p>The accumulated value is monotonic: it never jumps backwards, and it
 * never jumps forward on a timer. Stage boundaries are themselves measured
 * facts, so crossing into the next stage is the only way the percent grows
 * while nothing inside the stage can be counted.</p>
 */
public final class PatchProgressReporter {

    /** Canonical stage keys, in pipeline order. The UI timeline reads them. */
    public static final String PREPARE = "PREPARE";
    public static final String ANALYZE = "ANALYZE";
    public static final String EXTRACT = "EXTRACT";
    public static final String PROCESS = "PROCESS";
    public static final String MODIFY = "MODIFY";
    public static final String REBUILD = "REBUILD";
    public static final String VALIDATE = "VALIDATE";
    public static final String COMPLETE = "COMPLETE";

    public static final String[] KEYS = {
            PREPARE, ANALYZE, EXTRACT, PROCESS, MODIFY, REBUILD, VALIDATE, COMPLETE
    };

    /** Human labels of the canonical stages, same order as {@link #KEYS}. */
    public static final String[] LABELS = {
            "Preparing", "Analyzing APK", "Extracting APK", "Processing files",
            "Applying modifications", "Rebuilding APK", "Validating output", "Completing"
    };

    /** Immutable progress fact handed to the sink. */
    public static final class Snap {
        public final String stageKey;
        public final String stageLabel;
        /** What the engine is doing right now, one line. */
        public final String operation;
        /**
         * The measured percent of the whole job, 0..100. Negative when the
         * current stage cannot measure itself yet and the interface should
         * show the indeterminate state. The value is monotonic per job.
         */
        public final int percent;
        /** True when the current stage reports real units or bytes. */
        public final boolean measurable;
        public final int unitsDone;
        public final int unitsTotal;
        public final long bytesDone;
        public final long bytesTotal;
        /** True once the engine was asked to stop; the UI shows "Cancelling…". */
        public final boolean cancelRequested;

        public Snap(String stageKey, String stageLabel, String operation, int percent,
                    boolean measurable, int unitsDone, int unitsTotal,
                    long bytesDone, long bytesTotal, boolean cancelRequested) {
            this.stageKey = stageKey;
            this.stageLabel = stageLabel;
            this.operation = operation;
            this.percent = percent;
            this.measurable = measurable;
            this.unitsDone = unitsDone;
            this.unitsTotal = unitsTotal;
            this.bytesDone = bytesDone;
            this.bytesTotal = bytesTotal;
            this.cancelRequested = cancelRequested;
        }
    }

    /** Where every progress fact goes (the service persists and broadcasts it). */
    public interface Sink {
        void onProgress(Snap snap);
    }

    /** Thrown when the user cancelled; the engine surfaces it as a clean stop. */
    public static final class CancelledException extends RuntimeException {
        public CancelledException() {
            super("The patch was cancelled by the user");
        }
    }

    /** Band = [start, weight) inside the job, in percent. */
    private static final class Plan {
        final int[] starts;
        final int[] weights;
        final int total;

        Plan(int[] weights) {
            this.weights = weights;
            this.starts = new int[weights.length];
            int acc = 0;
            for (int i = 0; i < weights.length; i++) {
                starts[i] = acc;
                acc += weights[i];
            }
            this.total = acc;
        }
    }

    /** Full repatch plan. The heavy stages (extract, rebuild) carry the most. */
    static final Plan PLAN_FULL = new Plan(
            new int[]{4, 12, 26, 10, 12, 30, 4, 2});
    /** Payload-update plan: only one or two dex are touched, the repack dominates. */
    static final Plan PLAN_UPDATE = new Plan(
            new int[]{5, 20, 28, 12, 0, 29, 4, 2});

    private static final long EMIT_INTERVAL_MS = 150L;

    private final Object lock = new Object();
    private final Sink sink;
    /** Shared cancel switch, owned by PatchEngine so any entry point can stop. */
    private final java.util.concurrent.atomic.AtomicBoolean cancelFlag;

    private Plan plan = PLAN_FULL;
    private String stageKey = PREPARE;
    private String stageLabel = LABELS[0];
    private String operation = "Preparing patch engine";
    private int bandIndex = 0;
    /** Active measuring window inside the band, 0..1 of the band. */
    private double subFrom = 0.0;
    private double subTo = 1.0;
    private boolean measurable;
    private int unitsDone;
    private int unitsTotal;
    private long bytesDone;
    private long bytesTotal;
    private int accumulated;
    private long lastEmit;
    private String lastOperation;
    private boolean lastMeasurable;

    PatchProgressReporter(Sink sink, java.util.concurrent.atomic.AtomicBoolean cancelFlag) {
        this.sink = sink;
        this.cancelFlag = cancelFlag == null
                ? new java.util.concurrent.atomic.AtomicBoolean(false) : cancelFlag;
    }

    /** Switches the weight plan; used by the payload-update fast path. */
    void useUpdatePlan() {
        synchronized (lock) {
            plan = PLAN_UPDATE;
            accumulated = 0;
        }
    }

    /* ------------------------------------------------------------------ state */

    /** Enters a canonical stage. The measuring window resets to the full band. */
    public void stage(String key, String operation) {
        synchronized (lock) {
            int index = indexOf(key);
            if (index < 0) index = 0;
            bandIndex = index;
            stageKey = KEYS[index];
            stageLabel = LABELS[index];
            subFrom = 0.0;
            subTo = 1.0;
            measurable = false;
            unitsDone = 0;
            unitsTotal = 0;
            bytesDone = 0L;
            bytesTotal = 0L;
            this.operation = operation == null || operation.length() == 0
                    ? stageLabel : operation;
            emit(true);
        }
    }

    /** Narrows the active window inside the current band, fractions 0..1. */
    public void window(double from, double to) {
        synchronized (lock) {
            if (to <= from) to = from + 0.0001;
            if (from < 0.0) from = 0.0;
            if (to > 1.0) to = 1.0;
            subFrom = from;
            subTo = to;
            measurable = false;
            unitsDone = 0;
            unitsTotal = 0;
            bytesDone = 0L;
            bytesTotal = 0L;
        }
    }

    /** Only changes the operation line, without touching any measurement. */
    public void operation(String text) {
        synchronized (lock) {
            if (text == null || text.length() == 0) return;
            operation = text;
            emit(false);
        }
    }

    /** Declares measurable unit work inside the current window. */
    public void units(int total, String operationText) {
        synchronized (lock) {
            unitsTotal = Math.max(1, total);
            unitsDone = 0;
            measurable = true;
            if (operationText != null && operationText.length() > 0) operation = operationText;
            emit(true);
        }
    }

    /** One unit of the declared work finished. */
    public void unitDone(String operationText) {
        synchronized (lock) {
            if (unitsTotal <= 0) return;
            unitsDone++;
            if (operationText != null && operationText.length() > 0) operation = operationText;
            measurable = true;
            emit(false);
        }
    }

    /** Declares byte-measured work inside the current window. */
    public void bytes(long total, String operationText) {
        synchronized (lock) {
            bytesTotal = Math.max(1L, total);
            bytesDone = 0L;
            measurable = true;
            if (operationText != null && operationText.length() > 0) operation = operationText;
            emit(true);
        }
    }

    /** Real bytes landed inside the declared work. */
    public void bytesDone(long done, String operationText) {
        synchronized (lock) {
            if (bytesTotal <= 0L) return;
            if (done > bytesTotal) done = bytesTotal;
            if (done < bytesDone) done = bytesDone;
            bytesDone = done;
            if (operationText != null && operationText.length() > 0) operation = operationText;
            measurable = true;
            emit(false);
        }
    }

    /** Marks the current stage unmeasurable while it keeps running. */
    public void indeterminate(String operationText) {
        synchronized (lock) {
            measurable = false;
            if (operationText != null && operationText.length() > 0) operation = operationText;
            emit(false);
        }
    }

    public void requestCancel() {
        cancelFlag.set(true);
        synchronized (lock) {
            emit(true);
        }
    }

    public boolean cancelled() {
        return cancelFlag.get();
    }

    /** Stops the job with a clean cancellation when the user asked for it. */
    public void throwIfCancelled() {
        if (cancelFlag.get()) throw new CancelledException();
    }

    public Snap snap() {
        synchronized (lock) {
            return buildSnap();
        }
    }

    /* ------------------------------------------------------------------ math */

    private int indexOf(String key) {
        if (key == null) return -1;
        for (int i = 0; i < KEYS.length; i++) if (KEYS[i].equals(key)) return i;
        return -1;
    }

    /**
     * The percent of the whole job: band start + band weight * measured
     * fraction of the active window. Without a measurement the value stays at
     * the window start, which is the last measured fact.
     */
    private double computePercent() {
        int bandStart = plan.starts[bandIndex];
        int bandWeight = plan.weights[bandIndex];
        double fraction;
        if (measurable) {
            if (unitsTotal > 0) {
                fraction = subFrom + (subTo - subFrom)
                        * (unitsTotal <= 0 ? 0.0 : (double) unitsDone / (double) unitsTotal);
            } else if (bytesTotal > 0) {
                fraction = subFrom + (subTo - subFrom)
                        * ((double) bytesDone / (double) bytesTotal);
            } else {
                fraction = subFrom;
            }
        } else {
            fraction = subFrom;
        }
        if (fraction < 0.0) fraction = 0.0;
        if (fraction > 1.0) fraction = 1.0;
        return bandStart + bandWeight * fraction;
    }

    private void emit(boolean force) {
        int value = (int) Math.floor(computePercent() + 0.5);
        if (value > 100) value = 100;
        if (value < 0) value = 0;
        if (value > accumulated) accumulated = value;
        boolean stageChanged = lastOperation == null
                || !lastOperation.equals(operation) || lastMeasurable != measurable;
        long now = System.currentTimeMillis();
        if (force || stageChanged || now - lastEmit >= EMIT_INTERVAL_MS) {
            lastEmit = now;
            lastOperation = operation;
            lastMeasurable = measurable;
            if (sink != null) {
                try {
                    sink.onProgress(buildSnap());
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private Snap buildSnap() {
        int value = (int) Math.floor(computePercent() + 0.5);
        if (value > 100) value = 100;
        if (value < 0) value = 0;
        if (value > accumulated) accumulated = value;
        // The reported percent is the accumulated measured fact. The flag says
        // whether the CURRENT stage can move it right now; when it cannot, the
        // interface switches the bar to the indeterminate state.
        return new Snap(stageKey, stageLabel, operation, accumulated, measurable,
                unitsDone, unitsTotal, bytesDone, bytesTotal, cancelFlag.get());
    }
}
