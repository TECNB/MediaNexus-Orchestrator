package com.medianexus.orchestrator.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import com.medianexus.orchestrator.config.OpenListProperties;
import com.medianexus.orchestrator.dto.magnet.request.AnimeMagnetIngestTaskCreateRequest;
import com.medianexus.orchestrator.dto.magnet.response.AnimeMagnetIngestTaskListResponse;
import com.medianexus.orchestrator.dto.magnet.response.AnimeMagnetIngestTaskLogListResponse;
import com.medianexus.orchestrator.dto.magnet.response.AnimeMagnetIngestTaskLogResponse;
import com.medianexus.orchestrator.dto.magnet.response.AnimeMagnetIngestTaskResponse;
import com.medianexus.orchestrator.integration.openlist.OpenListClient;
import com.medianexus.orchestrator.integration.openlist.OpenListClientException;
import com.medianexus.orchestrator.integration.openlist.OpenListFileInfo;
import com.medianexus.orchestrator.integration.openlist.OpenListOfflineTaskInfo;
import com.medianexus.orchestrator.mapper.AnimeMagnetIngestTaskLogMapper;
import com.medianexus.orchestrator.mapper.AnimeMagnetIngestTaskMapper;
import com.medianexus.orchestrator.model.AnimeMagnetIngestTask;
import com.medianexus.orchestrator.model.AnimeMagnetIngestTaskLog;
import com.medianexus.orchestrator.model.User;
import com.medianexus.orchestrator.model.UserActionType;
import com.medianexus.orchestrator.service.organization.LibraryOrganizer;
import com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan;
import com.medianexus.orchestrator.service.settings.targets.IngestTargetRegistry;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import com.medianexus.orchestrator.config.AutoBangumiBridgeConfig;
import com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.MoveOperation;
import com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.RenameOperation;
@Service
public class AnimeMagnetIngestTaskService {

    private static final Logger log = LoggerFactory.getLogger(AnimeMagnetIngestTaskService.class);
    private static final Pattern MAGNET_HASH_PATTERN = Pattern.compile("xt=urn:btih:([a-zA-Z0-9]+)", Pattern.CASE_INSENSITIVE);
    private static final List<String> ACTIVE_STATUSES = List.of("PENDING", "SUBMITTED", "DOWNLOADING", "ORGANIZING");
    private static final List<String> UNFINISHED_STATUSES = List.of("PENDING", "SUBMITTED", "DOWNLOADING", "ORGANIZING");
    private static final Set<String> KNOWN_ANIME_AUXILIARY_DIRECTORY_NAMES = Set.of(
            "cd",
            "cds",
            "scan",
            "scans",
            "sp",
            "sps",
            "pv",
            "pvs",
            "menu",
            "menus",
            "font",
            "fonts",
            "extra",
            "extras",
            "special",
            "specials",
            "ost",
            "soundtrack",
            "soundtracks",
            "booklet",
            "booklets",
            "ncop",
            "nced",
            "特典",
            "扫图",
            "扫描"
    );
    private static final int DEFAULT_OFFSET = 0;
    private static final String ADMIN_ROLE = "ADMIN";
    private static final long[] DEFAULT_STAGING_VISIBILITY_DELAYS_MS = {1000L, 2000L, 4000L, 8000L};

    long[] stagingVisibilityDelaysMs = DEFAULT_STAGING_VISIBILITY_DELAYS_MS;

    private final IngestTargetRegistry targetRegistry;
    private final AnimeMagnetIngestTaskMapper taskMapper;
    private final AnimeMagnetIngestTaskLogMapper taskLogMapper;
    private final OpenListClient openListClient;
    private final OpenListProperties openListProperties;
    private final AnimeEpisodeRenameService renameService;
    private final LibraryOrganizer animeLibraryOrganizer;
    private final AuthService authService;
    private final UserActionQuotaService userActionQuotaService;
    private final AutoSymlinkRefreshService autoSymlinkRefreshService;
    private final MediaLibraryPresenceService mediaLibraryPresenceService;
    private final IngestTaskNotifier taskNotifier;
    private final ExecutorService executorService;

    @Autowired
    private OfflineIngestScheduler offlineScheduler;

    @Autowired
    private StrmDeliveryService strmDeliveryService;

    @Autowired
    public AnimeMagnetIngestTaskService(
            AnimeMagnetIngestTaskMapper taskMapper,
            AnimeMagnetIngestTaskLogMapper taskLogMapper,
            OpenListClient openListClient,
            OpenListProperties openListProperties,
            AnimeEpisodeRenameService renameService,
            @Qualifier("animeLibraryOrganizer") LibraryOrganizer animeLibraryOrganizer,
            AuthService authService,
            UserActionQuotaService userActionQuotaService,
            AutoSymlinkRefreshService autoSymlinkRefreshService,
            MediaLibraryPresenceService mediaLibraryPresenceService,
            IngestTargetRegistry targetRegistry,
            IngestTaskNotifier taskNotifier
    ) {
        this.targetRegistry = targetRegistry;
        this.taskMapper = taskMapper;
        this.taskLogMapper = taskLogMapper;
        this.openListClient = openListClient;
        this.openListProperties = openListProperties;
        this.renameService = renameService;
        this.animeLibraryOrganizer = animeLibraryOrganizer;
        this.authService = authService;
        this.userActionQuotaService = userActionQuotaService;
        this.autoSymlinkRefreshService = autoSymlinkRefreshService;
        this.mediaLibraryPresenceService = mediaLibraryPresenceService;
        this.taskNotifier = taskNotifier;
        this.executorService = new java.util.concurrent.ThreadPoolExecutor(1, 1, 0L, java.util.concurrent.TimeUnit.MILLISECONDS,
                new java.util.concurrent.ArrayBlockingQueue<>(128), new WorkerThreadFactory());
    }

    AnimeMagnetIngestTaskService(
            AnimeMagnetIngestTaskMapper taskMapper,
            AnimeMagnetIngestTaskLogMapper taskLogMapper,
            OpenListClient openListClient,
            OpenListProperties openListProperties,
            AnimeEpisodeRenameService renameService,
            LibraryOrganizer animeLibraryOrganizer,
            AuthService authService,
            UserActionQuotaService userActionQuotaService,
            AutoSymlinkRefreshService autoSymlinkRefreshService,
            MediaLibraryPresenceService mediaLibraryPresenceService,
            ExecutorService executorService,
            IngestTargetRegistry targetRegistry,
            IngestTaskNotifier taskNotifier
    ) {
        this.targetRegistry = targetRegistry;
        this.taskMapper = taskMapper;
        this.taskLogMapper = taskLogMapper;
        this.openListClient = openListClient;
        this.openListProperties = openListProperties;
        this.renameService = renameService;
        this.animeLibraryOrganizer = animeLibraryOrganizer;
        this.authService = authService;
        this.userActionQuotaService = userActionQuotaService;
        this.autoSymlinkRefreshService = autoSymlinkRefreshService;
        this.mediaLibraryPresenceService = mediaLibraryPresenceService;
        this.taskNotifier = taskNotifier;
        this.executorService = executorService;
    }

    /** Durable organization owns its file claims across restart; only unjournaled work is interrupted here. */
    private static final String WITHOUT_ORGANIZATION_JOURNAL = "NOT EXISTS (SELECT 1 FROM library_organization_journal j "
            + "WHERE j.task_type='anime' AND j.task_id=anime_magnet_ingest_tasks.id)";

    // 只续接已持久接单且阶段明确的补集。SUBMITTED 没有远端回执，保留原有待核实流程。
    private static final String RESUMABLE_BACKFILL = """
            (COALESCE(source_type,'')='AUTOBANGUMI' AND COALESCE(release_guid,'') LIKE 'anime-backfill:%'
             AND temp_path=CONCAT(save_path,'/autobangumi-',id) AND error_message IS NULL
             AND ((status='PENDING' AND stage='created' AND openlist_task_id IS NULL)
               OR (status IN ('DOWNLOADING','ORGANIZING') AND stage=LOWER(status)
                   AND COALESCE(openlist_task_id,'')<>''))
             AND EXISTS (SELECT 1 FROM (
                         SELECT task_id,btih,tmdb_id,season_number FROM autobangumi_release_receipts
                         UNION ALL SELECT task_id,btih,tmdb_id,season_number FROM autobangumi_episode_attempts) r
                         WHERE r.task_id=anime_magnet_ingest_tasks.id AND r.btih=anime_magnet_ingest_tasks.magnet_hash
                           AND r.tmdb_id=anime_magnet_ingest_tasks.tmdb_id AND r.season_number=anime_magnet_ingest_tasks.season_number))
            """;

    @EventListener(ApplicationReadyEvent.class)
    @org.springframework.core.annotation.Order(101)
    public void resumeBackfills() {
        for (var task : taskMapper.selectList(new LambdaQueryWrapper<AnimeMagnetIngestTask>()
                .apply(WITHOUT_ORGANIZATION_JOURNAL).apply(RESUMABLE_BACKFILL))) {
            scheduleEpisodeTask(task.getId());
        }
    }

