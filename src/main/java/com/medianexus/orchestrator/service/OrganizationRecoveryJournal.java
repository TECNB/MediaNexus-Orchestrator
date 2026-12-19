package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.integration.clouddrive.CloudDrive2LibraryOrganizer;
import com.medianexus.orchestrator.integration.openlist.OpenListClient;
import static com.medianexus.orchestrator.integration.clouddrive.CloudDrive2LibraryOrganizer.AUTOMATIC_PROVIDER;
import com.medianexus.orchestrator.mapper.OrganizationJournalMapper;
import com.medianexus.orchestrator.mapper.OrganizationJournalMapper.Row;
import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer;
import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.*;
import com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan;
import jakarta.annotation.PostConstruct;
import java.util.*;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/** Persistent write authority has no expiring lease. Only an explicitly rechecked, parked pre-write inspection may change owner without retirement. */
@Service
public class OrganizationRecoveryJournal {
    static final long EMBY_IDENTITY_WAIT_MILLIS = 5 * 60_000L;
    private final OrganizationJournalMapper mapper;
    private final ObjectMapper json;
    private final OfflineIngestScheduler scheduler;
    private final OpenListClient openList;
    private final OrganizationRecoveryAcceptance acceptance;
    private final String process = processIdentity();
    private final Set<String> active = new HashSet<>();
    private volatile boolean ready;
    private volatile boolean stopping;
    private final CloudDrive2LibraryOrganizer organizer;
    private String afterType = "";
    private String afterId = "";

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.medianexus.orchestrator.integration.pikpak.PikPakLibraryOrganizer patOrganizer;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private IngestTaskEvents events;

    @org.springframework.beans.factory.annotation.Autowired
    private ManualOrganization manual;

    public record ManualStatus(ManualIngestPlanner.Decision decision, String phase, String message,
                               List<String> actions, long revision, List<Integer> missingEpisodes,
                               Map<String, Long> milestones, Integer previousVideoCount,
                               List<PublicationBatch> batches, CloudDrive2LibraryOrganizer.Verification verification) {
        public ManualStatus(ManualIngestPlanner.Decision decision, String phase, String message,
                List<String> actions, long revision, List<Integer> missingEpisodes,
                Map<String, Long> milestones, Integer previousVideoCount) {
            this(decision, phase, message, actions, revision, missingEpisodes, milestones, previousVideoCount, List.of(), null);
        }
    }

    public record PublicationBatch(String key, String operation, List<String> sources, List<String> targets,
                                   long registered, Long returned, Long confirmed, boolean blocked) {
        PublicationBatch observed(Long receipt, Long done, boolean stopped) {
            return new PublicationBatch(key, operation, sources, targets, registered, receipt, done, stopped);
        }
    }

    public String inspectPublication(String type, String id) {
        Row row = mapper.get(type, id);
        if (row == null || !"MANUAL".equals(row.phase())) return "没有手动发布记录";
        return OpenListIngestExecution.safe(manual.inspectPublication(row));
    }

    public ManualStatus manualStatus(String type, String id) {
        Row row = mapper.get(type, id);
        if (row == null || !"MANUAL".equals(row.phase())) return null;
        var result = manual.status(row);
        if (process.equals(row.ownerToken()) || priorProcessGone(row.ownerToken()) || result.actions().isEmpty()
                || parkedInspection(row) || manual.read(row).stoppedReceipt(row)) return result;
        return new ManualStatus(result.decision(), "REVIEW", "原执行进程尚未确认退出", List.of(),
                result.revision(), result.missingEpisodes(), result.milestones(), result.previousVideoCount(), result.batches(), null);
    }

    public void prepareManual(String type, String id, String temp, String target, String category) {
        manual.prepare(type, id, temp, target, category);
    }

    public void startManual(String type, String id, String hash, Long user, String temp, String target,
                            ManualIngestPlanner.Input input) {
        String owner = type + ":" + id;
        synchronized (active) {
            if (stopping || !active.add(owner)) throw new IllegalStateException("已有整理执行者或调度已停止");
        }
        try { manual.start(type, id, hash, user, temp, target, input, process); }
        finally { synchronized (active) { active.remove(owner); } }
    }

    // A committed INSPECT wait has no mutation intent. Both the old and the new process must win
    // the same version/owner CAS before leaving this wait. Never transfer a running or published plan.
    private boolean parkedInspection(Row row) {
        if (!"MANUAL".equals(row.phase()) || !"WAITING".equals(row.status()) || row.nextCheck() != Long.MAX_VALUE)
            return false;
        var state = manual.read(row);
        return state.step == ManualOrganization.Step.INSPECT && "REVIEW".equals(state.phase)
                && state.decision != null && "PASS".equals(state.decision.verdict())
                && state.snapshot == null && state.actions.isEmpty() && state.predecessor == null
                && state.existing == null && state.supplement == null && !state.milestones.containsKey("T4");
    }

