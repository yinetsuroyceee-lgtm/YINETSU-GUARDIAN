package com.yinetsu.studio.ui;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The worker pool of one panel.
 *
 * A panel is detached from the window every time the user leaves its tab and
 * attached again when he comes back. A pool that is shut down on the detach
 * must never be used again: {@code execute()} on a terminated pool throws
 * {@link java.util.concurrent.RejectedExecutionException} on the UI thread and
 * kills the whole Guardian app:
 *
 * <pre>
 * FATAL EXCEPTION: main
 * java.util.concurrent.RejectedExecutionException: Task ...GgEditorPanel$3 rejected
 *   from java.util.concurrent.ThreadPoolExecutor@...[Terminated, ...]
 * </pre>
 *
 * The pool is created lazily, re-created when it was shut down and every
 * submit is guarded, so a panel that is on its way out can never crash the
 * app and a panel that comes back is fast again.
 */
public final class WorkerPool {

    private ExecutorService executor;

    /** The live pool. A new one is created when the old one was shut down. */
    public synchronized ExecutorService executor() {
        if (executor == null || executor.isShutdown() || executor.isTerminated()) {
            executor = Executors.newSingleThreadExecutor();
        }
        return executor;
    }

    /** Runs a task off the UI thread, or drops it when the pool is gone. */
    public void run(Runnable task) {
        if (task == null) return;
        try {
            executor().execute(task);
        } catch (Throwable ignored) {
        }
    }

    /** Stops the worker thread. The pool is rebuilt on the next use. */
    public synchronized void shutdown() {
        if (executor != null) {
            try {
                executor.shutdownNow();
            } catch (Throwable ignored) {
            }
            executor = null;
        }
    }
}
