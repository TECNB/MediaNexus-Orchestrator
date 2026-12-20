package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.integration.clouddrive.CloudDrive2LibraryOrganizer;
import com.medianexus.orchestrator.integration.clouddrive.CloudDrive2MoveFailure;
import com.medianexus.orchestrator.integration.clouddrive.CloudDrive2FileReview;
import com.medianexus.orchestrator.integration.openlist.OpenListClient;
import com.medianexus.orchestrator.integration.openlist.OpenListFileInfo;
import com.medianexus.orchestrator.mapper.OrganizationJournalMapper;
import com.medianexus.orchestrator.mapper.OrganizationJournalMapper.Row;
import com.medianexus.orchestrator.service.OrganizationRecoveryJournal.ManualStatus;
import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.ActionState;
import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.Snapshot;
import com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan;
import com.medianexus.orchestrator.service.OrganizationRecoveryJournal.PublicationBatch;
import java.util.*;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/** The scheduler owns execution. HTTP decisions only advance a versioned journal checkpoint. */
@Component
class ManualOrganization {
    // 仅限已逐项核查过的历史事故。其他任务不可借此改变回滚断点。
    private static final String REVIEWED_SERIES = "989b35f8-c532-4c00-8a42-20be7e98ece1";
    private static final long SERIES_IDENTITY_WAIT_MILLIS = 30_000L;
    private static final long SERIES_RECHECK_MILLIS = 3_000L;
    // 仅作唤醒提示。重启丢失时仍由持久化到期查询接管，绝不据此直接写入。
    private final java.util.concurrent.ConcurrentSkipListSet<Long> wakeups = new java.util.concurrent.ConcurrentSkipListSet<>();

    boolean activeCheckDue(long now) {
        if (wakeups.isEmpty()) return false;
        var due = wakeups.headSet(now, true);
        if (due.isEmpty()) return false;
        due.clear();
        return true;
    }

    private final String processId = UUID.randomUUID().toString();
    private final OrganizationJournalMapper mapper;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    private final ManualIngestPaths paths;
    private final OpenListClient openList;
    private final OfflineIngestScheduler scheduler;
    private final ManualIngestPlanner planner;
    private final CloudDrive2LibraryOrganizer cd2;
    private final ManualReplacement replacement;
    private final IngestExceptionNotifier notices;
    private final IngestTaskEvents events;
    private final StrmDeliveryService delivery;
    private final OrganizationRecoveryAcceptance acceptance;
    @org.springframework.beans.factory.annotation.Autowired private ManualReplacementArchive archive;
    @org.springframework.beans.factory.annotation.Autowired private AuthService auth;

    ManualOrganization(OrganizationJournalMapper mapper, ObjectMapper json, TransactionTemplate tx,
            ManualIngestPaths paths, OpenListClient openList, OfflineIngestScheduler scheduler,
            ManualIngestPlanner planner, CloudDrive2LibraryOrganizer cd2, ManualReplacement replacement,
            IngestExceptionNotifier notices, IngestTaskEvents events, StrmDeliveryService delivery,
            OrganizationRecoveryAcceptance acceptance) {
        this.mapper = mapper;
        this.json = json;
        this.tx = tx;
        this.paths = paths;
        this.openList = openList;
        this.scheduler = scheduler;
        this.planner = planner;
        this.cd2 = cd2;
        this.replacement = replacement;
        this.notices = notices;
        this.events = events;
        this.delivery = delivery;
        this.acceptance = acceptance;
    }

    /** CD2 已确定正片范围。只读取这些父目录，复用本轮路径解析，不遍历附件子树。 */
    List<OpenListFileInfo> stagedVideos(List<LibraryOrganizationPlan.Entry> entries) {
        var directories = new LinkedHashSet<String>();
        var expected = new HashMap<String, Long>();
        for (var entry : entries) {
            if (!"VIDEO".equals(entry.kind())) continue;
            var path = entry.sourcePath();
            directories.add(path.substring(0, path.lastIndexOf('/')));
            expected.put(path, entry.bytes());
        }
        var videos = new LinkedHashMap<String, OpenListFileInfo>();
        for (var directory : directories) {
            for (var file : openList.listFiles(directory, true)) {
                var path = file.path() + "/" + file.name();
                if (!expected.containsKey(path)) continue;
                if (Boolean.TRUE.equals(file.isDir()) || !expected.get(path).equals(file.size())
                        || videos.putIfAbsent(path, file) != null)
                    throw new IllegalStateException("CD2 正片清单已变化");
            }
        }
        if (videos.size() != expected.size()) throw new IllegalStateException("CD2 暂存正片尚未全部可见");
        return List.copyOf(videos.values());
    }

    // Each step describes the next work, so REVIEW can resume without repeating completed steps.
    enum Step { PLAN, INSPECT, BACKUP, PUBLISH, ENQUEUE, RESUME_DELIVERY, DELIVERY, ROLLBACK, VERIFY, CLEANUP, FINISH }
    static final class State {
        public String hash;
        public Long userId;
        public String temp;
        public String target;
        public OpenListClient.OfflineDirectory directory;
        public ManualIngestPlanner.Input input;
        public ManualIngestPlanner.Decision decision;
        public ManualReplacement.Existing existing;
        public ManualReplacement.Existing supplement;
        public String predecessor;
        public int rollbackRound;
        public boolean directPublication;
        public boolean restored;
        public boolean revalidating;
        public String rollbackReason;
        public MediaVersion media;
        public VersionPublication publication;
        public String intent() { return ReleaseSubmissionSafety.replacementVersion(input.submissionEvidence()); }
        public long identityWaitStarted;
        public String seriesRepairItem;

        OfflineIngestScheduler.ReplacementTarget replacementTarget() {
            return new OfflineIngestScheduler.ReplacementTarget(input.tmdbId(), input.season(), target, directory);
        }
        public Snapshot snapshot;
        public int retryCount;
        public int zeroProgressRepairs;
        public String returnedMoveError;
        public long uncertainSince;
        public long formalProbeAt;
        public String cleanupKey;
        public Map<Integer, String> sentSources = Map.of();
        public Map<Integer, String> observedSources = Map.of();
        public long observedAt;
        public String publishRecheckProcess;
        public Long publishRetryConsumed;
        // 仅兼容历史日志，错误码不能代替已返回的写入回执。
        public Boolean publishRpcInternal;
        public Step step = Step.PLAN;
        public String phase = "ORGANIZING";
        public String message = "正在核对暂存文件";
        public Map<String, PublicationBatch> batches = new LinkedHashMap<>();
        public Map<String,ActionState> actions = new LinkedHashMap<>();
        public Map<String,Long> milestones = new LinkedHashMap<>();

        boolean pausedAfterPublication() {
            return publication == null && existing == null && snapshot != null && !actions.containsValue(ActionState.SENT)
                    && (step == Step.DELIVERY && "DELIVERY_FAILED".equals(phase)
                    || step == Step.VERIFY && "REVIEW".equals(phase));
        }