    public void decide(String type, String id, String action, long revision) {
        Row row = mapper.get(type, id);
        if (stopping || row == null || !"MANUAL".equals(row.phase()) || row.version() != revision)
            throw new IllegalStateException("任务状态已变化，请刷新后重试");
        boolean receipt = "COMPLETE".equals(row.status()) && "RECHECK".equals(action)
                && manual.read(row).stoppedReceipt(row);
        if (!process.equals(row.ownerToken()) && (receipt || !priorProcessGone(row.ownerToken()))) {
            if (!receipt && (!"RECHECK".equals(action) || !parkedInspection(row)))
                throw new IllegalStateException("原执行进程尚未确认退出");
            if (mapper.claim(row, process) != 1) throw new IllegalStateException("核查已由其他执行者受理");
            row = mapper.get(type, id);
            if (row == null || !process.equals(row.ownerToken()) || row.version() != revision + 1 || stopping)
                throw new IllegalStateException("核查记录已变化");
        }
        manual.decide(row, action, row.version());
    }

    private DurableLibraryOrganizer filesFor(Snapshot snapshot) {
        if ("PIKPAK_PAT".equals(snapshot.provider())) {
            throw new IllegalStateException("历史 PAT 整理任务保留现场，请人工核查");
        }
        if (CloudDrive2LibraryOrganizer.isAutomaticProvider(snapshot.provider())) return organizer;
        if (!"CD2".equals(snapshot.provider())) throw new IllegalStateException("未知 journal provider，禁止写入");
        if (patOrganizer != null && patOrganizer.matches(snapshot.plan().targetDirectory()))
            throw new IllegalStateException("旧 CD2 journal 与 PAT 路由重叠；保留原提供方并暂停写入");
        return organizer;
    }
    private void requireOriginalProvider(Snapshot snapshot) {
        if ("CD2".equals(snapshot.provider())) openList.requireOrganizationQueuesQuiet();
        filesFor(snapshot); // 保留历史记录的提供方与路径归属校验。
    }
    private void milestone(Row row, String stage, String message, String detail) {
        if (events != null) events.milestone(row.taskType(), row.taskId(), stage, message, detail);
    }

    public OrganizationRecoveryJournal(OrganizationJournalMapper mapper, ObjectMapper json,
            OfflineIngestScheduler scheduler, OpenListClient openList,
            @org.springframework.beans.factory.annotation.Qualifier("cloudDrive2LibraryOrganizer")
            CloudDrive2LibraryOrganizer organizer,
            OrganizationRecoveryAcceptance acceptance) {
        this.mapper = mapper; this.json = json; this.scheduler = scheduler;
        this.openList = openList; this.organizer = organizer; this.acceptance = acceptance;
    }

    @PostConstruct void initialize() { mapper.createTable(); }

    public record IdentityRepair(com.medianexus.orchestrator.integration.emby.EmbyMovieIdentitySnapshot previous,
                                 Set<String> paths, int expectedTmdbId, String candidateId, String sentAt) {}

    public record Payload(Snapshot snapshot, Map<String, ActionState> actions, String hash,
                          OpenListClient.OfflineDirectory directory, int organized, int skipped, int videos,
                          int tmdbId, Integer season, boolean refreshSent, FrozenTaskEvidence taskEvidence,
                          IdentityRepair identityRepair, long observationStartedAt, boolean animeLibraryDiscoverySent,
                          boolean animePhysicalDiscoverySent) {
        public Payload(Snapshot snapshot, Map<String, ActionState> actions, String hash, OpenListClient.OfflineDirectory directory,
                       int organized, int skipped, int videos, int tmdbId, Integer season, boolean refreshSent,
                       FrozenTaskEvidence evidence, IdentityRepair repair, long observationStartedAt, boolean animeLibraryDiscoverySent) {
            this(snapshot, actions, hash, directory, organized, skipped, videos, tmdbId, season, refreshSent,
                    evidence, repair, observationStartedAt, animeLibraryDiscoverySent, false);
        }
        public Payload(Snapshot snapshot, Map<String, ActionState> actions, String hash, OpenListClient.OfflineDirectory directory,
                       int organized, int skipped, int videos, int tmdbId, Integer season, boolean refreshSent,
                       FrozenTaskEvidence evidence, IdentityRepair repair, long observationStartedAt) {
            this(snapshot, actions, hash, directory, organized, skipped, videos, tmdbId, season, refreshSent,
                    evidence, repair, observationStartedAt, false);
        }
        public Payload(Snapshot snapshot, Map<String, ActionState> actions, String hash, OpenListClient.OfflineDirectory directory,
                       int organized, int skipped, int videos, int tmdbId, Integer season, boolean refreshSent,
                       FrozenTaskEvidence evidence, IdentityRepair repair) {
            this(snapshot, actions, hash, directory, organized, skipped, videos, tmdbId, season, refreshSent, evidence, repair, 0);
        }
        public Payload(Snapshot snapshot, Map<String, ActionState> actions, String hash, OpenListClient.OfflineDirectory directory,
                       int organized, int skipped, int videos, int tmdbId, Integer season, boolean refreshSent, FrozenTaskEvidence evidence) {
            this(snapshot, actions, hash, directory, organized, skipped, videos, tmdbId, season, refreshSent, evidence, null);
        }
        Payload withRefreshSent(boolean sent) {
            return new Payload(snapshot, actions, hash, directory, organized, skipped, videos, tmdbId, season, sent,
                    taskEvidence, identityRepair, observationStartedAt, animeLibraryDiscoverySent, animePhysicalDiscoverySent);
        }
        Payload withIdentityRepair(IdentityRepair repair) {
            return new Payload(snapshot, actions, hash, directory, organized, skipped, videos, tmdbId, season, refreshSent,
                    taskEvidence, repair, observationStartedAt, animeLibraryDiscoverySent, animePhysicalDiscoverySent);
        }
        Payload observing() {
            return observationStartedAt != 0 ? this : new Payload(snapshot, actions, hash, directory, organized, skipped, videos,
                    tmdbId, season, refreshSent, taskEvidence, identityRepair, System.currentTimeMillis(), animeLibraryDiscoverySent, animePhysicalDiscoverySent);
        }
        Payload withAnimeLibraryDiscoverySent() {
            return new Payload(snapshot, actions, hash, directory, organized, skipped, videos, tmdbId, season, refreshSent,
                    taskEvidence, identityRepair, observationStartedAt, true, animePhysicalDiscoverySent);
        }
        Payload withAnimePhysicalDiscoverySent() {
            return new Payload(snapshot, actions, hash, directory, organized, skipped, videos, tmdbId, season, refreshSent,
                    taskEvidence, identityRepair, observationStartedAt, animeLibraryDiscoverySent, true);
        }
    }
    public record RecoveryStatus(String taskType, String taskId, String phase, String status,
                                 int attempt, long nextCheck, String lastError, int organized, int skipped, int videos) {
        public RecoveryStatus(String type, String id, String phase, String status, int attempt, long next, String error) {
            this(type, id, phase, status, attempt, next, error, 0, 0, 0);
        }
    }

