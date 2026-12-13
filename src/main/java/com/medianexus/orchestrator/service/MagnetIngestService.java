package com.medianexus.orchestrator.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import com.medianexus.orchestrator.config.OpenListProperties;
import com.medianexus.orchestrator.dto.magnet.request.MovieMagnetIngestRequest;
import com.medianexus.orchestrator.dto.magnet.request.SeriesMagnetIngestRequest;
import com.medianexus.orchestrator.dto.magnet.response.MagnetIngestNodeStatusResponse;
import com.medianexus.orchestrator.dto.magnet.response.MovieMagnetIngestTaskListResponse;
import com.medianexus.orchestrator.dto.magnet.response.MovieMagnetIngestTaskLogListResponse;
import com.medianexus.orchestrator.dto.magnet.response.MovieMagnetIngestTaskLogResponse;
import com.medianexus.orchestrator.dto.magnet.response.MovieMagnetIngestTaskResponse;
import com.medianexus.orchestrator.dto.magnet.response.SeriesMagnetIngestTaskListResponse;
import com.medianexus.orchestrator.dto.magnet.response.SeriesMagnetIngestTaskLogListResponse;
import com.medianexus.orchestrator.dto.magnet.response.SeriesMagnetIngestTaskLogResponse;
import com.medianexus.orchestrator.dto.magnet.response.SeriesMagnetIngestTaskResponse;
import com.medianexus.orchestrator.integration.openlist.OpenListClient;
import com.medianexus.orchestrator.integration.openlist.OpenListClientException;
import com.medianexus.orchestrator.integration.openlist.OpenListDirectoryPrepareException;
import com.medianexus.orchestrator.integration.openlist.OpenListFileInfo;
import com.medianexus.orchestrator.integration.openlist.OpenListOfflineTaskInfo;
import com.medianexus.orchestrator.integration.openlist.OpenListStorageStatus;
import com.medianexus.orchestrator.mapper.MovieMagnetIngestTaskLogMapper;
import com.medianexus.orchestrator.mapper.MovieMagnetIngestTaskMapper;
import com.medianexus.orchestrator.mapper.SeriesMagnetIngestTaskLogMapper;
import com.medianexus.orchestrator.mapper.SeriesMagnetIngestTaskMapper;
import com.medianexus.orchestrator.model.MovieMagnetIngestTask;
import com.medianexus.orchestrator.model.MovieMagnetIngestTaskLog;
import com.medianexus.orchestrator.model.SeriesMagnetIngestTask;
import com.medianexus.orchestrator.model.SeriesMagnetIngestTaskLog;
import com.medianexus.orchestrator.model.User;
import com.medianexus.orchestrator.model.UserActionType;
import com.medianexus.orchestrator.service.organization.LibraryOrganizer;
import com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan;
import com.medianexus.orchestrator.service.settings.targets.IngestTargetRegistry;
import java.time.LocalDateTime;
import java.time.Year;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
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

@Service
public class MagnetIngestService {

    private static final Logger log = LoggerFactory.getLogger(MagnetIngestService.class);
    private static final Pattern MAGNET_HASH_PATTERN =
            Pattern.compile("xt=urn:btih:([a-zA-Z0-9]+)", Pattern.CASE_INSENSITIVE);
    private static final List<String> ACTIVE_STATUSES = List.of("PENDING", "SUBMITTED", "DOWNLOADING", "ORGANIZING");
    private static final List<String> UNFINISHED_STATUSES = List.of("SUBMITTED", "DOWNLOADING", "ORGANIZING");
    private static final List<String> TERMINAL_STATUSES = List.of("SUCCEEDED", "PARTIAL_SUCCESS", "FAILED", "INTERRUPTED");
    private static final int FIRST_MOVIE_YEAR = 1888;
    private static final int OPENLIST_ORGANIZE_BATCH_SIZE = 10;
    private static final String ADMIN_ROLE = "ADMIN";
    private static final String SERIES_PRODUCT_TYPE = "SERIES";
    private static final String ANIME_PRODUCT_TYPE = "ANIME";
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

    private final IngestTargetRegistry targetRegistry;
    private final MovieMagnetIngestTaskMapper movieTaskMapper;
    private final MovieMagnetIngestTaskLogMapper movieTaskLogMapper;
    private final SeriesMagnetIngestTaskMapper seriesTaskMapper;
    private final SeriesMagnetIngestTaskLogMapper seriesTaskLogMapper;
    private final OpenListClient openListClient;
    private final OpenListProperties openListProperties;
    private final MovieSeriesFileRenameService renameService;
    private final LibraryOrganizer animeLibraryOrganizer;
    private final LibraryOrganizer movieLibraryOrganizer;
    private final LibraryOrganizer seriesLibraryOrganizer;
    private final AuthService authService;
    private final UserActionQuotaService userActionQuotaService;
    private final AutoSymlinkRefreshService autoSymlinkRefreshService;
    private final MediaLibraryPresenceService mediaLibraryPresenceService;
    private final IngestTaskNotifier taskNotifier;
    private final ExecutorService executorService;
    private boolean pendingRestartRestored;
    @Autowired
    private OfflineIngestScheduler offlineScheduler;
    @Autowired
    private ReleaseSubmissionSafety submissionSafety;
    @Autowired
    private ManualIngestPaths manualPaths;

    private boolean manualEnabled() { return manualPaths != null && manualPaths.enabled(); }
    private boolean staged(String id, String temp) { return manualPaths != null && manualPaths.staged(id, temp); }

    @Autowired
    private OrganizationRecoveryJournal organizationJournal;

    @Autowired
    private StrmDeliveryService strmDeliveryService;

    @Autowired
    public MagnetIngestService(
            MovieMagnetIngestTaskMapper movieTaskMapper,
            MovieMagnetIngestTaskLogMapper movieTaskLogMapper,
            SeriesMagnetIngestTaskMapper seriesTaskMapper,
            SeriesMagnetIngestTaskLogMapper seriesTaskLogMapper,
            OpenListClient openListClient,
            OpenListProperties openListProperties,
            MovieSeriesFileRenameService renameService,
            @Qualifier("animeLibraryOrganizer") LibraryOrganizer animeLibraryOrganizer,
            @Qualifier("movieLibraryOrganizer") LibraryOrganizer movieLibraryOrganizer,
            @Qualifier("seriesLibraryOrganizer") LibraryOrganizer seriesLibraryOrganizer,
            AuthService authService,
            UserActionQuotaService userActionQuotaService,
            AutoSymlinkRefreshService autoSymlinkRefreshService,
            MediaLibraryPresenceService mediaLibraryPresenceService,
            IngestTargetRegistry targetRegistry,
            IngestTaskNotifier taskNotifier
    ) {
        this(movieTaskMapper, movieTaskLogMapper, seriesTaskMapper, seriesTaskLogMapper,
                openListClient, openListProperties, renameService, animeLibraryOrganizer, movieLibraryOrganizer,
                seriesLibraryOrganizer, authService, userActionQuotaService, autoSymlinkRefreshService,
                mediaLibraryPresenceService, targetRegistry,
                new java.util.concurrent.ThreadPoolExecutor(1, 1, 0L, java.util.concurrent.TimeUnit.MILLISECONDS,
                        new java.util.concurrent.ArrayBlockingQueue<>(128), new WorkerThreadFactory()), taskNotifier);
    }

    MagnetIngestService(
            MovieMagnetIngestTaskMapper movieTaskMapper,
            MovieMagnetIngestTaskLogMapper movieTaskLogMapper,
            SeriesMagnetIngestTaskMapper seriesTaskMapper,
            SeriesMagnetIngestTaskLogMapper seriesTaskLogMapper,
            OpenListClient openListClient,
            OpenListProperties openListProperties,
            MovieSeriesFileRenameService renameService,
            LibraryOrganizer animeLibraryOrganizer,
            LibraryOrganizer movieLibraryOrganizer,
            LibraryOrganizer seriesLibraryOrganizer,
            AuthService authService,
            UserActionQuotaService userActionQuotaService,
            AutoSymlinkRefreshService autoSymlinkRefreshService,
            MediaLibraryPresenceService mediaLibraryPresenceService,
            IngestTargetRegistry targetRegistry,
            ExecutorService executorService,
            IngestTaskNotifier taskNotifier
    ) {
        this.targetRegistry = targetRegistry;
        this.movieTaskMapper = movieTaskMapper;
        this.movieTaskLogMapper = movieTaskLogMapper;
        this.seriesTaskMapper = seriesTaskMapper;
        this.seriesTaskLogMapper = seriesTaskLogMapper;
        this.openListClient = openListClient;
        this.openListProperties = openListProperties;
        this.renameService = renameService;
        this.animeLibraryOrganizer = animeLibraryOrganizer;
        this.movieLibraryOrganizer = movieLibraryOrganizer;
        this.seriesLibraryOrganizer = seriesLibraryOrganizer;
        this.authService = authService;
        this.userActionQuotaService = userActionQuotaService;
        this.autoSymlinkRefreshService = autoSymlinkRefreshService;
        this.mediaLibraryPresenceService = mediaLibraryPresenceService;
        this.taskNotifier = taskNotifier;
        this.executorService = executorService;
    }

    MagnetIngestService(
            MovieMagnetIngestTaskMapper movieTaskMapper,
            MovieMagnetIngestTaskLogMapper movieTaskLogMapper,
            SeriesMagnetIngestTaskMapper seriesTaskMapper,
            SeriesMagnetIngestTaskLogMapper seriesTaskLogMapper,
            OpenListClient openListClient,
            OpenListProperties openListProperties,
            MovieSeriesFileRenameService renameService,
            LibraryOrganizer libraryOrganizer,
            AuthService authService,
            UserActionQuotaService userActionQuotaService,
            AutoSymlinkRefreshService autoSymlinkRefreshService,
            MediaLibraryPresenceService mediaLibraryPresenceService,
            IngestTargetRegistry targetRegistry,
            IngestTaskNotifier taskNotifier
    ) {
        this(
                movieTaskMapper,
                movieTaskLogMapper,
                seriesTaskMapper,
                seriesTaskLogMapper,
                openListClient,
                openListProperties,
                renameService,
                libraryOrganizer,
                libraryOrganizer,
                libraryOrganizer,
                authService,
                userActionQuotaService,
                autoSymlinkRefreshService,
                mediaLibraryPresenceService,
                targetRegistry,
                taskNotifier
        );
    }