        boolean awaitingRevalidation(Row row) {
            return REVIEWED_SERIES.equals(row.taskId()) && "series".equals(row.taskType())
                    && "MANUAL".equals(row.phase()) && "WAITING".equals(row.status()) && row.nextCheck() == Long.MAX_VALUE
                    && "REVIEW".equals(phase) && step == Step.ROLLBACK && !restored && rollbackRound == 0
                    && "DELIVERY_EMBY_PENDING".equals(rollbackReason) && !revalidating
                    && existing == null && supplement == null && predecessor == null
                    && input != null && "TV".equals(input.category()) && Objects.equals(input.tmdbId(), 226529)
                    && Objects.equals(input.season(), 1) && intent() != null && intent().startsWith("add:")
                    && decision != null && decision.completeSeason() && "PASS".equals(decision.verdict())
                    && snapshot != null && "CD2_STAGED".equals(snapshot.provider()) && snapshot.plan().equals(decision.plan())
                    && target.equals(snapshot.plan().targetDirectory())
                    && temp.equals(snapshot.plan().publication().stagingDirectory()) && milestones.containsKey("T4")
                    && publication != null && "新增".equals(publication.choice().action()) && publication.choice().target() == null
                    && publication.replaced().isEmpty() && target.equals(publication.original().directory())
                    && snapshot.retainedFiles().equals(publication.retained()) && media != null
                    && actions.values().stream().allMatch(a -> a == ActionState.DONE)
                    && actions.keySet().stream().filter(k -> k.startsWith("exchange:")).collect(java.util.stream.Collectors.toSet())
                        .equals(Set.of("exchange:0:true:root", "exchange:0:true:task", "exchange:0:true:incoming"))
                    && actions.keySet().stream().noneMatch(k -> k.startsWith("version:remove:") || k.equals("version:cleanup"));
        }

        List<String> available(Row row) {
            if (REVIEWED_SERIES.equals(row.taskId()) && step == Step.ROLLBACK)
                return awaitingRevalidation(row) ? List.of("REVERIFY") : List.of();
            return stoppedReceipt(row) ? List.of("RECHECK") : choices();
        }

        boolean stoppedReceipt(Row row) {
            return "series".equals(row.taskType()) && "MANUAL".equals(row.phase()) && "COMPLETE".equals(row.status())
                    && row.nextCheck() == Long.MAX_VALUE && "STOPPED".equals(phase) && step == Step.INSPECT
                    && snapshot == null && existing == null && supplement == null && predecessor == null
                    && actions.isEmpty() && batches.isEmpty() && milestones.keySet().equals(Set.of("T3"))
                    && decision != null && "STOP".equals(decision.verdict()) && decision.plan() != null
                    && decision.checks().stream().filter(c -> "CONFLICT".equals(c.result()))
                        .map(ManualIngestPlanner.Check::reason).toList().equals(List.of("受理文件表与实收清单不一致"))
                    && input != null && input.season() != null && input.submissionEvidence() != null
                    && input.submissionEvidence().startsWith("ISOLATED; reason=")
                    && input.submissionEvidence().contains("; file_table_source=")
                    && input.submissionEvidence().contains("\noriginal_file=")
                    && temp != null && temp.equals(decision.plan().publication().stagingDirectory())
                    && target != null && target.equals(decision.plan().targetDirectory())
                    && hash != null && userId != null && directory != null;
        }

        List<Integer> missing() { return existing == null ? List.of() : existing.missingEpisodes(); }
        List<String> choices() {
            return switch (phase) {
                case "IDENTITY_CONFIRM" -> List.of("CONFIRM_IDENTITY", "REJECT");
                case "REPLACE_CONFIRM" -> List.of("CONFIRM_REPLACE", "REJECT");
                case "MISSING_CONFIRM" -> List.of("CONFIRM_MISSING", "REJECT");
                case "REVIEW" -> List.of("RECHECK");
                case "DELIVERY_FAILED" -> List.of("RESUME");
                default -> List.of();
            };
        }
    }

    State read(Row row) {
        try { return json.readValue(row.payload(), State.class); }
        catch (JsonProcessingException invalid) { throw new IllegalStateException("手动整理日志无效，禁止写入"); }
    }
    private String encode(State state) {
        try { return json.writeValueAsString(state); }
        catch (JsonProcessingException invalid) { throw new IllegalStateException("无法保存手动整理日志"); }
    }

    void prepare(String type, String id, String temp, String target, String category) {
        validate(type, id, temp, target, category);
        cd2.prepareStaging(temp);
    }

    private void validate(String type, String id, String temp, String target, String category) {
        boolean matches = switch (type) {
            case "movie" -> "MOVIE".equals(category);
            case "series" -> Set.of("TV", "ANIME").contains(category);
            case "anime" -> "ANIME".equals(category);
            default -> false;
        };
        if (!matches || !paths.media(id, category, target).equals(temp))
            throw new IllegalStateException("任务暂存目录或类别发生变化，已暂停");
    }

    void start(String type, String id, String hash, Long userId, String temp, String target,
               ManualIngestPlanner.Input input, String owner) {
        validate(type, id, temp, target, input.category());
        State state = new State();
        state.hash = hash;
        state.userId = userId;
        state.temp = temp;
        state.target = target;
        state.input = input;
        state.directory = openList.offlineDirectoryForPath(target);
        if (mapper.insertManual(type, id, encode(state), owner) != 1) throw new IllegalStateException("未取得整理权");
        scheduler.retainOrganizationRecovery(type + ":" + id, state.directory, hash);
        scheduler.completeRestartClaim(type + ":" + id, hash);
        run(mapper.get(type, id));
    }

    // 回执和 DONE 之间可能跨越多轮查询。临时观察只覆盖同一次登记，进程退出后退回持久证据。
    private record Attempt(String type, String id) {}
    private final Map<Attempt, PublicationBatch> receipts = new java.util.concurrent.ConcurrentHashMap<>();

    ManualStatus status(Row row) {
        State s = read(row);
        String phase = "DELIVERY_FAILED".equals(s.phase) ? "REVIEW" : s.phase;
        var live = receipts.get(new Attempt(row.taskType(), row.taskId()));
        var saved = live == null ? null : s.batches.get(live.key());
        if (saved != null && saved.registered() == live.registered() && saved.confirmed() == null) {
            s.batches.put(live.key(), live);
        }
        return new ManualStatus(s.decision, phase, s.message, s.available(row), row.version(), s.missing(), s.milestones,
                s.existing == null ? null : s.existing.pointers().size(), List.copyOf(s.batches.values()),
                "RUNNING".equals(row.status()) ? cd2.verification(s.temp) : null);
    }

    String inspectPublication(Row row) {
        Session session = new Session(row);
        State state = session.s;
        if (state.snapshot == null || state.step != Step.PUBLISH || !"WAITING".equals(row.status()))
            return "当前没有等待核查的发布断点";
        try {
            session.mapping();
            return cd2.inspectPublication(state.snapshot, state.actions);
        } catch (RuntimeException failure) {
            return diagnostic(failure);
        }
    }

    static String diagnostic(RuntimeException failure) {
        if (failure instanceof CloudDrive2MoveFailure move) return move.summary();
        String result = verificationDiagnostic(failure);
        for (var original : failure.getSuppressed()) {
            if (original instanceof CloudDrive2MoveFailure move) return result + " · " + move.summary();
        }
        return result;
    }

    private static String verificationDiagnostic(RuntimeException failure) {
        if (failure instanceof com.medianexus.orchestrator.integration.clouddrive.CloudDrive2ClientException cd2) {
            if (cd2.getStatusCode() == io.grpc.Status.Code.FAILED_PRECONDITION)
                return OpenListIngestExecution.safe(cd2.getMessage());
            return "云盘读取未确认 · " + cd2.getStatusCode();
        }
        if (failure instanceof OrganizationVerificationException verification) {
            return switch (verification.reason()) {
                case "STRM_PENDING" -> "播放入口指向与发布清单尚未完全匹配";
                case "EMBY_SERIES_INDEX_OR_IDENTITY_PENDING", "EMBY_INDEX_PENDING" -> "Emby 尚未按目标路径完整收录";
                case "EMBY_SERIES_IDENTITY_CONFLICT" -> "Emby 剧集或季度身份冲突";
                default -> "交付核验未通过 · " + verification.reason();
            };
        }
        if ("MEDIA_METADATA_NOT_READY".equals(failure.getMessage()))
            return "挂载正片尚未就绪或大小与清单不符";
        if (failure instanceof ManualReplacement.Conflict)
            return OpenListIngestExecution.safe(failure.getMessage());
        return "核查未完成 · " + failure.getClass().getSimpleName();
    }