    public record FrozenTaskEvidence(String title, String originalTitle, Integer year, int tmdbId, Integer season,
                                     String releaseTitle, String releaseFileEvidence, String originalStatus) {
        public FrozenTaskEvidence(String title, String originalTitle, Integer year, int tmdbId, Integer season,
                                  String releaseTitle, String releaseFileEvidence) {
            this(title, originalTitle, year, tmdbId, season, releaseTitle, releaseFileEvidence, null);
        }
    }

    public RecoveryStatus status(String type, String id) {
        Row row = mapper.get(type.toLowerCase(Locale.ROOT), id);
        if (row == null) return null;
        if ("MANUAL".equals(row.phase())) {
            var state = this.manual.read(row);
            return new RecoveryStatus(row.taskType(), id, state.phase, row.status(), row.attempt(), row.nextCheck(), row.lastError());
        }
        Payload payload = decode(row.payload());
        boolean manual = !process.equals(row.ownerToken()) && !priorProcessGone(row.ownerToken()) && !row.status().equals("COMPLETE");
        return new RecoveryStatus(row.taskType(), id, row.phase(), manual ? "MANUAL_CHECK" : row.status(), row.attempt(), row.nextCheck(),
                manual ? "OWNER_NOT_RETIRED" : row.lastError(),
                payload.organized(), payload.skipped(), payload.videos());
    }

    /** Only confirm planned writes, never adopt a coincidental same-size destination. */
    public RecoveryStatus confirmEpisodeFiles(String id) {
        Row row=mapper.get("anime",id);
        if(row==null || "MANUAL".equals(row.phase())) throw new IllegalStateException("单集恢复记录不存在");
        Payload payload=decode(row.payload());
        if(!supportsFileClaims(payload.snapshot())
                || !Set.of("FILES","REFRESH","VERIFY").contains(row.phase())
                || Set.of("COMPLETE","ISOLATED").contains(row.status())) return status("anime",id);
        if (AUTOMATIC_PROVIDER.equals(payload.snapshot().provider())) {
            for (var file : payload.snapshot().files()) {
                if (!file.originalPath().equals(file.renamedPath())
                        && !payload.actions().containsKey(file.originalPath() + " -> " + file.renamedPath())
                        || !file.renamedPath().equals(file.finalPath())
                        && !payload.actions().containsKey(file.renamedPath() + " -> " + file.finalPath()))
                    throw new IllegalStateException("原单集缺少写入登记，禁止认领目标文件");
            }
        }
        filesFor(payload.snapshot()).verifyFiles(payload.snapshot());
        if(!payload.directory().equals(openList.offlineDirectoryForPath(payload.snapshot().plan().targetDirectory())))
            throw new IllegalStateException("原单集目标映射已变化");
        if(mapper.confirmObservedFiles(row,process)!=1) throw new IllegalStateException("原单集恢复记录已变化，请重新核实");
        narrowRecovery(mapper.get("anime",id),payload);
        refreshAfterOrganization("anime",id);
        return status("anime",id);
    }