    @EventListener(ApplicationReadyEvent.class)
    @org.springframework.core.annotation.Order(0)
    public void markUnfinishedTasksInterrupted() {
        retainRestartOrganizations();
        reconcileStoppedRestartTasks();
        for (var task : movieTaskMapper.selectList(new LambdaQueryWrapper<MovieMagnetIngestTask>()
                .in(MovieMagnetIngestTask::getStatus, List.of("SUBMITTED", "DOWNLOADING"))
                .or().like(MovieMagnetIngestTask::getErrorMessage, "OFFLINE_UNRESOLVED"))) {
            if (!OfflineIngestScheduler.uncertainRestartWrite(task.getStatus(), task.getErrorMessage())) continue;
            offlineScheduler.retainRestartClaim("movie:" + task.getId(), task.getSavePath(), task.getMagnetHash());
        }
        for (var task : seriesTaskMapper.selectList(new LambdaQueryWrapper<SeriesMagnetIngestTask>()
                .in(SeriesMagnetIngestTask::getStatus, List.of("SUBMITTED", "DOWNLOADING"))
                .or().like(SeriesMagnetIngestTask::getErrorMessage, "OFFLINE_UNRESOLVED"))) {
            if (!OfflineIngestScheduler.uncertainRestartWrite(task.getStatus(), task.getErrorMessage())) continue;
            offlineScheduler.retainRestartClaim("series:" + task.getId(), task.getSavePath(), task.getMagnetHash());
        }
        int movieInterruptedCount = movieTaskMapper.update(new LambdaUpdateWrapper<MovieMagnetIngestTask>()
                .in(MovieMagnetIngestTask::getStatus, UNFINISHED_STATUSES)
                .apply(ManualIngestPaths.EXCLUDE_RESUMABLE)
                .and(query -> query.isNull(MovieMagnetIngestTask::getStage).or().ne(MovieMagnetIngestTask::getStage, "strm_delivery"))
                .setSql(OfflineIngestScheduler.RESTART_INTERRUPTION_ERROR)
                .set(MovieMagnetIngestTask::getStatus, "INTERRUPTED")
                .set(MovieMagnetIngestTask::getStage, "interrupted")
                .set(MovieMagnetIngestTask::getFinishedAt, LocalDateTime.now()));
        int seriesInterruptedCount = seriesTaskMapper.update(new LambdaUpdateWrapper<SeriesMagnetIngestTask>()
                .in(SeriesMagnetIngestTask::getStatus, UNFINISHED_STATUSES)
                .apply(ManualIngestPaths.EXCLUDE_RESUMABLE)
                .and(query -> query.isNull(SeriesMagnetIngestTask::getStage).or().ne(SeriesMagnetIngestTask::getStage, "strm_delivery"))
                .setSql(OfflineIngestScheduler.RESTART_INTERRUPTION_ERROR)
                .set(SeriesMagnetIngestTask::getStatus, "INTERRUPTED")
                .set(SeriesMagnetIngestTask::getStage, "interrupted")
                .set(SeriesMagnetIngestTask::getFinishedAt, LocalDateTime.now()));
        if (movieInterruptedCount > 0 || seriesInterruptedCount > 0) {
            log.info(
                    "Marked unfinished movie/series magnet ingest tasks interrupted movieCount={} seriesCount={}",
                    movieInterruptedCount,
                    seriesInterruptedCount
            );
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    @org.springframework.core.annotation.Order(org.springframework.core.Ordered.LOWEST_PRECEDENCE)
    public synchronized void restorePendingRestartTasks() {
        if (pendingRestartRestored) return;
        pendingRestartRestored = true;
        restoreManualDownloads();
        for (var task : movieTaskMapper.selectList(new LambdaQueryWrapper<MovieMagnetIngestTask>()
                .eq(MovieMagnetIngestTask::getStatus, "PENDING").isNull(MovieMagnetIngestTask::getOpenlistTaskId)
                .isNull(MovieMagnetIngestTask::getErrorMessage).orderByAsc(MovieMagnetIngestTask::getCreatedAt))) {
            if (!"PENDING".equals(task.getStatus()) || task.getOpenlistTaskId() != null || task.getErrorMessage() != null) continue;
            executorService.submit(() -> resumePendingMovie(task));
        }
        for (var task : seriesTaskMapper.selectList(new LambdaQueryWrapper<SeriesMagnetIngestTask>()
                .eq(SeriesMagnetIngestTask::getStatus, "PENDING").isNull(SeriesMagnetIngestTask::getOpenlistTaskId)
                .isNull(SeriesMagnetIngestTask::getErrorMessage).orderByAsc(SeriesMagnetIngestTask::getCreatedAt))) {
            if (!"PENDING".equals(task.getStatus()) || task.getOpenlistTaskId() != null || task.getErrorMessage() != null) continue;
            executorService.submit(() -> resumePendingSeries(task));
        }
    }

    private void restoreManualDownloads() {
        if (manualPaths == null) return;
        for (var task : movieTaskMapper.selectList(new LambdaQueryWrapper<MovieMagnetIngestTask>()
                .in(MovieMagnetIngestTask::getStatus, List.of("DOWNLOADING", "ORGANIZING")))) {
            if (!staged(task.getId(), task.getTempPath()) || organizationJournal.status("movie", task.getId()) != null) continue;
            offlineScheduler.retainRestartClaim("movie:" + task.getId(), task.getSavePath(), task.getMagnetHash());
            executorService.submit(() -> runMovieTask(task.getId()));
        }
        for (var task : seriesTaskMapper.selectList(new LambdaQueryWrapper<SeriesMagnetIngestTask>()
                .in(SeriesMagnetIngestTask::getStatus, List.of("DOWNLOADING", "ORGANIZING")))) {
            if (!staged(task.getId(), task.getTempPath()) || organizationJournal.status("series", task.getId()) != null) continue;
            offlineScheduler.retainRestartClaim("series:" + task.getId(), task.getSavePath(), task.getMagnetHash());
            executorService.submit(() -> runSeriesTask(task.getId()));
        }
    }

    private void resumePendingMovie(MovieMagnetIngestTask task) {
        if (staged(task.getId(), task.getTempPath())) {
            if (organizationJournal.status("movie", task.getId()) == null) runMovieTask(task.getId());
            return;
        }
        try {
            var presence = mediaLibraryPresenceService.checkForAutomation(new BgmWishlistTaskGateway.Target(
                    "MOVIE", task.getTmdbId(), null, task.getTitle(), task.getOriginalTitle(), task.getYear()));
            if (!presence.checkAvailable() || presence.exists()) throw new IllegalStateException("恢复前在库检查不可用或已有目标，保留原任务");
            var metadata = new ReleaseIngestMetadata(task.getSourceType(), task.getReleaseTitle(), task.getReleaseIndexer(),
                    task.getReleaseSize(), task.getReleaseIndexerId(), task.getReleaseGuid(), List.of(), List.of());
            String evidence = submissionSafety.checkMovie(task.getTmdbId(), task.getMagnet(),
                    ReleaseTarget.of(task.getTitle(), task.getOriginalTitle(), null, task.getYear(), null, null), metadata);
            writeMovieLog(task.getId(), "INFO", "restart_revalidated", "原排队任务已重新核验，沿用任务 ID", evidence);
            runMovieTask(task.getId());
        } catch (RuntimeException failure) {
            writeMovieLog(task.getId(), "WARN", "restart_waiting", "原排队任务复核未通过，未提交下载", safeMessage(failure));
        }
    }

    private void resumePendingSeries(SeriesMagnetIngestTask task) {
        if (staged(task.getId(), task.getTempPath())) {
            if (organizationJournal.status("series", task.getId()) == null) runSeriesTask(task.getId());
            return;
        }
        try {
            var presence = mediaLibraryPresenceService.checkForAutomation(new BgmWishlistTaskGateway.Target(
                    "SERIES", task.getTmdbId(), task.getSeasonNumber(), task.getTitle(), task.getOriginalTitle(), null));
            if (!presence.checkAvailable() || presence.exists()) throw new IllegalStateException("恢复前在库检查不可用或已有目标，保留原任务");
            var metadata = new ReleaseIngestMetadata(task.getSourceType(), task.getReleaseTitle(), task.getReleaseIndexer(),
                    task.getReleaseSize(), task.getReleaseIndexerId(), task.getReleaseGuid(), List.of(), List.of());
            String evidence = submissionSafety.checkSeries(task.getTmdbId(), task.getMagnet(),
                    ReleaseTarget.of(task.getTitle(), task.getOriginalTitle(), null, null, task.getSeasonNumber(), null), metadata);
            writeSeriesLog(task.getId(), "INFO", "restart_revalidated", "原排队任务已重新核验，沿用任务 ID", evidence);
            runSeriesTask(task.getId());
        } catch (RuntimeException failure) {
            writeSeriesLog(task.getId(), "WARN", "restart_waiting", "原排队任务复核未通过，未提交下载", safeMessage(failure));
        }
    }

    /** Organization cannot be replayed after process loss; retain its directory/hash exclusions, not a download slot. */
    private void retainRestartOrganizations() {
        for (var task : movieTaskMapper.selectList(new LambdaQueryWrapper<MovieMagnetIngestTask>()
                .eq(MovieMagnetIngestTask::getStatus, "ORGANIZING")
                .or().like(MovieMagnetIngestTask::getErrorMessage, "ORGANIZATION_UNRESOLVED"))) {
            if ("strm_delivery".equals(task.getStage()) || staged(task.getId(), task.getTempPath())) continue;
            if (!"ORGANIZING".equals(task.getStatus()) && (task.getErrorMessage() == null
                    || !task.getErrorMessage().contains("ORGANIZATION_UNRESOLVED"))) continue;
            if (organizationJournal == null || organizationJournal.status("movie", task.getId()) == null)
                offlineScheduler.retainOrganizationRecovery("movie:" + task.getId(), task.getSavePath(), task.getMagnetHash());
            if (!"ORGANIZING".equals(task.getStatus())) continue;
            movieTaskMapper.update(new LambdaUpdateWrapper<MovieMagnetIngestTask>()
                    .eq(MovieMagnetIngestTask::getId, task.getId())
                    .set(MovieMagnetIngestTask::getStatus, "INTERRUPTED")
                    .set(MovieMagnetIngestTask::getErrorMessage, "[ORGANIZATION_UNRESOLVED] 服务重启；保留整理目录/hash，未重放下载或文件写入"));
        }
        for (var task : seriesTaskMapper.selectList(new LambdaQueryWrapper<SeriesMagnetIngestTask>()
                .eq(SeriesMagnetIngestTask::getStatus, "ORGANIZING")
                .or().like(SeriesMagnetIngestTask::getErrorMessage, "ORGANIZATION_UNRESOLVED"))) {
            if ("strm_delivery".equals(task.getStage()) || staged(task.getId(), task.getTempPath())) continue;
            if (!"ORGANIZING".equals(task.getStatus()) && (task.getErrorMessage() == null
                    || !task.getErrorMessage().contains("ORGANIZATION_UNRESOLVED"))) continue;
            if (organizationJournal == null || organizationJournal.status("series", task.getId()) == null)
                offlineScheduler.retainOrganizationRecovery("series:" + task.getId(), task.getSavePath(), task.getMagnetHash());
            if (!"ORGANIZING".equals(task.getStatus())) continue;
            seriesTaskMapper.update(new LambdaUpdateWrapper<SeriesMagnetIngestTask>()
                    .eq(SeriesMagnetIngestTask::getId, task.getId())
                    .set(SeriesMagnetIngestTask::getStatus, "INTERRUPTED")
                    .set(SeriesMagnetIngestTask::getErrorMessage, "[ORGANIZATION_UNRESOLVED] 服务重启；保留整理目录/hash，未重放下载或文件写入"));
        }
    }

    /** Only a persisted upstream identity with a terminal stop can settle a restart hold. */
    private void reconcileStoppedRestartTasks() {
        for (var task : movieTaskMapper.selectList(new LambdaQueryWrapper<MovieMagnetIngestTask>()
                .in(MovieMagnetIngestTask::getStatus, List.of("INTERRUPTED", "FAILED"))
                .like(MovieMagnetIngestTask::getErrorMessage, "OFFLINE_UNRESOLVED"))) {
            var snapshot = stoppedRestartSnapshot(task.getOpenlistTaskId(), task.getErrorMessage());
            if (snapshot == null) continue;
            if (Integer.valueOf(2).equals(snapshot.state()) && Integer.valueOf(100).equals(snapshot.progress())) {
                offlineScheduler.retainOrganizationRecovery("movie:" + task.getId(), task.getSavePath(), task.getMagnetHash());
                settleMovieCancellation(task.getId(), snapshot);
            } else {
                markMovieFailed(task.getId(), stoppedRestartFailure(snapshot));
            }
        }
        for (var task : seriesTaskMapper.selectList(new LambdaQueryWrapper<SeriesMagnetIngestTask>()
                .in(SeriesMagnetIngestTask::getStatus, List.of("INTERRUPTED", "FAILED"))
                .like(SeriesMagnetIngestTask::getErrorMessage, "OFFLINE_UNRESOLVED"))) {
            var snapshot = stoppedRestartSnapshot(task.getOpenlistTaskId(), task.getErrorMessage());
            if (snapshot == null) continue;
            if (Integer.valueOf(2).equals(snapshot.state()) && Integer.valueOf(100).equals(snapshot.progress())) {
                offlineScheduler.retainOrganizationRecovery("series:" + task.getId(), task.getSavePath(), task.getMagnetHash());
                settleSeriesCancellation(task.getId(), snapshot);
            } else {
                markSeriesFailed(task.getId(), stoppedRestartFailure(snapshot));
            }
        }
    }

    private OpenListOfflineTaskInfo stoppedRestartSnapshot(String upstreamId, String priorError) {
        if (upstreamId == null || upstreamId.isBlank()) return null;
        try {
            var snapshot = openListClient.offlineTaskInfo(upstreamId);
            if (snapshot == null || !upstreamId.equals(snapshot.id())) return null;
            boolean canceledTerminal = priorError != null && (priorError.contains("离线下载超时，取消未确认")
                    || priorError.contains("离线下载超时，取消请求结果未知"))
                    && Integer.valueOf(2).equals(snapshot.state()) && snapshot.progress() != null && snapshot.progress() <= 100;
            if (!(canceledTerminal || Integer.valueOf(4).equals(snapshot.state()) || Integer.valueOf(7).equals(snapshot.state()))) return null;
            return snapshot;
        } catch (RuntimeException failure) {
            log.warn("Restart task remains unresolved; upstream read failed id={}", upstreamId);
            return null;
        }
    }

    private String stoppedRestartFailure(OpenListOfflineTaskInfo snapshot) {
        return "重启后已核实原上游停止；未重试或删除源文件；upstream=" + snapshot.id()
                + "; state=" + snapshot.state() + "; error=" + snapshot.error();
    }

    public MovieMagnetIngestTaskResponse createMovieTask(MovieMagnetIngestRequest request) {
        return createMovieTask(request, ReleaseIngestMetadata.manual().withUnverifiedRisk(request != null && request.acceptUnverifiedRisk()));
    }

    public MovieMagnetIngestTaskResponse createMovieTask(
            MovieMagnetIngestRequest request,
            ReleaseIngestMetadata metadata
    ) {
        User user = authService.requireCurrentUser();
        MovieTaskPlan plan = buildMoviePlan(request);
        if (!manualEnabled()) mediaLibraryPresenceService.requireMovieAbsent(plan.tmdbId());
        ReleaseIngestMetadata releaseMetadata = metadata == null ? ReleaseIngestMetadata.manual() : metadata;

        var replaceable = manualEnabled() ? offlineScheduler.replaceableIds("movie", plan.tmdbId(), null, plan.savePath()) : List.<String>of();
        MovieMagnetIngestTask activeTask = movieTaskMapper.selectOne(new LambdaQueryWrapper<MovieMagnetIngestTask>()
                .eq(MovieMagnetIngestTask::getMagnetHash, plan.magnetHash())
                .in(MovieMagnetIngestTask::getStatus, ACTIVE_STATUSES)
                .notIn(!replaceable.isEmpty(), MovieMagnetIngestTask::getId, replaceable)
                .last("LIMIT 1"));
        if (activeTask != null) {
            if (canAccessMovieTask(user, activeTask)) {
                writeMovieLog(activeTask.getId(), "INFO", activeTask.getStage(), "发现相同 magnet 正在处理，返回已有任务", null);
                return toMovieResponse(activeTask);
            }
            throw badRequest("相同 magnet 正在处理中，请稍后再试");
        }

        return insertMovieTask(user, plan, releaseMetadata, null, manualEnabled());
    }

    /** BGM 已核实目录、状态及在库结果后，以配置成员复用现有任务和额度链路。 */
    MovieMagnetIngestTaskResponse createMovieTaskForOwner(
            MovieMagnetIngestRequest request, ReleaseIngestMetadata metadata, User owner
    ) {
        return createConfirmedMovieTaskForOwner(request, metadata.withUnverifiedRisk(false), owner);
    }

    /** 人工确认许可来自已校验归属的操作；仍完整经过重复检查与共同安全受理。 */
    MovieMagnetIngestTaskResponse createConfirmedMovieTaskForOwner(
            MovieMagnetIngestRequest request, ReleaseIngestMetadata metadata, User owner
    ) {
        MovieTaskPlan plan = buildMoviePlan(request);
        MovieMagnetIngestTask active = movieTaskMapper.selectOne(new LambdaQueryWrapper<MovieMagnetIngestTask>()
                .eq(MovieMagnetIngestTask::getMagnetHash, plan.magnetHash())
                .in(MovieMagnetIngestTask::getStatus, ACTIVE_STATUSES).last("LIMIT 1"));
        if (active != null) {
            throw badRequest("相同 magnet 正在处理中，请稍后再试");
        }
        return insertMovieTask(owner, plan, metadata, null, false);
    }

    SeriesMagnetIngestTaskResponse createAnimeSeasonTaskForOwner(
            SeriesMagnetIngestRequest request, ReleaseIngestMetadata metadata, User owner
    ) {
        return createConfirmedAnimeSeasonTaskForOwner(request, metadata.withUnverifiedRisk(false), owner);
    }

    SeriesMagnetIngestTaskResponse createSeriesTaskForOwner(
            SeriesMagnetIngestRequest request, ReleaseIngestMetadata metadata, User owner
    ) {
        return createConfirmedSeriesTaskForOwner(request, metadata.withUnverifiedRisk(false), owner);
    }

    SeriesMagnetIngestTaskResponse createConfirmedAnimeSeasonTaskForOwner(
            SeriesMagnetIngestRequest request, ReleaseIngestMetadata metadata, User owner
    ) {
        return insertOwnerSeriesTask(buildAnimeSeasonSeriesPlan(request), metadata, owner, ANIME_PRODUCT_TYPE);
    }

    SeriesMagnetIngestTaskResponse createConfirmedSeriesTaskForOwner(
            SeriesMagnetIngestRequest request, ReleaseIngestMetadata metadata, User owner
    ) {
        return insertOwnerSeriesTask(buildSeriesPlan(request), metadata, owner, SERIES_PRODUCT_TYPE);
    }

    private SeriesMagnetIngestTaskResponse insertOwnerSeriesTask(
            SeriesTaskPlan plan, ReleaseIngestMetadata metadata, User owner, String productType
    ) {
        SeriesMagnetIngestTask active = seriesTaskMapper.selectOne(new LambdaQueryWrapper<SeriesMagnetIngestTask>()
                .eq(SeriesMagnetIngestTask::getMagnetHash, plan.magnetHash())
                .in(SeriesMagnetIngestTask::getStatus, ACTIVE_STATUSES).last("LIMIT 1"));
        if (active != null) {
            throw badRequest("相同 magnet 正在处理中，请稍后再试");
        }
        return insertSeriesTask(owner, plan, metadata, productType, null, false);
    }

    public MovieMagnetIngestTaskResponse createMovieRetryTask(
            MovieMagnetIngestTask originalTask,
            String magnet,
            TaskRetryReference retryReference
    ) {
        return createMovieRetryTask(originalTask, magnet, ReleaseIngestMetadata.manual(), retryReference);
    }

    public MovieMagnetIngestTaskResponse createMovieRetryTask(
            MovieMagnetIngestTask originalTask,
            String magnet,
            ReleaseIngestMetadata releaseMetadata,
            TaskRetryReference retryReference
    ) {
        requireDownloadRetryAllowed(originalTask.getStage());
        User user = authService.requireCurrentUser();
        if (!manualEnabled()) mediaLibraryPresenceService.requireMovieAbsent(originalTask.getTmdbId());
        String normalizedMagnet = normalizeMagnet(magnet);
        String magnetHash = extractMagnetHash(normalizedMagnet);
        MovieMagnetIngestTask activeTask = movieTaskMapper.selectOne(new LambdaQueryWrapper<MovieMagnetIngestTask>()
                .eq(MovieMagnetIngestTask::getMagnetHash, magnetHash)
                .in(MovieMagnetIngestTask::getStatus, ACTIVE_STATUSES)
                .last("LIMIT 1"));
        if (activeTask != null) {
            throw badRequest("相同 magnet 正在处理中，请稍后再试");
        }

        MovieTaskPlan plan = new MovieTaskPlan(
                normalizedMagnet,
                magnetHash,
                originalTask.getTitle(),
                trimToNull(originalTask.getOriginalTitle()),
                originalTask.getYear(),
                originalTask.getTmdbId(),
                targetRegistry.rootForExistingPath("MOVIE", originalTask.getSavePath(), cleanConfigValue(openListProperties.getMovieRootPath())),
                originalTask.getSavePath()
        );
        return insertMovieTask(user, plan, releaseMetadata, retryReference, manualEnabled());
    }

    /** A read-only admission check; FAILED alone is never evidence that upstream writes stopped. */
    TaskRetryReference automaticAlternative(String type, String id) {
        if ("MOVIE".equals(type)) {
            var task = movieTaskMapper.selectById(id);
            if (task == null) return null;
            String group = StringUtils.hasText(task.getAttemptGroupId()) ? task.getAttemptGroupId() : id;
            var attempts = movieTaskMapper.selectList(new LambdaQueryWrapper<MovieMagnetIngestTask>()
                    .and(q -> q.eq(MovieMagnetIngestTask::getAttemptGroupId, group).or().eq(MovieMagnetIngestTask::getId, group))
                    .orderByDesc(MovieMagnetIngestTask::getCreatedAt).orderByDesc(MovieMagnetIngestTask::getId));
            if (attempts.isEmpty() || attempts.size() >= 3 || !id.equals(attempts.get(0).getId())) return null;
            for (var attempt : attempts) if (!alternativeStopped("movie", attempt.getId(), attempt.getStatus(),
                    attempt.getErrorMessage(), attempt.getOpenlistTaskId(), attempt.getSavePath(), attempt.getMagnetHash())) return null;
            return new TaskRetryReference(group, type, id);
        }
        if ("SERIES".equals(type)) {
            var task = seriesTaskMapper.selectById(id);
            if (task == null) return null;
            String group = StringUtils.hasText(task.getAttemptGroupId()) ? task.getAttemptGroupId() : id;
            var attempts = seriesTaskMapper.selectList(new LambdaQueryWrapper<SeriesMagnetIngestTask>()
                    .and(q -> q.eq(SeriesMagnetIngestTask::getAttemptGroupId, group).or().eq(SeriesMagnetIngestTask::getId, group))
                    .orderByDesc(SeriesMagnetIngestTask::getCreatedAt).orderByDesc(SeriesMagnetIngestTask::getId));
            if (attempts.isEmpty() || attempts.size() >= 3 || !id.equals(attempts.get(0).getId())) return null;
            for (var attempt : attempts) if (!alternativeStopped("series", attempt.getId(), attempt.getStatus(),
                    attempt.getErrorMessage(), attempt.getOpenlistTaskId(), attempt.getSavePath(), attempt.getMagnetHash())) return null;
            return new TaskRetryReference(group, type, id);
        }
        return null;
    }

    private boolean alternativeStopped(String type, String id, String status, String error, String upstream, String path, String hash) {
        if (!"FAILED".equals(status) || error == null || !StringUtils.hasText(upstream) || !StringUtils.hasText(hash)
                || !error.startsWith("已核实取消后上游停止；")
                || organizationJournal.status(type, id) != null || !offlineScheduler.alternativeReleaseAvailable(path, hash)) return false;
        var snapshot = openListClient.offlineTaskInfo(upstream);
        // Tache cancellation can finish as canceled (4) or done (2) before 100%.
        // Only the durable cancellation checkpoint for this exact observation permits an alternative.
        return snapshot != null && upstream.equals(snapshot.id())
                && (Integer.valueOf(4).equals(snapshot.state()) || Integer.valueOf(2).equals(snapshot.state())
                        && snapshot.progress() != null && snapshot.progress() >= 0 && snapshot.progress() < 100)
                && error.contains("upstream=" + upstream + ";state=" + snapshot.state() + ";progress=" + snapshot.progress());
    }

    MovieMagnetIngestTaskResponse createMovieAlternativeForOwner(String id, String magnet, ReleaseIngestMetadata metadata, User owner) {
        requireAlternativeOwner(owner);
        var reference = automaticAlternative("MOVIE", id);
        if (reference == null) throw badRequest("原任务取消尚未结清或已达尝试上限");
        var original = movieTaskMapper.selectById(id);
        String hash = alternativeHash(magnet);
        var attempts = movieTaskMapper.selectList(new LambdaQueryWrapper<MovieMagnetIngestTask>()
                .and(q -> q.eq(MovieMagnetIngestTask::getAttemptGroupId, reference.attemptGroupId()).or()
                        .eq(MovieMagnetIngestTask::getId, reference.attemptGroupId())));
        if (attempts.stream().anyMatch(task -> hash.equals(alternativeHash(task.getMagnet()))))
            throw badRequest("该 BTIH 已在尝试链中受理");
        requireAutomaticAlternativeAbsent(new BgmWishlistTaskGateway.Target("MOVIE", original.getTmdbId(), null,
                original.getTitle(), original.getOriginalTitle(), original.getYear()));
        requireAlternativePath(original.getSavePath(), hash);
        var plan = new MovieTaskPlan(normalizeMagnet(magnet), hash, original.getTitle(), original.getOriginalTitle(),
                original.getYear(), original.getTmdbId(), targetRegistry.rootForExistingPath("MOVIE", original.getSavePath(),
                cleanConfigValue(openListProperties.getMovieRootPath())), original.getSavePath());
        return insertMovieTask(owner, plan, metadata.withUnverifiedRisk(false), reference, false);
    }

    SeriesMagnetIngestTaskResponse createSeriesAlternativeForOwner(String id, String magnet, ReleaseIngestMetadata metadata, User owner) {
        requireAlternativeOwner(owner);
        var reference = automaticAlternative("SERIES", id);
        if (reference == null) throw badRequest("原任务取消尚未结清或已达尝试上限");
        var original = seriesTaskMapper.selectById(id);
        String hash = alternativeHash(magnet);
        var attempts = seriesTaskMapper.selectList(new LambdaQueryWrapper<SeriesMagnetIngestTask>()
                .and(q -> q.eq(SeriesMagnetIngestTask::getAttemptGroupId, reference.attemptGroupId()).or()
                        .eq(SeriesMagnetIngestTask::getId, reference.attemptGroupId())));
        if (attempts.stream().anyMatch(task -> hash.equals(alternativeHash(task.getMagnet()))))
            throw badRequest("该 BTIH 已在尝试链中受理");
        requireAutomaticAlternativeAbsent(new BgmWishlistTaskGateway.Target("SERIES", original.getTmdbId(), original.getSeasonNumber(),
                original.getTitle(), original.getOriginalTitle(), null));
        requireAlternativePath(original.getSavePath(), hash);
        if (ANIME_PRODUCT_TYPE.equals(original.getTaskProductType())) targetRegistry.bindingForPath("ANIME", original.getSavePath());
        else targetRegistry.rootForExistingPath("TV", original.getSavePath(), cleanConfigValue(openListProperties.getTvRootPath()));
        var plan = new SeriesTaskPlan(normalizeMagnet(magnet), hash, original.getTitle(), original.getOriginalTitle(),
                original.getSeasonNumber(), original.getTmdbId(), original.getSeriesName(), original.getSeasonFolder(), original.getSavePath());
        return insertSeriesTask(owner, plan, metadata.withUnverifiedRisk(false), seriesTaskProductType(original), reference, false);
    }

    private void requireAutomaticAlternativeAbsent(BgmWishlistTaskGateway.Target target) {
        var presence = mediaLibraryPresenceService.checkForAutomation(target);
        if (!presence.checkAvailable() || presence.exists()) throw badRequest("自动替代在库检查不可用或目标已存在");
    }

    private void requireAlternativeOwner(User owner) {
        if (owner == null || owner.getId() == null || !ADMIN_ROLE.equals(owner.getRole()))
            throw badRequest("自动替代发布需要明确的管理员执行身份");
    }

    private String alternativeHash(String magnet) {
        return com.medianexus.orchestrator.integration.pansou.PanSouMagnetIdentity.fromUrl(magnet)
                .orElseThrow(() -> badRequest("磁力缺少唯一有效 BTIH")).btih();
    }

    private void requireAlternativePath(String path, String hash) {
        if (!offlineScheduler.alternativeReleaseAvailable(path, hash)
                || movieTaskMapper.selectCount(new LambdaQueryWrapper<MovieMagnetIngestTask>()
                        .eq(MovieMagnetIngestTask::getMagnetHash, hash).in(MovieMagnetIngestTask::getStatus, ACTIVE_STATUSES)) > 0
                || seriesTaskMapper.selectCount(new LambdaQueryWrapper<SeriesMagnetIngestTask>()
                        .eq(SeriesMagnetIngestTask::getMagnetHash, hash).in(SeriesMagnetIngestTask::getStatus, ACTIVE_STATUSES)) > 0)
            throw badRequest("替代发布目标存在文件或未结清认领，禁止覆盖或自动重放");
        openListClient.requireEmptyAlternativeTarget(path);
    }

    boolean unattemptedAlternative(String type, String id, String magnet) {
        String hash = alternativeHash(magnet);
        if ("MOVIE".equals(type)) {
            var task = movieTaskMapper.selectById(id);
            String group = StringUtils.hasText(task.getAttemptGroupId()) ? task.getAttemptGroupId() : id;
            return movieTaskMapper.selectList(new LambdaQueryWrapper<MovieMagnetIngestTask>()
                    .and(q -> q.eq(MovieMagnetIngestTask::getAttemptGroupId, group).or().eq(MovieMagnetIngestTask::getId, group)))
                    .stream().noneMatch(attempt -> hash.equals(alternativeHash(attempt.getMagnet())));
        }
        var task = seriesTaskMapper.selectById(id);
        String group = StringUtils.hasText(task.getAttemptGroupId()) ? task.getAttemptGroupId() : id;
        return seriesTaskMapper.selectList(new LambdaQueryWrapper<SeriesMagnetIngestTask>()
                .and(q -> q.eq(SeriesMagnetIngestTask::getAttemptGroupId, group).or().eq(SeriesMagnetIngestTask::getId, group)))
                .stream().noneMatch(attempt -> hash.equals(alternativeHash(attempt.getMagnet())));
    }

    private MovieMagnetIngestTaskResponse insertMovieTask(
            User user,
            MovieTaskPlan plan,
            ReleaseIngestMetadata releaseMetadata,
            TaskRetryReference retryReference, boolean staged
    ) {
        var target = ReleaseTarget.of(plan.title(), plan.originalTitle(), null, plan.year(), null, null);
        if (staged) mediaLibraryPresenceService.requireManualDestination("MOVIE", plan.tmdbId(), null, plan.savePath());
        String safetyRecord = staged ? submissionSafety.checkManualMovie(plan.tmdbId(), plan.magnet(), target, releaseMetadata)
                : submissionSafety.checkMovie(plan.tmdbId(), plan.magnet(), target, releaseMetadata);
        String taskId = UUID.randomUUID().toString();
        String tempPath = staged ? manualPaths.media(taskId, "MOVIE", plan.savePath()) : plan.savePath();
        userActionQuotaService.consumeDailyContentCreate(user, UserActionType.MAGNET_INGEST_CREATE);
        LocalDateTime now = LocalDateTime.now();

        MovieMagnetIngestTask task = new MovieMagnetIngestTask();
        task.setId(taskId);
        task.setStatus("PENDING");
        task.setStage("created");
        task.setMagnet(plan.magnet());
        task.setMagnetHash(plan.magnetHash());
        task.setTitle(plan.title());
        task.setOriginalTitle(plan.originalTitle());
        task.setYear(plan.year());
        task.setTmdbId(plan.tmdbId());
        applyReleaseMetadata(task, releaseMetadata);
        task.setSavePath(plan.savePath());
        task.setTempPath(tempPath);
        task.setAttemptGroupId(retryReference == null ? taskId : retryReference.attemptGroupId());
        if (retryReference != null) {
            task.setRetryOfTaskType(retryReference.taskType());
            task.setRetryOfTaskId(retryReference.taskId());
        }
        task.setCreatedByUserId(user.getId());
        task.setOrganizedCount(0);
        task.setSkippedCount(0);
        task.setCreatedAt(now);
        task.setUpdatedAt(now);
        movieTaskMapper.insert(task);
        try (var timing = IngestStageTiming.start("task_insert", "MOVIE", null)) {
            timing.finish("INSERTED", "taskType=MOVIE;taskId=" + taskId + ";task record exists before worker scheduling");
        }
        MovieMagnetIngestTaskResponse response = toMovieResponse(task);
        try {
            writeMovieLog(taskId, "INFO", "created", "已创建电影磁力任务", "savePath=" + plan.savePath());
            writeMovieLog(taskId, "INFO", "submission_safety", "提交前安全检查通过", safetyRecord);
            log.info(
                    "Created movie magnet ingest task taskId={} userId={} magnetHash={} savePath={}",
                    taskId,
                    user.getId(),
                    plan.magnetHash(),
                    plan.savePath()
            );
            executorService.submit(() -> runMovieTask(taskId));
            taskNotifier.movieStarted(task);
            return response;
        } catch (RuntimeException exception) {
            removeMovieTaskAfterCreationFailure(taskId, exception);
            throw exception;
        }
    }

    public SeriesMagnetIngestTaskResponse createSeriesTask(SeriesMagnetIngestRequest request) {
        return createSeriesTask(request, ReleaseIngestMetadata.manual().withUnverifiedRisk(request != null && request.acceptUnverifiedRisk()));
    }

    public SeriesMagnetIngestTaskResponse createSeriesTask(
            SeriesMagnetIngestRequest request,
            ReleaseIngestMetadata metadata
    ) {
        User user = authService.requireCurrentUser();
        SeriesTaskPlan plan = buildSeriesPlan(request);
        if (!manualEnabled()) mediaLibraryPresenceService.requireSeriesSeasonAbsent(plan.tmdbId(), plan.seasonNumber());
        ReleaseIngestMetadata releaseMetadata = metadata == null ? ReleaseIngestMetadata.manual() : metadata;
        return createPlannedSeriesTask(user, plan, releaseMetadata, SERIES_PRODUCT_TYPE);
    }

    public SeriesMagnetIngestTaskResponse createAnimeSeasonSeriesTask(
            SeriesMagnetIngestRequest request,
            ReleaseIngestMetadata metadata
    ) {
        User user = authService.requireCurrentUser();
        SeriesTaskPlan plan = buildAnimeSeasonSeriesPlan(request);
        if (!manualEnabled()) mediaLibraryPresenceService.requireSeriesSeasonAbsent(plan.tmdbId(), plan.seasonNumber());
        ReleaseIngestMetadata releaseMetadata = metadata == null ? ReleaseIngestMetadata.manual() : metadata;
        return createPlannedSeriesTask(user, plan, releaseMetadata, ANIME_PRODUCT_TYPE);
    }

    public SeriesMagnetIngestTaskResponse createSeriesRetryTask(
            SeriesMagnetIngestTask originalTask,
            String magnet,
            TaskRetryReference retryReference
    ) {
        return createSeriesRetryTask(originalTask, magnet, ReleaseIngestMetadata.manual(), retryReference);
    }

    public SeriesMagnetIngestTaskResponse createSeriesRetryTask(
            SeriesMagnetIngestTask originalTask,
            String magnet,
            ReleaseIngestMetadata releaseMetadata,
            TaskRetryReference retryReference
    ) {
        requireDownloadRetryAllowed(originalTask.getStage());
        User user = authService.requireCurrentUser();
        if (!manualEnabled()) mediaLibraryPresenceService.requireSeriesSeasonAbsent(
                originalTask.getTmdbId(),
                originalTask.getSeasonNumber()
        );
        String normalizedMagnet = normalizeMagnet(magnet);
        String magnetHash = extractMagnetHash(normalizedMagnet);
        SeriesMagnetIngestTask activeTask = seriesTaskMapper.selectOne(new LambdaQueryWrapper<SeriesMagnetIngestTask>()
                .eq(SeriesMagnetIngestTask::getMagnetHash, magnetHash)
                .in(SeriesMagnetIngestTask::getStatus, ACTIVE_STATUSES)
                .last("LIMIT 1"));
        if (activeTask != null) {
            throw badRequest("相同 magnet 正在处理中，请稍后再试");
        }

        if (ANIME_PRODUCT_TYPE.equals(originalTask.getTaskProductType())) {
            targetRegistry.bindingForPath("ANIME", originalTask.getSavePath());
        } else {
            targetRegistry.rootForExistingPath("TV", originalTask.getSavePath(), cleanConfigValue(openListProperties.getTvRootPath()));
        }

        if (originalTask.getSelectedEpisodes() != null) {
            if (releaseMetadata.selection() == null || !originalTask.getSelectedEpisodes().equals(
                    releaseMetadata.selection().files().values().stream().sorted().map(String::valueOf)
                            .collect(java.util.stream.Collectors.joining("、"))))
                throw badRequest("请重新选择覆盖原任务集号的发布资源：" + originalTask.getSelectedEpisodes());
        }
        SeriesTaskPlan plan = new SeriesTaskPlan(
                normalizedMagnet,
                magnetHash,
                originalTask.getTitle(),
                trimToNull(originalTask.getOriginalTitle()),
                originalTask.getSeasonNumber(),
                originalTask.getTmdbId(),
                originalTask.getSeriesName(),
                originalTask.getSeasonFolder(),
                originalTask.getSavePath()
        );
        return insertSeriesTask(
                user,
                plan,
                releaseMetadata,
                seriesTaskProductType(originalTask),
                retryReference, manualEnabled()
        );
    }

    private SeriesMagnetIngestTaskResponse createPlannedSeriesTask(
            User user,
            SeriesTaskPlan plan,
            ReleaseIngestMetadata releaseMetadata,
            String persistedProductType
    ) {
        var replaceable = manualEnabled() ? offlineScheduler.replaceableIds("series", plan.tmdbId(), plan.seasonNumber(), plan.savePath()) : List.<String>of();
        SeriesMagnetIngestTask activeTask = seriesTaskMapper.selectOne(new LambdaQueryWrapper<SeriesMagnetIngestTask>()
                .eq(SeriesMagnetIngestTask::getMagnetHash, plan.magnetHash())
                .in(SeriesMagnetIngestTask::getStatus, ACTIVE_STATUSES)
                .notIn(!replaceable.isEmpty(), SeriesMagnetIngestTask::getId, replaceable)
                .last("LIMIT 1"));
        if (activeTask != null) {
            if (canAccessSeriesTask(user, activeTask)) {
                if (releaseMetadata.episodeMatches() != null && !releaseMetadata.episodeMatches().isEmpty())
                    throw badRequest("该资源已有进行中的任务，不能改写原任务的集号匹配");
                writeSeriesLog(activeTask.getId(), "INFO", activeTask.getStage(), "发现相同 magnet 正在处理，返回已有任务", null);
                return toSeriesResponse(activeTask);
            }
            throw badRequest("相同 magnet 正在处理中，请稍后再试");
        }

        return insertSeriesTask(user, plan, releaseMetadata, persistedProductType, null, manualEnabled());
    }

    private SeriesMagnetIngestTaskResponse insertSeriesTask(
            User user,
            SeriesTaskPlan plan,
            ReleaseIngestMetadata releaseMetadata,
            String persistedProductType,
            TaskRetryReference retryReference, boolean staged
    ) {
        var target = ReleaseTarget.of(plan.title(), plan.originalTitle(), null, null, plan.seasonNumber(), null);
        String category = ANIME_PRODUCT_TYPE.equals(persistedProductType) ? "ANIME" : "TV";
        if (staged) mediaLibraryPresenceService.requireManualDestination(category, plan.tmdbId(), plan.seasonNumber(), plan.savePath());
        String safetyRecord = staged ? submissionSafety.checkManualSeries(plan.tmdbId(), plan.magnet(), target, releaseMetadata)
                : submissionSafety.checkSeries(plan.tmdbId(), plan.magnet(), target, releaseMetadata);
        String taskId = UUID.randomUUID().toString();
        String tempPath = staged ? manualPaths.media(taskId, category, plan.savePath()) : plan.savePath();
        userActionQuotaService.consumeDailyContentCreate(user, UserActionType.MAGNET_INGEST_CREATE);
        LocalDateTime now = LocalDateTime.now();

        SeriesMagnetIngestTask task = new SeriesMagnetIngestTask();
        task.setId(taskId);
        task.setStatus("PENDING");
        task.setStage("created");
        task.setMagnet(plan.magnet());
        task.setMagnetHash(plan.magnetHash());
        task.setTitle(plan.title());
        task.setOriginalTitle(plan.originalTitle());
        task.setSeasonNumber(plan.seasonNumber());
        task.setTmdbId(plan.tmdbId());
        task.setTaskProductType(persistedProductType);
        task.setCombinationId(releaseMetadata.combinationId());
        if (releaseMetadata.selection() != null)
            task.setSelectedEpisodes(releaseMetadata.episodeMatches().values().stream().sorted()
                    .map(String::valueOf).collect(java.util.stream.Collectors.joining("、")));
        applyReleaseMetadata(task, releaseMetadata);
        task.setSeriesName(plan.seriesName());
        task.setSeasonFolder(plan.seasonFolder());
        task.setSavePath(plan.savePath());
        task.setTempPath(tempPath);
        task.setAttemptGroupId(retryReference == null ? taskId : retryReference.attemptGroupId());
        if (retryReference != null) {
            task.setRetryOfTaskType(retryReference.taskType());
            task.setRetryOfTaskId(retryReference.taskId());
        }
        task.setCreatedByUserId(user.getId());
        task.setOrganizedCount(0);
        task.setSkippedCount(0);
        task.setCreatedAt(now);
        task.setUpdatedAt(now);
        seriesTaskMapper.insert(task);
        try (var timing = IngestStageTiming.start("task_insert", "SERIES", null)) {
            timing.finish("INSERTED", "taskType=SERIES;taskId=" + taskId + ";task record exists before worker scheduling");
        }
        SeriesMagnetIngestTaskResponse response = toSeriesResponse(task);
        try {
            writeSeriesLog(taskId, "INFO", "created", "已创建磁力任务", "savePath=" + plan.savePath());
            writeSeriesLog(taskId, "INFO", "submission_safety", "提交前安全检查通过", safetyRecord);
            log.info(
                    "Created {} magnet ingest task taskId={} userId={} magnetHash={} savePath={}",
                    persistedProductType,
                    taskId,
                    user.getId(),
                    plan.magnetHash(),
                    plan.savePath()
            );
            if (releaseMetadata.combinationId() != null) {
                // 整组预检、额度及清单在同一事务提交；失败回滚时不能启动任何下载。
                org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                        new org.springframework.transaction.support.TransactionSynchronization() {
                            @Override public void afterCommit() {
                                try {
                                    executorService.submit(() -> runSeriesTask(taskId));
                                } catch (RuntimeException failure) {
                                    markSeriesFailed(taskId, safeMessage(failure));
                                }
                            }
                        });
            } else {
                executorService.submit(() -> runSeriesTask(taskId));
                taskNotifier.seriesStarted(task);
            }
            return response;
        } catch (RuntimeException exception) {
            removeSeriesTaskAfterCreationFailure(taskId, exception);
            throw exception;
        }
    }

    public MovieMagnetIngestTaskListResponse listMovieTasks() {
        User user = authService.requireCurrentUser();
        LambdaQueryWrapper<MovieMagnetIngestTask> queryWrapper = new LambdaQueryWrapper<MovieMagnetIngestTask>()
                .and(query -> query
                        .eq(MovieMagnetIngestTask::getSourceType, "MANUAL_MAGNET")
                        .or()
                        .isNull(MovieMagnetIngestTask::getSourceType))
                .orderByDesc(MovieMagnetIngestTask::getCreatedAt)
                .last("LIMIT 20");
        if (!isAdmin(user)) {
            queryWrapper.eq(MovieMagnetIngestTask::getCreatedByUserId, user.getId());
        }
        List<MovieMagnetIngestTaskResponse> items = movieTaskMapper.selectList(queryWrapper).stream()
                .map(this::toMovieResponse)
                .toList();
        return new MovieMagnetIngestTaskListResponse(items, items.size());
    }

    public SeriesMagnetIngestTaskListResponse listSeriesTasks() {
        User user = authService.requireCurrentUser();
        LambdaQueryWrapper<SeriesMagnetIngestTask> queryWrapper = new LambdaQueryWrapper<SeriesMagnetIngestTask>()
                .and(query -> query
                        .eq(SeriesMagnetIngestTask::getSourceType, "MANUAL_MAGNET")
                        .or()
                        .isNull(SeriesMagnetIngestTask::getSourceType))
                .orderByDesc(SeriesMagnetIngestTask::getCreatedAt)
                .last("LIMIT 20");
        if (!isAdmin(user)) {
            queryWrapper.eq(SeriesMagnetIngestTask::getCreatedByUserId, user.getId());
        }
        List<SeriesMagnetIngestTaskResponse> items = seriesTaskMapper.selectList(queryWrapper).stream()
                .map(this::toSeriesResponse)
                .toList();
        return new SeriesMagnetIngestTaskListResponse(items, items.size());
    }

    public MagnetIngestNodeStatusResponse getNodeStatus() {
        return getNodeStatus("MOVIE");
    }

    public MagnetIngestNodeStatusResponse getNodeStatus(String category) {
        authService.requireCurrentUser();
        String selectedCategory = StringUtils.hasText(category) ? category.trim().toUpperCase(Locale.ROOT) : "MOVIE";
        String legacyRoot = switch (selectedCategory) {
            case "MOVIE" -> openListProperties.getMovieRootPath();
            case "TV" -> openListProperties.getTvRootPath();
            case "ANIME" -> openListProperties.getAnimePathTemplate();
            case "ADULT" -> openListProperties.getAdultRootPath();
            default -> throw badRequest("不支持的媒体类别: " + selectedCategory);
        };
        String root = targetRegistry.creationRoot(selectedCategory, cleanConfigValue(legacyRoot));
        var binding = targetRegistry.bindingForPath(selectedCategory, root);
        OpenListStorageStatus status = binding.isPresent()
                ? openListClient.storageStatusForPath(root) : openListClient.storageStatus();
        return new MagnetIngestNodeStatusResponse(
                status.provider(),
                status.online(),
                status.usedBytes(),
                status.totalBytes(),
                status.freeBytes(),
                binding.map(IngestTargetRegistry.CategoryBinding::targetId).orElse("legacy"),
                binding.map(IngestTargetRegistry.CategoryBinding::targetName).orElse("现有媒体库"),
                selectedCategory
        );
    }

    public OrganizationRecoveryJournal.RecoveryStatus organizationRecoveryStatus(String type, String id) {
        return organizationJournal.status(type, id);
    }

    /** Authenticated task-center owns access checks; this operation never changes historical task state. */
    public OrganizationRecoveryJournal.RecoveryStatus recoverOrganization(String type, String id) {
        var existing = organizationJournal.status(type, id);
        if (existing != null) return existing;
        String path;
        String hash;
        Runnable adoption;
        if ("movie".equals(type)) {
            var task = getExistingMovieTask(id);
            if (staged(id, task.getTempPath())) throw new IllegalStateException("请在原任务详情核查暂存整理");
            if (!"SUCCEEDED".equals(task.getStatus())) requireRecoverableOrganization(task.getStatus(), movieLibraryOrganizer, task.getSavePath());
            else if (!durableOrganization(movieLibraryOrganizer, task.getSavePath()))
                throw new IllegalStateException("身份验收需要持久整理日志");
            boolean completed = movieTaskLogMapper.selectCount(new LambdaQueryWrapper<MovieMagnetIngestTaskLog>()
                    .eq(MovieMagnetIngestTaskLog::getTaskId, id)
                    .eq(MovieMagnetIngestTaskLog::getMessage, "离线下载完成，开始整理文件")) > 0;
            requireCompletedDownload(completed, task.getOpenlistTaskId());
            path = task.getSavePath(); hash = task.getMagnetHash();
            adoption = () -> {
                validateLegacyMovie(task);
                organizeMovieFiles(task);
                writeMovieLog(id, "INFO", "organization_recovery", "已接管文件整理；原失败历史保持不变", null);
            };
        } else if ("series".equals(type)) {
            var task = getExistingSeriesTask(id);
            if (staged(id, task.getTempPath())) throw new IllegalStateException("请在原任务详情核查暂存整理");
            boolean anime = ANIME_PRODUCT_TYPE.equals(task.getTaskProductType());
            LibraryOrganizer organizer = anime ? animeLibraryOrganizer : seriesLibraryOrganizer;
            requireRecoverableOrganization(task.getStatus(), organizer, task.getSavePath());
            boolean completed = seriesTaskLogMapper.selectCount(new LambdaQueryWrapper<SeriesMagnetIngestTaskLog>()
                    .eq(SeriesMagnetIngestTaskLog::getTaskId, id)
                    .eq(SeriesMagnetIngestTaskLog::getMessage, "离线下载完成，开始整理文件")) > 0;
            requireCompletedDownload(completed, task.getOpenlistTaskId());
            path = task.getSavePath(); hash = task.getMagnetHash();
            adoption = () -> {
                validateLegacySeries(task);
                organizeSeriesFiles(task);
                writeSeriesLog(id, "INFO", "organization_recovery", "已接管文件整理；原失败历史保持不变", null);
            };
        } else throw new IllegalStateException("首版仅支持电影和剧集");
        openListClient.requireOrganizationQueuesQuiet(path);
        var admission = new java.util.concurrent.CompletableFuture<OrganizationRecoveryJournal.RecoveryStatus>();
        offlineScheduler.enqueueOrganizationRecovery(type + ":" + id, id, path, hash, () -> {
            try {
                openListClient.requireOrganizationQueuesQuiet(path); adoption.run();
                admission.complete(organizationJournal.status(type, id));
            } catch (RuntimeException failure) {
                try {
                    // A positively absent committed plan proves no durable file mutation was possible.
                    var persisted = organizationJournal.status(type, id);
                    if (persisted == null) offlineScheduler.refuseOrganizationAdmission(type + ":" + id, path, hash);
                    String reason = ReleaseSubmissionSafety.organizationRejectionReason(failure);
                    if ("movie".equals(type)) writeMovieLog(id, "WARN", "organization_recovery", "整理接管未完成，未改写原任务", reason);
                    else writeSeriesLog(id, "WARN", "organization_recovery", "整理接管未完成，未改写原任务", reason);
                    if (persisted != null) { admission.complete(persisted); return; }
                    admission.completeExceptionally(new BusinessException(ErrorCode.CONFLICT,
                            "整理接管校验未通过；未接受整理计划；" + reason, HttpStatus.CONFLICT));
                } catch (RuntimeException unavailable) { admission.completeExceptionally(unavailable); }
            }
        });
        try { return admission.join(); }
        catch (java.util.concurrent.CompletionException refused) {
            if (refused.getCause() instanceof RuntimeException failure) throw failure;
            throw refused;
        }
    }

    private boolean durableOrganization(LibraryOrganizer organizer, String path) {
        return openListClient.usesPat(path) || organizer instanceof com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer;
    }

    private void requireRecoverableOrganization(String status, LibraryOrganizer organizer, String path) {
        if (!Set.of("FAILED", "INTERRUPTED").contains(status) || !durableOrganization(organizer, path))
            throw new IllegalStateException("仅允许接管失败/中断的持久整理，不会重下或回退文件写入");
    }

    private void requireCompletedDownload(boolean logged, String upstreamId) {
        if (logged) return;
        if (upstreamId == null || upstreamId.isBlank()) throw new IllegalStateException("缺少原下载完成证明");
        var info = openListClient.offlineTaskInfo(upstreamId);
        if (info == null || !upstreamId.equals(info.id()) || !Integer.valueOf(2).equals(info.state())
                || !Integer.valueOf(100).equals(info.progress())) throw new IllegalStateException("原下载尚未证明完成");
    }

    private void validateLegacyMovie(MovieMagnetIngestTask task) {
        targetRegistry.bindingForPath("MOVIE", task.getSavePath()).orElseThrow(() -> new IllegalStateException("目标绑定未登记"));
        var metadata = new ReleaseIngestMetadata(task.getSourceType(), task.getReleaseTitle(), task.getReleaseIndexer(),
                task.getReleaseSize(), task.getReleaseIndexerId(), task.getReleaseGuid(), List.of(), List.of());
        String originalEvidence = movieTaskLogMapper.selectList(new LambdaQueryWrapper<MovieMagnetIngestTaskLog>()
                .eq(MovieMagnetIngestTaskLog::getTaskId, task.getId()).eq(MovieMagnetIngestTaskLog::getStage, "submission_safety")
                .orderByDesc(MovieMagnetIngestTaskLog::getId).last("LIMIT 1")).stream()
                .filter(log -> task.getId().equals(log.getTaskId()) && "submission_safety".equals(log.getStage()))
                .map(MovieMagnetIngestTaskLog::getDetail).findFirst().orElse(null);
        String evidence = submissionSafety.checkMovieOrganizationRecovery(task.getTmdbId(), task.getMagnet(), task.getMagnetHash(),
                ReleaseTarget.of(task.getTitle(), task.getOriginalTitle(), null, task.getYear(), null, null), metadata, originalEvidence);
        requireLegacyMovieCompleteness(task, evidence);
        writeMovieLog(task.getId(), "INFO", "organization_recovery_evidence", "已复核原发布身份和完整文件表", evidence);
    }

    private void validateLegacySeries(SeriesMagnetIngestTask task) {
        String category = ANIME_PRODUCT_TYPE.equals(task.getTaskProductType()) ? "ANIME" : "TV";
        targetRegistry.bindingForPath(category, task.getSavePath()).orElseThrow(() -> new IllegalStateException("目标绑定未登记"));
        var metadata = new ReleaseIngestMetadata(task.getSourceType(), task.getReleaseTitle(), task.getReleaseIndexer(),
                task.getReleaseSize(), task.getReleaseIndexerId(), task.getReleaseGuid(), List.of(), List.of());
        String originalEvidence = seriesTaskLogMapper.selectList(new LambdaQueryWrapper<SeriesMagnetIngestTaskLog>()
                .eq(SeriesMagnetIngestTaskLog::getTaskId, task.getId()).eq(SeriesMagnetIngestTaskLog::getStage, "submission_safety")
                .orderByDesc(SeriesMagnetIngestTaskLog::getId).last("LIMIT 1")).stream()
                .filter(log -> task.getId().equals(log.getTaskId()) && "submission_safety".equals(log.getStage()))
                .map(SeriesMagnetIngestTaskLog::getDetail).findFirst().orElse(null);
        String evidence = submissionSafety.checkSeriesOrganizationRecovery(task.getTmdbId(), task.getMagnet(), task.getMagnetHash(),
                ReleaseTarget.of(task.getTitle(), task.getOriginalTitle(), null, null, task.getSeasonNumber(), null), metadata, originalEvidence);
        requireLegacySeriesCompleteness(task, evidence);
        writeSeriesLog(task.getId(), "INFO", "organization_recovery_evidence", "已复核原发布身份、季度和完整文件表", evidence);
    }

    private void requireLegacyMovieCompleteness(MovieMagnetIngestTask task, String evidence) {
        String title = fileTitle(task.getTitle(), task.getOriginalTitle(), "电影标题不能为空");
        var release = trustedReleaseVideos(evidence).stream().map(file -> new ReleaseVideoCorrespondence(file.original(),
                renameService.isMovieSample(file.original()) ? file.original() : renameService.movieVideo(file.original(), title, task.getYear()).fileName(), file.bytes())).toList();
        requireReleaseCorrespondence(task.getTempPath(), release);
    }

    private void requireLegacySeriesCompleteness(SeriesMagnetIngestTask task, String evidence) {
        var release = trustedReleaseVideos(evidence).stream().map(file -> new ReleaseVideoCorrespondence(file.original(),
                renameService.seriesVideo(file.original(), seriesFileTitle(task), task.getSeasonNumber(), task.getTitle())
                        .orElseThrow(() -> new OpenListClientException("可信文件表含未知集数或跨季文件")).fileName(), file.bytes())).toList();
        requireReleaseCorrespondence(task.getTempPath(), release);
    }

    private record ReleaseVideoCorrespondence(String original, String canonical, long bytes) {}

    private List<ReleaseVideoCorrespondence> trustedReleaseVideos(String evidence) {
        var matcher = java.util.regex.Pattern.compile("(?m)^original_file=(.*); bytes=(\\d+); preview=").matcher(evidence);
        List<ReleaseVideoCorrespondence> videos = new ArrayList<>();
        while (matcher.find()) {
            String path = matcher.group(1).replace('\\', '/');
            if (java.util.Arrays.stream(path.split("/", -1)).anyMatch(p -> p.equals("..") || p.equals(".")))
                throw new OpenListClientException("可信文件表路径无效");
            String name = path.substring(path.lastIndexOf('/') + 1);
            if (renameService.isVideo(name)) videos.add(new ReleaseVideoCorrespondence(name, "", Long.parseLong(matcher.group(2))));
        }
        if (videos.isEmpty()) throw new OpenListClientException("可信文件表缺少视频文件");
        return videos;
    }

    private void requireReleaseCorrespondence(String source, List<ReleaseVideoCorrespondence> release) {
        Set<String> canonical = new HashSet<>();
        for (var file : release) {
            if (file.bytes() <= 0 || !canonical.add(file.canonical().toLowerCase(java.util.Locale.ROOT)))
                throw new OpenListClientException("可信文件表存在重复版本或目标文件歧义");
        }
        Set<ReleaseVideoCorrespondence> matched = new HashSet<>();
        String root = openListClient.normalizePath(source);
        if (!source.equals(root) || java.util.Arrays.stream(root.split("/", -1)).anyMatch(p -> p.equals(".") || p.equals("..")))
            throw new OpenListClientException("原下载文件目录不是规范绝对路径");
        for (var file : openListClient.findFiles(source, true)) {
            if (!renameService.isVideo(file.name())) continue;
            String parent = openListClient.normalizePath(file.path());
            if (!file.path().equals(parent) || java.util.Arrays.stream(parent.split("/", -1)).anyMatch(p -> p.equals(".") || p.equals(".."))
                    || !(parent.equals(root) || parent.startsWith(root + "/")) || file.name().contains("/") || file.name().contains("\\"))
                throw new OpenListClientException("当前文件路径不属于原下载目录");
            var candidates = release.stream().filter(expected -> java.util.Objects.equals(file.size(), expected.bytes())
                    && (file.name().equals(expected.original()) || file.name().equals(expected.canonical()))).toList();
            if (candidates.size() != 1 || !matched.add(candidates.get(0)))
                throw new OpenListClientException("当前文件与可信发布名称、字节无法唯一对应，禁止接管");
        }
        if (matched.size() != release.size()) throw new OpenListClientException("当前文件缺失可信发布视频，禁止接管");
    }

    public MovieMagnetIngestTaskResponse getMovieTask(String taskId) {
        User user = authService.requireCurrentUser();
        return toMovieResponse(getAccessibleMovieTask(taskId, user));
    }

    public SeriesMagnetIngestTaskResponse getSeriesTask(String taskId) {
        User user = authService.requireCurrentUser();
        return toSeriesResponse(getAccessibleSeriesTask(taskId, user));
    }

    public MovieMagnetIngestTaskLogListResponse getMovieTaskLogs(String taskId) {
        User user = authService.requireCurrentUser();
        getAccessibleMovieTask(taskId, user);
        List<MovieMagnetIngestTaskLogResponse> items = movieTaskLogMapper.selectList(new LambdaQueryWrapper<MovieMagnetIngestTaskLog>()
                        .eq(MovieMagnetIngestTaskLog::getTaskId, taskId)
                        .orderByAsc(MovieMagnetIngestTaskLog::getId))
                .stream()
                .map(this::toMovieLogResponse)
                .toList();
        return new MovieMagnetIngestTaskLogListResponse(items, items.size());
    }

    public SeriesMagnetIngestTaskLogListResponse getSeriesTaskLogs(String taskId) {
        User user = authService.requireCurrentUser();
        getAccessibleSeriesTask(taskId, user);
        List<SeriesMagnetIngestTaskLogResponse> items = seriesTaskLogMapper.selectList(new LambdaQueryWrapper<SeriesMagnetIngestTaskLog>()
                        .eq(SeriesMagnetIngestTaskLog::getTaskId, taskId)
                        .orderByAsc(SeriesMagnetIngestTaskLog::getId))
                .stream()
                .map(this::toSeriesLogResponse)
                .toList();
        return new SeriesMagnetIngestTaskLogListResponse(items, items.size());
    }

    private void runMovieTask(String taskId) {
        try (var binding = IngestStageTiming.task("MOVIE", taskId)) {
            MovieMagnetIngestTask task = getExistingMovieTask(taskId);
            boolean staged = staged(taskId, task.getTempPath());
            String category = "MOVIE";
            offlineScheduler.scheduleTask(task.getStatus(), task.getOpenlistTaskId(), task.getSavePath(), task.getMagnetHash(),
                    openListProperties.getOfflineTimeout(), openListProperties.getPollInterval(),
                    new OfflineIngestScheduler.Download() {
                        public OfflineIngestScheduler.ReplacementTarget replacementTarget(OpenListClient.OfflineDirectory directory) {
                            return staged ? new OfflineIngestScheduler.ReplacementTarget(task.getTmdbId(),
                                    null, task.getSavePath(), directory) : null;
                        }
                        public void prepare() {
                            if (staged) organizationJournal.prepareManual("movie", taskId, task.getTempPath(), task.getSavePath(), category);
                            else prepareMovieDownloadRoot(task);
                            markMovieSubmitted(task);
                        }
                        public String submit() {
                            return openListClient.addOfflineDownload(task.getTempPath(), task.getMagnet());
                        }
                        public void submitted(String id) { markMovieDownloading(taskId, id); }
                        public void recoverSubmittedCheckpoint(String id) {
                            updateMovieTask(taskId, "DOWNLOADING", "downloading", id, null, null);
                        }
                        public void progress(OpenListOfflineTaskInfo snapshot) { refreshMovieTaskUpdatedAt(taskId); }
                        public void organize(String id) {
                            markMovieOrganizing(taskId, id, task.getTempPath());
                            if (staged) {
                                var evidence = frozenOrganizationEvidence(new OrganizationTask("movie", taskId,
                                        task.getMagnetHash(), 0, task.getTmdbId(), null));
                                organizationJournal.startManual("movie", taskId, task.getMagnetHash(), task.getCreatedByUserId(),
                                        task.getTempPath(), task.getSavePath(), new ManualIngestPlanner.Input(category,
                                                evidence.tmdbId(), evidence.title(), evidence.originalTitle(), evidence.year(),
                                                evidence.season(), evidence.releaseTitle(), evidence.releaseFileEvidence()));
                                return;
                            }
                            safeDeleteOpenListTask((level, stage, message, detail) ->
                                    writeMovieLog(taskId, level, stage, message, detail), id);
                            OrganizeResult result;
                            try (var timing = IngestStageTiming.start("organize", "movie library organizer", null)) {
                                try {
                                result = organizeMovieFiles(getExistingMovieTask(taskId));
                                timing.finish(result.videoCount() > 0 ? "SUCCEEDED" : "FAILED", "taskId=" + taskId + ";videoCount=" + result.videoCount());
                                } catch (RuntimeException failure) { timing.finish("FAILED", failure.getClass().getSimpleName()); throw failure; }
                            }
                            if (result.videoCount() < 1) {
                                markMovieNoOrganizedFiles(taskId, id, result);
                                return;
                            }
                            if (durableOrganization(movieLibraryOrganizer, task.getSavePath())) {
                                organizationJournal.refreshAfterOrganization("movie", taskId);
                                return; // Journal owns strict success and retained acceptance claims, not this download callback.
                            }
                            enqueueMovieDelivery(task, id, result);
                        }
                        public void failed(RuntimeException failure) { markMovieFailed(taskId, safeMessage(failure)); }
                        public void recoverFailureCheckpoint(RuntimeException failure) {
                            updateMovieTask(taskId, "FAILED", "failed", null, null, safeMessage(failure));
                        }
                        public void cancellationSettled(OpenListOfflineTaskInfo snapshot) { settleMovieCancellation(taskId, snapshot); }
                        public void stage(String message) { writeMovieLog(taskId, "INFO", OfflineIngestScheduler.logStage(message), message, null); }
                    });
        } catch (Exception exception) {
            log.warn("Movie magnet ingest scheduling failed id={}", taskId, exception);
            markMovieFailed(taskId, safeMessage(exception));
        }
    }

    static boolean queueBlocked(SeriesMagnetIngestTask task) {
        String error = task.getErrorMessage();
        return "FAILED".equals(task.getStatus()) && "created".equals(task.getStage())
                && task.getOpenlistTaskId() == null && task.getTempPath() != null
                && task.getTempPath().endsWith("/MediaNexus-Ingest/" + task.getId())
                && error != null && ("CD2 写入/传输队列未结清".equals(error)
                    || error.startsWith("创建目录前传输队列繁忙，未发起下载"));
    }

    void requeueSeries(SeriesMagnetIngestTask task) {
        String id = task.getId();
        if (!queueBlocked(task) || !manualEnabled() || organizationJournal.status("series", id) != null
                || seriesTaskLogMapper.selectCount(new LambdaQueryWrapper<SeriesMagnetIngestTaskLog>()
                    .eq(SeriesMagnetIngestTaskLog::getTaskId, id)
                    .in(SeriesMagnetIngestTaskLog::getStage, List.of("submitted", "downloading", "organizing"))) != 0
                || seriesTaskMapper.selectCount(new LambdaQueryWrapper<SeriesMagnetIngestTask>()
                    .ne(SeriesMagnetIngestTask::getId, id)
                    .eq(SeriesMagnetIngestTask::getSavePath, task.getSavePath())
                    .eq(SeriesMagnetIngestTask::getMagnetHash, task.getMagnetHash())
                    .ge(SeriesMagnetIngestTask::getCreatedAt, task.getCreatedAt())) != 0)
            throw new IllegalStateException("任务已受理或已存在后续尝试");
        int updated = seriesTaskMapper.update(new LambdaUpdateWrapper<SeriesMagnetIngestTask>()
                .eq(SeriesMagnetIngestTask::getId, id).eq(SeriesMagnetIngestTask::getStatus, "FAILED")
                .eq(SeriesMagnetIngestTask::getStage, "created").isNull(SeriesMagnetIngestTask::getOpenlistTaskId)
                .eq(SeriesMagnetIngestTask::getUpdatedAt, task.getUpdatedAt())
                .eq(SeriesMagnetIngestTask::getErrorMessage, task.getErrorMessage())
                .set(SeriesMagnetIngestTask::getStatus, "PENDING").set(SeriesMagnetIngestTask::getErrorMessage, null)
                .set(SeriesMagnetIngestTask::getFinishedAt, null));
        if (updated != 1) throw new IllegalStateException("任务已变化");
        writeSeriesCheckpointLog(id, "INFO", "created", "队列繁忙后原任务重新排队，无新增额度",
                task.getErrorMessage());
        try { executorService.submit(() -> runSeriesTask(id)); }
        catch (RuntimeException rejected) { markSeriesFailed(id, task.getErrorMessage()); throw rejected; }
    }

    private void runSeriesTask(String taskId) {
        try (var binding = IngestStageTiming.task("SERIES", taskId)) {
            SeriesMagnetIngestTask task = getExistingSeriesTask(taskId);
            boolean staged = staged(taskId, task.getTempPath());
            String category = ANIME_PRODUCT_TYPE.equals(task.getTaskProductType()) ? "ANIME" : "TV";
            offlineScheduler.scheduleTask(task.getStatus(), task.getOpenlistTaskId(), task.getSavePath(), task.getMagnetHash(),
                    openListProperties.getOfflineTimeout(), openListProperties.getPollInterval(),
                    new OfflineIngestScheduler.Download() {
                        public OfflineIngestScheduler.ReplacementTarget replacementTarget(OpenListClient.OfflineDirectory directory) {
                            return staged ? new OfflineIngestScheduler.ReplacementTarget(task.getTmdbId(),
                                    task.getSeasonNumber(), task.getSavePath(), directory) : null;
                        }
                        public void prepare() {
                            if (staged) organizationJournal.prepareManual("series", taskId, task.getTempPath(), task.getSavePath(), category);
                            else if (ANIME_PRODUCT_TYPE.equals(task.getTaskProductType())) prepareAnimeSeasonDownloadRoot(task);
                            else prepareTelevisionSeriesDownloadRoot(task);
                            markSeriesSubmitted(task);
                        }
                        public String submit() {
                            return openListClient.addOfflineDownload(task.getTempPath(), task.getMagnet());
                        }
                        public void submitted(String id) { markSeriesDownloading(taskId, id); }
                        public void recoverSubmittedCheckpoint(String id) {
                            updateSeriesTask(taskId, "DOWNLOADING", "downloading", id, null, null);
                        }
                        public void progress(OpenListOfflineTaskInfo snapshot) { refreshSeriesTaskUpdatedAt(taskId); }
                        public void organize(String id) {
                            markSeriesOrganizing(taskId, id, task.getTempPath());
                            if (staged) {
                                var evidence = frozenOrganizationEvidence(new OrganizationTask("series", taskId,
                                        task.getMagnetHash(), 0, task.getTmdbId(), task.getSeasonNumber()));
                                organizationJournal.startManual("series", taskId, task.getMagnetHash(), task.getCreatedByUserId(),
                                        task.getTempPath(), task.getSavePath(), new ManualIngestPlanner.Input(category,
                                                evidence.tmdbId(), evidence.title(), evidence.originalTitle(), evidence.year(),
                                                evidence.season(), evidence.releaseTitle(), evidence.releaseFileEvidence()));
                                return;
                            }
                            safeDeleteOpenListTask((level, stage, message, detail) ->
                                    writeSeriesLog(taskId, level, stage, message, detail), id);
                            OrganizeResult result;
                            try (var timing = IngestStageTiming.start("organize", "series library organizer", null)) {
                                try {
                                result = organizeSeriesFiles(getExistingSeriesTask(taskId));
                                timing.finish(result.videoCount() > 0 ? "SUCCEEDED" : "FAILED", "taskId=" + taskId + ";videoCount=" + result.videoCount());
                                } catch (RuntimeException failure) { timing.finish("FAILED", failure.getClass().getSimpleName()); throw failure; }
                            }
                            if (result.videoCount() < 1) {
                                markSeriesNoOrganizedFiles(taskId, id, result);
                                return;
                            }
                            LibraryOrganizer selectedOrganizer = ANIME_PRODUCT_TYPE.equals(task.getTaskProductType())
                                    ? animeLibraryOrganizer : seriesLibraryOrganizer;
                            if (durableOrganization(selectedOrganizer, task.getSavePath())) {
                                organizationJournal.refreshAfterOrganization("series", taskId);
                                return;
                            }
                            enqueueSeriesDelivery(task, id, result);
                        }
                        public void failed(RuntimeException failure) { markSeriesFailed(taskId, safeMessage(failure)); }
                        public void recoverFailureCheckpoint(RuntimeException failure) {
                            updateSeriesTask(taskId, "FAILED", "failed", null, null, safeMessage(failure));
                        }
                        public void cancellationSettled(OpenListOfflineTaskInfo snapshot) { settleSeriesCancellation(taskId, snapshot); }
                        public void stage(String message) { writeSeriesLog(taskId, "INFO", OfflineIngestScheduler.logStage(message), message, null); }
                    });
        } catch (Exception exception) {
            log.warn("Series magnet ingest scheduling failed id={}", taskId, exception);
            markSeriesFailed(taskId, safeMessage(exception));
        }
    }


    private void prepareMovieDownloadRoot(MovieMagnetIngestTask task) {
        writeMovieLog(task.getId(), "INFO", "created", "正在准备保存目录", task.getSavePath());
        try {
            if (StringUtils.hasText(task.getRetryOfTaskId())) openListClient.requireEmptyAlternativeTarget(task.getSavePath());
            openListClient.ensureDirectoryReady(task.getSavePath(), targetRegistry.rootForExistingPath("MOVIE", task.getSavePath(), cleanConfigValue(openListProperties.getMovieRootPath())));
        } catch (OpenListDirectoryPrepareException exception) {
            throw mapDirectoryPrepareException(exception, "OpenList 电影基础路径不存在");
        }
        writeMovieLog(task.getId(), "INFO", "created", "保存目录准备完成", task.getSavePath());
    }

    private void prepareTelevisionSeriesDownloadRoot(SeriesMagnetIngestTask task) {
        writeSeriesLog(task.getId(), "INFO", "created", "正在准备保存目录", task.getSavePath());
        try {
            if (StringUtils.hasText(task.getRetryOfTaskId())) openListClient.requireEmptyAlternativeTarget(task.getSavePath());
            openListClient.ensureDirectoryReady(task.getSavePath(), targetRegistry.rootForExistingPath("TV", task.getSavePath(), cleanConfigValue(openListProperties.getTvRootPath())));
        } catch (OpenListDirectoryPrepareException exception) {
            throw mapDirectoryPrepareException(exception, "OpenList 剧集基础路径不存在");
        }
        writeSeriesLog(task.getId(), "INFO", "created", "保存目录准备完成", task.getSavePath());
    }

    private void prepareAnimeSeasonDownloadRoot(SeriesMagnetIngestTask task) {
        writeSeriesLog(task.getId(), "INFO", "created", "正在准备 OpenList 动漫保存目录", task.getSavePath());
        if (StringUtils.hasText(task.getRetryOfTaskId())) openListClient.requireEmptyAlternativeTarget(task.getSavePath());
        var binding = targetRegistry.bindingForPath("ANIME", task.getSavePath());
        if (binding.isPresent()) {
            openListClient.ensureDirectoryReady(task.getSavePath(), binding.get().rootPath());
        } else {
            openListClient.ensureDirectoryHierarchy(task.getSavePath());
        }
        writeSeriesLog(task.getId(), "INFO", "created", "OpenList 动漫保存目录准备完成", task.getSavePath());
    }

    private void markMovieSubmitted(MovieMagnetIngestTask task) {
        updateMovieTask(task.getId(), "SUBMITTED", "submitted", null, null, null);
        writeMovieCheckpointLog(task.getId(), "INFO", "submitted", "正在提交云端下载", task.getTempPath());
    }

    private void markSeriesSubmitted(SeriesMagnetIngestTask task) {
        updateSeriesTask(task.getId(), "SUBMITTED", "submitted", null, null, null);
        writeSeriesCheckpointLog(task.getId(), "INFO", "submitted", "正在提交云端下载", task.getTempPath());
    }

    private void markMovieDownloading(String taskId, String openListTaskId) {
        updateMovieTask(taskId, "DOWNLOADING", "downloading", openListTaskId, null, null);
        writeMovieCheckpointLog(taskId, "INFO", "downloading", "云端下载任务已受理", openListTaskId);
    }

    private void markSeriesDownloading(String taskId, String openListTaskId) {
        updateSeriesTask(taskId, "DOWNLOADING", "downloading", openListTaskId, null, null);
        writeSeriesCheckpointLog(taskId, "INFO", "downloading", "云端下载任务已受理", openListTaskId);
    }

    private void markMovieOrganizing(String taskId, String openListTaskId, String tempPath) {
        updateMovieTask(taskId, "ORGANIZING", "organizing", openListTaskId, null, null);
        writeMovieCheckpointLog(taskId, "INFO", "organizing", "离线下载完成，开始整理文件", tempPath);
    }

    private void markSeriesOrganizing(String taskId, String openListTaskId, String tempPath) {
        updateSeriesTask(taskId, "ORGANIZING", "organizing", openListTaskId, null, null);
        writeSeriesCheckpointLog(taskId, "INFO", "organizing", "离线下载完成，开始整理文件", tempPath);
    }

    private void markMovieNoOrganizedFiles(String taskId, String openListTaskId, OrganizeResult result) {
        writeMovieLog(taskId, "ERROR", "failed", "没有识别到可入库的视频文件", null);
        updateMovieTask(taskId, "FAILED", "failed", openListTaskId, result, "没有识别到可入库的视频文件");
    }

    private void markSeriesNoOrganizedFiles(String taskId, String openListTaskId, OrganizeResult result) {
        writeSeriesLog(taskId, "ERROR", "failed", "没有识别到可入库的视频文件", null);
        updateSeriesTask(taskId, "FAILED", "failed", openListTaskId, result, "没有识别到可入库的视频文件");
    }

    private void markMovieSucceeded(MovieMagnetIngestTask task, String openListTaskId, OrganizeResult result) {
        String taskId = task.getId();
        writeMovieLog(
                taskId,
                "INFO",
                "succeeded",
                "任务完成",
                "organized=" + result.organizedCount() + ", skipped=" + result.skippedCount()
        );
        updateMovieTask(taskId, "SUCCEEDED", "succeeded", openListTaskId, result, null);
        log.info("Movie magnet ingest task succeeded taskId={} openListTaskId={} organized={} skipped={}",
                taskId, openListTaskId, result.organizedCount(), result.skippedCount());
        taskNotifier.movieCompleted(task);
    }

    private void markSeriesSucceeded(SeriesMagnetIngestTask task, String openListTaskId, OrganizeResult result) {
        String taskId = task.getId();
        writeSeriesLog(
                taskId,
                "INFO",
                "succeeded",
                "任务完成",
                "organized=" + result.organizedCount() + ", skipped=" + result.skippedCount()
        );
        updateSeriesTask(taskId, "SUCCEEDED", "succeeded", openListTaskId, result, null);
        log.info("Series magnet ingest task succeeded taskId={} openListTaskId={} organized={} skipped={}",
                taskId, openListTaskId, result.organizedCount(), result.skippedCount());
        taskNotifier.seriesCompleted(task);
    }

    private StrmDeliveryService.Video plannedVideo(String directory, String name, OpenListFileInfo source) {
        if (source.size() == null || source.size() <= 0)
            throw new OpenListClientException("交付清单缺少有效视频字节数，保留源文件: " + source.path() + "/" + source.name());
        return new StrmDeliveryService.Video(openListClient.joinPath(directory, name), source.size());
    }

    private void requireDownloadRetryAllowed(String stage) {
        if ("delivery_failed".equals(stage) || "strm_delivery".equals(stage))
            throw badRequest("正式文件已保留，请恢复 STRM 交付，无需重新下载；禁止下载重试");
    }

    private void requireDeliveryManifest(String directory, OrganizeResult result) {
        if (result.videos().isEmpty() || result.videos().size() != result.videoCount())
            throw new IllegalStateException("本次整理视频清单为空或不完整，禁止交付");
        Set<String> paths = new HashSet<>();
        String parent = openListClient.normalizePath(directory);
        for (var video : result.videos()) {
            if (video.bytes() <= 0 || !renameService.isVideo(pathName(video.path()))
                    || !parent.equals(openListClient.normalizePath(parentPath(video.path())))
                    || !paths.add(video.path()))
                throw new IllegalStateException("本次整理视频清单路径或字节数无效，禁止交付");
        }
    }

    private void enqueueMovieDelivery(MovieMagnetIngestTask task, String upstreamId, OrganizeResult result) {
        try {
            requireDeliveryManifest(task.getSavePath(), result);
            strmDeliveryService.enqueueAndCheckpoint("MOVIE", task.getSavePath(), result.videos(),
                    new StrmDeliveryService.Completion("movie", task.getId(), "SUCCEEDED", result.organizedCount(), result.skippedCount()),
                    () -> updateMovieTask(task.getId(), "ORGANIZING", "strm_delivery", upstreamId, result, null));
        } catch (RuntimeException failure) {
            failMovieDelivery(task.getId(), safeMessage(failure));
        }
    }

    private void enqueueSeriesDelivery(SeriesMagnetIngestTask task, String upstreamId, OrganizeResult result) {
        try {
            requireDeliveryManifest(task.getSavePath(), result);
            strmDeliveryService.enqueueAndCheckpoint(ANIME_PRODUCT_TYPE.equals(task.getTaskProductType()) ? "ANIME" : "TV",
                    task.getSavePath(), result.videos(), new StrmDeliveryService.Completion(
                            "series", task.getId(), "SUCCEEDED", result.organizedCount(), result.skippedCount()),
                    () -> updateSeriesTask(task.getId(), "ORGANIZING", "strm_delivery", upstreamId, result, null));
        } catch (RuntimeException failure) {
            failSeriesDelivery(task.getId(), safeMessage(failure));
        }
    }

    private boolean awaitingDelivery(String stage, String status) {
        return "strm_delivery".equals(stage) && ("ORGANIZING".equals(status) || "INTERRUPTED".equals(status));
    }

    @EventListener
    public synchronized void onStrmDelivered(StrmDeliveryService.Delivered event) {
        var completion = event.completion();
        if (!"SUCCEEDED".equals(completion.terminalStatus())) return;
        var result = new OrganizeResult(completion.organized(), completion.skipped(), 0, List.of());
        if ("movie".equals(completion.type())) {
            var task = movieTaskMapper.selectById(completion.taskId());
            if (task != null && awaitingDelivery(task.getStage(), task.getStatus()))
                markMovieSucceeded(task, task.getOpenlistTaskId(), result);
        } else if ("series".equals(completion.type())) {
            var task = seriesTaskMapper.selectById(completion.taskId());
            if (task != null && awaitingDelivery(task.getStage(), task.getStatus()))
                markSeriesSucceeded(task, task.getOpenlistTaskId(), result);
        }
    }

    @EventListener
    public synchronized void onStrmDeliveryFailed(StrmDeliveryService.Failed event) {
        var completion = event.completion();
        if ("movie".equals(completion.type())) {
            var task = movieTaskMapper.selectById(completion.taskId());
            if (task != null && awaitingDelivery(task.getStage(), task.getStatus())) failMovieDelivery(task.getId(), event.reason());
        } else if ("series".equals(completion.type())) {
            var task = seriesTaskMapper.selectById(completion.taskId());
            if (task != null && awaitingDelivery(task.getStage(), task.getStatus())) failSeriesDelivery(task.getId(), event.reason());
        }
    }

    private void failMovieDelivery(String taskId, String reason) {
        String message = "STRM 交付失败；正式文件已保留，请恢复交付，无需重新下载: " + reason;
        updateMovieTask(taskId, "FAILED", "delivery_failed", null, null, message);
        writeMovieLog(taskId, "ERROR", "delivery_failed", message, null);
    }

    private void failSeriesDelivery(String taskId, String reason) {
        String message = "STRM 交付失败；正式文件已保留，请恢复交付，无需重新下载: " + reason;
        updateSeriesTask(taskId, "FAILED", "delivery_failed", null, null, message);
        writeSeriesLog(taskId, "ERROR", "delivery_failed", message, null);
    }

    private void markMovieFailed(String taskId, String errorMessage) {
        String phase = getExistingMovieTask(taskId).getStage();
        updateMovieTask(taskId, "FAILED", phase, null, null, errorMessage);
        writeMovieCheckpointLog(taskId, "ERROR", phase, "任务失败", errorMessage);
    }

    private void markSeriesFailed(String taskId, String errorMessage) {
        String phase = getExistingSeriesTask(taskId).getStage();
        updateSeriesTask(taskId, "FAILED", phase, null, null, errorMessage);
        writeSeriesCheckpointLog(taskId, "ERROR", phase, "任务失败", errorMessage);
    }

    // The task row is authoritative. Never replay a log insert whose commit outcome may be unknown.
    private void writeMovieCheckpointLog(String taskId, String level, String stage, String message, String detail) {
        try {
            writeMovieLog(taskId, level, stage, message, detail);
        } catch (RuntimeException failure) {
            // Log collection never invalidates an already committed upstream ID.
            log.warn("Movie checkpoint log unavailable; durable task checkpoint retained id={}", taskId);
        }
    }

    private void writeSeriesCheckpointLog(String taskId, String level, String stage, String message, String detail) {
        try {
            writeSeriesLog(taskId, level, stage, message, detail);
        } catch (RuntimeException failure) {
            // Log collection never invalidates an already committed upstream ID.
            log.warn("Series checkpoint log unavailable; durable task checkpoint retained id={}", taskId);
        }
    }

    private void settleMovieCancellation(String taskId, OpenListOfflineTaskInfo snapshot) {
        String evidence = cancellationEvidence(snapshot);
        writeMovieLog(taskId, "INFO", "offline_reconciled", evidence, getExistingMovieTask(taskId).getErrorMessage());
        int updated = movieTaskMapper.update(new LambdaUpdateWrapper<MovieMagnetIngestTask>()
                .eq(MovieMagnetIngestTask::getId, taskId).eq(MovieMagnetIngestTask::getOpenlistTaskId, snapshot.id())
                .in(MovieMagnetIngestTask::getStatus, List.of("FAILED", "SUBMITTED", "DOWNLOADING", "INTERRUPTED"))
                .set(MovieMagnetIngestTask::getStatus, "FAILED")
                .set(MovieMagnetIngestTask::getStage, "failed")
                .set(MovieMagnetIngestTask::getFinishedAt, LocalDateTime.now())
                .set(MovieMagnetIngestTask::getErrorMessage, evidence));
        if (updated != 1) throw new IllegalStateException("电影取消结清未持久化，保留认领");
    }

    private void settleSeriesCancellation(String taskId, OpenListOfflineTaskInfo snapshot) {
        String evidence = cancellationEvidence(snapshot);
        writeSeriesLog(taskId, "INFO", "offline_reconciled", evidence, getExistingSeriesTask(taskId).getErrorMessage());
        int updated = seriesTaskMapper.update(new LambdaUpdateWrapper<SeriesMagnetIngestTask>()
                .eq(SeriesMagnetIngestTask::getId, taskId).eq(SeriesMagnetIngestTask::getOpenlistTaskId, snapshot.id())
                .in(SeriesMagnetIngestTask::getStatus, List.of("FAILED", "SUBMITTED", "DOWNLOADING", "INTERRUPTED"))
                .set(SeriesMagnetIngestTask::getStatus, "FAILED")
                .set(SeriesMagnetIngestTask::getStage, "failed")
                .set(SeriesMagnetIngestTask::getFinishedAt, LocalDateTime.now())
                .set(SeriesMagnetIngestTask::getErrorMessage, evidence));
        if (updated != 1) throw new IllegalStateException("剧集取消结清未持久化，保留认领");
    }

    private String cancellationEvidence(OpenListOfflineTaskInfo snapshot) {
        String marker = Integer.valueOf(2).equals(snapshot.state()) && Integer.valueOf(100).equals(snapshot.progress())
                ? "[ORGANIZATION_UNRESOLVED] " : "";
        return marker + "已核实取消后上游停止；保留原 FAILED 和源文件，未重试或整理；upstream=" + snapshot.id()
                + ";state=" + snapshot.state() + ";progress=" + snapshot.progress();
    }


    private OrganizeResult organizeMovieFiles(MovieMagnetIngestTask task) {
        TaskLogWriter taskLogWriter = (level, stage, message, detail) ->
                writeMovieLog(task.getId(), level, stage, message, detail);
        taskLogWriter.write("INFO", "organizing", "正在扫描下载目录并生成整理计划", task.getTempPath());
        List<OpenListFileInfo> files = openListClient.findFiles(task.getTempPath());
        taskLogWriter.write("INFO", "organizing", "扫描完成", "count=" + files.size());
        OrganizationPlan plan = new OrganizationPlan();
        MovieVideoSelection videoSelection = selectMovieVideos(taskLogWriter, plan, files, task);
        Set<String> targetNames = targetNames(task.getSavePath());
        Map<String, String> videoQualityByBaseName = new HashMap<>();
        String mainVideoQuality = "";
        int organized = 0;
        int skipped = videoSelection.skippedCount();
        int videoCount = 0;
        List<StrmDeliveryService.Video> videos = new ArrayList<>();

        for (MovieVideoCandidate candidate : videoSelection.videos()) {
            OpenListFileInfo file = candidate.file();
            MovieSeriesFileRenameService.RenameResult rename = candidate.rename();
            if (durableOrganization(movieLibraryOrganizer, task.getSavePath())
                    && targetNames.contains(rename.fileName())
                    && !(openListClient.normalizePath(file.path()).equals(openListClient.normalizePath(task.getSavePath()))
                    && file.name().equals(rename.fileName())))
                throw new OpenListClientException("电影目标文件名冲突，持久整理禁止自动选副本");
            boolean accepted = planFile(taskLogWriter, task.getSavePath(), targetNames, plan, file, rename.fileName());
            if (accepted) {
                if (!durableOrganization(movieLibraryOrganizer, task.getSavePath()))
                    videos.add(plannedVideo(task.getSavePath(), rename.fileName(), file));
                organized++;
                videoCount++;
                if (videoCount == 1) {
                    mainVideoQuality = rename.quality();
                }
                videoQualityByBaseName.put(rename.quality(), rename.baseName());
            } else {
                skipped++;
            }
        }

        for (OpenListFileInfo file : files) {
            if (renameService.isVideo(file.name())) {
                continue;
            }
            if (!renameService.isSubtitle(file.name())) {
                skipped++;
                skipFile(taskLogWriter, plan, file, "跳过无法识别的文件");
                continue;
            }
            if (videoCount < 1) {
                skipped++;
                preserveSubtitle(taskLogWriter, task.getSavePath(), plan, file);
                continue;
            }

            String sourceQuality = renameService.qualityFull(file.name());
            if (!videoQualityByBaseName.containsKey(sourceQuality) && (videoCount != 1 || StringUtils.hasText(sourceQuality))) {
                preserveSubtitle(taskLogWriter, task.getSavePath(), plan, file);
                continue;
            }
            String matchedQuality = videoQualityByBaseName.containsKey(sourceQuality) ? sourceQuality : mainVideoQuality;
            Optional<MovieSeriesFileRenameService.RenameResult> rename = renameService.movieSubtitle(
                    file.name(),
                    fileTitle(task.getTitle(), task.getOriginalTitle(), "电影标题不能为空"),
                    task.getYear(),
                    matchedQuality
            );
            if (rename.isEmpty()) {
                skipped++;
                preserveSubtitle(taskLogWriter, task.getSavePath(), plan, file);
                continue;
            }
            if (planSubtitle(taskLogWriter, task.getSavePath(), targetNames, plan, file, rename.get().baseName())) {
                organized++;
            } else {
                skipped++;
            }
        }

        executeOrganizationPlan(movieLibraryOrganizer, taskLogWriter, task.getSavePath(), plan, organized, skipped, Set.of(),
                new OrganizationTask("movie", task.getId(), task.getMagnetHash(), videoCount, task.getTmdbId(), null));
        return new OrganizeResult(organized, skipped, videoCount, List.copyOf(videos));
    }

    private MovieVideoSelection selectMovieVideos(
            TaskLogWriter taskLogWriter,
            OrganizationPlan plan,
            List<OpenListFileInfo> files,
            MovieMagnetIngestTask task
    ) {
        Map<String, MovieVideoCandidate> videoByBaseName = new HashMap<>();
        int skipped = 0;
        String title = fileTitle(task.getTitle(), task.getOriginalTitle(), "电影标题不能为空");

        for (OpenListFileInfo file : files) {
            if (!renameService.isVideo(file.name())) {
                continue;
            }
            if (renameService.isMovieSample(file.name())) {
                skipped++;
                plan.preservedDirectories().add(openListClient.normalizePath(file.path()));
                taskLogWriter.write("INFO", "organizing", "保留明确样片，不参与正片整理", file.path() + "/" + file.name());
                continue;
            }
            if (file.size() == null) {
                throw new OpenListClientException(
                        "OpenList 未返回电影视频文件大小: " + file.path() + "/" + file.name()
                );
            }
            if (!renameService.isMovieFeatureVideo(file.name(), file.size())) {
                skipped++;
                skipFile(
                        taskLogWriter,
                        plan,
                        file,
                        "跳过不足 100 MiB 或名称明确为独立推广附件的视频（size=" + file.size() + "）"
                );
                continue;
            }

            MovieSeriesFileRenameService.RenameResult rename = renameService.movieVideo(
                    file.name(),
                    title,
                    task.getYear()
            );
            MovieVideoCandidate candidate = new MovieVideoCandidate(file, rename);
            MovieVideoCandidate retained = videoByBaseName.get(rename.baseName());
            if (retained == null) {
                videoByBaseName.put(rename.baseName(), candidate);
                continue;
            }

            if (durableOrganization(movieLibraryOrganizer, task.getSavePath()))
                throw new OpenListClientException("同一电影版本存在多份文件；持久整理禁止自动选副本或删除");
            skipped++;
            if (compareMovieVideoCandidates(candidate, retained) > 0) {
                skipFile(taskLogWriter, plan, retained.file(), "跳过同一电影版本的较小重复视频");
                videoByBaseName.put(rename.baseName(), candidate);
            } else {
                skipFile(taskLogWriter, plan, file, "跳过同一电影版本的较小重复视频");
            }
        }

        List<MovieVideoCandidate> videos = videoByBaseName.values().stream()
                .sorted(Comparator
                        .comparingLong((MovieVideoCandidate candidate) -> candidate.file().size())
                        .reversed()
                        .thenComparing(candidate -> candidate.file().name(), String.CASE_INSENSITIVE_ORDER))
                .toList();
        return new MovieVideoSelection(videos, skipped);
    }

    private int compareMovieVideoCandidates(MovieVideoCandidate left, MovieVideoCandidate right) {
        int sizeComparison = Long.compare(left.file().size(), right.file().size());
        if (sizeComparison != 0) {
            return sizeComparison;
        }
        return String.CASE_INSENSITIVE_ORDER.compare(left.file().name(), right.file().name());
    }

    private OrganizeResult organizeSeriesFiles(SeriesMagnetIngestTask task) {
        TaskLogWriter taskLogWriter = (level, stage, message, detail) ->
                writeSeriesLog(task.getId(), level, stage, message, detail);
        taskLogWriter.write("INFO", "organizing", "正在扫描下载目录并生成整理计划", task.getTempPath());
        AnimeSeriesOrganizeSelection selection = ANIME_PRODUCT_TYPE.equals(task.getTaskProductType())
                ? selectAnimeSeriesOrganizeFiles(taskLogWriter, task)
                : AnimeSeriesOrganizeSelection.passthrough(openListClient.findFiles(task.getTempPath()));
        List<OpenListFileInfo> files = selection.files();
        taskLogWriter.write("INFO", "organizing", "扫描完成", "count=" + files.size());
        Set<String> targetNames = targetNames(task.getSavePath());
        OrganizationPlan plan = new OrganizationPlan(selection.contentToDeleteByDir());
        Set<String> episodeQualityKeys = new HashSet<>();
        Map<Integer, String> mainQualityByEpisode = new HashMap<>();
        int organized = 0;
        int skipped = 0;
        int videoCount = 0;
        List<StrmDeliveryService.Video> videos = new ArrayList<>();

        for (OpenListFileInfo file : files) {
            if (!renameService.isVideo(file.name())) {
                continue;
            }
            if (file.size() == null || file.size() <= 0)
                throw new OpenListClientException("正式视频字节数缺失，停止整理并保留源文件");
            if (renameService.isPromotionalVideo(file.name(), file.size())) {
                skipped++;
                skipFile(taskLogWriter, plan, file, "跳过文件名完全由明确推广文案组成的辅助视频");
                continue;
            }
            Optional<MovieSeriesFileRenameService.RenameResult> rename = renameService.seriesVideo(
                    file.name(),
                    seriesFileTitle(task),
                    task.getSeasonNumber(), task.getTitle()
            );
            if (rename.isEmpty()) {
                if (renameService.isNonFeatureVideo(file.name())) {
                    skipped++;
                    skipFile(taskLogWriter, plan, file, "跳过已识别的辅助视频");
                    continue;
                }
                throw new OpenListClientException("无法识别集数，已停止整理并保留源文件: "
                        + file.path() + "/" + file.name());
            }
            MovieSeriesFileRenameService.RenameResult result = rename.get();
            boolean alreadyAtTarget = openListClient.normalizePath(file.path())
                    .equals(openListClient.normalizePath(task.getSavePath())) && file.name().equals(result.fileName());
            if (plan.plannedTargetNames().contains(result.fileName())
                    || (targetNames.contains(result.fileName()) && !alreadyAtTarget)) {
                throw new OpenListClientException("视频目标文件名冲突，已停止整理并保留源文件: "
                        + file.path() + "/" + file.name() + " ==> " + result.fileName());
            }
            if (planFile(taskLogWriter, task.getSavePath(), targetNames, plan, file, result.fileName())) {
                if (ANIME_PRODUCT_TYPE.equals(task.getTaskProductType())
                        || !durableOrganization(seriesLibraryOrganizer, task.getSavePath()))
                    videos.add(plannedVideo(task.getSavePath(), result.fileName(), file));
                organized++;
                videoCount++;
                episodeQualityKeys.add(episodeQualityKey(result.episodeNumber(), result.quality()));
                mainQualityByEpisode.putIfAbsent(result.episodeNumber(), result.quality());
            } else {
                skipped++;
            }
        }
        if (videoCount < 1) {
            throw new OpenListClientException("没有识别到可入库的视频文件，已停止整理并保留源文件");
        }

        for (OpenListFileInfo file : files) {
            if (renameService.isVideo(file.name())) {
                continue;
            }
            if (!renameService.isSubtitle(file.name())) {
                skipped++;
                skipFile(taskLogWriter, plan, file, "跳过无法识别的文件");
                continue;
            }
            String sourceQuality = renameService.qualityFull(file.name());
            Optional<MovieSeriesFileRenameService.RenameResult> detected = renameService.seriesSubtitle(
                    file.name(),
                    seriesFileTitle(task),
                    task.getSeasonNumber(),
                    sourceQuality, task.getTitle()
            );
            if (detected.isEmpty()) {
                skipped++;
                preserveSubtitle(taskLogWriter, task.getSavePath(), plan, file);
                continue;
            }
            Integer episodeNumber = detected.get().episodeNumber();
            if (!episodeQualityKeys.contains(episodeQualityKey(episodeNumber, sourceQuality))
                    && (StringUtils.hasText(sourceQuality)
                        || episodeQualityKeys.stream().filter(key -> key.startsWith(episodeNumber + "|")).count() != 1)) {
                preserveSubtitle(taskLogWriter, task.getSavePath(), plan, file);
                continue;
            }
            String matchedQuality = episodeQualityKeys.contains(episodeQualityKey(episodeNumber, sourceQuality))
                    ? sourceQuality
                    : mainQualityByEpisode.get(episodeNumber);
            if (matchedQuality == null) {
                skipped++;
                preserveSubtitle(taskLogWriter, task.getSavePath(), plan, file);
                continue;
            }
            MovieSeriesFileRenameService.RenameResult result = renameService.seriesSubtitle(
                    file.name(),
                    seriesFileTitle(task),
                    task.getSeasonNumber(),
                    matchedQuality, task.getTitle()
            ).orElseThrow();
            if (planSubtitle(taskLogWriter, task.getSavePath(), targetNames, plan, file, result.baseName())) {
                organized++;
            } else {
                skipped++;
            }
        }

        executeOrganizationPlan(
                ANIME_PRODUCT_TYPE.equals(task.getTaskProductType()) ? animeLibraryOrganizer : seriesLibraryOrganizer,
                taskLogWriter,
                task.getSavePath(),
                plan,
                organized,
                skipped,
                ANIME_PRODUCT_TYPE.equals(task.getTaskProductType()) ? selection.skippedDirectoryPaths() : Set.of(),
                new OrganizationTask("series", task.getId(), task.getMagnetHash(), videoCount,
                        task.getTmdbId(), task.getSeasonNumber())
        );
        return new OrganizeResult(organized, skipped, videoCount, List.copyOf(videos));
    }

    private AnimeSeriesOrganizeSelection selectAnimeSeriesOrganizeFiles(
            TaskLogWriter taskLogWriter,
            SeriesMagnetIngestTask task
    ) {
        String rootPath = openListClient.normalizePath(task.getTempPath());
        List<OpenListFileInfo> rootChildren = openListClient.listFiles(rootPath);
        List<OpenListFileInfo> rootFiles = directFiles(rootChildren);
        List<OpenListFileInfo> rootDirectories = directDirectories(rootChildren);
        Map<String, List<String>> contentToDeleteByDir = new LinkedHashMap<>();
        Set<String> skippedDirectoryPaths = new LinkedHashSet<>();

        if (hasRecognizableAnimeSeriesVideo(rootFiles, task)) {
            addAnimeDirectoriesToDelete(taskLogWriter, contentToDeleteByDir, skippedDirectoryPaths, rootPath,
                    rootDirectories.stream().filter(directory -> isKnownAnimeAuxiliaryDirectory(directory.name())).toList());
            return new AnimeSeriesOrganizeSelection(rootFiles, contentToDeleteByDir, skippedDirectoryPaths);
        }

        List<OpenListFileInfo> knownAuxiliaryDirectories = rootDirectories.stream()
                .filter(directory -> isKnownAnimeAuxiliaryDirectory(directory.name()))
                .toList();
        addAnimeDirectoriesToDelete(
                taskLogWriter,
                contentToDeleteByDir,
                skippedDirectoryPaths,
                rootPath,
                knownAuxiliaryDirectories
        );

        List<OpenListFileInfo> selectedFiles = new ArrayList<>();
        selectedFiles.addAll(rootFiles);
        for (OpenListFileInfo directory : rootDirectories) {
            if (isKnownAnimeAuxiliaryDirectory(directory.name())) {
                continue;
            }
            String directoryPath = openListClient.joinPath(rootPath, directory.name());
            List<OpenListFileInfo> children = openListClient.listFiles(directoryPath);
            List<OpenListFileInfo> files = directFiles(children);
            List<OpenListFileInfo> directories = directDirectories(children);
            if (hasRecognizableAnimeSeriesVideo(files, task)) {
                selectedFiles.addAll(files);
                addAnimeDirectoriesToDelete(taskLogWriter, contentToDeleteByDir, skippedDirectoryPaths, directoryPath,
                        directories.stream().filter(child -> isKnownAnimeAuxiliaryDirectory(child.name())).toList());
            }
        }

        return new AnimeSeriesOrganizeSelection(selectedFiles, contentToDeleteByDir, skippedDirectoryPaths);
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

    private boolean hasRecognizableAnimeSeriesVideo(List<OpenListFileInfo> files, SeriesMagnetIngestTask task) {
        return files.stream().anyMatch(file -> renameService.isVideo(file.name())
                && renameService.seriesVideo(
                        file.name(),
                        seriesFileTitle(task),
                        task.getSeasonNumber(), task.getTitle()
                ).isPresent());
    }

    private String seriesFileTitle(SeriesMagnetIngestTask task) {
        if (ANIME_PRODUCT_TYPE.equals(task.getTaskProductType())) {
            return displayTitle(task.getTitle(), task.getOriginalTitle(), "动漫标题不能为空");
        }
        return fileTitle(task.getTitle(), task.getOriginalTitle(), "剧集标题不能为空");
    }

    private void addAnimeDirectoriesToDelete(
            TaskLogWriter taskLogWriter,
            Map<String, List<String>> contentToDeleteByDir,
            Set<String> skippedDirectoryPaths,
            String parentPath,
            List<OpenListFileInfo> directories
    ) {
        addAnimeContentToDelete(contentToDeleteByDir, parentPath, directories.stream().map(OpenListFileInfo::name).toList());
        for (OpenListFileInfo directory : directories) {
            String directoryPath = openListClient.normalizePath(openListClient.joinPath(parentPath, directory.name()));
            skippedDirectoryPaths.add(directoryPath);
            taskLogWriter.write("WARN", "organizing", "跳过辅助目录", directoryPath);
        }
    }

    private void addAnimeContentToDelete(Map<String, List<String>> contentToDeleteByDir, String sourceDir, List<String> names) {
        if (names.isEmpty()) {
            return;
        }
        contentToDeleteByDir.computeIfAbsent(sourceDir, ignored -> new ArrayList<>()).addAll(names);
    }

    private boolean isKnownAnimeAuxiliaryDirectory(String name) {
        String normalized = name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
        return KNOWN_ANIME_AUXILIARY_DIRECTORY_NAMES.contains(normalized);
    }

    private boolean planSubtitle(
            TaskLogWriter writer, String savePath, Set<String> targetNames,
            OrganizationPlan plan, OpenListFileInfo file, String videoName
    ) {
        Optional<String> target = SubtitleFilenamePlanner.automaticName(videoName, file.path() + "/" + file.name());
        if (target.isEmpty() || targetNames.contains(target.get()) || plan.plannedTargetNames().contains(target.get())
                || (!file.name().equals(target.get()) && openListClient.listFiles(file.path()).stream()
                        .anyMatch(sibling -> sibling.name().equalsIgnoreCase(target.get())))) {
            preserveSubtitle(writer, savePath, plan, file);
            return false;
        }
        return planFile(writer, savePath, targetNames, plan, file, target.get());
    }

    private void preserveSubtitle(TaskLogWriter writer, String savePath, OrganizationPlan plan, OpenListFileInfo file) {
        String directory = openListClient.normalizePath(file.path());
        String root = openListClient.normalizePath(savePath);
        while (directory.startsWith(root + "/")) {
            plan.preservedDirectories().add(directory);
            directory = parentPath(directory);
        }
        writer.write("INFO", "organizing", "保留字幕原名及目录", file.path() + "/" + file.name());
    }

    private boolean planFile(
            TaskLogWriter taskLogWriter,
            String savePath,
            Set<String> targetNames,
            OrganizationPlan plan,
            OpenListFileInfo file,
            String targetName
    ) {
        String filePath = openListClient.normalizePath(file.path());
        String normalizedSavePath = openListClient.normalizePath(savePath);
        if (filePath.equals(normalizedSavePath) && file.name().equals(targetName)) {
            plan.plannedTargetNames().add(targetName);
            return true;
        }

        if (targetNames.contains(targetName) || plan.plannedTargetNames().contains(targetName)) {
            taskLogWriter.write("WARN", "organizing", "目标文件已存在或重复，删除当前文件", file.path() + "/" + file.name());
            plan.deleteByDir().computeIfAbsent(file.path(), ignored -> new ArrayList<>()).add(file.name());
            return false;
        }

        if (!file.name().equals(targetName)) {
            plan.renameByDir().computeIfAbsent(file.path(), ignored -> new HashMap<>()).put(file.name(), targetName);
        }
        if (!filePath.equals(normalizedSavePath)) {
            plan.moveByDir().computeIfAbsent(file.path(), ignored -> new ArrayList<>()).add(targetName);
        }
        plan.plannedTargetNames().add(targetName);
        return true;
    }

    private void skipFile(
            TaskLogWriter taskLogWriter,
            OrganizationPlan plan,
            OpenListFileInfo file,
            String message
    ) {
        taskLogWriter.write("WARN", "organizing", message, file.path() + "/" + file.name());
        plan.deleteByDir().computeIfAbsent(file.path(), ignored -> new ArrayList<>()).add(file.name());
    }

    private void executeOrganizationPlan(
            TaskLogWriter taskLogWriter,
            String savePath,
            OrganizationPlan plan,
            int organized,
            int skipped
    ) {
        executeOrganizationPlan(taskLogWriter, savePath, plan, organized, skipped, Set.of());
    }

    private void executeOrganizationPlan(
            TaskLogWriter taskLogWriter,
            String savePath,
            OrganizationPlan plan,
            int organized,
            int skipped,
            Set<String> skippedDirectoryPaths
    ) {
        int renameCount = countRenameOperations(plan.renameByDir());
        int moveCount = countFileOperations(plan.moveByDir());
        int deleteCount = countFileOperations(plan.deleteByDir());
        taskLogWriter.write(
                "INFO",
                "organizing",
                "整理计划已生成",
                "rename=" + renameCount + ", move=" + moveCount + ", delete=" + deleteCount
                        + ", organized=" + organized + ", skipped=" + skipped
        );

        for (Map.Entry<String, Map<String, String>> entry : plan.renameByDir().entrySet()) {
            List<Map<String, String>> batches = chunkMap(entry.getValue());
            for (int index = 0; index < batches.size(); index++) {
                Map<String, String> batch = batches.get(index);
                String detail = sourceBatchDetail(entry.getKey(), batch.size(), index + 1, batches.size());
                taskLogWriter.write("INFO", "organizing", "正在批量重命名文件", detail);
                openListClient.batchRename(entry.getKey(), batch);
                taskLogWriter.write("INFO", "organizing", "批量重命名完成", detail);
                for (Map.Entry<String, String> renameEntry : batch.entrySet()) {
                    taskLogWriter.write("INFO", "organizing", "重命名文件", renameEntry.getKey() + " ==> " + renameEntry.getValue());
                }
            }
        }
        for (Map.Entry<String, List<String>> entry : plan.moveByDir().entrySet()) {
            List<List<String>> batches = chunkList(entry.getValue());
            for (int index = 0; index < batches.size(); index++) {
                List<String> batch = batches.get(index);
                String detail = moveBatchDetail(entry.getKey(), savePath, batch.size(), index + 1, batches.size());
                taskLogWriter.write("INFO", "organizing", "正在批量移动文件到目标目录", detail);
                openListClient.move(entry.getKey(), savePath, batch);
                taskLogWriter.write("INFO", "organizing", "批量移动完成", detail);
                for (String name : batch) {
                    taskLogWriter.write("INFO", "organizing", "移动文件到目标目录", name);
                }
            }
        }
        for (Map.Entry<String, List<String>> entry : plan.deleteByDir().entrySet()) {
            List<List<String>> batches = chunkList(entry.getValue());
            for (int index = 0; index < batches.size(); index++) {
                List<String> batch = batches.get(index);
                String detail = sourceBatchDetail(entry.getKey(), batch.size(), index + 1, batches.size());
                taskLogWriter.write("INFO", "organizing", "正在删除跳过文件", detail);
                openListClient.remove(entry.getKey(), batch);
                taskLogWriter.write("INFO", "organizing", "跳过文件删除完成", detail);
                for (String name : batch) {
                    taskLogWriter.write("INFO", "organizing", "删除跳过文件", entry.getKey() + "/" + name);
                }
            }
        }
        String normalizedSavePath = openListClient.normalizePath(savePath);
        taskLogWriter.write("INFO", "organizing", "正在清理空目录", normalizedSavePath);
        cleanupEmptyDirectories(taskLogWriter, normalizedSavePath, normalizedSavePath, skippedDirectoryPaths);
        taskLogWriter.write("INFO", "organizing", "空目录清理完成", normalizedSavePath);
    }

    private void executeOrganizationPlan(
            LibraryOrganizer libraryOrganizer,
            TaskLogWriter taskLogWriter,
            String savePath,
            OrganizationPlan plan,
            int organized,
            int skipped,
            Set<String> cleanupExcludedDirectories
    ) {
        executeOrganizationPlan(libraryOrganizer, taskLogWriter, savePath, plan, organized, skipped, cleanupExcludedDirectories, null);
    }

    private OrganizationRecoveryJournal.FrozenTaskEvidence frozenOrganizationEvidence(OrganizationTask context) {
        if (context.type().equals("movie")) {
            var task = getExistingMovieTask(context.id());
            String evidence = movieTaskLogMapper.selectList(new LambdaQueryWrapper<MovieMagnetIngestTaskLog>()
                    .eq(MovieMagnetIngestTaskLog::getTaskId, task.getId())
                    .in(MovieMagnetIngestTaskLog::getStage, List.of("submission_safety", "organization_recovery_evidence"))
                    .orderByDesc(MovieMagnetIngestTaskLog::getId)).stream().map(MovieMagnetIngestTaskLog::getDetail)
                    .filter(java.util.Objects::nonNull).findFirst().orElse("");
            return new OrganizationRecoveryJournal.FrozenTaskEvidence(task.getTitle(), task.getOriginalTitle(), task.getYear(),
                    task.getTmdbId(), null, task.getReleaseTitle(), evidence, task.getStatus());
        }
        var task = getExistingSeriesTask(context.id());
        String evidence = seriesTaskLogMapper.selectList(new LambdaQueryWrapper<SeriesMagnetIngestTaskLog>()
                .eq(SeriesMagnetIngestTaskLog::getTaskId, task.getId())
                .in(SeriesMagnetIngestTaskLog::getStage, List.of("submission_safety", "organization_recovery_evidence"))
                .orderByDesc(SeriesMagnetIngestTaskLog::getId)).stream().map(SeriesMagnetIngestTaskLog::getDetail)
                .filter(java.util.Objects::nonNull).findFirst().orElse("");
        return new OrganizationRecoveryJournal.FrozenTaskEvidence(task.getTitle(), task.getOriginalTitle(), null,
                task.getTmdbId(), task.getSeasonNumber(), task.getReleaseTitle(), evidence, task.getStatus());
    }

    private record OrganizationTask(String type, String id, String hash, int videos, Integer tmdbId, Integer season) {}

    private void executeOrganizationPlan(
            LibraryOrganizer libraryOrganizer, TaskLogWriter taskLogWriter, String savePath, OrganizationPlan plan,
            int organized, int skipped, Set<String> cleanupExcludedDirectories, OrganizationTask task
    ) {
        int renameCount = countRenameOperations(plan.renameByDir());
        int moveCount = countFileOperations(plan.moveByDir());
        int deleteCount = countFileOperations(plan.deleteByDir());
        taskLogWriter.write(
                "INFO",
                "organizing",
                "整理计划已生成",
                "rename=" + renameCount + ", move=" + moveCount + ", delete=" + deleteCount
                        + ", organized=" + organized + ", skipped=" + skipped
        );
        Set<String> excludedDirectories = new LinkedHashSet<>(cleanupExcludedDirectories);
        excludedDirectories.addAll(plan.preservedDirectories());
        LibraryOrganizationPlan organizationPlan = LibraryOrganizationPlan.fromGroupedOperations(
                savePath,
                plan.renameByDir(),
                plan.moveByDir(),
                plan.deleteByDir(),
                plan.plannedTargetNames(),
                excludedDirectories
        ).preservingSourceFiles(openListClient.findFiles(savePath).stream()
                .filter(file -> renameService.isSubtitle(file.name()))
                .map(file -> openListClient.joinPath(file.path(), file.name()))
                .collect(java.util.stream.Collectors.toSet()));
        if (task != null && durableOrganization(libraryOrganizer, savePath)) {
            organizationJournal.organize(task.type(), task.id(), organizationPlan, organized, skipped,
                    task.videos(), task.tmdbId(), task.season(), task.hash(), frozenOrganizationEvidence(task));
            return;
        }
        libraryOrganizer.organize(
                organizationPlan,
                (message, detail) -> taskLogWriter.write("INFO", "organizing", message, detail)
        );
    }

    private void cleanupEmptyDirectories(
            TaskLogWriter taskLogWriter,
            String rootPath,
            String currentPath,
            Set<String> skippedDirectoryPaths
    ) {
        List<OpenListFileInfo> children;
        try {
            children = openListClient.listFiles(currentPath);
        } catch (RuntimeException exception) {
            taskLogWriter.write("WARN", "organizing", "扫描空目录失败，跳过清理", currentPath);
            return;
        }

        for (OpenListFileInfo child : children) {
            if (Boolean.TRUE.equals(child.isDir())) {
                String childPath = openListClient.normalizePath(openListClient.joinPath(currentPath, child.name()));
                if (skippedDirectoryPaths.contains(childPath)) {
                    continue;
                }
                cleanupEmptyDirectories(taskLogWriter, rootPath, childPath, skippedDirectoryPaths);
            }
        }

        if (openListClient.normalizePath(currentPath).equals(openListClient.normalizePath(rootPath))) {
            return;
        }

        try {
            if (openListClient.listFiles(currentPath).isEmpty()) {
                openListClient.remove(parentPath(currentPath), List.of(pathName(currentPath)));
                taskLogWriter.write("INFO", "organizing", "删除空目录", currentPath);
            }
        } catch (RuntimeException exception) {
            taskLogWriter.write("WARN", "organizing", "删除空目录失败", currentPath);
        }
    }

    private MovieTaskPlan buildMoviePlan(MovieMagnetIngestRequest request) {
        if (request == null) {
            throw badRequest("请求不能为空");
        }
        String magnet = normalizeMagnet(request.magnet());
        String magnetHash = extractMagnetHash(magnet);
        int year = validateMovieYear(request.year());
        String title = displayTitle(request.title(), request.originalTitle(), "电影标题不能为空");
        String fileTitle = fileTitle(request.title(), request.originalTitle(), "电影标题不能为空");
        String rootPath = configuredRootPath(targetRegistry.creationRoot("MOVIE", openListProperties.getMovieRootPath()), "OpenList 电影基础路径尚未配置");
        String folderName = renameService.movieFolderName(fileTitle, year);
        String savePath = openListClient.joinPath(rootPath, folderName);
        return new MovieTaskPlan(
                magnet,
                magnetHash,
                title,
                trimToNull(request.originalTitle()),
                year,
                request.tmdbId(),
                rootPath,
                savePath
        );
    }

    String seasonDirectory(String category, String title, String originalTitle, int season) {
        if ("ANIME".equals(category)) return renderAnimeSeasonPath(title, season);
        String root = configuredRootPath(targetRegistry.creationRoot("TV", openListProperties.getTvRootPath()), "剧集基础路径尚未配置");
        String folder = renameService.seriesFolderName(fileTitle(title, originalTitle, "剧集标题不能为空"));
        return openListClient.joinPath(openListClient.joinPath(root, folder), renameService.seasonFolderName(season));
    }

    private SeriesTaskPlan buildSeriesPlan(SeriesMagnetIngestRequest request) {
        if (request == null) {
            throw badRequest("请求不能为空");
        }
        String magnet = normalizeMagnet(request.magnet());
        String magnetHash = extractMagnetHash(magnet);
        int seasonNumber = validateSeasonNumber(request.seasonNumber());
        String title = displayTitle(request.title(), request.originalTitle(), "剧集标题不能为空");
        String fileTitle = fileTitle(request.title(), request.originalTitle(), "剧集标题不能为空");
        String rootPath = configuredRootPath(targetRegistry.creationRoot("TV", openListProperties.getTvRootPath()), "OpenList 剧集基础路径尚未配置");
        String seriesName = renameService.seriesFolderName(fileTitle);
        String seasonFolder = renameService.seasonFolderName(seasonNumber);
        String savePath = openListClient.joinPath(openListClient.joinPath(rootPath, seriesName), seasonFolder);
        return new SeriesTaskPlan(
                magnet,
                magnetHash,
                title,
                trimToNull(request.originalTitle()),
                seasonNumber,
                request.tmdbId(),
                seriesName,
                seasonFolder,
                savePath
        );
    }

    private SeriesTaskPlan buildAnimeSeasonSeriesPlan(SeriesMagnetIngestRequest request) {
        if (request == null) {
            throw badRequest("请求不能为空");
        }
        String magnet = normalizeMagnet(request.magnet());
        String magnetHash = extractMagnetHash(magnet);
        int seasonNumber = validateSeasonNumber(request.seasonNumber());
        String title = displayTitle(request.title(), request.originalTitle(), "动漫标题不能为空");
        String originalTitle = trimToNull(request.originalTitle());
        String seriesName = renameService.seriesFolderName(title);
        String seasonFolder = renameService.seasonFolderName(seasonNumber);
        String savePath = renderAnimeSeasonPath(title, seasonNumber);
        return new SeriesTaskPlan(
                magnet,
                magnetHash,
                title,
                originalTitle,
                seasonNumber,
                request.tmdbId(),
                seriesName,
                seasonFolder,
                savePath
        );
    }

    String renderAnimeSeasonPath(String title, int seasonNumber) {
        String template = cleanConfigValue(targetRegistry.creationAnimeTemplate(openListProperties.getAnimePathTemplate()));
        if (!StringUtils.hasText(template)) {
            throw serviceUnavailable("OpenList 动漫保存路径尚未配置");
        }
        String folderTitle = sanitizePathSegment(title);
        String path = replaceTemplateValue(template, "themoviedbName", folderTitle);
        path = replaceTemplateValue(path, "title", folderTitle);
        path = replaceTemplateValue(path, "season", String.valueOf(seasonNumber));
        path = replaceTemplateValue(path, "seasonFormat", String.format("%02d", seasonNumber));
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

    private String replaceTemplateValue(String template, String key, String value) {
        return template
                .replace("{" + key + "}", value)
                .replace("${" + key + "}", value);
    }

    private String normalizeMagnet(String magnet) {
        String normalized = magnet == null ? "" : magnet.trim();
        if (!normalized.toLowerCase(Locale.ROOT).startsWith("magnet:?")) {
            throw badRequest("magnet 链接需以 magnet:? 开头");
        }
        return normalized;
    }

    private String extractMagnetHash(String magnet) {
        Matcher matcher = MAGNET_HASH_PATTERN.matcher(magnet);
        if (!matcher.find()) {
            throw badRequest("magnet 缺少 btih hash");
        }
        return matcher.group(1).toLowerCase(Locale.ROOT);
    }

    private int validateMovieYear(Integer year) {
        int maxYear = Year.now().getValue() + 2;
        if (year == null || year < FIRST_MOVIE_YEAR || year > maxYear) {
            throw badRequest("年份无效");
        }
        return year;
    }

    private int validateSeasonNumber(Integer seasonNumber) {
        if (seasonNumber == null || seasonNumber < 1) {
            throw badRequest("季数无效");
        }
        return seasonNumber;
    }

    private String displayTitle(String title, String originalTitle, String missingMessage) {
        String normalizedTitle = trimToNull(title);
        if (StringUtils.hasText(normalizedTitle)) {
            return normalizedTitle;
        }
        String normalizedOriginalTitle = trimToNull(originalTitle);
        if (StringUtils.hasText(normalizedOriginalTitle)) {
            return normalizedOriginalTitle;
        }
        throw badRequest(missingMessage);
    }

    private String fileTitle(String title, String originalTitle, String missingMessage) {
        String normalizedOriginalTitle = trimToNull(originalTitle);
        if (StringUtils.hasText(normalizedOriginalTitle)) {
            return normalizedOriginalTitle;
        }
        String normalizedTitle = trimToNull(title);
        if (StringUtils.hasText(normalizedTitle)) {
            return normalizedTitle;
        }
        throw badRequest(missingMessage);
    }

    private String configuredRootPath(String configuredPath, String missingMessage) {
        String cleanedPath = cleanConfigValue(configuredPath);
        if (!StringUtils.hasText(cleanedPath)) {
            throw serviceUnavailable(missingMessage);
        }
        return openListClient.normalizePath(cleanedPath);
    }

    private String cleanConfigValue(String value) {
        if (!StringUtils.hasText(value)) {
            return "";
        }
        String cleaned = value.trim();
        if (cleaned.length() >= 2
                && ((cleaned.startsWith("'") && cleaned.endsWith("'"))
                || (cleaned.startsWith("\"") && cleaned.endsWith("\"")))) {
            cleaned = cleaned.substring(1, cleaned.length() - 1).trim();
        }
        return cleaned;
    }

    private Set<String> targetNames(String savePath) {
        return openListClient.listFiles(savePath).stream()
                .map(OpenListFileInfo::name)
                .collect(HashSet::new, HashSet::add, HashSet::addAll);
    }

    private String offlineProgressMessage(Integer progress) {
        if (progress == null) {
            return "云端下载进行中";
        }
        return "云端下载进度 " + progress + "%";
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


    private void safeDeleteOpenListTask(TaskLogWriter taskLogWriter, String openListTaskId) {
        try {
            openListClient.deleteOfflineTask(openListTaskId);
        } catch (RuntimeException exception) {
            taskLogWriter.write("WARN", "downloading", "删除 OpenList 离线任务记录失败，继续后续整理", null);
        }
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

    private String sourceBatchDetail(String sourceDir, int count) {
        return "srcDir=" + sourceDir + ", count=" + count;
    }

    private String sourceBatchDetail(String sourceDir, int count, int batchNumber, int batchCount) {
        return sourceBatchDetail(sourceDir, count) + ", batch=" + batchNumber + "/" + batchCount;
    }

    private String moveBatchDetail(String sourceDir, String destinationDir, int count) {
        return "srcDir=" + sourceDir + ", dstDir=" + destinationDir + ", count=" + count;
    }

    private String moveBatchDetail(String sourceDir, String destinationDir, int count, int batchNumber, int batchCount) {
        return moveBatchDetail(sourceDir, destinationDir, count) + ", batch=" + batchNumber + "/" + batchCount;
    }

    private List<Map<String, String>> chunkMap(Map<String, String> values) {
        List<Map.Entry<String, String>> entries = new ArrayList<>(values.entrySet());
        List<Map<String, String>> chunks = new ArrayList<>();
        for (int start = 0; start < entries.size(); start += OPENLIST_ORGANIZE_BATCH_SIZE) {
            Map<String, String> chunk = new LinkedHashMap<>();
            for (Map.Entry<String, String> entry : entries.subList(
                    start,
                    Math.min(start + OPENLIST_ORGANIZE_BATCH_SIZE, entries.size())
            )) {
                chunk.put(entry.getKey(), entry.getValue());
            }
            chunks.add(chunk);
        }
        return chunks;
    }

    private List<List<String>> chunkList(List<String> values) {
        List<List<String>> chunks = new ArrayList<>();
        for (int start = 0; start < values.size(); start += OPENLIST_ORGANIZE_BATCH_SIZE) {
            chunks.add(new ArrayList<>(values.subList(
                    start,
                    Math.min(start + OPENLIST_ORGANIZE_BATCH_SIZE, values.size())
            )));
        }
        return chunks;
    }

    private String parentPath(String path) {
        String normalized = openListClient.normalizePath(path);
        int index = normalized.lastIndexOf('/');
        return index <= 0 ? "/" : normalized.substring(0, index);
    }

    private String pathName(String path) {
        String normalized = openListClient.normalizePath(path);
        int index = normalized.lastIndexOf('/');
        return index < 0 ? normalized : normalized.substring(index + 1);
    }

    private String episodeQualityKey(Integer episodeNumber, String quality) {
        return episodeNumber + "|" + (quality == null ? "" : quality);
    }

    private void updateMovieTask(
            String taskId,
            String status,
            String stage,
            String openListTaskId,
            OrganizeResult result,
            String errorMessage
    ) {
        var failedTask = "FAILED".equals(status) ? movieTaskMapper.selectById(taskId) : null;
        LambdaUpdateWrapper<MovieMagnetIngestTask> updateWrapper = new LambdaUpdateWrapper<MovieMagnetIngestTask>()
                .eq(MovieMagnetIngestTask::getId, taskId)
                .set(MovieMagnetIngestTask::getStatus, status)
                .set(MovieMagnetIngestTask::getStage, stage);
        if (openListTaskId != null) {
            updateWrapper.set(MovieMagnetIngestTask::getOpenlistTaskId, openListTaskId);
        }
        if (result != null) {
            updateWrapper
                    .set(MovieMagnetIngestTask::getOrganizedCount, result.organizedCount())
                    .set(MovieMagnetIngestTask::getSkippedCount, result.skippedCount());
        }
        if (errorMessage != null) {
            updateWrapper.set(MovieMagnetIngestTask::getErrorMessage, truncate(errorMessage, 1000));
        }
        if ("SUCCEEDED".equals(status)) updateWrapper.set(MovieMagnetIngestTask::getErrorMessage, null);
        if (TERMINAL_STATUSES.contains(status)) {
            updateWrapper.set(MovieMagnetIngestTask::getFinishedAt, LocalDateTime.now());
        }
        if (movieTaskMapper.update(updateWrapper) != 1) throw new IllegalStateException("电影任务检查点未持久化，保留认领");
        if (failedTask != null) {
            taskNotifier.failed("movie", taskId, failedTask.getCreatedByUserId(), failedTask.getTitle(), failedTask.getStage(), errorMessage);
        }
    }

    private void updateSeriesTask(
            String taskId,
            String status,
            String stage,
            String openListTaskId,
            OrganizeResult result,
            String errorMessage
    ) {
        var failedTask = "FAILED".equals(status) ? seriesTaskMapper.selectById(taskId) : null;
        LambdaUpdateWrapper<SeriesMagnetIngestTask> updateWrapper = new LambdaUpdateWrapper<SeriesMagnetIngestTask>()
                .eq(SeriesMagnetIngestTask::getId, taskId)
                .set(SeriesMagnetIngestTask::getStatus, status)
                .set(SeriesMagnetIngestTask::getStage, stage);
        if (openListTaskId != null) {
            updateWrapper.set(SeriesMagnetIngestTask::getOpenlistTaskId, openListTaskId);
        }
        if (result != null) {
            updateWrapper
                    .set(SeriesMagnetIngestTask::getOrganizedCount, result.organizedCount())
                    .set(SeriesMagnetIngestTask::getSkippedCount, result.skippedCount());
        }
        if (errorMessage != null) {
            updateWrapper.set(SeriesMagnetIngestTask::getErrorMessage, truncate(errorMessage, 1000));
        }
        if ("SUCCEEDED".equals(status)) updateWrapper.set(SeriesMagnetIngestTask::getErrorMessage, null);
        if (TERMINAL_STATUSES.contains(status)) {
            updateWrapper.set(SeriesMagnetIngestTask::getFinishedAt, LocalDateTime.now());
        }
        if (seriesTaskMapper.update(updateWrapper) != 1) throw new IllegalStateException("剧集任务检查点未持久化，保留认领");
        if (failedTask != null) {
            taskNotifier.failed("series", taskId, failedTask.getCreatedByUserId(), failedTask.getTitle(), failedTask.getStage(), errorMessage);
        }
    }

    private void removeMovieTaskAfterCreationFailure(String taskId, RuntimeException cause) {
        try {
            movieTaskLogMapper.delete(new LambdaQueryWrapper<MovieMagnetIngestTaskLog>()
                    .eq(MovieMagnetIngestTaskLog::getTaskId, taskId));
        } catch (RuntimeException cleanupException) {
            cause.addSuppressed(cleanupException);
        }
        try {
            movieTaskMapper.deleteById(taskId);
        } catch (RuntimeException cleanupException) {
            cause.addSuppressed(cleanupException);
        }
    }

    private void removeSeriesTaskAfterCreationFailure(String taskId, RuntimeException cause) {
        try {
            seriesTaskLogMapper.delete(new LambdaQueryWrapper<SeriesMagnetIngestTaskLog>()
                    .eq(SeriesMagnetIngestTaskLog::getTaskId, taskId));
        } catch (RuntimeException cleanupException) {
            cause.addSuppressed(cleanupException);
        }
        try {
            seriesTaskMapper.deleteById(taskId);
        } catch (RuntimeException cleanupException) {
            cause.addSuppressed(cleanupException);
        }
    }

    private void writeMovieLog(String taskId, String level, String stage, String message, String detail) {
        MovieMagnetIngestTaskLog taskLog = new MovieMagnetIngestTaskLog();
        taskLog.setTaskId(taskId);
        taskLog.setLevel(level);
        taskLog.setStage(stage);
        taskLog.setMessage(message);
        taskLog.setDetail(detail);
        movieTaskLogMapper.insert(taskLog);
    }

    private void writeSeriesLog(String taskId, String level, String stage, String message, String detail) {
        SeriesMagnetIngestTaskLog taskLog = new SeriesMagnetIngestTaskLog();
        taskLog.setTaskId(taskId);
        taskLog.setLevel(level);
        taskLog.setStage(stage);
        taskLog.setMessage(message);
        taskLog.setDetail(detail);
        seriesTaskLogMapper.insert(taskLog);
    }

    private void refreshMovieTaskUpdatedAt(String taskId) {
        movieTaskMapper.update(new LambdaUpdateWrapper<MovieMagnetIngestTask>()
                .eq(MovieMagnetIngestTask::getId, taskId)
                .set(MovieMagnetIngestTask::getUpdatedAt, LocalDateTime.now()));
    }

    private void refreshSeriesTaskUpdatedAt(String taskId) {
        seriesTaskMapper.update(new LambdaUpdateWrapper<SeriesMagnetIngestTask>()
                .eq(SeriesMagnetIngestTask::getId, taskId)
                .set(SeriesMagnetIngestTask::getUpdatedAt, LocalDateTime.now()));
    }

    private MovieMagnetIngestTask getExistingMovieTask(String taskId) {
        MovieMagnetIngestTask task = movieTaskMapper.selectById(taskId);
        if (task == null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "任务不存在", HttpStatus.NOT_FOUND);
        }
        return task;
    }

    private SeriesMagnetIngestTask getExistingSeriesTask(String taskId) {
        SeriesMagnetIngestTask task = seriesTaskMapper.selectById(taskId);
        if (task == null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "任务不存在", HttpStatus.NOT_FOUND);
        }
        return task;
    }

    private MovieMagnetIngestTask getAccessibleMovieTask(String taskId, User user) {
        MovieMagnetIngestTask task = getExistingMovieTask(taskId);
        if (!canAccessMovieTask(user, task)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "任务不存在", HttpStatus.NOT_FOUND);
        }
        return task;
    }

    private SeriesMagnetIngestTask getAccessibleSeriesTask(String taskId, User user) {
        SeriesMagnetIngestTask task = getExistingSeriesTask(taskId);
        if (!canAccessSeriesTask(user, task)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "任务不存在", HttpStatus.NOT_FOUND);
        }
        return task;
    }

    private boolean canAccessMovieTask(User user, MovieMagnetIngestTask task) {
        return isAdmin(user) || (task.getCreatedByUserId() != null && task.getCreatedByUserId().equals(user.getId()));
    }

    private boolean canAccessSeriesTask(User user, SeriesMagnetIngestTask task) {
        return isAdmin(user) || (task.getCreatedByUserId() != null && task.getCreatedByUserId().equals(user.getId()));
    }

    private boolean isAdmin(User user) {
        return user != null && ADMIN_ROLE.equalsIgnoreCase(user.getRole());
    }

    private MovieMagnetIngestTaskResponse toMovieResponse(MovieMagnetIngestTask task) {
        List<String> resolutionTags = deserializeTags(task.getResolutionTags());
        return new MovieMagnetIngestTaskResponse(
                task.getId(),
                task.getCreatedByUserId(),
                task.getStatus(),
                task.getStage(),
                task.getTitle(),
                task.getOriginalTitle(),
                task.getYear(),
                task.getSourceType() == null ? "MANUAL_MAGNET" : task.getSourceType(),
                task.getReleaseTitle(),
                task.getReleaseIndexer(),
                task.getReleaseSize(),
                resolutionTags,
                task.getQualityTag() != null
                        ? task.getQualityTag()
                        : resolutionTags.stream().findFirst().orElse(null),
                deserializeTags(task.getDynamicRangeTags()),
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

    private SeriesMagnetIngestTaskResponse toSeriesResponse(SeriesMagnetIngestTask task) {
        List<String> resolutionTags = deserializeTags(task.getResolutionTags());
        return new SeriesMagnetIngestTaskResponse(
                task.getId(),
                task.getCreatedByUserId(),
                task.getStatus(),
                task.getStage(),
                task.getTitle(),
                task.getOriginalTitle(),
                task.getSeasonNumber(),
                seriesTaskProductType(task),
                task.getSourceType() == null ? "MANUAL_MAGNET" : task.getSourceType(),
                task.getReleaseTitle(),
                task.getReleaseIndexer(),
                task.getReleaseSize(),
                resolutionTags,
                task.getQualityTag() != null
                        ? task.getQualityTag()
                        : resolutionTags.stream().findFirst().orElse(null),
                deserializeTags(task.getDynamicRangeTags()),
                task.getSeriesName(),
                task.getSeasonFolder(),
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

    private MovieMagnetIngestTaskLogResponse toMovieLogResponse(MovieMagnetIngestTaskLog taskLog) {
        return new MovieMagnetIngestTaskLogResponse(
                taskLog.getId(),
                taskLog.getTaskId(),
                taskLog.getLevel(),
                taskLog.getStage(),
                taskLog.getMessage(),
                taskLog.getDetail(),
                taskLog.getCreatedAt()
        );
    }

    private SeriesMagnetIngestTaskLogResponse toSeriesLogResponse(SeriesMagnetIngestTaskLog taskLog) {
        return new SeriesMagnetIngestTaskLogResponse(
                taskLog.getId(),
                taskLog.getTaskId(),
                taskLog.getLevel(),
                taskLog.getStage(),
                taskLog.getMessage(),
                taskLog.getDetail(),
                taskLog.getCreatedAt()
        );
    }

    private BusinessException mapDirectoryPrepareException(
            OpenListDirectoryPrepareException exception,
            String missingRootMessage
    ) {
        if (exception.getReason() == OpenListDirectoryPrepareException.Reason.ROOT_NOT_FOUND) {
            return serviceUnavailable(missingRootMessage);
        }
        if (exception.getReason() == OpenListDirectoryPrepareException.Reason.PATH_OUTSIDE_ROOT) {
            return internalError("OpenList 路径配置无效");
        }
        return new BusinessException(
                ErrorCode.INTERNAL_ERROR,
                "OpenList 目标目录创建失败",
                HttpStatus.BAD_GATEWAY
        );
    }

    private String seriesTaskProductType(SeriesMagnetIngestTask task) {
        return StringUtils.hasText(task.getTaskProductType()) ? task.getTaskProductType() : SERIES_PRODUCT_TYPE;
    }

    private BusinessException badRequest(String message) {
        return new BusinessException(ErrorCode.BAD_REQUEST, message);
    }

    private BusinessException serviceUnavailable(String message) {
        return new BusinessException(ErrorCode.SERVICE_UNAVAILABLE, message, HttpStatus.SERVICE_UNAVAILABLE);
    }

    private BusinessException internalError(String message) {
        return new BusinessException(ErrorCode.INTERNAL_ERROR, message, HttpStatus.INTERNAL_SERVER_ERROR);
    }

    private String trimToNull(String value) {
        return StringUtils.hasText(value) ? value.trim() : null;
    }

    private void applyReleaseMetadata(MovieMagnetIngestTask task, ReleaseIngestMetadata metadata) {
        List<String> resolutionTags = metadata.resolutionTags() == null ? List.of() : metadata.resolutionTags();
        task.setSourceType(trimToNull(metadata.sourceType()));
        task.setReleaseTitle(trimToNull(metadata.releaseTitle()));
        task.setReleaseIndexer(trimToNull(metadata.releaseIndexer()));
        task.setReleaseSize(metadata.releaseSize());
        task.setReleaseIndexerId(metadata.releaseIndexerId());
        task.setReleaseGuid(trimToNull(metadata.releaseGuid()));
        task.setResolutionTags(serializeTags(resolutionTags));
        task.setQualityTag(resolutionTags.stream().findFirst().map(this::trimToNull).orElse(null));
        task.setDynamicRangeTags(serializeTags(metadata.dynamicRangeTags()));
    }

    private void applyReleaseMetadata(SeriesMagnetIngestTask task, ReleaseIngestMetadata metadata) {
        List<String> resolutionTags = metadata.resolutionTags() == null ? List.of() : metadata.resolutionTags();
        task.setSourceType(trimToNull(metadata.sourceType()));
        task.setReleaseTitle(trimToNull(metadata.releaseTitle()));
        task.setReleaseIndexer(trimToNull(metadata.releaseIndexer()));
        task.setReleaseSize(metadata.releaseSize());
        task.setReleaseIndexerId(metadata.releaseIndexerId());
        task.setReleaseGuid(trimToNull(metadata.releaseGuid()));
        task.setResolutionTags(serializeTags(resolutionTags));
        task.setQualityTag(resolutionTags.stream().findFirst().map(this::trimToNull).orElse(null));
        task.setDynamicRangeTags(serializeTags(metadata.dynamicRangeTags()));
    }

    private String serializeTags(List<String> tags) {
        if (tags == null || tags.isEmpty()) {
            return null;
        }
        List<String> cleanedTags = tags.stream()
                .map(this::trimToNull)
                .filter(tag -> StringUtils.hasText(tag))
                .distinct()
                .toList();
        return cleanedTags.isEmpty() ? null : String.join(",", cleanedTags);
    }

    private List<String> deserializeTags(String value) {
        if (!StringUtils.hasText(value)) {
            return List.of();
        }
        return Arrays.stream(value.split(","))
                .map(this::trimToNull)
                .filter(tag -> StringUtils.hasText(tag))
                .toList();
    }

    private String safeMessage(Exception exception) {
        if (OfflineIngestScheduler.isTransientJdbcFailure(exception)
                && !(exception instanceof OpenListClientException)) return "数据库连接暂不可用，任务检查点待核实";
        String message = exception.getMessage();
        return StringUtils.hasText(message) ? truncate(message, 1000) : "任务执行失败";
    }

    private String truncate(String value, int maxLength) {
        if (value == null || value.length() <= maxLength) {
            return value;
        }
        return value.substring(0, maxLength);
    }


    @FunctionalInterface
    private interface TaskLogWriter {
        void write(String level, String stage, String message, String detail);
    }

    private record MovieTaskPlan(
            String magnet,
            String magnetHash,
            String title,
            String originalTitle,
            Integer year,
            Integer tmdbId,
            String rootPath,
            String savePath
    ) {
    }

    private record SeriesTaskPlan(
            String magnet,
            String magnetHash,
            String title,
            String originalTitle,
            Integer seasonNumber,
            Integer tmdbId,
            String seriesName,
            String seasonFolder,
            String savePath
    ) {
    }

    private record OrganizationPlan(
            Map<String, Map<String, String>> renameByDir,
            Map<String, List<String>> moveByDir,
            Map<String, List<String>> deleteByDir,
            Set<String> plannedTargetNames,
            Set<String> preservedDirectories
    ) {
        private OrganizationPlan() {
            this(new HashMap<>(), new HashMap<>(), new LinkedHashMap<>(), new HashSet<>(), new LinkedHashSet<>());
        }

        private OrganizationPlan(Map<String, List<String>> deleteByDir) {
            this(new HashMap<>(), new HashMap<>(), new LinkedHashMap<>(deleteByDir), new HashSet<>(), new LinkedHashSet<>());
        }
    }

    private record AnimeSeriesOrganizeSelection(
            List<OpenListFileInfo> files,
            Map<String, List<String>> contentToDeleteByDir,
            Set<String> skippedDirectoryPaths
    ) {
        private static AnimeSeriesOrganizeSelection passthrough(List<OpenListFileInfo> files) {
            return new AnimeSeriesOrganizeSelection(files, Map.of(), Set.of());
        }
    }

    private record MovieVideoCandidate(
            OpenListFileInfo file,
            MovieSeriesFileRenameService.RenameResult rename
    ) {
    }

    private record MovieVideoSelection(List<MovieVideoCandidate> videos, int skippedCount) {
    }

    private record OrganizeResult(int organizedCount, int skippedCount, int videoCount,
                                  List<StrmDeliveryService.Video> videos) {
    }

    private static class WorkerThreadFactory implements ThreadFactory {
        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable);
            thread.setName("movie-series-magnet-ingest-worker");
            thread.setDaemon(true);
            return thread;
        }
    }
}