    void decide(Row row, String action, long revision) {
        State state = read(row);
        if (!state.pausedAfterPublication()) {
            applyDecision(row, action, revision);
            return;
        }
        String owner = row.taskType() + ":" + row.taskId();
        scheduler.reserveOriginalResume(owner);
        try {
            applyDecision(row, action, revision);
        } catch (RuntimeException failure) {
            if (row.equals(mapper.get(row.taskType(), row.taskId())))
                scheduler.markRecoveryIsolated(owner, state.replacementTarget());
            throw failure;
        }
    }

    private void applyDecision(Row row, String action, long revision) {
        Session session = new Session(row);
        State s = session.s;
        if (row.version() == revision && "RECHECK".equals(action) && s.stoppedReceipt(row)) {
            session.mapping();
            s.step = Step.PLAN;
            s.decision = null;
            s.milestones.remove("T3");
            s.milestones.put("CHECK_ACCEPTED", System.currentTimeMillis());
            s.phase = "ORGANIZING";
            s.message = "正在重新核对原任务暂存文件";
            tx.executeWithoutResult(ignored -> {
                session.save(0);
                if (mapper.reopenReceipt(row.taskId(), s.userId, s.hash, s.temp, s.target,
                        s.input.tmdbId(), s.input.season()) != 1)
                    throw new IllegalStateException("原任务已变化或已有后续尝试");
            });
            session.log("organizing", s.message);
            return;
        }
        if (row.version() != revision || !s.available(row).contains(action))
            throw new IllegalStateException("任务状态已变化，请刷新后重试");
        if ("REVERIFY".equals(action)) {
            session.mapping();
            session.requirePublishedAddition();
            var plan = s.decision.plan();
            int skipped = (int) plan.publication().entries().stream()
                    .filter(e -> "DISCARD".equals(e.kind()) || "RETAIN".equals(e.kind())).count();
            var completion = new StrmDeliveryService.Completion("manual_series", row.taskId(), "SUCCEEDED", 8, skipped);
            tx.executeWithoutResult(ignored -> {
                delivery.reverifyAddition(s.target, s.publication.videos(plan), completion);
                s.revalidating = true;
                s.step = Step.DELIVERY;
                session.transition("MOUNT", "正在复验已发布双源，失败保留现场");
            });
            return;
        }
        if ("REJECT".equals(action)) {
            session.transition("REJECTED", "已拒绝，原版与暂存文件均已保留");
        } else if ("CONFIRM_REPLACE".equals(action) && !s.missing().isEmpty()) {
            session.confirmMissing();
        } else {
            if ("RECHECK".equals(action)) {
                s.milestones.put("CHECK_ACCEPTED", System.currentTimeMillis());
                if (s.step == Step.PUBLISH && s.publishRetryConsumed == null)
                    s.publishRecheckProcess = processId;
            }
            if ("RESUME".equals(action)) s.step = Step.RESUME_DELIVERY;
            session.transition("ORGANIZING", switch (action) {
                case "CONFIRM_IDENTITY" -> "已确认作品身份，等待继续整理";
                case "CONFIRM_REPLACE" -> "已确认替换，等待核查原任务";
                case "CONFIRM_MISSING" -> "已确认缺集替换，等待核查原任务";
                case "RESUME" -> "已受理，等待继续交付";
                case "RECHECK" -> "已受理，等待核查原任务";
                default -> throw new IllegalStateException("不支持的整理操作");
            });
        }
    }

    private static boolean media(Row row) {
        return Set.of("movie", "series", "anime").contains(row.taskType());
    }

    private static long nextCheck(int attempt) {
        return System.currentTimeMillis() + Math.min(3_600_000L, 15_000L << Math.min(8, attempt));
    }

    private static long activeDelay(int attempt) {
        return switch (attempt) {
            case 0 -> 2_000;
            case 1 -> 5_000;
            default -> 10_000;
        };
    }

    void resumeFinalCheck(Row row, State state) {
        long now = System.currentTimeMillis();
        if (!media(row) || !"RUNNING".equals(row.status()) || row.nextCheck() == Long.MAX_VALUE
                || row.nextCheck() <= now + 10_000 || state.step != Step.PUBLISH || state.retryCount < 1
                || state.snapshot == null || state.existing != null || state.revalidating
                || state.publication != null && !state.directPublication || !state.milestones.containsKey("CHECKED")) return;
        try {
            if (!cd2.publicationWritesComplete(state.snapshot, state.actions)) return;
        } catch (RuntimeException invalidPlan) {
            // 历史计划无法重建时沿用原排期，不阻塞其余任务安装目录锁。
            return;
        }
        long due = now + activeDelay(state.retryCount - 1);
        if (mapper.checkpoint(row, row.payload(), row.phase(), row.status(), due, row.attempt(), row.lastError()) == 1)
            wakeups.add(due);
    }

    void run(Row row) {
        Session session = media(row) ? new MediaSession(row) : new Session(row);
        State s = session.s;
        if ("MISSING_CONFIRM".equals(s.phase) && "WAITING".equals(row.status()) && row.nextCheck() != Long.MAX_VALUE) {
            session.notifyMissing();
            return;
        }
        if (!s.choices().isEmpty() || "COMPLETE".equals(row.status())) return;
        try {
            session.mapping();
            session.advance();
        } catch (RuntimeException failure) {
            if (failure instanceof ManualReplacement.Conflict && s.actions.isEmpty()) {
                session.transition("STOPPED", failure.getMessage());
                return;
            }
            String reason = switch (s.step) {
                case PLAN -> "暂存目录清单尚未核实";
                case INSPECT -> "发布前检查未通过";
                case BACKUP -> "旧版备份待核查";
                case PUBLISH -> "文件发布待核查";
                case ENQUEUE, RESUME_DELIVERY, DELIVERY -> "交付任务待核查";
                case ROLLBACK -> "原版恢复待核查";
                case VERIFY -> "目标文件、指针或 Emby 身份待核查";
                case CLEANUP -> "备份清理待核查";
                case FINISH -> "原任务完成状态待核查";
            };
            // 事务可能回滚，内存中的下一步可能仍需确认。只从本执行者最后提交的断点进入核查。
            Row saved = mapper.get(row.taskType(), row.taskId());
            if (saved == null) throw failure;
            if (!saved.ownerToken().equals(row.ownerToken()) || !"RUNNING".equals(saved.status())
                    || saved.version() > session.row.version()) return;
            Session paused = new Session(saved);
            // 只补充已持久登记的回执或写前阻止证据，绝不从未提交状态复制 DONE。
            paused.s.batches.replaceAll((key, prior) -> {
                var observed = s.batches.get(key);
                return observed == null ? prior : prior.observed(observed.returned(), prior.confirmed(), observed.blocked());
            });
            paused.s.publishRecheckProcess = null;
            paused.s.milestones.put("CHECKED", System.currentTimeMillis());
            String detail = diagnostic(failure);
            org.slf4j.LoggerFactory.getLogger(ManualOrganization.class).warn(
                    "整理核查 task={} step={} actions={} reason={} location={}", row.taskId(), s.step,
                    paused.s.actions, detail, Arrays.stream(failure.getStackTrace()).findFirst().orElse(null));
            if (session instanceof MediaSession media && !paused.s.revalidating && paused.s.existing == null
                    && (paused.s.publication == null || paused.s.directPublication)
                    && paused.s.step != Step.ROLLBACK && paused.s.step != Step.BACKUP
                    && (paused.s.snapshot == null || "CD2_STAGED".equals(paused.s.snapshot.provider()))) {
                if (!media.observed) {
                    paused.s.observedSources = Map.of();
                    paused.s.observedAt = 0;
                }
                paused.checkingManifest = media.checkingManifest;
                paused.retry(reason + " · " + detail);
                return;
            }
            if (failure instanceof CloudDrive2FileReview) {
                paused.transition("REVIEW", detail
                        + "。已暂停发布，未清理现场，无需重新下载。点击「核查并继续」重新核对，仅补齐能确认尚未完成的文件");
                return;
            }
            paused.transition("REVIEW", reason + " · " + detail + "。已保留现场，手动核查后续接，无需重新下载");
        }
    }

