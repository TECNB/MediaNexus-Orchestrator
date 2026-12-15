package com.medianexus.orchestrator.integration.openlist;

import java.util.concurrent.TimeUnit;

/** One process-wide pace for new offline POSTs across accounts and providers. */
public final class OfflineSubmissionRate {
    private static final long SPACING = TimeUnit.MILLISECONDS.toNanos(500);
    private static long nextStart = System.nanoTime();

    private OfflineSubmissionRate() {}

    // Only submit workers wait here. Never hold the scheduler lock or serialize network I/O.
    public static synchronized void awaitTurn() {
        try {
            long remaining;
            while ((remaining = nextStart - System.nanoTime()) > 0) {
                TimeUnit.NANOSECONDS.sleep(remaining);
            }
            nextStart = System.nanoTime() + SPACING;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new OpenListClientException("等待离线提交时被中断", interrupted);
        }
    }
}