    public void refreshAfterOrganization(String type, String id) {
        String owner = type + ":" + id;
        synchronized (active) {
            if (stopping || !active.add(owner)) return;
        }
        try (var context = IngestStageTiming.task(type, id)) {
            try {
                Row row = mapper.get(type, id);
                if (row == null) throw new IllegalStateException("整理日志不存在");
                Session session = new Session(row, decode(row.payload()));
                try { session.accept(); }
                catch (RuntimeException pending) { session.waiting(pending); }
            } catch (RuntimeException unavailable) {
                // FILES is already committed. DB/acceptance failure is journal-owned, never a failed download callback.
                org.slf4j.LoggerFactory.getLogger(getClass()).warn("整理验收检查点待恢复；未报告原任务成功");
            }
        } finally { synchronized (active) { active.remove(owner); } }
    }

    /** Called inside the existing organization lane, before the first rename or move. */
    @org.springframework.transaction.annotation.Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    public void organize(String type, String id, LibraryOrganizationPlan plan, int organized, int skipped,
                         int videos, int tmdbId, Integer season, String hash, FrozenTaskEvidence taskEvidence) {
        String owner = type + ":" + id;
        synchronized (active) {
            if (stopping) throw new IllegalStateException("整理执行者已停止接收写入");
            if (!active.add(owner)) throw new IllegalStateException("整理日志已有活动执行者");
        }
        try (var context = IngestStageTiming.task(type, id)) {
            acceptance.validateAdoptionTarget(type, plan.targetDirectory(), tmdbId, season);
            Snapshot snapshot = organizer.captureAutomatic(plan);
            if (!AUTOMATIC_PROVIDER.equals(snapshot.provider()))
                throw new IllegalStateException("自动整理必须使用 CD2 快照");
            var directory = openList.offlineDirectoryForPath(plan.targetDirectory());
            if (directory.account().equals("unknown") || directory.rootId().isBlank())
                throw new IllegalStateException("持久整理需要已核实账号和根目录身份");
            Payload payload = new Payload(snapshot, new LinkedHashMap<>(), hash, directory,
                    organized, skipped, videos, tmdbId, season, false, taskEvidence);
            if (taskEvidence != null && "SUCCEEDED".equals(taskEvidence.originalStatus())
                    && (!type.equals("movie") || !plan.renames().isEmpty() || !plan.moves().isEmpty() || !plan.deletions().isEmpty()))
                throw new IllegalStateException("历史成功任务仅允许零文件变更的身份验收");
            acceptance.validateCapturedTarget(type, payload);
            if (useFileClaims(type, payload))
                scheduler.requireOrganizationFilesAvailable(owner, recoveryFiles(payload), hash);
            if (mapper.insert(type, id, encode(payload), process) != 1) throw new IllegalStateException("整理计划未持久化");
            // Retain before mutation, including when a later error checkpoint cannot reach the database.
            scheduler.retainOrganizationRecovery(owner, directory, hash);
            Session session = new Session(mapper.get(type, id), payload);
            try { session.files(); }
            catch (RuntimeException failure) { session.waiting(failure); }
        } finally { synchronized (active) { active.remove(owner); } }
    }

    @EventListener(ApplicationReadyEvent.class)
    @org.springframework.core.annotation.Order(org.springframework.core.Ordered.HIGHEST_PRECEDENCE)
    public void startupGuardInstalled() {
        // Install every exclusion, including permanently isolated rows, before enabling the dispatcher.
        for (Row row : mapper.unfinished()) {
            if ("SUPERSEDED".equals(row.phase())) continue;
            if ("MANUAL".equals(row.phase())) {
                var state = manual.read(row);
                scheduler.retainOrganizationRecovery(row.taskType() + ":" + row.taskId(), state.directory, state.hash);
                if ("RUNNING".equals(row.status()) && priorProcessGone(row.ownerToken()))
                    manual.resumeFinalCheck(row, state);
                if ("WAITING".equals(row.status()) && state.pausedAfterPublication()
                        && (process.equals(row.ownerToken()) || priorProcessGone(row.ownerToken())))
                    scheduler.markRecoveryIsolated(row.taskType() + ":" + row.taskId(), state.replacementTarget());
                continue;
            }
            Payload payload = decode(row.payload());
            if ("ISOLATED".equals(row.status())) isolate(row, payload);
            if (finalFileRecovery(row, payload)) narrowRecovery(row, payload);
            else scheduler.retainOrganizationRecovery(row.taskType() + ":" + row.taskId(), payload.directory(), payload.hash());
        }
        ready = true;
    }

    private void isolate(Row row, Payload payload) {
        boolean published = "VERIFY".equals(row.phase()) && payload.refreshSent()
                && !payload.actions().containsValue(ActionState.SENT) && payload.identityRepair() == null;
        scheduler.markRecoveryIsolated(row.taskType() + ":" + row.taskId(), published
                ? new OfflineIngestScheduler.ReplacementTarget(payload.tmdbId(), payload.season(),
                        payload.snapshot().plan().targetDirectory(), payload.directory()) : null);
    }

    private final java.util.concurrent.atomic.AtomicBoolean cleaning = new java.util.concurrent.atomic.AtomicBoolean();