    // 已成功任务只有清理断点可以推进。即使两个进程同时看见到期记录，也只有 SENT 的 CAS 胜者可写。
    void cleanup(Row row) {
        if (!media(row) || !"COMPLETE".equals(row.status()) || !"MANUAL".equals(row.phase())) return;
        var session = new MediaSession(row);
        var s = session.s;
        if (!"COMPLETE".equals(s.phase) || s.step != Step.FINISH || s.cleanupKey == null) return;
        try {
            session.mapping();
            session.requirePlan();
            session.releaseBlocked();
            cd2.cleanupStage(s.snapshot, s.cleanupKey, s.actions, session);
        } catch (RuntimeException failure) {
            org.slf4j.LoggerFactory.getLogger(ManualOrganization.class).warn(
                    "暂存清理延期 task={} attempt={} reason={}", row.taskId(), s.retryCount, diagnostic(failure));
            session.save(nextCheck(s.retryCount++));
        }
    }

    private final class MediaSession extends Session implements CloudDrive2LibraryOrganizer.AutomaticRecovery {
        boolean observed;
        private String priorMoveError;
        private PublicationBatch priorBatch;
        private Map<Integer, String> priorSources;
        private long priorUncertainSince;
        private long priorFormalProbeAt;
        private int priorZeroProgressRepairs;

        MediaSession(Row row) { super(row); }

        void requirePlan() {
            if (!"CD2_STAGED".equals(s.snapshot.provider()) || !s.snapshot.plan().equals(s.decision.plan())
                    || !s.temp.equals(s.snapshot.plan().publication().stagingDirectory())
                    || !s.target.equals(s.snapshot.plan().targetDirectory()))
                throw new IllegalStateException("发布计划或任务目录已变化");
        }

        void releaseBlocked() {
            s.actions.entrySet().removeIf(entry -> {
                var batch = s.batches.get(entry.getKey());
                return entry.getValue() == ActionState.SENT && batch != null && batch.key().equals(entry.getKey())
                        && batch.blocked() && batch.returned() == null && batch.confirmed() == null;
            });
        }

        @Override public void checkingFinalManifest() { checkingManifest = true; }
        @Override public void deferCleanup(String key) { s.cleanupKey = key; }

        @Override public void repairNotSent() {
            s.returnedMoveError = priorMoveError;
            s.batches.put(priorBatch.key(), priorBatch);
            s.sentSources = priorSources;
            s.uncertainSince = priorUncertainSince;
            s.formalProbeAt = priorFormalProbeAt;
            s.zeroProgressRepairs = priorZeroProgressRepairs;
            save(nextCheck(s.retryCount));
        }

        @Override public void confirmObservation(String key, Runnable verifyFormal) {
            var batch = s.batches.get(key);
            if (batch == null || batch.blocked() || !key.equals(batch.key()) || s.actions.get(key) != ActionState.SENT)
                throw new CloudDrive2FileReview("缺少原操作登记，保留现场");
            if (batch.returned() != null) return;
            long now = System.currentTimeMillis();
            // RPC 耗时不算作缓存年龄。每次恢复均已普通读取两端，暂存跨期前不能采信全齐。
            if (s.uncertainSince < batch.registered() || now - s.uncertainSince < 5_000)
                throw new CloudDrive2FileReview("写入回执未知，等待暂存缓存到期后复核");
            String stagingRoot = LibraryOrganizationPlan.parentPath(s.temp) + "/";
            if (java.util.stream.Stream.concat(batch.sources().stream(), batch.targets().stream())
                    .allMatch(path -> path.startsWith(stagingRoot))) return;
            // 正式目录独立取证一次。若读取失败或与普通结果矛盾，等该次缓存到期再采信两端。
            if (s.formalProbeAt != 0) {
                if (now - s.formalProbeAt < 300_000)
                    throw new CloudDrive2FileReview("正式目录独立核验未通过，等待缓存到期后复核");
                return;
            }
            if (now - s.uncertainSince >= 300_000) return;
            s.formalProbeAt = now;
            save(0);
            verifyFormal.run();
        }

        @Override public void moveErrorReturned(String key) {
            s.returnedMoveError = key;
            save(0);
        }

        @Override public void freezeSources(Map<Integer, String> stamps) {
            s.returnedMoveError = null;
            s.sentSources = Map.copyOf(stamps);
            s.observedSources = Map.of();
            s.observedAt = 0;
        }

        @Override public boolean authorizeRepair(String key, String operation, List<String> sources, List<String> targets,
                                                  Map<Integer, String> remaining, long settleMillis, Runnable verifyObservation) {
            requirePlan();
            var batch = s.batches.get(key);
            if (s.step != Step.PUBLISH || batch == null || !key.equals(batch.key()) || !operation.equals(batch.operation())
                    || s.actions.get(key) != ActionState.SENT || Collections.frequency(s.actions.values(), ActionState.SENT) != 1
                    || batch.blocked() || batch.confirmed() != null || !sources.equals(batch.sources()) || !targets.equals(batch.targets())
                    || remaining.isEmpty() || !s.sentSources.entrySet().containsAll(remaining.entrySet())
                    || sources.stream().anyMatch(path -> !path.startsWith(s.temp + "/"))) return false;
            boolean skipMove = Set.of("publishFiles", "supplement", "gather").contains(operation);
            if (!skipMove && batch.returned() == null) return false;
            // 只有新快照的单次 Skip 返回可免除旧预算。失联、旧波次和改名不享受此优化。
            boolean returnedMove = skipMove && s.snapshot.serialFileMoves()
                    && (batch.returned() != null || key.equals(s.returnedMoveError));
            boolean returnedMoveError = skipMove && s.snapshot.serialFileMoves() && key.equals(s.returnedMoveError);
            boolean zeroProgress = remaining.size() == s.sentSources.size();
            if (remaining.size() > s.sentSources.size() || zeroProgress && (!returnedMoveError || s.zeroProgressRepairs >= 2))
                return false;
            long now = System.currentTimeMillis();
            if (!remaining.equals(s.observedSources)) {
                if (skipMove) verifyObservation.run();
                observed = true;
                s.observedSources = Map.copyOf(remaining);
                s.observedAt = System.currentTimeMillis();
                save(nextCheck(0));
                return false;
            }
            observed = true;
            if (now - s.observedAt < 15_000 || !returnedMove && now - batch.registered() < settleMillis) return false;
            mapping();
            priorMoveError = s.returnedMoveError;
            priorBatch = batch;
            priorSources = s.sentSources;
            priorUncertainSince = s.uncertainSince;
            priorFormalProbeAt = s.formalProbeAt;
            priorZeroProgressRepairs = s.zeroProgressRepairs;
            s.formalProbeAt = 0;
            s.uncertainSince = 0;
            if (remaining.size() < priorSources.size()) {
                s.retryCount = 0;
                s.zeroProgressRepairs = 0;
            } else {
                s.zeroProgressRepairs++;
            }
            freezeSources(remaining);
            s.batches.put(key, new PublicationBatch(key, operation, sources, targets, now, null, null, false));
            save(nextCheck(s.retryCount));
            return true;
        }
    }