    @org.springframework.core.annotation.Order(100)
    @EventListener(ApplicationReadyEvent.class)
    public void markUnfinishedTasksInterrupted() {
        for (var task : taskMapper.selectList(new LambdaQueryWrapper<AnimeMagnetIngestTask>()
                .apply(WITHOUT_ORGANIZATION_JOURNAL)
                .apply("NOT " + RESUMABLE_BACKFILL)
                .apply("NOT EXISTS (SELECT 1 FROM autobangumi_episode_attempts a WHERE a.parent_id=anime_magnet_ingest_tasks.id)")
                .and(query -> query.isNull(AnimeMagnetIngestTask::getStage).or().ne(AnimeMagnetIngestTask::getStage, "strm_delivery"))
                .and(query -> query.in(AnimeMagnetIngestTask::getStatus, List.of("SUBMITTED", "DOWNLOADING", "ORGANIZING"))
                        .or().like(AnimeMagnetIngestTask::getErrorMessage, "OFFLINE_UNRESOLVED")))) {
            if (!OfflineIngestScheduler.uncertainRestartWrite(task.getStatus(), task.getErrorMessage())
                    || "strm_delivery".equals(task.getStage())) continue;
            offlineScheduler.retainRestartClaim("anime:" + task.getId(), task.getSavePath(), task.getMagnetHash());
        }
        LambdaUpdateWrapper<AnimeMagnetIngestTask> updateWrapper = new LambdaUpdateWrapper<AnimeMagnetIngestTask>()
                .apply(WITHOUT_ORGANIZATION_JOURNAL)
                .apply("NOT " + RESUMABLE_BACKFILL)
                .apply(ManualIngestPaths.EXCLUDE_RESUMABLE)
                .in(AnimeMagnetIngestTask::getStatus, UNFINISHED_STATUSES)
                .and(query -> query.isNull(AnimeMagnetIngestTask::getStage).or().ne(AnimeMagnetIngestTask::getStage, "strm_delivery"))
                .setSql(OfflineIngestScheduler.RESTART_INTERRUPTION_ERROR)
                .set(AnimeMagnetIngestTask::getStatus, "INTERRUPTED")
                .set(AnimeMagnetIngestTask::getStage, "interrupted")
                .set(AnimeMagnetIngestTask::getFinishedAt, LocalDateTime.now());
        int interruptedCount = taskMapper.update(updateWrapper);
        if (interruptedCount > 0) {
            log.info("Marked unfinished anime magnet ingest tasks interrupted count={}", interruptedCount);
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    @org.springframework.core.annotation.Order(org.springframework.core.Ordered.LOWEST_PRECEDENCE)
    public void resumeManualTasks() {
        if (manualPaths == null) return;
        for (var task : taskMapper.selectList(new LambdaQueryWrapper<AnimeMagnetIngestTask>()
                .apply(WITHOUT_ORGANIZATION_JOURNAL)
                .in(AnimeMagnetIngestTask::getStatus, List.of("PENDING", "DOWNLOADING", "ORGANIZING")))) {
            if ("PENDING".equals(task.getStatus()) && (task.getOpenlistTaskId() != null || task.getErrorMessage() != null)) continue;
            if (manualPaths.staged(task.getId(), task.getTempPath())) executorService.submit(() -> runTask(task.getId()));
        }
    }

    /**
     * 创建整季 magnet 导入任务并异步提交执行。
     *
     * 同一 btih hash 在 PENDING/SUBMITTED/DOWNLOADING/ORGANIZING 中只能存在一个活跃任务；
     * 命中时返回已有任务而不是重复提交 OpenList 离线下载。
     */
    public AnimeMagnetIngestTaskResponse createTask(AnimeMagnetIngestTaskCreateRequest request) {
        return createTask(request, request == null ? null : request.tmdbId());
    }

    public AnimeMagnetIngestTaskResponse createTask(
            AnimeMagnetIngestTaskCreateRequest request,
            Integer tmdbId
    ) {
        User user = authService.requireCurrentUser();
        validateCreateRequest(request);
        if ((tmdbId == null || tmdbId <= 0) && !StringUtils.hasText(request.bgmId())) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "TMDB id 不能为空");
        }
        Integer season = request.seasonNumber() == null ? 1 : request.seasonNumber();
        if (manualEnabled() && (tmdbId == null || tmdbId <= 0))
            tmdbId = mediaLibraryPresenceService.check("series", null, request.bgmId(), season).tmdbId();
        if (!manualEnabled() || tmdbId == null)
            mediaLibraryPresenceService.requireAnimeSeasonAbsent(tmdbId, request.bgmId(), season);
        String magnet = request.magnet().trim();
        String magnetHash = extractMagnetHash(magnet);

        AnimeSeasonPack.Verified pack = null;
        if (request.packRef() != null) {
            if (!manualEnabled() || !magnet.equalsIgnoreCase("magnet:?xt=urn:btih:" + magnetHash))
                throw new BusinessException(ErrorCode.BAD_REQUEST, "自动换算需要独立暂存区和原合集磁力");
            pack = animeFollow.requirePack(request.packRef(), magnetHash, tmdbId, season);
        }
        String title = preferredTitle(request);
        String folderTitle = animeFolderTitle(request, title);
        String savePath = renderAnimePath(folderTitle, season);
        var replaceable = manualEnabled() ? offlineScheduler.replaceableIds("anime", tmdbId, season, savePath) : List.<String>of();
        AnimeMagnetIngestTask activeTask = taskMapper.selectOne(new LambdaQueryWrapper<AnimeMagnetIngestTask>()
                .eq(AnimeMagnetIngestTask::getMagnetHash, magnetHash)
                .in(AnimeMagnetIngestTask::getStatus, ACTIVE_STATUSES)
                .notIn(!replaceable.isEmpty(), AnimeMagnetIngestTask::getId, replaceable)
                .last("LIMIT 1"));
        if (activeTask != null) {
            if (canAccessTask(user, activeTask)) {
                writeLog(activeTask.getId(), "INFO", activeTask.getStage(), "发现相同 magnet 正在处理，返回已有任务", null);
                log.info(
                        "Returned active anime magnet ingest task taskId={} userId={} magnetHash={}",
                        activeTask.getId(),
                        user.getId(),
                        magnetHash
                );
                return toResponse(activeTask);
            }
            log.warn(
                    "Rejected duplicate anime magnet ingest task userId={} magnetHash={} activeTaskId={}",
                    user.getId(),
                    magnetHash,
                    activeTask.getId()
            );
            throw new BusinessException(ErrorCode.BAD_REQUEST, "相同 magnet 正在处理中，请稍后再试");
        }

        AnimeMagnetIngestTaskResponse response = insertTask(
                user,
                new AnimeTaskSeed(
                        magnet,
                        magnetHash,
                        trimToNull(request.bgmId()),
                        trimToNull(request.bgmUrl()),
                        tmdbId,
                        title,
                        trimToNull(request.nameCn()),
                        trimToNull(request.name()),
                        season,
                        savePath
                ),
                ReleaseIngestMetadata.manual().withUnverifiedRisk(request.acceptUnverifiedRisk()),
                null, pack
        );
        return response;
    }

    public AnimeMagnetIngestTaskResponse createRetryTask(
            AnimeMagnetIngestTask originalTask,
            String magnet,
            TaskRetryReference retryReference
    ) {
        return createRetryTask(originalTask, magnet, ReleaseIngestMetadata.manual(), retryReference);
    }

