package com.medianexus.orchestrator.service;

import com.medianexus.orchestrator.integration.guangya.GuangyaException;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;

/** 所有比较任务共用四个解析名额。降级时在开始下一项前等待，已发出的请求自然结束。 */
final class ReleaseResolutionPool implements AutoCloseable {
    private final ExecutorService workers = Executors.newFixedThreadPool(4);
    private int active;
    private int limit = 4;
    private int healthy;
    private long resumeAt;

    Future<?> submit(BooleanSupplier cancelled, Runnable work) {
        return workers.submit(() -> {
            try {
                if (!enter(cancelled)) return;
                try { work.run(); }
                finally { leave(); }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
    }

    <T> T execute(Callable<T> work) throws Exception {
        enter(() -> false);
        try { return work.call(); }
        finally { leave(); }
    }

    private synchronized boolean enter(BooleanSupplier cancelled) throws InterruptedException {
        while (!cancelled.getAsBoolean()) {
            long delay = resumeAt - System.nanoTime();
            if (delay > 0) TimeUnit.NANOSECONDS.timedWait(this, delay);
            else if (active >= limit) wait();
            else { active++; return true; }
        }
        return false;
    }

    synchronized void report(GuangyaException failure) {
        if (failure != null && (failure.reason() == GuangyaException.Reason.ACCOUNT_BLOCKED
                || failure.reason() == GuangyaException.Reason.UNAVAILABLE)) {
            limit = Math.max(1, limit / 2);
            healthy = 0;
            resumeAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(limit == 2 ? 500 : 1500);
        } else if (failure == null && limit < 4 && System.nanoTime() >= resumeAt && ++healthy >= 4) {
            limit *= 2;
            healthy = 0;
            notifyAll();
        }
    }

    synchronized int concurrency() { return limit; }

    private synchronized void leave() { active--; notifyAll(); }
    void purge() {
        if (workers instanceof ThreadPoolExecutor pool) pool.purge();
    }

    @Override public void close() { workers.shutdownNow(); }
}
