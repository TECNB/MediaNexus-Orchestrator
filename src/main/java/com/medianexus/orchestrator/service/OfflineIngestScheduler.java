package com.medianexus.orchestrator.service;

import com.medianexus.orchestrator.integration.openlist.OpenListClient;
import com.medianexus.orchestrator.integration.openlist.OpenListClientException;
import com.medianexus.orchestrator.integration.openlist.OpenListOfflineTaskInfo;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/** Owns process-local capacity and claims from download preparation through organization. */
@Service
public class OfflineIngestScheduler implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(OfflineIngestScheduler.class);
    private static final int QUEUE_LIMIT = 128;
    private static final int CHECKPOINT_ATTEMPTS = 3;
    private static final long[] EARLY_POLL_OFFSETS = {
            TimeUnit.SECONDS.toNanos(2), TimeUnit.SECONDS.toNanos(5), TimeUnit.SECONDS.toNanos(10)
    };
    // Apply before the status assignment: MySQL single-table UPDATE evaluates assignments left to right.
    static final String RESTART_INTERRUPTION_ERROR = "error_message = CASE WHEN error_message LIKE '%OFFLINE_UNRESOLVED%' THEN error_message "
            + "WHEN status IN ('SUBMITTED','DOWNLOADING','ORGANIZING') THEN '[OFFLINE_UNRESOLVED] 服务重启，云端状态待核实' "
            + "ELSE '服务重启，排队任务已中断' END";

    static boolean uncertainRestartWrite(String status, String error) {
        return "SUBMITTED".equals(status) || "DOWNLOADING".equals(status) || "ORGANIZING".equals(status)
                || error != null && error.contains("[OFFLINE_UNRESOLVED]");
    }
    private final OpenListClient client;
    private final ExecutorService submissions = Executors.newFixedThreadPool(2, threads("offline-submit"));
    private final ExecutorService queries = Executors.newFixedThreadPool(2, threads("offline-query"));
    private final ExecutorService organizations = Executors.newSingleThreadExecutor(threads("offline-organize"));
    private final java.util.concurrent.ScheduledThreadPoolExecutor timer = new java.util.concurrent.ScheduledThreadPoolExecutor(1, threads("offline-timer"));
    private final List<Job> waiting = new ArrayList<>();
    private final List<Job> claimed = new ArrayList<>();
    private final List<RecoveryClaim> organizationRecoveryClaims = new ArrayList<>();

    private record RecoveryClaim(String owner, String hash, OpenListClient.OfflineDirectory directory) {}
    private record RestartClaim(String owner, String hash, String path, OpenListClient.OfflineDirectory directory) {}
    private final List<RestartClaim> restartClaims = new ArrayList<>();
    private final java.util.Set<String> recoveryWorkers = new java.util.HashSet<>();
    private final java.util.Set<RecoveryClaim> newRecoveryAdmissions = new java.util.HashSet<>();
    private final java.util.Set<String> isolatedOwners = new java.util.HashSet<>();
    record ReplacementTarget(Integer tmdbId, Integer season, String path, OpenListClient.OfflineDirectory directory) {}
    private final java.util.Map<String, ReplacementTarget> isolatedTargets = new java.util.HashMap<>();
    private int activeDownloads;
    private volatile boolean closed;

    /** Media-specific persistence and organization stay with the entrypoint that owns them. */
    public interface Download {
        /** Only independent manual staging may request inspection of an isolated, fully published target. */
        default ReplacementTarget replacementTarget(OpenListClient.OfflineDirectory directory) { return null; }
        void prepare();
        String submit();
        void submitted(String upstreamId);
        /** Recovery must be an idempotent task checkpoint only, without counters or log-insert replay. */
        default void recoverSubmittedCheckpoint(String upstreamId) {
            throw new IllegalStateException("该入口尚未支持恢复提交检查点，继续保留认领");
        }
        void progress(OpenListOfflineTaskInfo snapshot);
        void organize(String upstreamId);
        void failed(RuntimeException failure);
        default void recoverFailureCheckpoint(RuntimeException failure) {
            throw new IllegalStateException("该入口尚未支持恢复失败检查点，继续保留认领");
        }
        void stage(String message);
        default void cancellationSettled(OpenListOfflineTaskInfo snapshot) {
            throw new IllegalStateException("该入口尚未支持持久化取消结清，继续保留认领");
        }
    }

    /** A download whose isolated staging content may be discarded once its deadline expires. */
    public interface DiscardableDownload extends Download {
        String discard(String upstreamId);
    }

    public OfflineIngestScheduler(OpenListClient client) {
        this.client = client;
        timer.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        timer.setContinueExistingPeriodicTasksAfterShutdownPolicy(false);
    }

    public CompletableFuture<Void> enqueue(String path, String hash, Duration timeout,
                                            Duration interval, Download download) {
        return enqueueBatch(List.of(new DownloadRequest(path, hash, timeout, interval, download))).get(0);
    }

    void scheduleTask(String status, String upstream, String path, String hash, Duration timeout, Duration interval, Download download) {
        if ("ORGANIZING".equals(status)) {
            // Keep the staging identity across a restart between download completion and journal insertion.
            enqueueBatch(List.of(new DownloadRequest(path, hash, timeout, interval, download, upstream,
                    () -> download.organize(upstream))));
        } else if ("DOWNLOADING".equals(status)) {
            if (upstream == null || upstream.isBlank()) throw new IllegalStateException("缺少原任务回执，禁止重新提交");
            enqueueBatch(List.of(new DownloadRequest(path, hash, timeout, interval, download, upstream)));
        } else if ("PENDING".equals(status)) {
            enqueue(path, hash, timeout, interval, download);
        }
    }

    static String logStage(String message) {
        return message.startsWith("第") && message.contains("次查询") || message.startsWith("确认下载成功")
                ? "downloading" : "scheduling";
    }

    public record DownloadRequest(String path, String hash, Duration timeout, Duration interval, Download download,
                                  String acceptedUpstreamId, Runnable finishedOrganization) {
        public DownloadRequest(String path, String hash, Duration timeout, Duration interval, Download download) {
            this(path, hash, timeout, interval, download, null, null);
        }
        public DownloadRequest(String path, String hash, Duration timeout, Duration interval, Download download, String acceptedUpstreamId) {
            this(path, hash, timeout, interval, download, acceptedUpstreamId, null);
        }
        public static DownloadRequest finished(String path, String hash, Runnable organization) {
            return new DownloadRequest(path, hash, Duration.ZERO, Duration.ZERO, null, null, organization);
        }
    }

    /** A batch shares its final directory, but never its hash claim, with its own independent temp downloads. */
    public synchronized List<CompletableFuture<Void>> enqueueBatch(List<DownloadRequest> requests) {
        if (closed || waiting.size() + claimed.size() + requests.size() > QUEUE_LIMIT) {
            throw new RejectedExecutionException("离线调度队列已满或已关闭");
        }
        Object directoryOwner = new Object();
        List<Job> jobs = requests.stream().map(request -> new Job(normalizePath(request.path()),
                downloadKey(request.hash()),
                request.timeout(), request.interval(), request.download(), directoryOwner,
                request.acceptedUpstreamId(), request.finishedOrganization())).toList();
        for (Job job : jobs) {
            recordStage(job, "等待目录和资源认领，新下载全局每秒最多提交 2 个");
        }
        waiting.addAll(jobs);
        for (Job job : jobs) submissions.execute(() -> resolveDirectory(job));
        drain();
        return jobs.stream().map(job -> job.completion).toList();
    }

    public void finishBatchAfter(List<CompletableFuture<Void>> completions, Runnable finish) {
        CompletableFuture.allOf(completions.toArray(CompletableFuture[]::new))
                .whenComplete((ignored, failure) -> organizations.execute(finish));
    }

    private void resolveDirectory(Job job) {
        try {
            job.directory = client.offlineDirectoryForPath(job.path);
            // PAT admission is account/resource-specific; the legacy route retains its own queue guard.
            if (!client.usesPat(job.path)) client.requireOrganizationQueuesQuiet();
            synchronized (this) {
                if (!waiting.contains(job)) return;
                job.directoryResolved = true;
                drain();
            }
        } catch (RuntimeException exception) {
            synchronized (this) { waiting.remove(job); }
            // A mapping outage cannot prove that an already accepted download has stopped.
            if (job.finishedOrganization != null || job.upstreamId != null) job.completion.completeExceptionally(exception);
            else fail(job, exception);
            release(job);
        }
    }

    /** A lost receipt is neither proof of a write nor permission to repeat it. */
    public void retainRestartClaim(String owner, String path, String hash) {
        String logicalPath = path == null || path.isBlank() ? null : normalizePath(path);
        OpenListClient.OfflineDirectory directory = null;
        if (logicalPath != null) {
            try {
                var resolved = client.offlineDirectoryForPath(logicalPath);
                if (resolved != null && knownDirectory(resolved)) directory = resolved;
            } catch (RuntimeException unavailable) {
                log.warn("Restart claim identity unavailable; retaining recorded path and resource key owner={}", owner);
            }
        }
        retainRestartClaim(owner, logicalPath, hash, directory);
    }

    private synchronized void retainRestartClaim(String owner, String logicalPath, String hash, OpenListClient.OfflineDirectory directory) {
        var claim = new RestartClaim(owner, downloadKey(hash), logicalPath, directory);
        if (!restartClaims.contains(claim)) restartClaims.add(claim);
        drain();
    }

    public synchronized void completeRestartClaim(String owner, String hash) {
        restartClaims.removeIf(claim -> claim.owner().equals(owner) && downloadKey(hash).equals(claim.hash()));
        drain();
    }

    private boolean restartConflict(String owner, String hash, String path, OpenListClient.OfflineDirectory directory) {
        return restartClaims.stream().anyMatch(claim -> (owner.isBlank() || !claim.owner().equals(owner))
                && (!hash.isBlank() && hash.equals(claim.hash())
                || claim.path() != null && path != null && pathsOverlap(path, claim.path())
                || claim.directory() != null && knownDirectory(directory) && directoriesConflict(directory, claim.directory())));
    }

    /** Automatic alternatives must wait until every lifecycle/checkpoint claim has been released. */
    public boolean alternativeReleaseAvailable(String path, String hash) {
        String logicalPath = normalizePath(path);
        var directory = client.offlineDirectoryForPath(logicalPath);
        String key = downloadKey(hash);
        synchronized (this) {
            return !closed && knownDirectory(directory) && !restartConflict("", key, logicalPath, directory)
                    && java.util.stream.Stream.concat(waiting.stream(), claimed.stream()).noneMatch(job ->
                            job.directory == null || key.equals(job.hash) || jobDirectories(job).stream().anyMatch(scope -> directoriesConflict(directory, scope)))
                    && organizationRecoveryClaims.stream().noneMatch(claim -> key.equals(claim.hash())
                            || directoriesConflict(directory, claim.directory()));
        }
    }

    /** Retains a stopped process's organization exclusions without claiming a download slot or replaying writes. */
    public void retainOrganizationRecovery(String path, String hash) {
        retainOrganizationRecovery("", path, hash);
    }

    public void retainOrganizationRecovery(String owner, String path, String hash) {
        String logicalPath = normalizePath(path);
        try {
            var directory = client.offlineDirectoryForPath(logicalPath);
            if (knownDirectory(directory)) retainOrganizationRecovery(owner, directory, hash);
            else retainRestartClaim(owner, logicalPath, hash, null);
        } catch (RuntimeException unavailable) {
            retainRestartClaim(owner, logicalPath, hash, null);
        }
    }

    public void retainOrganizationRecovery(String owner, OpenListClient.OfflineDirectory directory, String hash) {
        retainOrganizationRecovery(owner, List.of(directory), hash);
    }

    public synchronized void retainOrganizationRecovery(String owner, Collection<OpenListClient.OfflineDirectory> directories, String hash) {
        for (var directory : directories) {
            var claim = new RecoveryClaim(owner, downloadKey(hash), directory);
            newRecoveryAdmissions.remove(claim);
            if (!organizationRecoveryClaims.contains(claim)) organizationRecoveryClaims.add(claim);
        }
    }

    /** Called in the single organization lane before journaling a new PAT file mutation. */
    public synchronized void requireOrganizationFilesAvailable(String owner,
            Collection<OpenListClient.OfflineDirectory> files, String hash) {
        String normalizedHash = downloadKey(hash);
        if (files.stream().anyMatch(file -> restartConflict(owner, normalizedHash, file.ingestPath(), file))
                || organizationRecoveryClaims.stream().anyMatch(claim -> !claim.owner().equals(owner)
                && (!normalizedHash.isBlank() && normalizedHash.equals(claim.hash())
                || files.stream().anyMatch(file -> directoriesConflict(file, claim.directory()))))
                || java.util.stream.Stream.concat(waiting.stream(), claimed.stream()).anyMatch(job ->
                !(owner.equals(jobOwner(job)) && job.organizationStarted)
                && (job.directory == null || !normalizedHash.isBlank() && normalizedHash.equals(job.hash)
                || files.stream().anyMatch(file -> jobDirectories(job).stream().anyMatch(scope -> directoriesConflict(file, scope))))))
            throw new RejectedExecutionException("最终文件或 hash 已被其他任务认领");
    }

    /** A committed file phase replaces only this owner's parent exclusion, without releasing its hash. */
    public synchronized void narrowOrganizationRecovery(String owner, OpenListClient.OfflineDirectory parent, String hash,
            Collection<OpenListClient.OfflineDirectory> files) {
        var scopes = List.copyOf(files);
        String parentPath = normalizePath(parent.relativePath());
        if (scopes.isEmpty() || scopes.stream().anyMatch(file -> !file.account().equals(parent.account())
                || !file.rootId().equals(parent.rootId()) || file.relativePath().equals(parentPath)
                || !file.relativePath().startsWith(parentPath.equals("/") ? "/" : parentPath + "/")))
            throw new IllegalArgumentException("文件认领必须是原目录内的非空最终文件范围");
        String normalizedHash = downloadKey(hash);
        var previous = new RecoveryClaim(owner, normalizedHash, parent);
        // Validate everything before mutation. Re-entry repairs an interrupted post-checkpoint handoff.
        retainOrganizationRecovery(owner, scopes, normalizedHash);
        organizationRecoveryClaims.remove(previous);
        newRecoveryAdmissions.remove(previous);
        for (Job job : claimed) {
            if (owner.equals(jobOwner(job)) && normalizedHash.equals(job.hash) && job.organizationStarted
                    && !job.downloadActive && !job.failureCheckpointPending) job.organizationDirectories = scopes;
        }
        drain();
    }

    /** Recovery consumes only the single organization lane and respects conflicting restart claims. */
    public void enqueueOrganizationRecovery(String owner, String task, String path, String hash, Runnable recovery) {
        String logicalPath = normalizePath(path);
        var directory = client.offlineDirectoryForPath(logicalPath);
        enqueueRecovery(owner, List.of(directory.withIngestPath(logicalPath)), List.of(directory), hash, recovery);
    }

    void enqueueStageCleanup(Runnable cleanup) {
        organizations.execute(cleanup);
    }

    void enqueueManualRecovery(String owner, ManualOrganization.State state, Runnable recovery) {
        var directory = client.offlineDirectoryForPath(state.target);
        if (!directory.equals(state.directory)) throw new RejectedExecutionException("原账号映射已变化");
        enqueueRecovery(owner, List.of(directory.withIngestPath(state.target)), List.of(directory), state.hash,
                recovery, state.replacementTarget());
    }

    /** Refresh/verification uses the same single lane with durable final-file exclusions. */
    public void enqueueOrganizationVerification(String owner, String task,
            Collection<OpenListClient.OfflineDirectory> files, String hash, Runnable recovery) {
        enqueueRecovery(owner, List.copyOf(files), hash, recovery);
    }

    /** Check only captured action paths while keeping an unresolved write's original parent exclusion. */
    public void enqueueOrganizationReconciliation(String owner,String task,OpenListClient.OfflineDirectory parent,
            Collection<OpenListClient.OfflineDirectory> actions,String hash,Runnable recovery) {
        enqueueRecovery(owner,List.copyOf(actions),List.of(parent),hash,recovery);
    }

    private void enqueueRecovery(String owner, List<OpenListClient.OfflineDirectory> directories, String hash, Runnable recovery) {
        enqueueRecovery(owner,directories,directories,hash,recovery);
    }

    private void enqueueRecovery(String owner,List<OpenListClient.OfflineDirectory> directories,
            List<OpenListClient.OfflineDirectory> retained,String hash,Runnable recovery) {
        enqueueRecovery(owner, directories, retained, hash, recovery, null);
    }

    private void enqueueRecovery(String owner, List<OpenListClient.OfflineDirectory> directories,
            List<OpenListClient.OfflineDirectory> retained, String hash, Runnable recovery, ReplacementTarget target) {
        String normalizedHash = downloadKey(hash);
        synchronized (this) {
            if (closed) throw new RejectedExecutionException("整理恢复已关闭");
            if (recoveryWorkers.contains(owner)) throw new RejectedExecutionException("原任务整理恢复已排队");
            if (recoveryWorkers.size() >= 8) throw new RejectedExecutionException("整理恢复队列已满，等待中的原任务数=" + recoveryWorkers.size());
            if (directories.isEmpty() || directories.stream().anyMatch(directory -> !knownDirectory(directory)))
                throw new RejectedExecutionException("整理恢复目标账号或根身份未知");
            // A queued download cannot start until the original durable owner releases its claim.
            boolean retainedByOwner = !owner.isBlank() && retained.stream().allMatch(directory ->
                    organizationRecoveryClaims.contains(new RecoveryClaim(owner, normalizedHash, directory)));
            var competitors = retainedByOwner ? claimed.stream() : java.util.stream.Stream.concat(waiting.stream(), claimed.stream());
            if (directories.stream().anyMatch(directory -> restartConflict(owner, normalizedHash, directory.ingestPath(), directory))
                    || competitors.anyMatch(job ->
                    !(owner.equals(jobOwner(job)) && job.organizationStarted && job.completion.isDone() && !job.failureCheckpointPending)
                            && (job.directory == null || !normalizedHash.isBlank() && normalizedHash.equals(job.hash)
                            || directories.stream().anyMatch(directory -> jobDirectories(job).stream().anyMatch(scope -> directoriesConflict(directory, scope)))))
                    || organizationRecoveryClaims.stream().anyMatch(claim -> !claim.owner().equals(owner)
                    && !canInspect(target, claim)
                    && (!normalizedHash.isBlank() && normalizedHash.equals(claim.hash())
                            || directories.stream().anyMatch(directory -> directoriesConflict(directory, claim.directory())))))
                throw new RejectedExecutionException("整理恢复与活动或等待任务认领冲突");
            for (var directory : retained) {
                var exact = new RecoveryClaim(owner, normalizedHash, directory);
                if (!organizationRecoveryClaims.contains(exact)) {
                    organizationRecoveryClaims.add(exact);
                    newRecoveryAdmissions.add(exact);
                }
            }
            recoveryWorkers.add(owner);
            try {
                organizations.execute(() -> {
                    try {
                        synchronized (OfflineIngestScheduler.this) {
                            if (closed) return;
                        }
                        recovery.run();
                    } finally {
                        synchronized (OfflineIngestScheduler.this) { recoveryWorkers.remove(owner); }
                    }
                });
            } catch (RuntimeException failure) { recoveryWorkers.remove(owner); throw failure; }
        }
    }

    /** Only a newly admitted, still-unjournaled exclusion may be discarded after a proven pre-write refusal. */
    public void refuseOrganizationAdmission(String owner, String path, String hash) {
        var claim = new RecoveryClaim(owner, downloadKey(hash),
                client.offlineDirectoryForPath(normalizePath(path)));
        synchronized (this) {
            if (newRecoveryAdmissions.remove(claim)) organizationRecoveryClaims.remove(claim);
            drain();
        }
    }

    /** Only the exact completed claim can be released; unresolved other owners remain exclusions. */
    public void completeOrganizationRecovery(String owner, String path, String hash) {
        var directory = client.offlineDirectoryForPath(normalizePath(path));
        completeOrganizationRecovery(owner, directory, hash);
    }

    public void completeOrganizationRecovery(String owner, OpenListClient.OfflineDirectory directory, String hash) {
        completeOrganizationRecovery(owner, List.of(directory), hash);
    }

    public void completeOrganizationRecovery(String owner, Collection<OpenListClient.OfflineDirectory> directories, String hash) {
        synchronized (this) {
            isolatedOwners.remove(owner);
            isolatedTargets.remove(owner);
            for (var directory : directories) organizationRecoveryClaims.remove(new RecoveryClaim(owner,
                    downloadKey(hash), directory));
            restartClaims.removeIf(claim -> claim.owner().equals(owner) && downloadKey(hash).equals(claim.hash()));
            for (Job job : List.copyOf(claimed)) {
                if (owner.equals(jobOwner(job)) && job.organizationStarted && job.completion.isDone()
                        && !job.failureCheckpointPending) {
                    job.unresolved = false;
                    release(job);
                }
            }
            drain();
        }
    }


    synchronized void markRecoveryIsolated(String owner, ReplacementTarget target) {
        if (target != null && target.tmdbId() != null && target.tmdbId() > 0 && knownDirectory(target.directory()))
            isolatedTargets.put(owner, target);
        isolatedOwners.add(owner);
        drain();
    }

    private boolean canInspect(ReplacementTarget target, RecoveryClaim claim) {
        return target != null && target.equals(isolatedTargets.get(claim.owner()));
    }

    record Occupant(String owner, boolean isolated) {}

    synchronized Occupant occupant(OpenListClient.OfflineDirectory directory) {
        for (var claim : organizationRecoveryClaims)
            if (directoriesConflict(directory, claim.directory()))
                return new Occupant(claim.owner(), isolatedOwners.contains(claim.owner()));
        for (var job : claimed)
            if (jobDirectories(job).stream().anyMatch(other -> directoriesConflict(directory, other)))
                return new Occupant(jobOwner(job), false);
        for (var job : waiting)
            if (job.directoryResolved && jobDirectories(job).stream().anyMatch(other -> directoriesConflict(directory, other)))
                return new Occupant(jobOwner(job), false);
        return null;
    }

    synchronized List<String> replaceableIds(String type, Integer tmdb, Integer season, String path) {
        String prefix = type + ":";
        return isolatedTargets.entrySet().stream().filter(e -> e.getKey().startsWith(prefix)
                && e.getValue().tmdbId().equals(tmdb) && java.util.Objects.equals(e.getValue().season(), season)
                && e.getValue().path().equals(path)).map(e -> e.getKey().substring(prefix.length())).toList();
    }

    /** Withdrawing the exception and admitting a replacement must serialize on the same lock. */
    synchronized void reserveOriginalResume(String owner) {
        var target = isolatedTargets.get(owner);
        if (target == null) return;
        if (claimed.stream().anyMatch(job -> !jobOwner(job).equals(owner)
                && (job.directory == null || directoriesConflict(job.directory, target.directory())))
                || organizationRecoveryClaims.stream().anyMatch(c -> !owner.equals(c.owner())
                && directoriesConflict(c.directory(), target.directory())))
            throw new IllegalStateException("替换任务已占用目录，暂不能同时恢复旧版");
        isolatedTargets.remove(owner);
        isolatedOwners.remove(owner);
    }

    synchronized String isolatedPredecessor(ReplacementTarget target) {
        var owners = isolatedTargets.entrySet().stream().filter(e -> e.getValue().equals(target))
                .map(java.util.Map.Entry::getKey).toList();
        if (owners.size() > 1) throw new ManualReplacement.Conflict("同一目录有多条隔离记录，无法唯一确认旧版");
        return owners.isEmpty() ? null : owners.get(0);
    }

    synchronized void releaseSuperseded(String owner) {
        if (isolatedTargets.remove(owner) == null) return;
        isolatedOwners.remove(owner);
        organizationRecoveryClaims.removeIf(c -> c.owner().equals(owner));
        drain();
    }

    private boolean blocks(Job job, RecoveryClaim claim) {
        if (isolatedTargets.containsKey(claim.owner()) && job.download != null
                && canInspect(job.download.replacementTarget(job.directory), claim)) return false;
        return !job.hash.isBlank() && job.hash.equals(claim.hash())
                || jobDirectories(job).stream().anyMatch(scope -> directoriesConflict(scope, claim.directory()));
    }

    private synchronized void drain() {
        if (closed) return;
        for (int i = 0; i < waiting.size();) {
            Job job = waiting.get(i);
            // Isolated journals never run in the dispatcher. Only reject work with no prior receipt.
            if (job.directoryResolved && job.upstreamId == null && job.finishedOrganization == null
                    && organizationRecoveryClaims.stream().anyMatch(claim ->
                    isolatedOwners.contains(claim.owner()) && blocks(job, claim))) {
                waiting.remove(i);
                submissions.execute(() -> fail(job, new IllegalStateException(
                        "历史整理任务已隔离，仍占用相同资源或目标目录。未提交下载，请先核实原任务和在库文件。")));
                continue;
            }
            if (!job.directoryResolved
                    || restartConflict(jobOwner(job), job.hash, job.path, job.directory)
                    || claimed.stream().anyMatch(other -> conflicts(job, other))
                    || organizationRecoveryClaims.stream().anyMatch(other -> blocks(job, other))) {
                i++;
                continue;
            }
            waiting.remove(i);
            claimed.add(job);
            if (job.finishedOrganization != null) {
                organizations.execute(() -> {
                    try (var binding = IngestStageTiming.bind(job.timingContext)) {
                        job.finishedOrganization.run();
                        job.completion.complete(null);
                    } catch (RuntimeException failure) { job.completion.completeExceptionally(failure); }
                    finally { release(job); }
                });
            } else {
                job.downloadActive = true;
                activeDownloads++;
                submissions.execute(() -> submit(job));
            }
        }
    }

    private boolean conflicts(Job left, Job right) {
        if (!left.hash.isBlank() && left.hash.equals(right.hash)) return true;
        if (left.directoryOwner == right.directoryOwner) return false;
        if (left.directory == null || right.directory == null) return true;
        return jobDirectories(left).stream().anyMatch(a -> jobDirectories(right).stream().anyMatch(b -> directoriesConflict(a, b)));
    }

    private List<OpenListClient.OfflineDirectory> jobDirectories(Job job) {
        return job.organizationDirectories == null ? List.of(job.directory) : job.organizationDirectories;
    }

    private boolean directoriesConflict(OpenListClient.OfflineDirectory a, OpenListClient.OfflineDirectory b) {
        if (a.account().equals("unknown") || b.account().equals("unknown")) return true;
        if (!a.account().equals(b.account())) {
            // 旧日志只存账号 UUID。不同代的认领仍保护重叠路径。
            if (!a.account().startsWith("media:") && !b.account().startsWith("media:")) return false;
            return pathsOverlap(a.relativePath(), b.relativePath());
        }
        if (a.rootId().isBlank() || b.rootId().isBlank() || !a.rootId().equals(b.rootId())) return true;
        return pathsOverlap(a.relativePath(), b.relativePath());
    }

    private static boolean knownDirectory(OpenListClient.OfflineDirectory directory) {
        return !directory.account().equals("unknown") && !directory.rootId().isBlank();
    }

    private static boolean pathsOverlap(String a, String b) {
        return a.equals(b) || a.startsWith(b.equals("/") ? "/" : b + "/") || b.startsWith(a.equals("/") ? "/" : a + "/");
    }

    private static String downloadKey(String hash) {
        return hash == null ? "" : com.medianexus.orchestrator.integration.pikpak.PikPakPatClient.canonicalBtih(hash);
    }

    private void submit(Job job) {
        if (closed) return;
        if (job.upstreamId != null) {
            job.startedAt = System.nanoTime();
            try (var binding = IngestStageTiming.bind(job.timingContext)) {
                job.downloadTiming = IngestStageTiming.start("download", "existing upstream task; resumed observation", null);
                job.queueTiming.finish("ACCEPTED", "resumed existing upstream task");
            }
            scheduleQuery(job);
            return;
        }
        try (var binding = IngestStageTiming.bind(job.timingContext)) {
            recordStage(job, "已认领下载目录和资源；排队耗时 ms=" + elapsed(job.enqueuedAt));
            client.requireOfflineResourceAvailable(job.path, job.hash);
            job.download.prepare();
        } catch (RuntimeException exception) {
            fail(job, exception);
            release(job);
            return;
        }
        job.startedAt = System.nanoTime();
        try (var binding = IngestStageTiming.bind(job.timingContext)) {
            job.downloadTiming = IngestStageTiming.start("download", "OpenList submission-call-to-completion-observation; not pure transfer", null);
        }
        try (var binding = IngestStageTiming.bind(job.timingContext);
             var timing = IngestStageTiming.start("download_submit", "OpenList", null)) {
            job.upstreamId = job.download.submit();
            if (job.upstreamId == null || job.upstreamId.isBlank()) {
                throw new OpenListClientException("上游任务 ID 缺失");
            }
            if (job.upstreamId.startsWith("pat:")) job.patAcceptedAt = System.nanoTime();
            timing.finish("ACCEPTED", "upstreamId=" + job.upstreamId + ";not actual transfer start");
            job.queueTiming.finish("ACCEPTED", "upstreamId=" + job.upstreamId + ";scheduler enqueue-to-upstream acceptance; task insertion event provides earlier boundary");
        } catch (RuntimeException exception) {
            hold(job, "提交结果未知，保留目录/hash 认领；禁止自动重发", exception);
            stopTrackingUnknownDownload(job);
            return;
        }
        checkpointSubmitted(job);
    }

    private void checkpointSubmitted(Job job) {
        job.submittedAttempts++;
        try {
            // Original callbacks may mutate counters or append logs; only explicit recovery operations may replay.
            if (job.submittedAttempts == 1) job.download.submitted(job.upstreamId);
            else job.download.recoverSubmittedCheckpoint(job.upstreamId);
        } catch (RuntimeException exception) {
            if (isTransientJdbcFailure(exception) && job.submittedAttempts < CHECKPOINT_ATTEMPTS) {
                log.warn("Accepted offline identity checkpoint unavailable; retrying checkpoint only attempt={}", job.submittedAttempts);
                scheduleCheckpoint(job, () -> checkpointSubmitted(job), job.submittedAttempts);
            } else {
                hold(job, "上游已受理但身份检查点未确认；保留目录/hash，禁止重发", exception);
                stopTrackingUnknownDownload(job);
            }
            return;
        }
        scheduleQuery(job);
    }

    private synchronized void stopTrackingUnknownDownload(Job job) {
        // Keep resource claims for unknown outcomes, but stop counting the download as active.
        if (job.downloadActive) {
            activeDownloads--;
            job.downloadActive = false;
        }
        drain();
    }

    private synchronized void scheduleCheckpoint(Job job, Runnable checkpoint, int attempt) {
        if (!closed) timer.schedule(() -> {
            if (!closed) submissions.execute(checkpoint);
        }, Math.max(10, job.interval.toMillis()) * attempt, TimeUnit.MILLISECONDS);
    }

    // 早期检查按回执后的绝对时点排程；检查点或前次查询耗时过长时跳过错过的时点，不补发。
    static long nextPatPollDelay(long elapsedNanos, long intervalNanos) {
        if (intervalNanos < TimeUnit.SECONDS.toNanos(10)) return intervalNanos;
        for (long offset : EARLY_POLL_OFFSETS) {
            if (elapsedNanos < offset) return offset - elapsedNanos;
        }
        return intervalNanos;
    }

    private synchronized void scheduleQuery(Job job) {
        if (!closed) {
            job.polling = true;
            long now = System.nanoTime();
            long delay = job.interval.toNanos();
            if (job.patAcceptedAt != null) delay = nextPatPollDelay(now - job.patAcceptedAt, delay);
            if (job.download instanceof DiscardableDownload)
                delay = Math.max(0, Math.min(delay, job.timeout.toNanos() - (now - job.startedAt)));
            timer.schedule(() -> dispatchQuery(job), delay, TimeUnit.NANOSECONDS);
        }
    }

    private synchronized void dispatchQuery(Job job) {
        if (!closed) queries.execute(() -> query(job));
    }

    void cancelDownload(String owner, String upstreamId, Runnable checkpoint) {
        Job job;
        synchronized (this) {
            job = claimed.stream().filter(candidate -> owner.equals(jobOwner(candidate))
                    && upstreamId.equals(candidate.upstreamId)).findFirst().orElseThrow(IllegalStateException::new);
        }
        if (!job.cancelling.compareAndSet(false, true)) throw new IllegalStateException();
        try {
            // 与本任务的轮询、超时取消和转整理互斥，不占用全局调度锁。
            synchronized (job) {
                if (closed || !job.polling || !job.downloadActive || job.cancelRequested || job.completion.isDone())
                    throw new IllegalStateException();
                if (!job.cancelAcknowledged) {
                    client.cancelActiveDownload(upstreamId);
                    job.cancelAcknowledged = true;
                }
                checkpoint.run();
                completeRestartClaim(owner, job.hash);
                job.downloadTiming.finish("CANCELLED", "用户取消离线下载");
                job.completion.cancel(false);
                release(job);
            }
        } finally {
            job.cancelling.set(false);
        }
    }

    private void query(Job job) {
        synchronized (job) {
            if (!job.cancelAcknowledged) pollDownload(job);
        }
    }

    private void pollDownload(Job job) {
        if (job.download instanceof DiscardableDownload && System.nanoTime() - job.startedAt >= job.timeout.toNanos()) {
            cancelTimedOut(job);
            return;
        }
        int attempt = ++job.pollCount;
        String poll = "第" + (attempt <= 10 ? "一二三四五六七八九十".substring(attempt - 1, attempt) : attempt) + "次查询 · ";
        OpenListOfflineTaskInfo snapshot;
        String offset = job.patAcceptedAt == null ? "" : ";pollStartAfterAckMs=" + elapsed(job.patAcceptedAt);
        try (var binding = IngestStageTiming.bind(job.timingContext);
             var timing = IngestStageTiming.start("download_poll", "OpenList", null)) {
            snapshot = job.download instanceof DiscardableDownload
                    ? client.offlineTaskInfo(job.upstreamId, Duration.ofNanos(Math.max(1,
                            Math.min(TimeUnit.SECONDS.toNanos(5), job.timeout.toNanos() - (System.nanoTime() - job.startedAt)))))
                    : client.offlineTaskInfo(job.upstreamId);
            if (!job.upstreamId.equals(snapshot.id())) throw new OpenListClientException("上游任务 ID 不匹配");
            timing.finish("OBSERVED", "upstreamId=" + job.upstreamId + ";state=" + snapshot.state()
                    + ";progress=" + snapshot.progress() + ";totalBytes=" + snapshot.totalBytes()
                    + ";pollIntervalMs=" + job.interval.toMillis() + offset + ";actual transition time UNKNOWN");
        } catch (RuntimeException exception) {
            recordPoll(job, poll + "未取得有效下载状态");
            if (System.nanoTime() - job.startedAt >= job.timeout.toNanos()) cancelTimedOut(job);
            else {
                log.warn("Offline query failed; retrying query only id={}", job.upstreamId);
                scheduleQuery(job);
            }
            return;
        }
        recordPoll(job, poll + (snapshot.progress() == null ? "下载进度未知" : "下载进度 " + snapshot.progress() + "%"));
        if (job.download instanceof DiscardableDownload && System.nanoTime() - job.startedAt >= job.timeout.toNanos()) {
            cancelTimedOut(job);
            return;
        }
        if (isMissingEpisode(job, snapshot)) {
            if (System.nanoTime() - job.startedAt < job.timeout.toNanos()) {
                scheduleQuery(job);
                return;
            }
            hold(job, "原下载记录缺失，保留认领等待复核", null);
            stopTrackingUnknownDownload(job);
            deferEpisode(job);
            return;
        }
        Integer state = snapshot.state();
        if (Integer.valueOf(2).equals(state) && Integer.valueOf(100).equals(snapshot.progress())) {
            job.downloadCompletedAt = System.nanoTime();
            job.downloadTiming.finish("COMPLETE_OBSERVED", "upstreamId=" + job.upstreamId
                    + ";state=2;actual transfer start/end UNKNOWN; derive observation bounds from download_poll");
            synchronized (this) {
                activeDownloads--;
                job.downloadActive = false;
                drain();
            }
            // Record observation time before queueing, even when another job holds the organization lane.
            recordPoll(job, "确认下载成功，等待整理，下载耗时 " + elapsed(job.startedAt) + " ms");
            organizations.execute(() -> organize(job));
            return;
        }
        // tache: 3=canceling, 4=canceled, 5/6/8/9 can still retry; only 7 is terminal failure.
        if (Integer.valueOf(4).equals(state) || Integer.valueOf(7).equals(state)) {
            fail(job, new OpenListClientException("OpenList 离线任务终止: state=" + state + ", " + snapshot.error()));
            release(job);
            return;
        }
        try {
            job.download.progress(snapshot);
        } catch (RuntimeException exception) {
            if (!isTransientJdbcFailure(exception)) {
                hold(job, "进度检查点异常，保留认领待核实", exception);
                stopTrackingUnknownDownload(job);
                return;
            }
            log.warn("Offline progress telemetry unavailable; continuing deadline and polling");
        }
        if (System.nanoTime() - job.startedAt >= job.timeout.toNanos()) cancelTimedOut(job);
        else scheduleQuery(job);
    }

    private void cancelTimedOut(Job job) {
        if (job.download instanceof DiscardableDownload discardable) {
            String result;
            try { result = discardable.discard(job.upstreamId); }
            catch (RuntimeException failure) { result = "cleanup=FAILED; " + failure.getMessage(); }
            fail(job, new OpenListClientException("[DOWNLOAD_TIMEOUT] 下载超时，已结束本次尝试；" + result));
            stopTrackingUnknownDownload(job);
            return;
        }
        job.cancelRequested = true;
        try {
            client.cancelOfflineTask(job.upstreamId);
        } catch (RuntimeException exception) {
            hold(job, "离线下载超时，取消请求结果未知；保留源文件、目录/hash 认领", exception);
            stopTrackingUnknownDownload(job);
            scheduleHeldRecheck(job);
            return;
        }
        try {
            OpenListOfflineTaskInfo snapshot = client.offlineTaskInfo(job.upstreamId);
            if (stoppedAfterCancellation(job, snapshot)) {
                hold(job, "离线下载超时，保留源文件及目录/hash 认领，等待结清", null);
                settleCancellation(job, snapshot);
                return;
            }
        } catch (RuntimeException exception) {
            hold(job, "离线下载超时，取消未确认；保留源文件、目录/hash 认领", exception);
            stopTrackingUnknownDownload(job);
            scheduleHeldRecheck(job);
            return;
        }
        hold(job, "离线下载超时，取消未确认；保留源文件、目录/hash 认领", null);
        stopTrackingUnknownDownload(job);
        scheduleHeldRecheck(job);
    }

    private boolean stoppedAfterCancellation(Job job, OpenListOfflineTaskInfo snapshot) {
        return job.cancelRequested && snapshot != null && job.upstreamId.equals(snapshot.id())
                && (Integer.valueOf(4).equals(snapshot.state()) || Integer.valueOf(7).equals(snapshot.state())
                || Integer.valueOf(2).equals(snapshot.state()) && snapshot.progress() != null && snapshot.progress() <= 100);
    }

    private synchronized void scheduleHeldRecheck(Job job) {
        if (closed || job.recheckScheduled || !job.unresolved) return;
        job.recheckScheduled = true;
        timer.schedule(() -> {
            synchronized (OfflineIngestScheduler.this) { job.recheckScheduled = false; }
            if (!closed) queries.execute(() -> recheckHeld(job));
        }, Math.max(10, job.interval.toMillis()), TimeUnit.MILLISECONDS);
    }

    private void recheckHeld(Job job) {
        if (!job.unresolved || job.upstreamId == null) return;
        try {
            OpenListOfflineTaskInfo snapshot = client.offlineTaskInfo(job.upstreamId);
            if (stoppedAfterCancellation(job, snapshot)) {
                settleCancellation(job, snapshot);
                return;
            }
        } catch (RuntimeException exception) {
            log.warn("Held offline task recheck failed; retaining claims id={}", job.upstreamId);
        }
        scheduleHeldRecheck(job);
    }

    private boolean isMissingEpisode(Job job, OpenListOfflineTaskInfo snapshot) {
        return "missing".equals(snapshot.status()) && job.upstreamId.startsWith("pat:")
                && job.timingContext != null && "anime".equals(job.timingContext.taskType())
                && job.path.endsWith("/autobangumi-" + job.timingContext.taskId());
    }

    /** 将未决单集移交给同一任务的持久化复核，始终保持目录及 hash 的排他认领。 */
    private synchronized void deferEpisode(Job job) {
        if (job.failureCheckpointPending || !job.unresolved) return;
        retainRestartClaim(jobOwner(job), job.path, job.hash, job.directory);
        job.unresolved = false;
        release(job);
    }

    private void settleCancellation(Job job, OpenListOfflineTaskInfo snapshot) {
        if (job.failureCheckpointPending) {
            scheduleHeldRecheck(job);
            return;
        }
        if (isMissingEpisode(job, snapshot)) {
            deferEpisode(job);
            return;
        }
        if (Integer.valueOf(2).equals(snapshot.state()) && Integer.valueOf(100).equals(snapshot.progress())) {
            synchronized (this) {
                // Reuse the resolved directory; no upstream calls while holding scheduler capacity locks.
                var claim = new RecoveryClaim(jobOwner(job), job.hash, job.directory);
                if (!organizationRecoveryClaims.contains(claim)) organizationRecoveryClaims.add(claim);
            }
        }
        job.download.cancellationSettled(snapshot);
        synchronized (this) { job.unresolved = false; }
        release(job);
    }

    private String jobOwner(Job job) {
        return job.timingContext == null ? "" : job.timingContext.taskType().toLowerCase(Locale.ROOT) + ":" + job.timingContext.taskId();
    }

    private void organize(Job job) {
        long organizationStarted = System.nanoTime();
        try (var binding = IngestStageTiming.bind(job.timingContext)) {
            recordStage(job, "开始单路整理；下载完成后等待 ms=" + elapsed(job.downloadCompletedAt));
            job.organizationStarted = true;
            job.download.organize(job.upstreamId);
            job.completion.complete(null);
        } catch (RuntimeException exception) {
            if (isTransientJdbcFailure(exception)) holdOrganization(job, exception);
            else fail(job, exception);
        } finally {
            log.info("Offline organization/refresh settled id={} organizationMs={} lifecycleMs={}",
                    job.upstreamId, elapsed(organizationStarted), elapsed(job.enqueuedAt));
            release(job);
        }
    }

    private void holdOrganization(Job job, RuntimeException cause) {
        synchronized (this) {
            job.unresolved = true;
            retainOrganizationRecovery(jobOwner(job), jobDirectories(job), job.hash);
        }
        fail(job, new OpenListClientException("[ORGANIZATION_UNRESOLVED] 整理结果未结清；保留目录/hash，禁止自动重放整理或下载", cause));
    }

    private void recordPoll(Job job, String message) {
        try { recordStage(job, message); }
        catch (RuntimeException unavailable) {
            log.warn("下载查询日志未写入，继续按上游真实状态处理");
        }
    }

    private void recordStage(Job job, String message) {
        if (job.download == null || job.finishedOrganization != null) return;
        try {
            job.download.stage(message);
        } catch (RuntimeException exception) {
            if (!isTransientJdbcFailure(exception)) throw exception;
            log.warn("Offline scheduling telemetry unavailable; log insert not replayed");
        }
    }

    /** Connection failures may be wrapped by MyBatis; syntax, constraints and generic runtime errors are not retryable. */
    static boolean isTransientJdbcFailure(Throwable failure) {
        for (int depth = 0; failure != null && depth < 16; depth++, failure = failure.getCause()) {
            if (failure instanceof org.springframework.jdbc.CannotGetJdbcConnectionException
                    || failure instanceof org.springframework.dao.RecoverableDataAccessException
                    || failure instanceof org.springframework.dao.TransientDataAccessResourceException
                    || failure instanceof java.sql.SQLTransientConnectionException
                    || failure instanceof java.sql.SQLRecoverableException) return true;
        }
        return false;
    }

    private void hold(Job job, String message, RuntimeException cause) {
        job.unresolved = true;
        fail(job, new OpenListClientException("[OFFLINE_UNRESOLVED] " + message, cause));
    }

    private void fail(Job job, RuntimeException exception) {
        job.queueTiming.finish(job.unresolved ? "UNKNOWN" : "FAILED", exception.getClass().getSimpleName());
        if (job.downloadTiming != null) job.downloadTiming.finish(job.unresolved ? "UNKNOWN" : "FAILED", exception.getClass().getSimpleName());
        synchronized (this) {
            job.failureCheckpointPending = true;
            if (!claimed.contains(job)) claimed.add(job);
        }
        checkpointFailure(job, exception);
    }

    private void checkpointFailure(Job job, RuntimeException failure) {
        job.failedAttempts++;
        try {
            if (job.failedAttempts == 1) job.download.failed(failure);
            else job.download.recoverFailureCheckpoint(failure);
        } catch (RuntimeException persistenceFailure) {
            if (job.organizationStarted && !job.unresolved) {
                synchronized (this) {
                    job.unresolved = true;
                    retainOrganizationRecovery(jobOwner(job), jobDirectories(job), job.hash);
                }
                failure = new OpenListClientException("[ORGANIZATION_UNRESOLVED] 整理失败且结清未持久化；保留目录/hash，禁止重放", failure);
            }
            log.warn("Offline failure checkpoint unavailable; retaining lifecycle claims attempt={}", job.failedAttempts);
            if (isTransientJdbcFailure(persistenceFailure) && job.failedAttempts < CHECKPOINT_ATTEMPTS) {
                RuntimeException capturedFailure = failure;
                scheduleCheckpoint(job, () -> checkpointFailure(job, capturedFailure), job.failedAttempts);
            } else {
                job.completion.completeExceptionally(failure);
            }
            return;
        }
        synchronized (this) {
            job.failureCheckpointPending = false;
            if (!job.unresolved && !job.organizationStarted && job.upstreamId != null && !jobOwner(job).isBlank()) {
                completeRestartClaim(jobOwner(job), job.hash);
            }
        }
        job.completion.completeExceptionally(failure);
        release(job);
    }

    private synchronized void release(Job job) {
        if (job.failureCheckpointPending || job.unresolved) return;
        if (job.downloadActive) {
            activeDownloads--;
            job.downloadActive = false;
        }
        boolean batchWaiting = waiting.stream().anyMatch(other -> other.directoryOwner == job.directoryOwner);
        boolean batchUnfinished = claimed.stream().anyMatch(other -> other.directoryOwner == job.directoryOwner
                && (!other.completion.isDone() || other.unresolved || other.failureCheckpointPending));
        if (!batchWaiting && !batchUnfinished) claimed.removeIf(other -> other.directoryOwner == job.directoryOwner);
        drain();
    }

    private static long elapsed(long since) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - since);
    }

    private static String normalizePath(String path) {
        if (path == null || !path.startsWith("/") || path.contains("/../") || path.endsWith("/..")) {
            throw new IllegalArgumentException("调度目录必须是绝对且不含上级跳转的路径");
        }
        String normalized = path.replaceAll("/+", "/");
        return normalized.length() > 1 && normalized.endsWith("/")
                ? normalized.substring(0, normalized.length() - 1) : normalized;
    }

    private static ThreadFactory threads(String name) {
        return runnable -> {
            Thread thread = new Thread(runnable, name);
            thread.setDaemon(true);
            return thread;
        };
    }

    /** Stops admission permanently; remote calls are never interrupted to manufacture retirement proof. */
    public boolean quiesceOrganizationRecovery() {
        synchronized (this) {
            closed = true;
            timer.shutdown();
            submissions.shutdown();
            queries.shutdown();
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        try {
            boolean producersSettled = awaitShutdown(timer, deadline) && awaitShutdown(submissions, deadline)
                    && awaitShutdown(queries, deadline);
            // Producers cannot enqueue another organization after their executors have terminated.
            organizations.shutdown();
            boolean writersSettled = awaitShutdown(organizations, deadline);
            synchronized (this) {
                return producersSettled && writersSettled && activeDownloads == 0 && waiting.isEmpty()
                        && recoveryWorkers.isEmpty() && claimed.stream().allMatch(job -> job.organizationStarted
                        && job.completion.isDone() && !job.failureCheckpointPending);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            organizations.shutdown();
            return false;
        }
    }

    private boolean awaitShutdown(ExecutorService executor, long deadline) throws InterruptedException {
        return executor.isTerminated() || executor.awaitTermination(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
    }

    @Override
    @PreDestroy
    public void close() {
        // A failed graceful drain is not permission to interrupt an accepted cloud write.
        quiesceOrganizationRecovery();
    }

    private static final class Job {
        final Object directoryOwner;
        final String path;
        final String hash;
        final Duration timeout;
        final Duration interval;
        final Download download;
        final Runnable finishedOrganization;
        final IngestStageTiming.Context timingContext = IngestStageTiming.context();
        final IngestStageTiming.Span queueTiming = IngestStageTiming.start("download_queue", "shared offline scheduler", null);
        IngestStageTiming.Span downloadTiming;
        final CompletableFuture<Void> completion = new CompletableFuture<>();
        final long enqueuedAt = System.nanoTime();
        long startedAt;
        Long patAcceptedAt;
        long downloadCompletedAt;
        volatile String upstreamId;
        boolean downloadActive;
        boolean unresolved;
        boolean cancelRequested;
        volatile boolean polling;
        final java.util.concurrent.atomic.AtomicBoolean cancelling = new java.util.concurrent.atomic.AtomicBoolean();
        boolean cancelAcknowledged;
        boolean recheckScheduled;
        volatile boolean failureCheckpointPending;
        boolean organizationStarted;
        int pollCount;
        int submittedAttempts;
        int failedAttempts;
        boolean directoryResolved;
        OpenListClient.OfflineDirectory directory;
        List<OpenListClient.OfflineDirectory> organizationDirectories;
        Job(String path, String hash, Duration timeout, Duration interval, Download download, Object directoryOwner,
                String acceptedUpstreamId, Runnable finishedOrganization) {
            this.directoryOwner = directoryOwner;
            this.finishedOrganization = finishedOrganization;
            this.upstreamId = acceptedUpstreamId;
            this.path = path;
            this.hash = hash;
            this.timeout = timeout;
            this.interval = interval;
            this.download = download;
        }
    }
}
