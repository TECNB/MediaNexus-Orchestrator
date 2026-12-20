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

    private final Map<String, CloudDrive2PublicationTiming> checking;
    private final String staging;
    private String operation;
    private String label;
    private String location;
    private String error;
    private Long timeoutMs;
    private long checkStarted;
    private int rounds;
    private int refreshes;
    private int matched;
    private int total;

    CloudDrive2PublicationTiming(String staging, String phase, Map<String, CloudDrive2PublicationTiming> checking) {
        this.staging = staging;
        this.checking = checking;
        String id = staging == null ? "" : fileName(staging);
        task = id.matches("[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}(?:-[0-9]+)?") ? id : "unknown";
        this.phase = phase;
    }

    synchronized CloudDrive2LibraryOrganizer.Verification current() {
        return operation == null ? null : new CloudDrive2LibraryOrganizer.Verification(operation, label, location,
                checkStarted, timeoutMs, rounds, refreshes, error, matched, total);
    }

    synchronized void begin(String operation, String label, Long timeoutMs) {
        if (staging == null || phase.equals("inspect")) return;
        this.operation = operation;
        this.label = label;
        this.timeoutMs = timeoutMs;
        checkStarted = System.currentTimeMillis();
        location = error = null;
        rounds = refreshes = matched = total = 0;
        checking.put(staging, this);
    }

    synchronized void round() {
        rounds++;
        matched = total = 0;
        location = null;
    }

    synchronized void reading(String path, boolean force) {
        location = path.contains("/.medianexus-empty-") ? "暂移的空目录"
                : path.contains("/MediaNexus-Ingest/") ? "暂存目录"
                : path.endsWith("/MediaNexus-Ingest") ? "暂存区上级目录" : "目标目录及上级路径";
        if (force) refreshes++;
        rounds = Math.max(1, rounds);
    }

    synchronized void files(int matched, int total) {
        this.matched = matched;
        this.total = total;
    }

    synchronized void issue(String error) { this.error = error; }

    synchronized void end() {
        operation = null;
        if (staging != null) checking.remove(staging, this);
    }

    void readFailure(String path, String reason, io.grpc.Status.Code code) {
        if (!"resume".equals(phase) && !"verify".equals(phase)) return;
        String area = path.contains("/MediaNexus-Ingest/") ?
                (path.contains("/Subs/") ? "subtitleChild" : path.endsWith("/Subs") ? "subtitles" : "staging")
                : path.endsWith("/MediaNexus-Ingest") ? "stagingParent" : "targetTree";
        log.warn("CD2_STAGED taskId={} phase={} area={} read={} status={}", task, phase, area, reason, code);
    }

    void retainedParked() {
        log.warn("CD2_STAGED taskId={} preservedParkedDirectory=true reason=non207", task);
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

    private int publishedReads;

    void publishedRead() { publishedReads++; }

    void report() {
        end();
        log.info("CD2_STAGED taskId={} phase={} elapsedMs={} ordinaryCount={} ordinaryMs={} forcedCount={} forcedMs={} "
                        + "verifyCount={} verifyMs={} writeCount={} writeMs={} readsByReason={} writesByOperation={} rcloneReads={}",
                task, phase, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started),
                ordinary.count, ordinary.ms(), forced.count, forced.ms(), verification.count, verification.ms(),
                writes.count, writes.ms(), readsByReason, writesByOperation, publishedReads);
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
