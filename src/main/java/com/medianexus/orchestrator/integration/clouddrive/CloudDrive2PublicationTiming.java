package com.medianexus.orchestrator.integration.clouddrive;

import static com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.fileName;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 一次发布阶段调用独占，包含失败调用。核验时间含读目录和等待，不与 RPC 耗时相加。 */
final class CloudDrive2PublicationTiming {
    private static final Logger log = LoggerFactory.getLogger(CloudDrive2PublicationTiming.class);
    private final long started = System.nanoTime();
    private final String task;
    private final String phase;
    private final Cost ordinary = new Cost();
    private final Cost forced = new Cost();
    private final Cost verification = new Cost();
    private final Cost writes = new Cost();
    private final Map<String, Cost> readsByReason = new LinkedHashMap<>();
    private final Map<String, Cost> writesByOperation = new LinkedHashMap<>();

    CloudDrive2PublicationTiming(String staging, String phase) {
        String id = staging == null ? "" : fileName(staging);
        task = id.matches("[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}(?:-[0-9]+)?") ? id : "unknown";
        this.phase = phase;
    }

    void read(boolean refresh, String reason, long start) {
        long elapsed = System.nanoTime() - start;
        (refresh ? forced : ordinary).add(elapsed);
        readsByReason.computeIfAbsent(reason, ignored -> new Cost()).add(elapsed);
    }

    void write(String operation, long start) {
        long elapsed = System.nanoTime() - start;
        writes.add(elapsed);
        writesByOperation.computeIfAbsent(operation, ignored -> new Cost()).add(elapsed);
    }

    void uncertainMove(String operation, CloudDrive2MoveFailure failure) {
        log.warn("CD2_STAGED taskId={} phase={} operation={} pendingVerification={}",
                task, phase, operation, failure.summary());
    }

    void verified(long start) {
        verification.add(System.nanoTime() - start);
    }

    void report() {
        log.info("CD2_STAGED taskId={} phase={} elapsedMs={} ordinaryCount={} ordinaryMs={} forcedCount={} forcedMs={} "
                        + "verifyCount={} verifyMs={} writeCount={} writeMs={} readsByReason={} writesByOperation={}",
                task, phase, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started),
                ordinary.count, ordinary.ms(), forced.count, forced.ms(), verification.count, verification.ms(),
                writes.count, writes.ms(), readsByReason, writesByOperation);
    }

    private static final class Cost {
        private int count;
        private long nanos;

        void add(long elapsed) {
            count++;
            nanos += elapsed;
        }

        long ms() { return TimeUnit.NANOSECONDS.toMillis(nanos); }

        @Override public String toString() { return count + "/" + ms() + "ms"; }
    }
}