    private class Session implements CloudDrive2LibraryOrganizer.PublishRecheck {
        Row row;
        final State s;
        boolean checkingManifest;
        Session(Row row) { this.row = row; this.s = read(row); }
        Row predecessor() {
            String[] key = s.predecessor.split(":", 2);
            Row previous = mapper.get(key[0], key[1]);
            if (previous != null && "MANUAL".equals(previous.phase()) && "WAITING".equals(previous.status())
                    && read(previous).pausedAfterPublication()) return previous;
            if (previous == null || !"VERIFY".equals(previous.phase()) || !"ISOLATED".equals(previous.status()))
                throw new ManualReplacement.Conflict("历史验收状态已变化，停止替换");
            return previous;
        }

        ManualReplacement.Existing inspect(LibraryOrganizationPlan plan) {
            if (!Objects.equals(s.predecessor, scheduler.isolatedPredecessor(s.replacementTarget())))
                throw new ManualReplacement.Conflict("历史隔离记录已变化，停止替换");
            var input = s.input;
            if (s.predecessor == null && s.intent() != null) return replacement.inspectVersions(input, plan);
            if (s.predecessor == null) return replacement.inspect(input.category(), input.tmdbId(), input.season(), plan);
            try {
                Row previous = predecessor();
                if ("MANUAL".equals(previous.phase())) {
                    var prior = read(previous);
                    if (!prior.replacementTarget().equals(s.replacementTarget()))
                        throw new ManualReplacement.Conflict("旧版目录与当前目标不一致");
                    return replacement.inspectIsolated(input, plan, prior.snapshot);
                }
                var old = json.readValue(previous.payload(), OrganizationRecoveryJournal.Payload.class);
                if (!Objects.equals(input.tmdbId(), old.tmdbId()) || !Objects.equals(input.season(), old.season())
                        || !s.directory.equals(old.directory()) || !s.target.equals(old.snapshot().plan().targetDirectory())
                        || !s.target.equals(plan.targetDirectory()))
                    throw new ManualReplacement.Conflict("历史隔离目录与当前发布目标不一致");
                return replacement.inspectIsolated(input, plan, old.snapshot());
            } catch (JsonProcessingException invalid) {
                throw new ManualReplacement.Conflict("历史隔离快照无法核实");
            }
        }

        void mapping() {
            validate(row.taskType(), row.taskId(), s.temp, s.target, s.input.category());
            if (s.intent() != null) auth.requireVersionAdmin(s.userId);
            if (s.existing != null && s.publication == null && s.step.ordinal() >= Step.BACKUP.ordinal()
                    && !s.actions.isEmpty()) throw new IllegalStateException("历史整目录替换已暂停，请核实版本归属");
            if (!s.directory.equals(openList.offlineDirectoryForPath(s.target)))
                throw new IllegalStateException("原账号映射已变化");
        }
        void retry(String reason) {
            s.message = reason + "。已保留现场，系统将自动复查";
            s.phase = s.step.ordinal() >= Step.ENQUEUE.ordinal() ? "MOUNT" : "ORGANIZING";
            var pending = s.step == Step.PUBLISH && s.snapshot != null && "CD2_STAGED".equals(s.snapshot.provider())
                    ? s.actions.entrySet().stream().filter(e -> e.getValue() == ActionState.SENT)
                        .map(e -> s.batches.get(e.getKey())).filter(Objects::nonNull).filter(b -> !b.blocked()).findFirst().orElse(null)
                    : null;
            if (checkingManifest && s.step == Step.PUBLISH && s.snapshot != null && !s.actions.isEmpty()
                    && s.actions.values().stream().allMatch(a -> a == ActionState.DONE)) {
                scheduleActiveCheck(System.currentTimeMillis());
            } else if (pending == null) {
                save(nextCheck(s.retryCount++));
            } else {
                long now = System.currentTimeMillis();
                if (pending.returned() == null && s.uncertainSince < pending.registered()) s.uncertainSince = now;
                if (pending.returned() == null && !pending.key().equals(s.returnedMoveError)
                        && Set.of("publishFiles", "supplement", "gather").contains(pending.operation())) {
                    s.message = reason + "。移动回执未知，保留任务锁并自动复查；"
                            + "到齐后续接，仅在原文件身份和缩小的缺项均已核实时补移";
                }
                scheduleActiveCheck(now);
            }
            if (s.retryCount == 1 || s.retryCount == 6)
                log("MOUNT".equals(s.phase) ? "strm_delivery" : "organizing", s.message);
        }

        void scheduleActiveCheck(long now) {
            // 写后已经立即读过一次。后续间隔从本轮读完算起，不占用整理队列。
            long due = now + activeDelay(s.retryCount++);
            save(due);
            wakeups.add(due);
        }

        void log(String stage, String message) {
            events.milestone(row.taskType(), row.taskId(), stage, message, null);
        }
        void confirmMissing() {
            transition("MISSING_CONFIRM", "新版缺少原有集号 " + s.missing() + "，请确认是否替换");
            notifyMissing();
        }

        void verifyDelivery() {
            if (s.cleanupKey == null) cd2.verifyFiles(s.snapshot);
            else cd2.verifyDelivery(s.snapshot, s.cleanupKey);
        }

        void requirePublishedAddition() {
            var plan = s.decision.plan();
            var videos = s.publication.videos(plan);
            var episodes = Set.of(1, 2, 3, 4, 5, 6, 7, 8);
            var identities = new HashSet<String>();
            var expected = new HashMap<String, Long>();
            for (var video : videos) expected.put(java.nio.file.Path.of(video.path()).getFileName().toString(), video.bytes());
            if (!openList.usesPat(s.target) || videos.size() != 16 || expected.size() != 16
                    || s.publication.prior().size() != 8 || s.media.parts().size() != 8
                    || s.publication.migrations().size() != 8
                    || s.publication.migrations().keySet().stream().anyMatch(k -> s.actions.get("version:" + k) != ActionState.DONE)
                    || !s.publication.prior().stream().map(MediaVersion.Part::episode).collect(java.util.stream.Collectors.toSet()).equals(episodes)
                    || !s.media.parts().stream().map(MediaVersion.Part::episode).collect(java.util.stream.Collectors.toSet()).equals(episodes)
                    || episodes.stream().anyMatch(n -> videos.stream().filter(v -> n.equals(v.group())).count() != 2))
                throw new IllegalStateException("原任务版本清单不完整");
            var files = openList.listFiles(s.target, true);
            s.publication.requireIdentities(files, false, s.media, plan);
            for (var file : files) {
                if (!Boolean.FALSE.equals(file.isDir()) || file.size() == null || !file.size().equals(expected.remove(file.name()))
                        || file.identity() == null || file.identity().isBlank() || !identities.add(file.identity()))
                    throw new IllegalStateException("原任务目标文件身份变化");
            }
            if (!expected.isEmpty()) throw new IllegalStateException("目标文件缺失");
            verifyDelivery();
            replacement.verifyVersions(s.input, s.publication, plan);
        }