    @Scheduled(fixedDelay = 15000, initialDelay = 15000)
    public void cleanup() {
        if (!ready || stopping || !cleaning.compareAndSet(false, true)) return;
        try {
            scheduler.enqueueStageCleanup(() -> {
                try {
                    Row row = mapper.dueCleanup(System.currentTimeMillis());
                    if (row != null) manual.cleanup(row);
                } finally { cleaning.set(false); }
            });
        } catch (RuntimeException rejected) {
            cleaning.set(false);
            throw rejected;
        }
    }

    @Scheduled(fixedDelay = 200, initialDelay = 2000)
    public void wakeActiveChecks() {
        if (ready && !stopping && manual.activeCheckDue(System.currentTimeMillis())) dispatch();
    }

    @Scheduled(fixedDelay = 2000, initialDelay = 2000)
    public synchronized void dispatch() {
        if (stopping || !ready) return;
        try {
            List<Row> page = mapper.due(System.currentTimeMillis(), afterType, afterId);
            if (page.isEmpty()) {
                afterType = ""; afterId = "";
                page = mapper.due(System.currentTimeMillis(), afterType, afterId);
                if (page.isEmpty()) return;
            }
            for (Row row : page) {
                // Advance even for foreign/blocked owners without modifying their journal checkpoints.
                afterType = row.taskType(); afterId = row.taskId();
                String owner = row.taskType() + ":" + row.taskId();
                synchronized (active) { if (active.contains(owner)) continue; }
                // Unknown owners need explicit file confirmation; repeated observations cannot fence their writes.
                if (!process.equals(row.ownerToken()) && !priorProcessGone(row.ownerToken())) continue;
                try {
                    if ("MANUAL".equals(row.phase())) {
                        var state = manual.read(row);
                        scheduler.enqueueManualRecovery(owner, state,
                                () -> recover(row.taskType(), row.taskId()));
                        continue;
                    }
                    Payload payload = decode(row.payload());
                    if (finalFileRecovery(row, payload)) {
                        narrowRecovery(row, payload);
                        scheduler.enqueueOrganizationVerification(owner, row.taskId(), recoveryFiles(payload),
                                payload.hash(), () -> recover(row.taskType(), row.taskId()));
                    } else if (useFileClaims(row.taskType(), payload)) {
                        scheduler.enqueueOrganizationReconciliation(owner, row.taskId(), payload.directory(),
                                recoveryActionFiles(payload), payload.hash(), () -> recover(row.taskType(), row.taskId()));
                    } else scheduler.enqueueOrganizationRecovery(owner, row.taskId(), payload.snapshot().plan().targetDirectory(),
                            payload.hash(), () -> recover(row.taskType(), row.taskId()));
                } catch (java.util.concurrent.RejectedExecutionException excluded) {
                    // Claims remain; a conflict never creates original-task success or consumes a download slot.
                }
            }
        } catch (RuntimeException unavailable) {
            org.slf4j.LoggerFactory.getLogger(getClass()).warn("整理恢复日志暂不可读；本轮未授权写入");
        }
    }

    // Legacy CD2 rows own the whole directory. New CD2 and frozen PAT rows retain exact episode paths.
    private static boolean supportsFileClaims(Snapshot snapshot) {
        return CloudDrive2LibraryOrganizer.isAutomaticProvider(snapshot.provider()) || "PIKPAK_PAT".equals(snapshot.provider());
    }

    private boolean useFileClaims(String type, Payload payload) {
        return supportsFileClaims(payload.snapshot()) && ("anime".equals(type) || acceptance.isAnimeTarget(payload));
    }

    private boolean finalFileRecovery(Row row, Payload payload) {
        return Set.of("REFRESH", "VERIFY").contains(row.phase()) && useFileClaims(row.taskType(), payload);
    }


    /** Translate captured final paths using the captured target mapping, never a live/guessed mount prefix. */
    private List<OpenListClient.OfflineDirectory> recoveryFiles(Payload payload) {
        return mapRecoveryPaths(payload,payload.snapshot().files().stream().map(FileEvidence::finalPath).toList());
    }

    private List<OpenListClient.OfflineDirectory> recoveryActionFiles(Payload payload) {
        return mapRecoveryPaths(payload,payload.snapshot().files().stream()
                .flatMap(file->java.util.stream.Stream.of(file.originalPath(),file.renamedPath(),file.finalPath())).toList());
    }

    private List<OpenListClient.OfflineDirectory> mapRecoveryPaths(Payload payload,List<String> paths) {
        String target = LibraryOrganizationPlan.normalizePath(payload.snapshot().plan().targetDirectory());
        String relative = LibraryOrganizationPlan.normalizePath(payload.directory().relativePath());
        List<OpenListClient.OfflineDirectory> files = paths.stream().map(value -> {
            String path = LibraryOrganizationPlan.normalizePath(value);
            if (!path.startsWith(target.equals("/") ? "/" : target + "/") || path.equals(target))
                throw new IllegalStateException("最终文件不在已捕获目标目录内");
            String suffix = path.substring(target.equals("/") ? 0 : target.length());
            String mapped = LibraryOrganizationPlan.normalizePath((relative.equals("/") ? "" : relative) + suffix);
            return new OpenListClient.OfflineDirectory(payload.directory().account(), payload.directory().rootId(), mapped, path);
        }).distinct().toList();
        if (files.isEmpty()) throw new IllegalStateException("最终文件证据为空，不能缩小目录认领");
        return files;
    }