    public AnimeMagnetIngestTaskResponse createRetryTask(
            AnimeMagnetIngestTask originalTask,
            String magnet,
            ReleaseIngestMetadata releaseMetadata,
            TaskRetryReference retryReference
    ) {
        if ("delivery_failed".equals(originalTask.getStage()) || "strm_delivery".equals(originalTask.getStage()))
            throw new BusinessException(ErrorCode.BAD_REQUEST, "正式文件已保留，请恢复 STRM 交付，无需重新下载；禁止下载重试");
        User user = authService.requireCurrentUser();
        if (!manualEnabled() || originalTask.getTmdbId() == null) mediaLibraryPresenceService.requireAnimeSeasonAbsent(
                originalTask.getTmdbId(),
                originalTask.getBgmId(),
                originalTask.getSeasonNumber()
        );
        String normalizedMagnet = magnet == null ? "" : magnet.trim();
        if (!normalizedMagnet.toLowerCase(Locale.ROOT).startsWith("magnet:?")) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "请输入有效 magnet 链接");
        }
        String magnetHash = extractMagnetHash(normalizedMagnet);

        AnimeMagnetIngestTask activeTask = taskMapper.selectOne(new LambdaQueryWrapper<AnimeMagnetIngestTask>()
                .eq(AnimeMagnetIngestTask::getMagnetHash, magnetHash)
                .in(AnimeMagnetIngestTask::getStatus, ACTIVE_STATUSES)
                .last("LIMIT 1"));
        if (activeTask != null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "相同 magnet 正在处理中，请稍后再试");
        }

        targetRegistry.bindingForPath("ANIME", originalTask.getSavePath());
        return insertTask(
                user,
                new AnimeTaskSeed(
                        normalizedMagnet,
                        magnetHash,
                        originalTask.getBgmId(),
                        trimToNull(originalTask.getBgmUrl()),
                        originalTask.getTmdbId(),
                        originalTask.getTitle(),
                        trimToNull(originalTask.getNameCn()),
                        trimToNull(originalTask.getName()),
                        originalTask.getSeasonNumber(),
                        originalTask.getSavePath()
                ),
                releaseMetadata,
                retryReference, null
        );
    }

    /** Called only inside the bridge receipt transaction, with a server-selected user. */
    public AnimeMagnetIngestTask persistEpisodeTask(String id, User user, AutoBangumiBridgeConfig.Binding binding,
            String magnet, String hash, String releaseTitle) {
        String savePath = renderAnimePath(binding.title(), binding.season());
        targetRegistry.bindingForPath("ANIME", savePath);
        userActionQuotaService.consumeDailyContentCreate(user, UserActionType.MAGNET_INGEST_CREATE);
        var task = new AnimeMagnetIngestTask();
        task.setId(id); task.setAttemptGroupId(id);
        task.setStatus("PENDING"); task.setStage("created");
        task.setMagnet(magnet); task.setMagnetHash(hash);
        task.setTmdbId(binding.tmdbId()); task.setTitle(binding.title());
        task.setNameCn(binding.title()); task.setName(binding.originalTitle());
        task.setSeasonNumber(binding.season()); task.setSourceType("AUTOBANGUMI");
        task.setReleaseTitle(releaseTitle); task.setSavePath(savePath);
        task.setTempPath(openListClient.joinPath(savePath, "autobangumi-" + UUID.fromString(id)));
        task.setCreatedByUserId(user.getId()); task.setOrganizedCount(0); task.setSkippedCount(0);
        task.setCreatedAt(LocalDateTime.now()); task.setUpdatedAt(task.getCreatedAt());
        taskMapper.insert(task);
        return task;
    }

    public void scheduleEpisodeTask(String id) {
        try { executorService.submit(() -> runTask(id)); }
        catch (RuntimeException failure) {
            updateTask(id, "FAILED", "failed", null, null, "Bridge queue submission failed; task retained, no automatic retry");
        }
    }

    @Autowired
    private com.medianexus.orchestrator.mapper.AutoBangumiReceiptMapper bridgeReceipts;
    @Autowired
    private OrganizationRecoveryJournal organizationJournal;
    @Autowired
    private ManualIngestPaths manualPaths;
    @Autowired
    private ReleaseSubmissionSafety submissionSafety;

    private boolean manualEnabled() { return manualPaths != null && manualPaths.enabled(); }

    /** 只读核实原下载。取消中、可重试、查无记录及缺少回执均不证明已停止。 */
    boolean cloudStopped(AnimeMagnetIngestTask task) {
        if (!StringUtils.hasText(task.getOpenlistTaskId())) return false;
        var remote = openListClient.offlineTaskInfo(task.getOpenlistTaskId());
        return remote != null && !"missing".equals(remote.status()) && task.getOpenlistTaskId().equals(remote.id())
                && (Integer.valueOf(4).equals(remote.state()) || Integer.valueOf(7).equals(remote.state()));
    }

    void confirmStopped(AnimeMagnetIngestTask task) {
        if (!cloudStopped(task)) throw new IllegalStateException("云端结果待核实");
        String hash = getExistingTask(task.getId()).getMagnetHash();
        org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                new org.springframework.transaction.support.TransactionSynchronization() {
                    @Override public void afterCommit() {
                        offlineScheduler.completeRestartClaim("anime:" + task.getId(), hash);
                    }
                });
    }

    /** Requeues only a proven never-submitted episode after restart or preparation failure, keeping its original identity. */
    public String resumeQueuedEpisode(String taskId) {
        authService.requireAdminUser();
        var task=getExistingTask(taskId);
        requireAutoBangumiTask(task);
        var receipt=bridgeReceipts.find(taskId);
        if (!Set.of("INTERRUPTED","FAILED").contains(task.getStatus()) || StringUtils.hasText(task.getOpenlistTaskId())
                || receipt==null || !taskId.equals(receipt.taskId())
                || !receipt.btih().equalsIgnoreCase(task.getMagnetHash())
                || !Integer.valueOf(receipt.tmdbId()).equals(task.getTmdbId())
                || !Integer.valueOf(receipt.seasonNumber()).equals(task.getSeasonNumber())
                || receipt.expectedEpisode()<=0 || (long)receipt.rawEpisode()+receipt.episodeOffset()!=receipt.expectedEpisode()
                || !openListClient.joinPath(task.getSavePath(),"autobangumi-"+UUID.fromString(taskId)).equals(task.getTempPath())
                || taskLogMapper.selectCount(new LambdaQueryWrapper<AnimeMagnetIngestTaskLog>()
                    .eq(AnimeMagnetIngestTaskLog::getTaskId,taskId)
                    .in(AnimeMagnetIngestTaskLog::getStage,List.of("submitted","downloading","organizing")))>0)
            throw new BusinessException(ErrorCode.CONFLICT,"仅可续排有凭据且从未提交下载的中断或失败单集",HttpStatus.CONFLICT);
        int claimed=taskMapper.update(new LambdaUpdateWrapper<AnimeMagnetIngestTask>()
                .eq(AnimeMagnetIngestTask::getId,taskId).eq(AnimeMagnetIngestTask::getStatus,task.getStatus())
                .isNull(AnimeMagnetIngestTask::getOpenlistTaskId)
                .set(AnimeMagnetIngestTask::getStatus,"PENDING").set(AnimeMagnetIngestTask::getStage,"created")
                .set(AnimeMagnetIngestTask::getErrorMessage,null).set(AnimeMagnetIngestTask::getFinishedAt,null));
        if(claimed!=1) throw new BusinessException(ErrorCode.CONFLICT,"原单集状态已变化，请刷新",HttpStatus.CONFLICT);
        writeLog(taskId,"INFO","download_recovery","续排原未提交下载的单集任务",null);
        scheduleEpisodeTask(taskId);
        return taskId;
    }

    public OrganizationRecoveryJournal.RecoveryStatus confirmEpisodeFiles(String taskId) {
        authService.requireAdminUser();
        requireAutoBangumiTask(getExistingTask(taskId));
        return organizationJournal.confirmEpisodeFiles(taskId);
    }

    /** Resumes only the existing AB episode's completed download; never submits a download or creates a task. */
    public OrganizationRecoveryJournal.RecoveryStatus recoverEpisodeOrganization(String taskId) {
        authService.requireAdminUser();
        var task = getExistingTask(taskId);
        requireAutoBangumiTask(task);
        var existing = organizationJournal.status("anime", taskId);
        if (existing != null) return existing;
        requireEpisodeRecoveryEvidence(task);
        String save = task.getSavePath();
        String recoveryPath=task.getTempPath();
        String hash = task.getMagnetHash();
        offlineScheduler.enqueueOrganizationRecovery("anime:" + taskId, taskId, recoveryPath, hash, () -> {
            try {
                if (organizationJournal.status("anime", taskId) != null) return;
                var current = getExistingTask(taskId);
                requireEpisodeRecoveryEvidence(current);
                if (!save.equals(current.getSavePath()) || !hash.equals(current.getMagnetHash()))
                    throw new IllegalStateException("Bridge recovery task identity changed; files retained");
                openListClient.requireOrganizationQueuesQuiet(save);
                writeLog(taskId, "INFO", "organization_recovery", "续接原任务的已下载单集整理，不重新下载",
                        "original_status=" + current.getStatus() + ", original_stage=" + current.getStage()
                                + ", original_error=" + current.getErrorMessage());
                organizeEpisodeFiles(current);
                offlineScheduler.refuseOrganizationAdmission("anime:"+taskId,recoveryPath,hash);
            } catch (RuntimeException failure) {
                // Only positively absent durable evidence authorizes releasing the new admission.
                // An unreadable journal retains its claim and owns any potentially committed file writes.
                try {
                    if (organizationJournal.status("anime", taskId) == null) {
                        offlineScheduler.refuseOrganizationAdmission("anime:" + taskId, recoveryPath, hash);
                        markFailed(taskId, safeMessage(failure));
                    }
                } catch (RuntimeException unavailable) {
                    log.warn("AB episode recovery evidence unavailable; claim retained taskId={}", taskId);
                }
            }
        });
        var status = organizationJournal.status("anime", taskId);
        return status != null ? status : new OrganizationRecoveryJournal.RecoveryStatus(
                "anime", taskId, "organization_recovery", "QUEUED", 0, 0L, null);
    }

    private void requireAutoBangumiTask(AnimeMagnetIngestTask task) {
        if (!"AUTOBANGUMI".equals(task.getSourceType()))
            throw new BusinessException(ErrorCode.CONFLICT, "仅支持 AutoBangumi 单集原任务整理续接", HttpStatus.CONFLICT);
    }

    private void requireEpisodeRecoveryEvidence(AnimeMagnetIngestTask task) {
        requireAutoBangumiTask(task);
        var receipt = bridgeReceipts.find(task.getId());
        if (!("FAILED".equals(task.getStatus()) || "INTERRUPTED".equals(task.getStatus())
                || "ORGANIZING".equals(task.getStatus()) && "strm_delivery".equals(task.getStage()))
                || receipt == null || !task.getId().equals(receipt.taskId())
                || !StringUtils.hasText(task.getMagnetHash()) || !task.getMagnetHash().equalsIgnoreCase(receipt.btih())
                || !Integer.valueOf(receipt.tmdbId()).equals(task.getTmdbId())
                || !Integer.valueOf(receipt.seasonNumber()).equals(task.getSeasonNumber())
                || receipt.rawEpisode() < 1 || receipt.expectedEpisode() < 1
                || (long) receipt.rawEpisode() + receipt.episodeOffset() != receipt.expectedEpisode()
                || !StringUtils.hasText(task.getSavePath()) || !StringUtils.hasText(task.getTempPath()))
            throw new BusinessException(ErrorCode.CONFLICT, "原任务状态或单集接收凭据不匹配，禁止续接整理", HttpStatus.CONFLICT);
        boolean completed = taskLogMapper.selectCount(new LambdaQueryWrapper<AnimeMagnetIngestTaskLog>()
                .eq(AnimeMagnetIngestTaskLog::getTaskId, task.getId())
                .eq(AnimeMagnetIngestTaskLog::getStage, "organizing")
                .eq(AnimeMagnetIngestTaskLog::getMessage, "离线下载完成，开始整理文件")) > 0;
        if (completed) return;
        String upstream = task.getOpenlistTaskId();
        if ("INTERRUPTED".equals(task.getStatus()) && upstream != null && upstream.startsWith("pat:")
                && task.getErrorMessage() != null && task.getErrorMessage().contains("[OFFLINE_UNRESOLVED]")
                && task.getTempPath().equals(openListClient.joinPath(task.getSavePath(), "autobangumi-" + task.getId()))) {
            var snapshot = openListClient.offlineTaskInfo(upstream);
            if (snapshot != null && upstream.equals(snapshot.id()) && Integer.valueOf(2).equals(snapshot.state())
                    && "PHASE_TYPE_COMPLETE".equals(snapshot.status()) && Integer.valueOf(100).equals(snapshot.progress())) {
                // 只读核实原下载，落下完成凭据后仍由原任务的整理队列接管。
                writeLog(task.getId(), "INFO", "organizing", "离线下载完成，开始整理文件", "重启后已核实原云端任务完成");
                return;
            }
        }
        throw new BusinessException(ErrorCode.CONFLICT, "缺少原任务下载完成证据，禁止续接整理", HttpStatus.CONFLICT);
    }


    /** Single-release planner: no unknown-file deletion, no season recursion, no destination overwrite. */
    private OrganizeResult organizeEpisodeFiles(AnimeMagnetIngestTask task) {
        var receipt = bridgeReceipts.find(task.getId());
        if (receipt == null) throw new IllegalStateException("Missing bridge receipt; files retained");
        String save = openListClient.normalizePath(task.getSavePath());
        String temp = openListClient.normalizePath(task.getTempPath());
        if (!temp.equals(openListClient.joinPath(save, "autobangumi-" + UUID.fromString(task.getId()))))
            throw new IllegalStateException("Bridge task isolation mismatch; files retained");
        // PAT 创建的单集目录可能尚未同步到 CD2/WebDAV 缓存，有界退避等待目录与文件可见。
        List<OpenListFileInfo> files = awaitStagedFiles(save, temp);
        for (var file : files) {
            String path = openListClient.normalizePath(file.path());
            if (!(path.equals(temp) || path.startsWith(temp + "/")) || path.contains("/../") || path.endsWith("/..")
                    || file.name() == null || file.name().contains("/") || file.name().contains("\\"))
                throw new IllegalStateException("File outside isolated task directory; files retained");
        }
        var videos = files.stream().filter(file -> renameService.isVideo(file.name())).toList();
        if (videos.size() != 1) throw new IllegalStateException("Expected exactly one video; all files retained");
        var video = videos.get(0);
        var renamed = renameService.renameRegularEpisode(video.name(), task.getTitle(), task.getSeasonNumber(), receipt.episodeOffset())
                .filter(value -> value.episodeNumber() == receipt.expectedEpisode())
                .orElseThrow(() -> new IllegalStateException("Unrecognized or unexpected episode; all files retained"));
        var manifest = plannedVideo(save, renamed.fileName(), video);
        Set<String> occupied = openListClient.listFiles(save).stream().map(file -> file.name().toLowerCase(Locale.ROOT))
                .collect(java.util.stream.Collectors.toSet());
        if (occupied.contains(renamed.fileName().toLowerCase(Locale.ROOT)))
            throw new IllegalStateException("Episode destination already exists; files retained, replacement disabled");
        List<RenameOperation> renames = new ArrayList<>();
        List<MoveOperation> moves = new ArrayList<>();
        Set<String> expected = new HashSet<>();
        addEpisodeOperation(video, renamed.fileName(), save, renames, moves, expected);
        var subtitleQuality = new MovieSeriesFileRenameService();
        for (var file : files) {
            if (!renameService.isSubtitle(file.name())) continue;
            var detected = renameService.renameRegularEpisode(file.name(), task.getTitle(), task.getSeasonNumber(), receipt.episodeOffset());
            if (detected.isEmpty() || detected.get().episodeNumber() != receipt.expectedEpisode()
                    || StringUtils.hasText(subtitleQuality.qualityFull(file.name()))) continue;
            var target = SubtitleFilenamePlanner.automaticName(renamed.fileName().substring(0, renamed.fileName().lastIndexOf('.')),
                    file.path() + "/" + file.name());
            if (target.isEmpty() || occupied.contains(target.get().toLowerCase(Locale.ROOT))
                    || expected.stream().anyMatch(name -> name.equalsIgnoreCase(target.get()))) continue;
            if (!file.name().equals(target.get()) && openListClient.listFiles(file.path()).stream()
                    .anyMatch(sibling -> sibling.name().equalsIgnoreCase(target.get()))) continue;
            addEpisodeOperation(file, target.get(), save, renames, moves, expected);
        }
        var protectedSources = files.stream().map(file -> openListClient.joinPath(file.path(), file.name()))
                .collect(java.util.stream.Collectors.toSet());
        var plan = new LibraryOrganizationPlan(save, renames, moves, List.of(), expected, Set.of(temp))
                .preservingSourceFiles(protectedSources);
        var evidence = new OrganizationRecoveryJournal.FrozenTaskEvidence(task.getTitle(), task.getName(), null,
                task.getTmdbId(), task.getSeasonNumber(), task.getReleaseTitle(),
                "original_file=" + video.name() + ", original_stage=" + task.getStage()
                        + ", original_error=" + task.getErrorMessage(), task.getStatus());
        updateTask(task.getId(), "ORGANIZING", "organization_recovery", null, null, null);
        organizationJournal.organize("anime", task.getId(), plan, expected.size(), files.size() - expected.size(),
                1, task.getTmdbId(), task.getSeasonNumber(), task.getMagnetHash(),
                evidence);
        organizationJournal.refreshAfterOrganization("anime", task.getId());
        return new OrganizeResult(expected.size(), files.size() - expected.size(), List.of(manifest));
    }

    private void addEpisodeOperation(OpenListFileInfo file, String name, String save, List<RenameOperation> renames,
            List<MoveOperation> moves, Set<String> expected) {
        if (!file.name().equals(name)) {
            if (openListClient.listFiles(file.path()).stream().anyMatch(sibling -> sibling.name().equalsIgnoreCase(name)))
                throw new IllegalStateException("Rename destination exists; files retained");
            renames.add(new RenameOperation(openListClient.joinPath(file.path(), file.name()), name));
        }
        moves.add(new MoveOperation(openListClient.joinPath(file.path(), name), save));
        expected.add(name);
    }

    @Autowired
    @org.springframework.context.annotation.Lazy
    private AnimeFollowService animeFollow;

    private AnimeMagnetIngestTaskResponse insertTask(
            User user,
            AnimeTaskSeed seed,
            ReleaseIngestMetadata releaseMetadata,
            TaskRetryReference retryReference,
            AnimeSeasonPack.Verified pack
    ) {
        String taskId = UUID.randomUUID().toString();
        boolean staged = manualEnabled();
        if (staged && seed.tmdbId() != null)
            mediaLibraryPresenceService.requireManualDestination("ANIME", seed.tmdbId(), seed.seasonNumber(), seed.savePath());
        String tempPath = staged ? manualPaths.media(taskId, "ANIME", seed.savePath()) : seed.savePath();
        String evidence = null;
        if (staged) {
            var target = ReleaseTarget.of(seed.title(), seed.name(), seed.nameCn(), null, seed.seasonNumber(), null);
            evidence = pack == null ? submissionSafety.checkManualSeries(seed.tmdbId(), seed.magnet(), target, releaseMetadata)
                    : submissionSafety.checkAnimePack(seed.tmdbId(), seed.magnet(), target, pack);
        }
        userActionQuotaService.consumeDailyContentCreate(user, UserActionType.MAGNET_INGEST_CREATE);

        AnimeMagnetIngestTask task = new AnimeMagnetIngestTask();
        task.setId(taskId);
        task.setStatus("PENDING");
        task.setStage("created");
        task.setMagnet(seed.magnet());
        task.setMagnetHash(seed.magnetHash());
        task.setBgmId(seed.bgmId());
        task.setBgmUrl(seed.bgmUrl());
        task.setTmdbId(seed.tmdbId());
        task.setTitle(seed.title());
        task.setNameCn(seed.nameCn());
        task.setName(seed.name());
        task.setSeasonNumber(seed.seasonNumber());
        applyReleaseMetadata(task, releaseMetadata);
        task.setSavePath(seed.savePath());
        task.setTempPath(tempPath);
        task.setAttemptGroupId(retryReference == null ? taskId : retryReference.attemptGroupId());
        if (retryReference != null) {
            task.setRetryOfTaskType(retryReference.taskType());
            task.setRetryOfTaskId(retryReference.taskId());
        }
        task.setCreatedByUserId(user.getId());
        task.setOrganizedCount(0);
        task.setSkippedCount(0);
        task.setCreatedAt(LocalDateTime.now());
        task.setUpdatedAt(task.getCreatedAt());
        if (staged) task.setTmdbSeconds(submissionSafety.cachedTiming(task.getTmdbId(), task.getSeasonNumber()));
        taskMapper.insert(task);
        AnimeMagnetIngestTaskResponse response = toResponse(task);
        try {
            writeLog(taskId, "INFO", "created", "已创建动漫整季磁力任务", "savePath=" + seed.savePath());
            if (staged) writeLog(taskId, "INFO", "submission_safety", "提交前安全检查通过", evidence);
            log.info(
                    "Created anime magnet ingest task taskId={} userId={} tmdbId={} bgmId={} magnetHash={} savePath={}",
                    taskId,
                    user.getId(),
                    task.getTmdbId(),
                    task.getBgmId(),
                    seed.magnetHash(),
                    seed.savePath()
            );

            executorService.submit(() -> runTask(taskId));
            taskNotifier.animeStarted(task);
            return response;
        } catch (RuntimeException exception) {
            removeTaskAfterCreationFailure(taskId, exception);
            throw exception;
        }
    }

    private void applyReleaseMetadata(AnimeMagnetIngestTask task, ReleaseIngestMetadata metadata) {
        ReleaseIngestMetadata effectiveMetadata = metadata == null ? ReleaseIngestMetadata.manual() : metadata;
        List<String> resolutionTags = effectiveMetadata.resolutionTags() == null
                ? List.of()
                : effectiveMetadata.resolutionTags();
        task.setSourceType(trimToNull(effectiveMetadata.sourceType()));
        task.setReleaseTitle(trimToNull(effectiveMetadata.releaseTitle()));
        task.setReleaseIndexer(trimToNull(effectiveMetadata.releaseIndexer()));
        task.setReleaseSize(effectiveMetadata.releaseSize());
        task.setReleaseIndexerId(effectiveMetadata.releaseIndexerId());
        task.setReleaseGuid(trimToNull(effectiveMetadata.releaseGuid()));
        task.setResolutionTags(serializeTags(resolutionTags));
        task.setQualityTag(resolutionTags.stream().findFirst().map(this::trimToNull).orElse(null));
        task.setDynamicRangeTags(serializeTags(effectiveMetadata.dynamicRangeTags()));
    }

    private String serializeTags(List<String> tags) {
        if (tags == null || tags.isEmpty()) {
            return null;
        }
        String serialized = tags.stream()
                .map(this::trimToNull)
                .filter(StringUtils::hasText)
                .distinct()
                .collect(java.util.stream.Collectors.joining(","));
        return StringUtils.hasText(serialized) ? serialized : null;
    }

    /**
     * 返回最近创建的导入任务列表。
     *
     * 当前接口面向工作台概览，固定返回最近 20 条，后续需要分页时再扩大契约。
     */
    public AnimeMagnetIngestTaskListResponse listTasks() {
        User user = authService.requireCurrentUser();
        LambdaQueryWrapper<AnimeMagnetIngestTask> queryWrapper = new LambdaQueryWrapper<AnimeMagnetIngestTask>()
                .and(query -> query
                        .eq(AnimeMagnetIngestTask::getSourceType, "MANUAL_MAGNET")
                        .or()
                        .isNull(AnimeMagnetIngestTask::getSourceType))
                .orderByDesc(AnimeMagnetIngestTask::getCreatedAt)
                .last("LIMIT 20");
        if (!isAdmin(user)) {
            queryWrapper.eq(AnimeMagnetIngestTask::getCreatedByUserId, user.getId());
        }

        List<AnimeMagnetIngestTaskResponse> items = taskMapper.selectList(queryWrapper)
                .stream()
                .map(this::toResponse)
                .toList();
        return new AnimeMagnetIngestTaskListResponse(items, items.size());
    }

    /**
     * 获取导入任务详情；任务不存在时返回 404 语义的业务错误。
     */
    public AnimeMagnetIngestTaskResponse getTask(String taskId) {
        User user = authService.requireCurrentUser();
        return toResponse(getAccessibleTask(taskId, user));
    }

    /**
     * 获取导入任务日志；先校验任务存在，避免无效 id 被解释成空日志。
     */
    public AnimeMagnetIngestTaskLogListResponse getTaskLogs(String taskId) {
        User user = authService.requireCurrentUser();
        getAccessibleTask(taskId, user);
        List<AnimeMagnetIngestTaskLogResponse> items = taskLogMapper.selectList(new LambdaQueryWrapper<AnimeMagnetIngestTaskLog>()
                        .eq(AnimeMagnetIngestTaskLog::getTaskId, taskId)
                        .orderByAsc(AnimeMagnetIngestTaskLog::getId))
                .stream()
                .map(this::toLogResponse)
                .toList();
        return new AnimeMagnetIngestTaskLogListResponse(items, items.size());
    }

    private void runTask(String taskId) {
        try (var timing = IngestStageTiming.task("anime", taskId)) {
            AnimeMagnetIngestTask task = getExistingTask(taskId);
            boolean staged = manualPaths != null && manualPaths.staged(taskId, task.getTempPath());
            boolean bridge = "AUTOBANGUMI".equals(task.getSourceType());
            if (staged && task.getTmdbSeconds() == null)
                submissionSafety.supplementTiming(task.getTmdbId(), task.getSeasonNumber(), seconds ->
                        taskMapper.update(new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<AnimeMagnetIngestTask>()
                                .eq(AnimeMagnetIngestTask::getId, taskId)
                                .isNull(AnimeMagnetIngestTask::getTmdbSeconds)
                                .set(AnimeMagnetIngestTask::getTmdbSeconds, seconds)));
            boolean follow = bridge && (task.getReleaseGuid() == null || !task.getReleaseGuid().startsWith("anime-backfill:"));
            offlineScheduler.scheduleTask(task.getStatus(), task.getOpenlistTaskId(),
                    bridge ? task.getTempPath() : task.getSavePath(), task.getMagnetHash(),
                    follow ? openListProperties.getAutobangumiFollowTimeout() : openListProperties.getOfflineTimeout(),
                    openListProperties.getPollInterval(),
                    new OfflineIngestScheduler.Download() {
                        public OfflineIngestScheduler.ReplacementTarget replacementTarget(OpenListClient.OfflineDirectory directory) {
                            return staged ? new OfflineIngestScheduler.ReplacementTarget(task.getTmdbId(),
                                    task.getSeasonNumber(), task.getSavePath(), directory) : null;
                        }
                        public void prepare() {
                            if (staged) organizationJournal.prepareManual("anime", taskId, task.getTempPath(), task.getSavePath(), "ANIME");
                            else prepareDownloadRoot(task);
                            markSubmitted(task);
                        }
                        public String submit() {
                            return openListClient.addOfflineDownload(task.getTempPath(), task.getMagnet());
                        }
                        public void submitted(String id) { markDownloading(taskId, id); }
                        public void recoverSubmittedCheckpoint(String id) {
                            updateTask(taskId, "DOWNLOADING", "downloading", id, null, null);
                        }
                        public void progress(OpenListOfflineTaskInfo snapshot) { refreshTaskUpdatedAt(taskId); }
                        public void organize(String id) {
                            if (!staged) safeDeleteOpenListTask(taskId, id);
                            markOrganizing(taskId, id, task.getTempPath());
                            if (staged) {
                                var evidence = taskLogMapper.selectList(new LambdaQueryWrapper<AnimeMagnetIngestTaskLog>()
                                        .eq(AnimeMagnetIngestTaskLog::getTaskId, taskId)
                                        .eq(AnimeMagnetIngestTaskLog::getStage, "submission_safety"))
                                        .stream().map(AnimeMagnetIngestTaskLog::getDetail).filter(java.util.Objects::nonNull)
                                        .findFirst().orElse("");
                                organizationJournal.startManual("anime", taskId, task.getMagnetHash(), task.getCreatedByUserId(),
                                        task.getTempPath(), task.getSavePath(), new ManualIngestPlanner.Input("ANIME", task.getTmdbId(),
                                                task.getTitle(), task.getName(), null, task.getSeasonNumber(), task.getReleaseTitle(), evidence,
                                                TmdbTiming.decode(getExistingTask(taskId).getTmdbSeconds())));
                                return;
                            }
                            OrganizeResult result = "AUTOBANGUMI".equals(task.getSourceType())
                                    ? organizeEpisodeFiles(getExistingTask(taskId)) : organizeFiles(getExistingTask(taskId));
                            if (result.organizedCount() < 1) {
                                markNoOrganizedFiles(taskId, id, result);
                                return;
                            }
                            if ("AUTOBANGUMI".equals(task.getSourceType())) return; // 单集由整理日志负责刷新与终验
                            if (openListClient.usesPat(task.getSavePath())) {
                                updateTask(taskId, "ORGANIZING", "organization_recovery", id, result, null);
                                organizationJournal.refreshAfterOrganization("anime", taskId);
                            } else enqueueDelivery(task, id, result);
                        }
                        public void failed(RuntimeException failure) { markFailed(taskId, safeMessage(failure)); }
                        public void stage(String message) { writeLog(taskId, "INFO", OfflineIngestScheduler.logStage(message), message, null); }
                    });
        } catch (Exception exception) {
            log.warn("Anime magnet ingest scheduling failed id={}", taskId, exception);
            markFailed(taskId, safeMessage(exception));
        }
    }

    private void prepareDownloadRoot(AnimeMagnetIngestTask task) {
        String downloadPath = "AUTOBANGUMI".equals(task.getSourceType()) ? task.getTempPath() : task.getSavePath();
        writeLog(task.getId(), "INFO", "created", "正在准备 OpenList 保存目录", task.getSavePath());
        var binding = targetRegistry.bindingForPath("ANIME", task.getSavePath());
        if (binding.isPresent()) {
            openListClient.ensureDirectoryReady(downloadPath, binding.get().rootPath());
        } else {
            openListClient.ensureDirectoryHierarchy(downloadPath);
        }
        writeLog(task.getId(), "INFO", "created", "OpenList 保存目录准备完成", task.getSavePath());
    }

    private void markSubmitted(AnimeMagnetIngestTask task) {
        updateTask(task.getId(), "SUBMITTED", "submitted", null, null, null);
        writeLog(task.getId(), "INFO", "submitted", "正在提交 OpenList 离线下载", task.getTempPath());
    }

    private void markDownloading(String taskId, String openListTaskId) {
        updateTask(taskId, "DOWNLOADING", "downloading", openListTaskId, null, null);
        writeLog(taskId, "INFO", "downloading", "OpenList 离线任务已创建", openListTaskId);
    }

    private void markOrganizing(String taskId, String openListTaskId, String tempPath) {
        updateTask(taskId, "ORGANIZING", "organizing", openListTaskId, null, null);
        writeLog(taskId, "INFO", "organizing", "离线下载完成，开始整理文件", tempPath);
    }

    private void markNoOrganizedFiles(String taskId, String openListTaskId, OrganizeResult result) {
        writeLog(taskId, "ERROR", "failed", "没有识别到可入库的视频文件", null);
        updateTask(taskId, "FAILED", "failed", openListTaskId, result, "没有识别到可入库的视频文件");
    }

    private void markSucceeded(AnimeMagnetIngestTask task, String openListTaskId, OrganizeResult result) {
        String taskId = task.getId();
        writeLog(taskId, "INFO", "succeeded", "任务完成", "organized=" + result.organizedCount() + ", skipped=" + result.skippedCount());
        updateTask(taskId, "SUCCEEDED", "succeeded", openListTaskId, result, null);
        log.info(
                "Anime magnet ingest task succeeded taskId={} openListTaskId={} organized={} skipped={}",
                taskId,
                openListTaskId,
                result.organizedCount(),
                result.skippedCount()
        );
        taskNotifier.animeCompleted(task);
    }

    private StrmDeliveryService.Video plannedVideo(String directory, String name, OpenListFileInfo source) {
        if (source.size() == null || source.size() <= 0)
            throw new OpenListClientException("交付清单缺少有效视频字节数，保留源文件: " + source.path() + "/" + source.name());
        return new StrmDeliveryService.Video(openListClient.joinPath(directory, name), source.size());
    }

    private void enqueueDelivery(AnimeMagnetIngestTask task, String upstreamId, OrganizeResult result) {
        try {
            if (result.videos().isEmpty()) throw new IllegalStateException("本次整理视频清单为空，禁止交付");
            Set<String> paths = new HashSet<>();
            String parent = openListClient.normalizePath(task.getSavePath());
            for (var video : result.videos()) {
                int separator = video.path().lastIndexOf('/');
                if (separator < 0 || video.bytes() <= 0 || !renameService.isVideo(video.path().substring(separator + 1))
                        || !parent.equals(openListClient.normalizePath(video.path().substring(0, separator)))
                        || !paths.add(video.path()))
                    throw new IllegalStateException("本次整理视频清单路径或字节数无效，禁止交付");
            }
            strmDeliveryService.enqueueAndCheckpoint("ANIME", task.getSavePath(), result.videos(), new StrmDeliveryService.Completion(
                    "anime", task.getId(), "SUCCEEDED", result.organizedCount(), result.skippedCount()),
                    () -> updateTask(task.getId(), "ORGANIZING", "strm_delivery", upstreamId, result, null));
        } catch (RuntimeException failure) {
            failDelivery(task.getId(), safeMessage(failure));
        }
    }

    private boolean awaitingDelivery(AnimeMagnetIngestTask task) {
        return task != null && Set.of("strm_delivery", "organization_recovery", "interrupted").contains(task.getStage())
                && ("ORGANIZING".equals(task.getStatus()) || "INTERRUPTED".equals(task.getStatus()));
    }
    @EventListener
    public synchronized void onStrmDelivered(StrmDeliveryService.Delivered event) {
        var completion = event.completion();
        if (!"anime".equals(completion.type()) || !"SUCCEEDED".equals(completion.terminalStatus())) return;
        var task = taskMapper.selectById(completion.taskId());
        if (awaitingDelivery(task)) markSucceeded(task, task.getOpenlistTaskId(),
                new OrganizeResult(completion.organized(), completion.skipped(), List.of()));
    }

    @EventListener
    public synchronized void onStrmDeliveryFailed(StrmDeliveryService.Failed event) {
        var completion = event.completion();
        if (!"anime".equals(completion.type())) return;
        var task = taskMapper.selectById(completion.taskId());
        if (awaitingDelivery(task)) failDelivery(task.getId(), event.reason());
    }

    private void failDelivery(String taskId, String reason) {
        String message = "STRM 交付失败；正式文件已保留，请恢复交付，无需重新下载: " + reason;
        updateTask(taskId, "FAILED", "delivery_failed", null, null, message);
        writeLog(taskId, "ERROR", "delivery_failed", message, null);
    }

    private void markFailed(String taskId, String errorMessage) {
        writeLog(taskId, "ERROR", "failed", "任务失败", errorMessage);
        updateTask(taskId, "FAILED", "failed", null, null, errorMessage);
    }


    private void writeOfflineProgressLog(String taskId, String openListTaskId, OpenListOfflineTaskInfo taskInfo) {
        writeLog(
                taskId,
                "INFO",
                "downloading",
                offlineProgressMessage(taskInfo.progress()),
                offlineProgressDetail(openListTaskId, taskInfo)
        );
        refreshTaskUpdatedAt(taskId);
    }

    private String offlineProgressMessage(Integer progress) {
        if (progress == null) {
            return "OpenList 离线下载进行中";
        }
        return "OpenList 离线下载进度 " + progress + "%";
    }

    private String offlineProgressDetail(String openListTaskId, OpenListOfflineTaskInfo taskInfo) {
        List<String> details = new ArrayList<>();
        if (taskInfo.progress() != null) {
            details.add("progress=" + taskInfo.progress());
        }
        if (StringUtils.hasText(taskInfo.status())) {
            details.add("status=" + taskInfo.status().trim());
        }
        if (taskInfo.totalBytes() != null && taskInfo.totalBytes() > 0) {
            details.add("totalBytes=" + taskInfo.totalBytes());
        }
        if (taskInfo.state() != null) {
            details.add("state=" + taskInfo.state());
        }
        if (StringUtils.hasText(taskInfo.error())) {
            details.add("error=" + taskInfo.error().trim());
        }
        details.add("openListTaskId=" + openListTaskId);
        return String.join(", ", details);
    }

    /** 视频沿用既有安全筛选；字幕不因未知、无法匹配或重名而删除。 */
    private OrganizeResult organizeFiles(AnimeMagnetIngestTask task) {
        writeLog(task.getId(), "INFO", "organizing", "正在扫描临时目录并生成整理计划", task.getTempPath());
        AnimeOrganizeSelection selection = selectAnimeOrganizeFiles(task);
        List<OpenListFileInfo> files = selection.files();
        // 目标目录已有文件优先保留，重复导入或补集时不能覆盖媒体库中已整理的剧集。
        Set<String> targetNames = openListClient.listFiles(task.getSavePath()).stream()
                .map(OpenListFileInfo::name)
                .collect(HashSet::new, HashSet::add, HashSet::addAll);

        // OpenList 的重命名、移动和删除都依赖父目录参数，整理计划需要保留源目录上下文。
        Map<String, Map<String, String>> renameByDir = new HashMap<>();
        Map<String, List<String>> moveByDir = new HashMap<>();
        Map<String, List<String>> deleteByDir = new LinkedHashMap<>(selection.contentToDeleteByDir());
        int skipped = 0;
        int organized = 0;
        List<StrmDeliveryService.Video> videos = new ArrayList<>();
        // 本次整理计划内的目标文件名必须唯一，避免同一批文件识别成同一集后互相覆盖。
        Set<String> plannedTargetNames = new HashSet<>();
        String savePath = openListClient.normalizePath(task.getSavePath());

        Map<Integer, String> videoNames = new HashMap<>();
        for (OpenListFileInfo file : files) {
            if (renameService.isSubtitle(file.name())) continue;
            String filePath = openListClient.normalizePath(file.path());
            Optional<AnimeEpisodeRenameService.RenameResult> rename = renameService.rename(
                    file.name(),
                    task.getTitle(),
                    task.getSeasonNumber(),
                    DEFAULT_OFFSET
            );
            if (rename.isEmpty()) {
                skipped++;
                writeLog(task.getId(), "WARN", "organizing", "跳过无法识别的文件", file.path() + "/" + file.name());
                deleteByDir.computeIfAbsent(file.path(), ignored -> new ArrayList<>()).add(file.name());
                continue;
            }

            String targetName = rename.get().fileName();
            videoNames.putIfAbsent(rename.get().episodeNumber(), targetName);
            if (filePath.equals(savePath) && file.name().equals(targetName)) {
                plannedTargetNames.add(targetName);
                videos.add(plannedVideo(savePath, targetName, file));
                organized++;
                continue;
            }

            if (targetNames.contains(targetName) || plannedTargetNames.contains(targetName)) {
                skipped++;
                writeLog(task.getId(), "WARN", "organizing", "目标文件已存在或重复，删除当前文件", file.path() + "/" + file.name());
                deleteByDir.computeIfAbsent(file.path(), ignored -> new ArrayList<>()).add(file.name());
                continue;
            }

            if (!file.name().equals(targetName)) {
                renameByDir.computeIfAbsent(file.path(), ignored -> new HashMap<>()).put(file.name(), targetName);
            }
            if (!filePath.equals(savePath)) {
                moveByDir.computeIfAbsent(file.path(), ignored -> new ArrayList<>()).add(targetName);
            }
            plannedTargetNames.add(targetName);
            videos.add(plannedVideo(savePath, targetName, file));
            organized++;
        }

        Set<String> subtitlePaths = new LinkedHashSet<>();
        MovieSeriesFileRenameService subtitleQuality = new MovieSeriesFileRenameService();
        for (OpenListFileInfo file : openListClient.findFiles(task.getTempPath())) {
            if (!renameService.isSubtitle(file.name())) continue;
            subtitlePaths.add(openListClient.joinPath(file.path(), file.name()));
            Optional<AnimeEpisodeRenameService.RenameResult> detected = renameService.rename(
                    file.name(), task.getTitle(), task.getSeasonNumber(), DEFAULT_OFFSET);
            String videoName = detected.map(value -> videoNames.get(value.episodeNumber())).orElse(null);
            String declaredQuality = subtitleQuality.qualityFull(file.name());
            Optional<String> target = videoName == null || StringUtils.hasText(declaredQuality) ? Optional.empty()
                    : SubtitleFilenamePlanner.automaticName(videoName.substring(0, videoName.lastIndexOf('.')),
                            file.path() + "/" + file.name());
            if (target.isEmpty() || targetNames.contains(target.get()) || plannedTargetNames.contains(target.get())
                    || (!file.name().equals(target.get()) && openListClient.listFiles(file.path()).stream()
                            .anyMatch(sibling -> sibling.name().equalsIgnoreCase(target.get())))) {
                writeLog(task.getId(), "INFO", "organizing", "保留字幕原名及目录", file.path() + "/" + file.name());
                continue;
            }
            if (!file.name().equals(target.get())) {
                renameByDir.computeIfAbsent(file.path(), ignored -> new HashMap<>()).put(file.name(), target.get());
            }
            if (!openListClient.normalizePath(file.path()).equals(savePath)) {
                moveByDir.computeIfAbsent(file.path(), ignored -> new ArrayList<>()).add(target.get());
            }
            plannedTargetNames.add(target.get());
            organized++;
        }

        int renameCount = countRenameOperations(renameByDir);
        int moveCount = countFileOperations(moveByDir);
        int deleteCount = countFileOperations(deleteByDir);
        writeLog(
                task.getId(),
                "INFO",
                "organizing",
                "整理计划已生成",
                "rename=" + renameCount + ", move=" + moveCount + ", delete=" + deleteCount
                        + ", organized=" + organized + ", skipped=" + skipped
        );

        LibraryOrganizationPlan organizationPlan = LibraryOrganizationPlan.fromGroupedOperations(
                task.getSavePath(),
                renameByDir,
                moveByDir,
                deleteByDir,
                plannedTargetNames,
                selection.skippedDirectoryPaths()
        ).preservingSourceFiles(subtitlePaths);
        if (openListClient.usesPat(task.getSavePath())) {
            var evidence = new OrganizationRecoveryJournal.FrozenTaskEvidence(task.getTitle(), task.getName(), null,
                    task.getTmdbId(), task.getSeasonNumber(), task.getReleaseTitle(), null, task.getStatus());
            updateTask(task.getId(), "ORGANIZING", "organization_recovery", null, null, null);
            organizationJournal.organize("anime", task.getId(), organizationPlan, organized, skipped,
                    videos.size(), task.getTmdbId(), task.getSeasonNumber(), task.getMagnetHash(), evidence);
        } else {
            animeLibraryOrganizer.organize(organizationPlan,
                    (message, detail) -> writeLog(task.getId(), "INFO", "organizing", message, detail));
        }
        return new OrganizeResult(organized, skipped, List.copyOf(videos));
    }

    private List<OpenListFileInfo> awaitStagedFiles(String save, String temp) {
        return awaitStaged(save, () -> openListClient.findFiles(temp, true));
    }

    private List<OpenListFileInfo> awaitStagedChildren(String save, String rootPath) {
        return awaitStaged(save, () -> openListClient.listFiles(rootPath, true));
    }

    private List<OpenListFileInfo> awaitStaged(String save, java.util.function.Supplier<List<OpenListFileInfo>> loader) {
        for (int attempt = 0; ; attempt++) {
            try {
                openListClient.listFiles(save, true);
                List<OpenListFileInfo> files = loader.get();
                if (!files.isEmpty() || attempt >= stagingVisibilityDelaysMs.length) {
                    return files;
                }
            } catch (com.medianexus.orchestrator.integration.clouddrive.CloudDrive2ClientException missing) {
                if (missing.getStatusCode() != io.grpc.Status.Code.NOT_FOUND
                        || attempt >= stagingVisibilityDelaysMs.length) {
                    throw missing;
                }
            }
            sleepStagingVisibility(stagingVisibilityDelaysMs[attempt]);
        }
    }

    private void sleepStagingVisibility(long delayMs) {
        if (delayMs <= 0L) {
            return;
        }
        try {
            Thread.sleep(delayMs);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for staged files", interrupted);
        }
    }

    private AnimeOrganizeSelection selectAnimeOrganizeFiles(AnimeMagnetIngestTask task) {
        String rootPath = openListClient.normalizePath(task.getTempPath());
        List<OpenListFileInfo> rootChildren = openListClient.usesPat(task.getSavePath())
                ? awaitStagedChildren(openListClient.normalizePath(task.getSavePath()), rootPath)
                : openListClient.listFiles(rootPath);
        List<OpenListFileInfo> rootFiles = directFiles(rootChildren);
        List<OpenListFileInfo> rootDirectories = directDirectories(rootChildren);
        Map<String, List<String>> contentToDeleteByDir = new LinkedHashMap<>();
        Set<String> skippedDirectoryPaths = new LinkedHashSet<>();

        if (hasRecognizableAnimeVideo(rootFiles, task)) {
            addContentToDelete(contentToDeleteByDir, rootPath, rootDirectories.stream().map(OpenListFileInfo::name).toList());
            addSkippedDirectories(skippedDirectoryPaths, rootPath, rootDirectories);
            return new AnimeOrganizeSelection(rootFiles, contentToDeleteByDir, skippedDirectoryPaths);
        }

        addContentToDelete(
                contentToDeleteByDir,
                rootPath,
                rootDirectories.stream()
                        .filter(directory -> isKnownAnimeAuxiliaryDirectory(directory.name()))
                        .map(OpenListFileInfo::name)
                        .toList()
        );
        addSkippedDirectories(
                skippedDirectoryPaths,
                rootPath,
                rootDirectories.stream()
                        .filter(directory -> isKnownAnimeAuxiliaryDirectory(directory.name()))
                        .toList()
        );

        List<OpenListFileInfo> selectedFiles = new ArrayList<>();
        List<String> rootLooseFiles = rootFiles.stream().map(OpenListFileInfo::name).toList();
        List<String> rootDirectoriesWithoutMedia = new ArrayList<>();
        for (OpenListFileInfo directory : rootDirectories) {
            if (isKnownAnimeAuxiliaryDirectory(directory.name())) {
                continue;
            }
            String directoryPath = openListClient.joinPath(rootPath, directory.name());
            List<OpenListFileInfo> children = openListClient.listFiles(directoryPath);
            List<OpenListFileInfo> files = directFiles(children);
            List<OpenListFileInfo> directories = directDirectories(children);
            if (hasRecognizableAnimeVideo(files, task)) {
                selectedFiles.addAll(files);
                addContentToDelete(contentToDeleteByDir, directoryPath, directories.stream().map(OpenListFileInfo::name).toList());
                addSkippedDirectories(skippedDirectoryPaths, directoryPath, directories);
            } else {
                rootDirectoriesWithoutMedia.add(directory.name());
            }
        }

        if (!selectedFiles.isEmpty()) {
            addContentToDelete(contentToDeleteByDir, rootPath, rootLooseFiles);
            addContentToDelete(contentToDeleteByDir, rootPath, rootDirectoriesWithoutMedia);
            addSkippedDirectories(
                    skippedDirectoryPaths,
                    rootPath,
                    rootDirectories.stream()
                            .filter(directory -> rootDirectoriesWithoutMedia.contains(directory.name()))
                            .toList()
            );
        }
        return new AnimeOrganizeSelection(selectedFiles, contentToDeleteByDir, skippedDirectoryPaths);
    }

    private List<OpenListFileInfo> directFiles(List<OpenListFileInfo> children) {
        return children.stream()
                .filter(child -> !Boolean.TRUE.equals(child.isDir()))
                .toList();
    }

    private List<OpenListFileInfo> directDirectories(List<OpenListFileInfo> children) {
        return children.stream()
                .filter(child -> Boolean.TRUE.equals(child.isDir()))
                .toList();
    }

    private boolean hasRecognizableAnimeVideo(List<OpenListFileInfo> files, AnimeMagnetIngestTask task) {
        return files.stream().anyMatch(file -> renameService.isVideo(file.name())
                && renameService.rename(file.name(), task.getTitle(), task.getSeasonNumber(), DEFAULT_OFFSET).isPresent());
    }

    private void addContentToDelete(Map<String, List<String>> contentToDeleteByDir, String sourceDir, List<String> names) {
        if (names.isEmpty()) {
            return;
        }
        contentToDeleteByDir.computeIfAbsent(sourceDir, ignored -> new ArrayList<>()).addAll(names);
    }

    private void addSkippedDirectories(Set<String> skippedDirectoryPaths, String parentPath, List<OpenListFileInfo> directories) {
        for (OpenListFileInfo directory : directories) {
            skippedDirectoryPaths.add(openListClient.normalizePath(openListClient.joinPath(parentPath, directory.name())));
        }
    }

    private boolean isKnownAnimeAuxiliaryDirectory(String name) {
        String normalized = name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
        return KNOWN_ANIME_AUXILIARY_DIRECTORY_NAMES.contains(normalized);
    }

    private int countRenameOperations(Map<String, Map<String, String>> renameByDir) {
        return renameByDir.values().stream()
                .mapToInt(Map::size)
                .sum();
    }

    private int countFileOperations(Map<String, List<String>> namesByDir) {
        return namesByDir.values().stream()
                .mapToInt(List::size)
                .sum();
    }


    private void safeDeleteOpenListTask(String taskId, String openListTaskId) {
        try {
            openListClient.deleteOfflineTask(openListTaskId);
        } catch (RuntimeException exception) {
            // 离线任务记录清理失败不影响文件整理结果，保留 WARN 日志供人工回收。
            writeLog(taskId, "WARN", "downloading", "删除 OpenList 离线任务记录失败，继续后续整理", null);
        }
    }

    private AnimeMagnetIngestTask getExistingTask(String taskId) {
        AnimeMagnetIngestTask task = taskMapper.selectById(taskId);
        if (task == null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "任务不存在", HttpStatus.NOT_FOUND);
        }
        return task;
    }

    private AnimeMagnetIngestTask getAccessibleTask(String taskId, User user) {
        AnimeMagnetIngestTask task = getExistingTask(taskId);
        if (!canAccessTask(user, task)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "任务不存在", HttpStatus.NOT_FOUND);
        }
        return task;
    }

    private boolean canAccessTask(User user, AnimeMagnetIngestTask task) {
        if (isAdmin(user)) {
            return true;
        }
        return task.getCreatedByUserId() != null && task.getCreatedByUserId().equals(user.getId());
    }

    private boolean isAdmin(User user) {
        return user != null && ADMIN_ROLE.equalsIgnoreCase(user.getRole());
    }

    private void updateTask(
            String taskId,
            String status,
            String stage,
            String openListTaskId,
            OrganizeResult result,
            String errorMessage
    ) {
        var failedTask = "FAILED".equals(status) ? taskMapper.selectById(taskId) : null;
        LambdaUpdateWrapper<AnimeMagnetIngestTask> updateWrapper = new LambdaUpdateWrapper<AnimeMagnetIngestTask>()
                .eq(AnimeMagnetIngestTask::getId, taskId)
                .set(AnimeMagnetIngestTask::getStatus, status)
                .set(AnimeMagnetIngestTask::getStage, stage);
        if (openListTaskId != null) {
            updateWrapper.set(AnimeMagnetIngestTask::getOpenlistTaskId, openListTaskId);
        }
        if (result != null) {
            updateWrapper
                    .set(AnimeMagnetIngestTask::getOrganizedCount, result.organizedCount())
                    .set(AnimeMagnetIngestTask::getSkippedCount, result.skippedCount());
        }
        if (errorMessage != null) {
            updateWrapper.set(AnimeMagnetIngestTask::getErrorMessage, truncate(errorMessage, 1000));
        }
        if ("SUCCEEDED".equals(status)) updateWrapper.set(AnimeMagnetIngestTask::getErrorMessage, null);
        if (List.of("SUCCEEDED", "PARTIAL_SUCCESS", "FAILED", "INTERRUPTED").contains(status)) {
            updateWrapper.set(AnimeMagnetIngestTask::getFinishedAt, LocalDateTime.now());
        }
        int updated = taskMapper.update(updateWrapper);
        if (("submitted".equals(stage) || "downloading".equals(stage) || "organizing".equals(stage)
                || "strm_delivery".equals(stage) || "organization_recovery".equals(stage)
                || "succeeded".equals(stage) || "delivery_failed".equals(stage)) && updated != 1)
            throw new IllegalStateException("动漫任务检查点未持久化");
        if (failedTask != null) {
            taskNotifier.failed("anime", taskId, failedTask.getCreatedByUserId(), failedTask.getTitle(), failedTask.getStage(), errorMessage);
        }
    }

    private void removeTaskAfterCreationFailure(String taskId, RuntimeException cause) {
        try {
            taskLogMapper.delete(new LambdaQueryWrapper<AnimeMagnetIngestTaskLog>()
                    .eq(AnimeMagnetIngestTaskLog::getTaskId, taskId));
        } catch (RuntimeException cleanupException) {
            cause.addSuppressed(cleanupException);
        }
        try {
            taskMapper.deleteById(taskId);
        } catch (RuntimeException cleanupException) {
            cause.addSuppressed(cleanupException);
        }
    }

    private void writeLog(String taskId, String level, String stage, String message, String detail) {
        AnimeMagnetIngestTaskLog taskLog = new AnimeMagnetIngestTaskLog();
        taskLog.setTaskId(taskId);
        taskLog.setLevel(level);
        taskLog.setStage(stage);
        taskLog.setMessage(message);
        taskLog.setDetail(detail);
        taskLogMapper.insert(taskLog);
    }

    private void refreshTaskUpdatedAt(String taskId) {
        LambdaUpdateWrapper<AnimeMagnetIngestTask> updateWrapper = new LambdaUpdateWrapper<AnimeMagnetIngestTask>()
                .eq(AnimeMagnetIngestTask::getId, taskId)
                .set(AnimeMagnetIngestTask::getUpdatedAt, LocalDateTime.now());
        taskMapper.update(updateWrapper);
    }

    private AnimeMagnetIngestTaskResponse toResponse(AnimeMagnetIngestTask task) {
        return new AnimeMagnetIngestTaskResponse(
                task.getId(),
                task.getCreatedByUserId(),
                task.getStatus(),
                task.getStage(),
                task.getBgmId(),
                task.getTitle(),
                task.getNameCn(),
                task.getName(),
                task.getSeasonNumber(),
                task.getMagnetHash(),
                task.getSavePath(),
                task.getTempPath(),
                task.getOrganizedCount(),
                task.getSkippedCount(),
                task.getErrorMessage(),
                task.getCreatedAt(),
                task.getUpdatedAt(),
                task.getFinishedAt()
        );
    }

    private AnimeMagnetIngestTaskLogResponse toLogResponse(AnimeMagnetIngestTaskLog taskLog) {
        return new AnimeMagnetIngestTaskLogResponse(
                taskLog.getId(),
                taskLog.getTaskId(),
                taskLog.getLevel(),
                taskLog.getStage(),
                taskLog.getMessage(),
                taskLog.getDetail(),
                taskLog.getCreatedAt()
        );
    }

    private void validateCreateRequest(AnimeMagnetIngestTaskCreateRequest request) {
        if (request == null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "请求不能为空");
        }
        if (!request.magnet().trim().toLowerCase(Locale.ROOT).startsWith("magnet:?")) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "请输入有效 magnet 链接");
        }
        extractMagnetHash(request.magnet());
        if (!StringUtils.hasText(preferredTitle(request))) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "动漫标题不能为空");
        }
    }

    private String extractMagnetHash(String magnet) {
        Matcher matcher = MAGNET_HASH_PATTERN.matcher(magnet);
        if (!matcher.find()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "magnet 缺少 btih hash");
        }
        return matcher.group(1).toLowerCase(Locale.ROOT);
    }

    private String preferredTitle(AnimeMagnetIngestTaskCreateRequest request) {
        if (StringUtils.hasText(request.title())) {
            return request.title().trim();
        }
        if (StringUtils.hasText(request.nameCn())) {
            return request.nameCn().trim();
        }
        return StringUtils.hasText(request.name()) ? request.name().trim() : "";
    }

    private String animeFolderTitle(AnimeMagnetIngestTaskCreateRequest request, String fallbackTitle) {
        if (StringUtils.hasText(request.nameCn())) {
            return request.nameCn().trim();
        }
        if (StringUtils.hasText(request.title())) {
            return request.title().trim();
        }
        return fallbackTitle;
    }

    private String renderAnimePath(String title, Integer season) {
        String template = targetRegistry.creationAnimeTemplate(openListProperties.getAnimePathTemplate());
        String folderTitle = sanitizePathSegment(title);
        String path = replaceTemplateValue(template, "themoviedbName", folderTitle);
        path = replaceTemplateValue(path, "title", folderTitle);
        path = replaceTemplateValue(path, "season", String.valueOf(season));
        path = replaceTemplateValue(path, "seasonFormat", String.format("%02d", season));
        return openListClient.normalizePath(path);
    }

    private String sanitizePathSegment(String value) {
        String trimmed = trimToNull(value);
        if (!StringUtils.hasText(trimmed)) {
            return "";
        }
        return trimmed.replaceAll("[\\\\/:*?\"<>|]+", " ")
                .replaceAll("\\s+", " ")
                .trim();
    }

    private String trimToNull(String value) {
        return StringUtils.hasText(value) ? value.trim() : null;
    }

    private String replaceTemplateValue(String template, String key, String value) {
        return template
                .replace("{" + key + "}", value)
                .replace("${" + key + "}", value);
    }

    private String safeMessage(Exception exception) {
        String message = exception.getMessage();
        return StringUtils.hasText(message) ? truncate(message, 1000) : "任务执行失败";
    }

    private String truncate(String value, int maxLength) {
        if (value == null || value.length() <= maxLength) {
            return value;
        }
        return value.substring(0, maxLength);
    }


    private record OrganizeResult(int organizedCount, int skippedCount, List<StrmDeliveryService.Video> videos) {
    }

    private record AnimeOrganizeSelection(
            List<OpenListFileInfo> files,
            Map<String, List<String>> contentToDeleteByDir,
            Set<String> skippedDirectoryPaths
    ) {
    }

    private record AnimeTaskSeed(
            String magnet,
            String magnetHash,
            String bgmId,
            String bgmUrl,
            Integer tmdbId,
            String title,
            String nameCn,
            String name,
            Integer seasonNumber,
            String savePath
    ) {
    }

    private static class WorkerThreadFactory implements ThreadFactory {
        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable);
            thread.setName("anime-magnet-ingest-worker");
            thread.setDaemon(true);
            return thread;
        }
    }
}