        void rename(String label) {
            var prior = s.decision;
            var entries = MediaVersion.name(prior.plan().publication().entries(), s.target, s.input.season(), label);
            if (s.publication != null) {
                var kept = new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
                kept.addAll(s.publication.retained().keySet());
                entries = entries.stream().map(e -> "SUBTITLE".equals(e.kind()) && kept.contains(e.targetName())
                        ? new LibraryOrganizationPlan.Entry(e.ordinal(), e.sourcePath(), null, e.bytes(), e.episode(),
                            "RETAIN", "保留已有共享字幕，新字幕留在暂存区") : e).toList();
            }
            s.decision = new ManualIngestPlanner.Decision(LibraryOrganizationPlan.publish(s.temp, s.target, entries),
                    prior.checks(), prior.verdict(), prior.seasonExtras(), prior.completeSeason());
        }

        VersionInventory inventory() {
            var stock = replacement.inventory(s.input.category(), s.input.tmdbId(), s.input.season(), s.target, s.input.seconds());
            if (stock == null) throw new ManualReplacement.Conflict("原版已变化，请刷新库存");
            stock.require(s.intent());
            return stock;
        }

        // 确认关口先落库。进程在通知前退出时，调度器只补通知，沿用企微事件键去重。
        void notifyMissing() {
            String result = notices.sendToWeComUser(s.userId, "missing:" + row.taskId(), "替换后将缺集",
                    s.input.title() + " 第 " + s.input.season() + " 季将缺少 " + s.missing() + "，请到任务详情确认。",
                    "/tasks/" + row.taskType() + "/" + row.taskId());
            if (mapper.finishMissingNotice(row) == 1)
                log("missing_confirm", "缺集提醒发送结果 · " + result);
        }
        void advance() {
            var input = s.input;
            if (s.step == Step.PLAN && s.decision == null) {
                var tree = cd2.readStaging(s.temp);
                if (tree.isEmpty()) throw new IllegalStateException("暂存区尚未可读");
                var decision = planner.plan(s.temp, s.target, tree, input);
                s.media = null;
                if (decision.plan() != null && "PASS".equals(decision.verdict())
                        && (input.season() == null || decision.completeSeason())) {
                    var entries = decision.plan().publication().entries();
                    // 仅版本写入冻结暂存身份，普通命名只使用已取得的 CD2 计划。
                    var files = s.intent() != null && openList.usesPat(s.temp) ? stagedVideos(entries) : tree;
                    s.media = planner.measure(input, entries, files);
                }
                s.decision = decision;
                if (s.media != null) rename(s.media.label(1));
                s.milestones.put("T3", System.currentTimeMillis());
                save(0);
            }
            if (s.step == Step.PLAN) {
                s.step = Step.INSPECT;
                if (!Set.of("PASS", "CONFIRM").contains(s.decision.verdict()) || s.decision.plan() == null
                        || s.decision.plan().publication().entries().stream().anyMatch(e -> "UNKNOWN".equals(e.kind()))) {
                    transition("STOPPED", "身份或文件存在冲突，已保留暂存文件，请查看核验依据");
                    return;
                }
                if ("CONFIRM".equals(s.decision.verdict())) {
                    transition("IDENTITY_CONFIRM", "请核对作品身份和文件清单后确认");
                    return;
                }
                save(0);
                log("identity_check", s.decision.checks().stream().anyMatch(c -> "WARN".equals(c.result()))
                        ? "核验有提醒，按搜索选择继续整理，详见核验依据" : "身份核验通过，已保存完整整理计划");
            }
            if (s.step == Step.INSPECT) {
                var plan = s.decision.plan();
                s.predecessor = scheduler.isolatedPredecessor(s.replacementTarget());
                s.existing = inspect(plan);
                if (s.intent() != null) {
                    if (s.predecessor != null || s.media == null || !"PASS".equals(s.decision.verdict())
                            || input.season() != null && !s.decision.completeSeason())
                        throw new ManualReplacement.Conflict("历史任务或身份疑点未解决，停止版本操作");
                    s.publication = VersionPublication.plan(s.existing, inventory(), s.intent(), s.media, plan);
                    var choice = s.publication.choice();
                    log("version", choice.action() + " · " + choice.label());
                    if ("复用".equals(choice.action())) {
                        s.step = Step.FINISH;
                        s.existing = null;
                        save(0);
                    } else {
                        rename(choice.label());
                        s.publication.requireVacant(s.decision.plan());
                        s.existing = null;
                        s.directPublication = true;
                        s.step = Step.PUBLISH;
                        save(0);
                    }
                } else {
                    if (s.predecessor == null && s.existing != null && s.target.equals(s.existing.directory())
                            && input.season() != null && input.submissionEvidence() != null
                            && input.submissionEvidence().startsWith("SELECTED_")
                            && s.existing.pointers().stream().allMatch(pointer -> pointer.episode() != null
                                && plan.publication().entries().stream().filter(e -> "VIDEO".equals(e.kind()))
                                    .noneMatch(e -> e.episode() >= pointer.episode()
                                            && e.episode() <= (pointer.end() == null ? pointer.episode() : pointer.end())))) {
                        s.supplement = s.existing;
                        s.existing = null;
                    }
                    if (s.existing == null && s.supplement == null && s.predecessor == null && input.season() != null)
                        s.decision = s.decision.forNewSeason();
                    s.step = s.existing == null ? Step.PUBLISH : Step.BACKUP;
                    if (s.existing != null)
                        throw new ManualReplacement.Conflict("已有版本，请由管理员刷新库存并选择新增或指定替换");
                    save(0);
                }
            }
            var plan = s.decision.plan();
            if (s.existing != null || s.step == Step.BACKUP || s.step == Step.ROLLBACK || s.restored
                    || s.publication != null && !s.directPublication && !s.revalidating && s.step != Step.FINISH)
                throw new IllegalStateException("历史备份或恢复任务仅保留现场，请人工核查");
            if (s.step == Step.PUBLISH) {
                if (s.snapshot == null) {
                    cd2.prepareParent(s.target, s.temp);
                    if (s.publication != null) {
                        if (s.actions.isEmpty()) {
                            inventory();
                            if (!s.publication.original().equals(inspect(plan)))
                                throw new ManualReplacement.Conflict("原版清单已变化，已停止发布");
                        }
                        if (!s.publication.migrations().isEmpty())
                            archive.migrate(s.publication, s.actions, this::checkpoint);
                    }
                    if (s.supplement != null && !s.supplement.equals(inspect(plan)))
                        throw new ManualReplacement.Conflict("原版清单已变化，已停止补集");
                    s.snapshot = s.publication != null && !s.publication.replaced().isEmpty()
                            ? cd2.captureReplacement(plan, s.publication.retained(), s.publication.oldVideos(), s.media.parts().stream()
                                    .collect(java.util.stream.Collectors.toMap(MediaVersion.Part::path, MediaVersion.Part::identity)))
                            : s.publication != null ? cd2.captureSupplement(plan, s.publication.retained())
                            : s.supplement == null ? cd2.capture(plan)
                            : cd2.captureSupplement(plan, s.supplement.files());
                    if (this instanceof MediaSession && "CD2_STAGED".equals(s.snapshot.provider()))
                        s.snapshot = s.snapshot.withSerialFileMoves();
                    save(0);
                }
                if (!plan.equals(s.snapshot.plan()) || !s.snapshot.replaced().equals(
                        s.publication == null ? Map.of() : s.publication.oldVideos()))
                    throw new IllegalStateException("替换断点与授权清单不符");
                try {
                    if (this instanceof MediaSession media && "CD2_STAGED".equals(s.snapshot.provider())) {
                        media.requirePlan();
                        media.releaseBlocked();
                        if (s.milestones.containsKey("CHECKED")) s.publishRecheckProcess = processId;
                    }
                    cd2.resume(s.snapshot, s.actions, this);
                } finally {
                    receipts.remove(new Attempt(row.taskType(), row.taskId()));
                }
                s.publishRecheckProcess = null;
                checkingManifest = this instanceof MediaSession;
                verifyDelivery();
                checkingManifest = false;
                s.milestones.put("T4", System.currentTimeMillis());
                s.step = Step.ENQUEUE;
                transition("MOUNT", "整理完成，正在核对挂载与交付清单");
            }
            var entries = plan.publication().entries();
            var videos = entries.stream().filter(e -> "VIDEO".equals(e.kind())).map(e -> new StrmDeliveryService.Video(
                    LibraryOrganizationPlan.join(s.target, e.targetName()), e.bytes())).toList();
            int skipped = (int) entries.stream().filter(e -> "DISCARD".equals(e.kind()) || "RETAIN".equals(e.kind())).count();
            String type = "manual_" + row.taskType();
            if (s.step == Step.ENQUEUE || s.step == Step.RESUME_DELIVERY) {
                if (s.revalidating) {
                    if (s.restored || s.step != Step.RESUME_DELIVERY || delivery.status(type, row.taskId()) == null)
                        throw new IllegalStateException("双源复验断点变化");
                    requirePublishedAddition();
                }
                // 续接前重新核对原任务冻结清单，未知通知沿用交付日志的只读回查。
                if (!s.revalidating) delivery.enqueue(input.category(), s.target, s.publication == null ? videos : s.publication.videos(plan),
                        new StrmDeliveryService.Completion(type, row.taskId(), "SUCCEEDED", videos.size(), skipped));
                if (s.step == Step.RESUME_DELIVERY && ("FAILED".equals(delivery.status(type, row.taskId()))
                        || s.publication != null && "COMPLETE".equals(delivery.status(type, row.taskId()))))
                    delivery.resumeSaved(type, row.taskId());
                s.step = Step.DELIVERY;
                transition("MOUNT", "已排入交付队列，等待挂载、指针和 Emby 验收");
            }
            if (s.step == Step.DELIVERY) {
                String status = delivery.status(type, row.taskId());
                if ("FAILED".equals(status)) {
                    if (s.revalidating) {
                        transition("DELIVERY_FAILED", "双源复验未通过，已保留两版文件和原指针备份");
                        return;
                    }
                    if (this instanceof MediaSession) {
                        s.step = Step.RESUME_DELIVERY;
                        retry("交付暂未完成，仅续接原交付断点");
                    } else transition("DELIVERY_FAILED", "交付失败，保留已发布文件和断点，仅续接交付");
                    return;
                } else {
                    if (!"COMPLETE".equals(status)) return;
                    s.step = Step.VERIFY;
                    save(0);
                }
            }
            int tmdb = input.tmdbId() == null ? 0 : input.tmdbId();
            var evidence = new OrganizationRecoveryJournal.FrozenTaskEvidence(input.title(), input.originalTitle(),
                    input.year(), tmdb, input.season(), input.releaseTitle(), input.submissionEvidence(), "ORGANIZING");
            var payload = new OrganizationRecoveryJournal.Payload(s.snapshot, s.actions, s.hash, s.directory,
                    videos.size(), skipped, videos.size(), tmdb, input.season(), true, evidence);
            if (s.step == Step.VERIFY || s.step == Step.CLEANUP) {
                if (s.revalidating) requirePublishedAddition();
                else verifyDelivery();
                if (s.publication != null && !s.revalidating) {
                    replacement.verifyVersions(input, s.publication, plan);
                } else if (s.publication == null && tmdb > 0 && !verifyIdentity(payload)) return;
                s.step = Step.CLEANUP;
                if (s.publication != null)
                    archive.cleanupVersions(s.publication, plan, s.actions, this::checkpoint);
                s.step = Step.FINISH;
                transition("EMBY", "收录验收通过，正在完成原任务");
            }
            tx.executeWithoutResult(ignored -> {
                if (s.predecessor != null) retirePredecessor();
                acceptance.recordCompletion(row.taskType(), row.taskId(), payload);
                s.phase = "COMPLETE";
                s.message = s.publication == null ? "整理与交付验收完成" : s.publication.choice().action() + " · " + s.publication.choice().label();
                s.retryCount = 0;
                save(s.cleanupKey == null ? Long.MAX_VALUE : nextCheck(0));
            });
            if (s.predecessor != null) scheduler.releaseSuperseded(s.predecessor);
            release();
        }