    private void narrowRecovery(Row row, Payload payload) {
        scheduler.narrowOrganizationRecovery(row.taskType() + ":" + row.taskId(), payload.directory(), payload.hash(), recoveryFiles(payload));
    }

    /** Spring destroys this dependent before scheduler/CD2 clients. No shutdown lease or cloud write is involved. */
    @jakarta.annotation.PreDestroy
    public void retireAfterQuiescence() {
        synchronized (active) { stopping = true; ready = false; }
        if (!scheduler.quiesceOrganizationRecovery()) return;
        synchronized (active) { if (!active.isEmpty()) return; }
        try {
            List<Row> owned = mapper.unfinished().stream().filter(row -> process.equals(row.ownerToken())).toList();
            if (owned.isEmpty()) return;
            for (Row row : owned) {
                if (!"MANUAL".equals(row.phase())) requireOriginalProvider(decode(row.payload()).snapshot());
            }
            mapper.retireOwner(process);
        } catch (RuntimeException uncertain) {
            org.slf4j.LoggerFactory.getLogger(getClass()).warn("整理执行者未取得安全退役证明；下次启动仅允许只读核对");
        }
    }

    private static String processIdentity() {
        String locked = OrganizationOwnerLock.current();
        if (locked != null) return locked;
        try {
            String kernel = java.nio.file.Files.readString(java.nio.file.Path.of("/proc/sys/kernel/random/boot_id"))
                    + java.nio.file.Files.readSymbolicLink(java.nio.file.Path.of("/proc/self/ns/pid"));
            String namespace = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(kernel.getBytes(java.nio.charset.StandardCharsets.UTF_8))).substring(0, 16);
            return namespace + ":" + ProcessHandle.current().pid() + ":" + UUID.randomUUID();
        } catch (java.io.IOException | java.security.NoSuchAlgorithmException unavailable) { return UUID.randomUUID().toString(); }
    }

    private boolean priorProcessGone(String owner) {
        if (owner.startsWith("RETIRED:")) return true;
        if (owner.startsWith("lock-")) return OrganizationOwnerLock.exited(owner);
        String[] prior = owner.split(":", -1);
        String[] current = process.split(":", -1);
        if (prior.length != 3 || current.length != 3 || !prior[0].equals(current[0])) return false;
        try { return ProcessHandle.of(Long.parseLong(prior[1])).isEmpty(); }
        catch (RuntimeException unavailable) { return false; }
    }

    private void recover(String type, String id) {
        String owner = type + ":" + id;
        synchronized (active) { if (!active.add(owner)) return; }
        if (stopping) { synchronized (active) { active.remove(owner); } return; }
        try (var context = IngestStageTiming.task(type, id)) {
            Row row = mapper.get(type, id);
            if (row == null || Set.of("COMPLETE", "ISOLATED").contains(row.status())) return;
            if (!process.equals(row.ownerToken()) && priorProcessGone(row.ownerToken())) {
                if (!"MANUAL".equals(row.phase())) requireOriginalProvider(decode(row.payload()).snapshot());
                if (mapper.claim(row, process) != 1) return;
                row = mapper.get(type, id);
            }
            if ("MANUAL".equals(row.phase())) {
                if (process.equals(row.ownerToken()) && row.nextCheck() <= System.currentTimeMillis()) manual.run(row);
                return;
            }
            Session session = new Session(row, decode(row.payload()));
            try {
                if (!session.payload.directory().equals(openList.offlineDirectoryForPath(session.path())))
                    throw new IllegalStateException("目标账号或根目录映射已变化");
                if (row.phase().equals("FILES") && (!"PIKPAK_PAT".equals(session.payload.snapshot().provider())
                        || session.payload.actions().containsValue(ActionState.SENT)) || !process.equals(row.ownerToken())) requireOriginalProvider(session.payload.snapshot());
                if (!process.equals(row.ownerToken())) {
                    // Never checkpoint on behalf of a live/unknown owner: even read-only observation cannot fence it.
                    filesFor(session.payload.snapshot()).verifyFiles(session.payload.snapshot());
                    return;
                }
                if (row.phase().equals("FILES")) session.files();
                session.accept();
            } catch (RuntimeException failure) {
                if (process.equals(session.row.ownerToken())) session.waiting(failure);
            }
        } finally { synchronized (active) { active.remove(owner); } }
    }

    private final class Session {
        Row row;
        Payload payload;
        Session(Row row, Payload payload) { this.row = Objects.requireNonNull(row); this.payload = payload; }
        String path() { return payload.snapshot().plan().targetDirectory(); }
        void files() {
            if (!process.equals(row.ownerToken())) throw new IllegalStateException("禁止接管未知进程写权限");
            save("FILES", "RUNNING", null);
            filesFor(payload.snapshot()).resume(payload.snapshot(), payload.actions(), (key, state) -> {
                if (state == ActionState.SENT) {
                    if (!"PIKPAK_PAT".equals(payload.snapshot().provider())) requireOriginalProvider(payload.snapshot());
                    if (!payload.directory().equals(openList.offlineDirectoryForPath(path())))
                        throw new IllegalStateException("目标账号映射已变化");
                }
                ActionState previous = payload.actions().put(key, state);
                try { save("FILES", "RUNNING", null); }
                catch (RuntimeException failed) {
                    if (previous == null) payload.actions().remove(key); else payload.actions().put(key, previous);
                    throw failed;
                }
                actionDiagnostic(key, state);
            });
            save("REFRESH", "WAITING", null);
            if (finalFileRecovery(row, payload)) narrowRecovery(row, payload);
            milestone(row, "organizing", "文件整理完成", "organized=" + payload.organized() + ", skipped=" + payload.skipped());
        }
        void actionDiagnostic(String key, ActionState state) {
            if (events == null) return;
            try {
                for (FileEvidence file : payload.snapshot().files()) {
                    String source, target;
                    if (key.equals(file.originalPath() + " -> " + file.renamedPath())) {
                        source = file.originalPath(); target = file.renamedPath();
                    } else if (key.equals(file.renamedPath() + " -> " + file.finalPath())) {
                        source = file.renamedPath(); target = file.finalPath();
                    } else continue;
                    String operation = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                            .digest((row.taskType() + "\n" + row.taskId() + "\n" + payload.snapshot().provider() + "\n"
                                    + file.providerFileId() + "\n" + key).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                    Map<String, Object> fields = new LinkedHashMap<>();
                    fields.put("provider", payload.snapshot().provider()); fields.put("result", state.name());
                    fields.put("operation_id", operation);
                    if (file.providerFileId() != null) fields.put("file_id", file.providerFileId());
                    fields.put("source_path", source); fields.put("target_path", target);
                    String parent = payload.snapshot().directoryIds().get(LibraryOrganizationPlan.parentPath(target));
                    if (parent != null) fields.put("parent_id", parent);
                    events.debug(row.taskType(), row.taskId(), "organization.action", fields);
                    return;
                }
            } catch (Exception unavailable) {
                org.slf4j.LoggerFactory.getLogger(getClass()).warn("整理操作诊断暂不可用；不重放外部写入");
            }
        }
        void accept() {
            if (Set.of("COMPLETE", "ISOLATED").contains(row.status())) return;
            if (row.phase().equals("FILES")) return;
            if (finalFileRecovery(row, payload)) narrowRecovery(row, payload);
            if (!process.equals(row.ownerToken())) throw new IllegalStateException("刷新写权限不属于当前进程");
            filesFor(payload.snapshot());
            if (!payload.directory().equals(openList.offlineDirectoryForPath(path())))
                throw new IllegalStateException("目标账号映射已变化");
            // Pending rounds inspect delivery only. Final cloud identity is always read afresh before success.
            if (row.phase().equals("REFRESH")) {
                if ("anime".equals(row.taskType())) acceptance.startEpisodeDelivery(row.taskId());
                if (!payload.refreshSent()) {
                    payload = payload.observing();
                    payload = payload.withRefreshSent(true);
                    save("REFRESH", "RUNNING", null);
                    var outcome = acceptance.refresh(row.taskType(), path());
                    if (outcome.status() == AutoSymlinkRefreshService.Status.SKIPPED) {
                        payload = payload.withRefreshSent(false);
                        save("REFRESH", "WAITING", "REFRESH_NOT_SENT");
                        throw new IllegalStateException("刷新尚未发送");
                    }
                }
                // A refresh timeout is not permission to resubmit. VERIFY reconciles visibility only.
                save("VERIFY", "WAITING", null);
                milestone(row, "delivery", "STRM 刷新已提交，正在验收交付", null);
            }
            if (payload.refreshSent() && row.phase().equals("VERIFY")) {
                if ((row.taskType().equals("anime") || acceptance.isAnimeTarget(payload))
                        && !payload.animePhysicalDiscoverySent()) {
                    Runnable discovery = acceptance.prepareAnimeLibraryDiscovery(payload);
                    Payload previous = payload;
                    payload = payload.withAnimePhysicalDiscoverySent();
                    try { save("VERIFY", "RUNNING", "ANIME_PHYSICAL_DISCOVERY_SENT"); }
                    catch (RuntimeException failed) { payload = previous; throw failed; }
                    // The durable marker authorizes one write; an unknown response only permits verification.
                    discovery.run();
                }
                try { acceptance.verify(row.taskType(), payload); }
                catch (OrganizationVerificationException mismatch) {
                    if (!row.taskType().equals("movie") || !mismatch.reason().equals("EMBY_IDENTITY_MISMATCH")) throw mismatch;
                    if (payload.identityRepair() != null)
                        throw new OrganizationVerificationException("EMBY_REPAIR_OUTCOME_UNKNOWN", false);
                    var candidate = acceptance.movieRepairCandidate(payload, mismatch.movie());
                    payload = payload.withIdentityRepair(new IdentityRepair(mismatch.movie(), mismatch.paths(), payload.tmdbId(),
                            candidate.candidateId(), java.time.Instant.now().toString()));
                    save("VERIFY", "RUNNING", "EMBY_REPAIR_SENT");
                    // Once intent commits, even a lost response only permits observation on re-entry.
                    filesFor(payload.snapshot()).verifyFiles(payload.snapshot());
                    requireOriginalProvider(payload.snapshot());
                    if (!payload.directory().equals(openList.offlineDirectoryForPath(path())))
                        throw new OrganizationVerificationException("EMBY_REPAIR_MAPPING_CHANGED", true);
                    try { acceptance.applyMovieRepair(payload, mismatch.movie(), mismatch.paths(), candidate); }
                    catch (OrganizationVerificationException refused) { throw refused; }
                    catch (RuntimeException unknown) { throw new OrganizationVerificationException("EMBY_REPAIR_OUTCOME_UNKNOWN", false); }
                    save("VERIFY", "WAITING", "EMBY_REPAIR_APPLIED_PENDING_VERIFY");
                    acceptance.verify(row.taskType(), payload);
                }
                filesFor(payload.snapshot()).verifyFiles(payload.snapshot());
                acceptance.recordCompletion(row.taskType(), row.taskId(), payload);
                save("COMPLETE", "COMPLETE", null);
                if (useFileClaims(row.taskType(), payload))
                    scheduler.completeOrganizationRecovery(row.taskType() + ":" + row.taskId(), recoveryFiles(payload), payload.hash());
                else scheduler.completeOrganizationRecovery(row.taskType() + ":" + row.taskId(), payload.directory(), payload.hash());
            }
        }
        void waiting(RuntimeException failure) {
            var classified = failure instanceof OrganizationVerificationException known ? known : null;
            String error = classified == null ? "OBSERVATION_FAILED" : classified.reason();
            boolean normalPending = Set.of("STRM_PENDING", "EMBY_INDEX_PENDING", "EMBY_SERIES_INDEX_OR_IDENTITY_PENDING").contains(error);
            payload = payload.observing();
            long elapsed = System.currentTimeMillis() - payload.observationStartedAt();
            boolean identityPending = "EMBY_IDENTITY_UNVERIFIED".equals(error);
            // A new Emby item can be visible before its provider identity is saved.
            boolean identityTimedOut = identityPending && elapsed >= EMBY_IDENTITY_WAIT_MILLIS;
            if (identityTimedOut) error = "EMBY_IDENTITY_TIMEOUT";
            boolean shortObservation = identityPending && !identityTimedOut || normalPending && elapsed < 60000;
            int attempt = row.attempt() + (shortObservation ? 0 : 1);
            String status = identityTimedOut || classified != null && classified.isolated() || attempt >= 12 ? "ISOLATED" : "WAITING";
            if (status.equals("ISOLATED")) acceptance.recordIsolation(row.taskType(), row.taskId(), error);
            if (!Objects.equals(row.lastError(), error)) milestone(row, row.phase().equals("FILES") ? "organizing" : "delivery",
                    "等待验收：" + error, null);
            if (shortObservation) persistAt(row.phase(), status, attempt, error, System.currentTimeMillis()
                    + (identityPending ? Math.min(3000, EMBY_IDENTITY_WAIT_MILLIS - elapsed) : 3000));
            else persist(row.phase(), status, attempt, error);
            if ("ISOLATED".equals(status)) isolate(row, payload);
        }
        void save(String phase, String status, String error) { persist(phase, status, row.attempt(), error); }
        void persist(String phase, String status, int attempt, String error) {
            long next = System.currentTimeMillis() + Math.min(1800000L, 30000L << Math.min(attempt, 6));
            persistAt(phase, status, attempt, error, next);
        }
        void persistAt(String phase, String status, int attempt, String error, long next) {
            if (mapper.checkpoint(row, encode(payload), phase, status, next, attempt, error) != 1)
                throw new IllegalStateException("整理日志所有权或版本已变化，禁止后续写入");
            row = new Row(row.taskType(), row.taskId(), encode(payload), phase, status, row.version() + 1,
                    row.ownerToken(), next, attempt, error);
            try {
                if (events != null) events.debug(row.taskType(), row.taskId(), "organization.checkpoint", Map.of(
                        "provider", payload.snapshot().provider(), "operation_id", row.taskType() + ":" + row.taskId(),
                        "result", status, "attempt", attempt, "next_check_at", next, "reason", error == null ? phase : error));
            } catch (RuntimeException unavailable) {
                org.slf4j.LoggerFactory.getLogger(getClass()).warn("整理检查点诊断暂不可用；不重放外部写入");
            }
        }
    }

    private String encode(Payload payload) {
        try { return json.writeValueAsString(payload); }
        catch (JsonProcessingException failure) { throw new IllegalStateException("整理日志序列化失败"); }
    }
    private Payload decode(String payload) {
        try { return json.readValue(payload, Payload.class); }
        catch (JsonProcessingException failure) { throw new IllegalStateException("整理日志无效，禁止恢复写入"); }
    }
}