        boolean verifyIdentity(OrganizationRecoveryJournal.Payload payload) {
            try {
                acceptance.verify(row.taskType(), payload);
                if (s.seriesRepairItem != null) acceptance.verifyRepairedSeries(payload, s.seriesRepairItem);
                return true;
            } catch (OrganizationVerificationException failure) {
                if (s.step != Step.VERIFY || !"series".equals(row.taskType())) throw failure;
                long now = System.currentTimeMillis();
                if (s.identityWaitStarted == 0) s.identityWaitStarted = now;
                boolean conflict = "EMBY_SERIES_IDENTITY_CONFLICT".equals(failure.reason());
                if (!conflict && !"EMBY_SERIES_INDEX_OR_IDENTITY_PENDING".equals(failure.reason())) throw failure;
                if (conflict && s.seriesRepairItem == null) {
                    if (s.existing != null || s.supplement != null || s.predecessor != null
                            || !"TV".equals(s.input.category()) || !"PASS".equals(s.decision.verdict())
                            || s.decision.checks().stream().noneMatch(c -> "identity".equals(c.key()) && "PASS".equals(c.result()))
                            || s.decision.checks().stream().noneMatch(c -> "episodes".equals(c.key()) && "PASS".equals(c.result())))
                        throw failure;
                    var repair = acceptance.prepareSeriesRepair(payload);
                    // Persist before Apply. A lost acknowledgement can only lead to read-back.
                    s.seriesRepairItem = repair.itemId();
                    s.identityWaitStarted = System.currentTimeMillis();
                    save(s.identityWaitStarted + SERIES_RECHECK_MILLIS);
                    mapping();
                    verifyDelivery();
                    try { repair.apply().run(); }
                    catch (com.medianexus.orchestrator.integration.emby.EmbyClientException unknown) {
                        log("strm_delivery", "Emby 纠正结果待回读，不重复提交");
                    }
                    // The write itself may be slow. Give read-back its own observation window.
                    s.identityWaitStarted = System.currentTimeMillis();
                }
                s.message = s.seriesRepairItem == null ? "等待 Emby 剧集身份写入，自动复核中" : "正在回读 Emby 剧集纠正结果";
                long deadline = s.identityWaitStarted + SERIES_IDENTITY_WAIT_MILLIS;
                long checkedAt = System.currentTimeMillis();
                if (checkedAt >= deadline) throw failure;
                save(Math.min(deadline, checkedAt + SERIES_RECHECK_MILLIS));
                return false;
            }
        }

        void retirePredecessor() {
            Row previous = predecessor();
            if ("MANUAL".equals(previous.phase())) {
                Session old = new Session(previous);
                old.s.phase = "STOPPED";
                old.s.message = "已由确认的新版本替换，原交付未通过";
                old.save(Long.MAX_VALUE);
                if (mapper.manualStage(previous.taskType(), previous.taskId(), "stopped", "FAILED", old.s.message) != 1)
                    throw new IllegalStateException("旧版任务状态已变化");
            } else if (mapper.supersedeIsolated(previous) != 1)
                throw new IllegalStateException("原隔离记录已变化，暂未释放认领");
        }

        @Override public boolean consumeFileRecheck(String key, String operation, List<String> sources, List<String> targets) {
            var batch = s.batches.get(key);
            if (!processId.equals(s.publishRecheckProcess) || s.step != Step.PUBLISH
                    || s.actions.get(key) != ActionState.SENT || batch == null || !key.equals(batch.key()) || !operation.equals(batch.operation())
                    || batch.blocked() || batch.returned() == null || batch.confirmed() != null || !sources.equals(batch.sources())
                    || !targets.equals(batch.targets())) return false;
            mapping();
            s.publishRecheckProcess = null;
            s.batches.put(key, new PublicationBatch(key, operation, sources, targets, batch.registered(), null, null, false));
            save(0);
            return true;
        }

        @Override public CloudDrive2LibraryOrganizer.RetryPermit permit(String key, List<String> sources, List<String> targets) {
            var batch = s.batches.get(key);
            Long checked = s.milestones.get("CHECKED");
            if (!processId.equals(s.publishRecheckProcess) || s.publishRetryConsumed != null
                    || batch == null || batch.returned() == null
                    || s.step != Step.PUBLISH || s.supplement != null || s.snapshot == null
                    || !s.snapshot.plan().equals(s.decision.plan())
                    || !s.temp.equals(s.snapshot.plan().publication().stagingDirectory())
                    || !s.target.equals(s.snapshot.plan().targetDirectory())
                    || s.actions.get(key) != ActionState.SENT || Collections.frequency(s.actions.values(), ActionState.SENT) != 1
                    || !key.equals(batch.key()) || !"publish".equals(batch.operation())
                    || batch.confirmed() != null || batch.blocked()
                    || !sources.equals(batch.sources()) || !targets.equals(batch.targets())
                    || batch.registered() <= 0 || checked == null || checked < batch.registered()) return null;
            return new CloudDrive2LibraryOrganizer.RetryPermit(batch.registered(), checked, () -> {
                mapping();
                if (s.existing != null || s.actions.keySet().stream().anyMatch(k -> k.startsWith("replacement:")))
                    throw new ManualReplacement.Conflict("原版备份记录不完整");
            }, () -> {
                mapping();
                if (s.publishRetryConsumed != null) throw new IllegalStateException("本次补移机会已用完");
                s.publishRetryConsumed = System.currentTimeMillis();
                s.retryCount = 0;
                s.batches.put(key, new PublicationBatch(key, "publish", sources, targets, s.publishRetryConsumed, null, null, false));
                s.uncertainSince = 0;
                s.formalProbeAt = 0;
                s.publishRecheckProcess = null;
                save(0); // 先以原任务版本和执行者提交，再允许发出唯一一次补移。
            });
        }

        @Override public void scope(String key, String operation, List<String> sources, List<String> targets) {
            if ("removeOld".equals(operation)) {
                if (!s.directPublication || s.publication == null || s.publication.replaced().isEmpty())
                    throw new IllegalStateException("缺少替换授权");
                if (s.actions.keySet().stream().noneMatch(k -> k.endsWith(":removeOld"))) {
                    inventory();
                    archive.requireOriginal(s.publication.original());
                }
            }
            if (s.step == Step.PUBLISH) s.retryCount = 0;
            s.batches.put(key, new PublicationBatch(key, operation, sources, targets, System.currentTimeMillis(),
                    null, null, false));
        }

        @Override public void repairing(String key) {
            mapping();
            s.batches.computeIfPresent(key, (ignored, prior) -> prior.observed(null, null, false));
            receipts.remove(new Attempt(row.taskType(), row.taskId()));
            save(0);
        }

        @Override public void returned(String key) {
            var batch = s.batches.computeIfPresent(key, (ignored, prior) ->
                    prior.observed(System.currentTimeMillis(), null, false));
            if (batch != null && !"COMPLETE".equals(s.phase)) receipts.put(new Attempt(row.taskType(), row.taskId()), batch);
        }

        @Override public void blockedBeforeWrite(String key) {
            s.batches.computeIfPresent(key, (ignored, prior) -> prior.observed(null, null, true));
        }

        @Override public void save(String key, ActionState state) {
            if (state == ActionState.DONE) s.batches.computeIfPresent(key, (ignored, prior) ->
                    prior.observed(prior.returned(), System.currentTimeMillis(), prior.blocked()));
            if (state == ActionState.DONE) {
                s.retryCount = 0;
                s.zeroProgressRepairs = 0;
                s.uncertainSince = 0;
                s.formalProbeAt = 0;
                s.returnedMoveError = null;
                s.sentSources = Map.of();
                s.observedSources = Map.of();
                if (key.equals(s.cleanupKey)) s.cleanupKey = null;
            }
            checkpoint(key, state);
        }

        void checkpoint(String key, ActionState state) {
            if (state == ActionState.SENT) mapping();
            ActionState previous = s.actions.put(key, state);
            try {
                if ("COMPLETE".equals(s.phase)) save(s.cleanupKey == null ? Long.MAX_VALUE : nextCheck(s.retryCount));
                else save(0);
            }
            catch (RuntimeException failure) {
                if (previous == null) s.actions.remove(key); else s.actions.put(key, previous);
                throw failure;
            }
        }
        void release() {
            scheduler.completeOrganizationRecovery(row.taskType() + ":" + row.taskId(), s.directory, s.hash);
        }
        void transition(String phase, String message) {
            s.phase = phase;
            s.message = message;
            boolean failed = Set.of("REJECTED", "STOPPED").contains(phase);
            boolean paused = !s.choices().isEmpty() || failed;
            String stage = switch (phase) {
                case "MOUNT", "STRM", "EMBY" -> "strm_delivery";
                case "ORGANIZING" -> s.step == Step.FINISH ? "strm_delivery" : "organizing";
                default -> phase.toLowerCase(Locale.ROOT);
            };
            tx.executeWithoutResult(ignored -> {
                save(paused && !"MISSING_CONFIRM".equals(phase) ? Long.MAX_VALUE : 0L);
                if (mapper.manualStage(row.taskType(), row.taskId(), stage, failed ? "FAILED" : "ORGANIZING",
                        failed || "DELIVERY_FAILED".equals(phase) ? message : null) != 1)
                    throw new IllegalStateException("原任务状态已变化");
            });
            if (s.pausedAfterPublication())
                scheduler.markRecoveryIsolated(row.taskType() + ":" + row.taskId(), s.replacementTarget());
            log(stage, message);
            if (failed) release();
        }
        void save(long next) {
            String status = Set.of("REJECTED", "STOPPED", "COMPLETE").contains(s.phase) ? "COMPLETE"
                    : s.choices().isEmpty() ? "RUNNING" : "WAITING";
            String encoded = encode(s);
            if (mapper.checkpoint(row, encoded, "MANUAL", status, next, 0, null) != 1)
                throw new IllegalStateException("整理记录已变化，禁止重复操作");
            row = new Row(row.taskType(), row.taskId(), encoded, "MANUAL", status, row.version() + 1,
                    row.ownerToken(), next, 0, null);
        }
    }
}
