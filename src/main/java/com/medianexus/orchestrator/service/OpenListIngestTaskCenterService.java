package com.medianexus.orchestrator.service;

import static com.medianexus.orchestrator.service.OpenListIngestExecution.safe;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.medianexus.orchestrator.integration.openlist.OpenListClientException;
import com.baomidou.mybatisplus.core.toolkit.support.SFunction;
import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import com.medianexus.orchestrator.dto.magnet.response.AnimeMagnetIngestTaskResponse;
import com.medianexus.orchestrator.dto.magnet.response.AdultMagnetFailureResponse;
import com.medianexus.orchestrator.dto.magnet.response.MovieMagnetIngestTaskResponse;
import com.medianexus.orchestrator.dto.magnet.response.SeriesMagnetIngestTaskResponse;
import com.medianexus.orchestrator.dto.taskcenter.request.OpenListIngestDecisionRequest;
import com.medianexus.orchestrator.dto.taskcenter.request.OpenListManualMagnetRetryRequest;
import com.medianexus.orchestrator.dto.taskcenter.request.OpenListAdultBatchRetryRequest;
import com.medianexus.orchestrator.dto.taskcenter.request.OpenListReleaseRetryRequest;
import com.medianexus.orchestrator.dto.taskcenter.response.OpenListIngestTaskCenterAttemptChainResponse;
import com.medianexus.orchestrator.dto.taskcenter.response.OpenListIngestTaskCenterAttemptResponse;
import com.medianexus.orchestrator.dto.taskcenter.response.OpenListIngestTaskCenterDetailResponse;
import com.medianexus.orchestrator.dto.taskcenter.response.OpenListIngestTaskCenterItemResponse;
import com.medianexus.orchestrator.dto.taskcenter.response.OpenListIngestTaskCenterListResponse;
import com.medianexus.orchestrator.dto.taskcenter.response.OpenListIngestTaskCenterLogResponse;
import com.medianexus.orchestrator.dto.taskcenter.response.OpenListIngestTaskCenterLogsResponse;
import com.medianexus.orchestrator.dto.taskcenter.response.OpenListIngestTaskCenterProgressResponse;
import com.medianexus.orchestrator.dto.taskcenter.response.OpenListManualMagnetRetryResponse;
import com.medianexus.orchestrator.dto.taskcenter.response.OpenListReleaseRetryContextResponse;
import com.medianexus.orchestrator.mapper.AdultMagnetIngestTaskMapper;
import com.medianexus.orchestrator.mapper.AdultMagnetIngestTaskLogMapper;
import com.medianexus.orchestrator.mapper.AnimeMagnetIngestTaskMapper;
import com.medianexus.orchestrator.mapper.AnimeMagnetIngestTaskLogMapper;
import com.medianexus.orchestrator.mapper.MovieMagnetIngestTaskMapper;
import com.medianexus.orchestrator.mapper.MovieMagnetIngestTaskLogMapper;
import com.medianexus.orchestrator.mapper.SeriesMagnetIngestTaskMapper;
import com.medianexus.orchestrator.mapper.SeriesMagnetIngestTaskLogMapper;
import com.medianexus.orchestrator.mapper.UserMapper;
import com.medianexus.orchestrator.model.AdultMagnetIngestTask;
import com.medianexus.orchestrator.model.AdultMagnetIngestTaskLog;
import com.medianexus.orchestrator.model.AnimeMagnetIngestTask;
import com.medianexus.orchestrator.model.AnimeMagnetIngestTaskLog;
import com.medianexus.orchestrator.model.MovieMagnetIngestTask;
import com.medianexus.orchestrator.model.MovieMagnetIngestTaskLog;
import com.medianexus.orchestrator.model.SeriesMagnetIngestTask;
import com.medianexus.orchestrator.model.SeriesMagnetIngestTaskLog;
import com.medianexus.orchestrator.model.User;
import com.medianexus.orchestrator.service.OpenListIngestExecution.Task;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

@Service
public class OpenListIngestTaskCenterService {

    private static final String ADMIN_ROLE = "ADMIN";
    private static final String MOVIE_TASK_TYPE = "MOVIE";
    private static final String SERIES_TASK_TYPE = "SERIES";
    private static final String ANIME_TASK_TYPE = "ANIME";
    private static final String ADULT_TASK_TYPE = "ADULT";
    private static final String MOVIE_PRODUCT_TYPE = "MOVIE";
    private static final String SERIES_PRODUCT_TYPE = "SERIES";
    private static final String ANIME_PRODUCT_TYPE = "ANIME";
    private static final String ADULT_PRODUCT_TYPE = "ADULT";
    private static final String MANUAL_MAGNET_SOURCE = "MANUAL_MAGNET";
    private static final String PROWLARR_RELEASE_SOURCE = "PROWLARR_RELEASE";
    private static final String PANSOU_SOURCE = "PANSOU";
    private static final String JAVDB_AUTOMATION_SOURCE = "JAVDB_AUTOMATION";
    private static final String ALL_FILTER = "ALL";
    private static final String IN_PROGRESS_VIEW = "IN_PROGRESS";
    private static final String NEEDS_ATTENTION_VIEW = "NEEDS_ATTENTION";
    private static final String SUCCEEDED_VIEW = "SUCCEEDED";
    private static final int DEFAULT_PAGE = 1;
    private static final int DEFAULT_PAGE_SIZE = 10;
    private static final int DEFAULT_LOG_LIMIT = 100;
    private static final int MAX_LOG_LIMIT = 200;
    private static final Set<String> IN_PROGRESS_STATUSES = Set.of(
            "PENDING",
            "SUBMITTED",
            "DOWNLOADING",
            "ORGANIZING"
    );
    private static final Set<String> NEEDS_ATTENTION_STATUSES = Set.of(
            "FAILED",
            "INTERRUPTED",
            "PARTIAL_SUCCESS"
    );

    private static final Set<String> ATTENTION_STAGES = Set.of(
            "identity_confirm", "replace_confirm", "missing_confirm", "review", "delivery_failed");

    private final OpenListIngestExecution execution;
    private final OrganizationRecoveryJournal journal;
    private final StrmDeliveryRecovery deliveryRecovery;
    private final AuthService authService;
    private final MovieMagnetIngestTaskMapper movieTaskMapper;
    private final SeriesMagnetIngestTaskMapper seriesTaskMapper;
    private final AnimeMagnetIngestTaskMapper animeTaskMapper;
    private final AdultMagnetIngestTaskMapper adultTaskMapper;
    private final MovieMagnetIngestTaskLogMapper movieTaskLogMapper;
    private final SeriesMagnetIngestTaskLogMapper seriesTaskLogMapper;
    private final AnimeMagnetIngestTaskLogMapper animeTaskLogMapper;
    private final AdultMagnetIngestTaskLogMapper adultTaskLogMapper;
    private final UserMapper userMapper;
    private final ObjectMapper objectMapper;
    private final MagnetIngestService magnetIngestService;
    private final AnimeMagnetIngestTaskService animeMagnetIngestTaskService;
    private final AdultMagnetIngestService adultMagnetIngestService;
    private final ProwlarrReleaseIngestService prowlarrReleaseIngestService;
    private final MovieSeriesResourceSearchService resourceSearchService;

    public OpenListIngestTaskCenterService(
            AuthService authService,
            MovieMagnetIngestTaskMapper movieTaskMapper,
            SeriesMagnetIngestTaskMapper seriesTaskMapper,
            AnimeMagnetIngestTaskMapper animeTaskMapper,
            AdultMagnetIngestTaskMapper adultTaskMapper,
            MovieMagnetIngestTaskLogMapper movieTaskLogMapper,
            SeriesMagnetIngestTaskLogMapper seriesTaskLogMapper,
            AnimeMagnetIngestTaskLogMapper animeTaskLogMapper,
            AdultMagnetIngestTaskLogMapper adultTaskLogMapper,
            UserMapper userMapper,
            ObjectMapper objectMapper,
            MagnetIngestService magnetIngestService,
            AnimeMagnetIngestTaskService animeMagnetIngestTaskService,
            AdultMagnetIngestService adultMagnetIngestService,
            ProwlarrReleaseIngestService prowlarrReleaseIngestService,
            MovieSeriesResourceSearchService resourceSearchService,
            OpenListIngestExecution execution,
            OrganizationRecoveryJournal journal,
            StrmDeliveryRecovery deliveryRecovery
    ) {
        this.execution = execution;
        this.journal = journal;
        this.deliveryRecovery = deliveryRecovery;
        this.authService = authService;
        this.movieTaskMapper = movieTaskMapper;
        this.seriesTaskMapper = seriesTaskMapper;
        this.animeTaskMapper = animeTaskMapper;
        this.adultTaskMapper = adultTaskMapper;
        this.movieTaskLogMapper = movieTaskLogMapper;
        this.seriesTaskLogMapper = seriesTaskLogMapper;
        this.animeTaskLogMapper = animeTaskLogMapper;
        this.adultTaskLogMapper = adultTaskLogMapper;
        this.userMapper = userMapper;
        this.objectMapper = objectMapper;
        this.magnetIngestService = magnetIngestService;
        this.animeMagnetIngestTaskService = animeMagnetIngestTaskService;
        this.adultMagnetIngestService = adultMagnetIngestService;
        this.prowlarrReleaseIngestService = prowlarrReleaseIngestService;
        this.resourceSearchService = Objects.requireNonNull(resourceSearchService, "resourceSearchService");
    }

    public OpenListIngestTaskCenterListResponse listOpenListIngestTasks() {
        return listOpenListIngestTasks(null, null, null, null, null, null);
    }

    public OpenListIngestTaskCenterListResponse listOpenListIngestTasks(
            String view,
            String productType,
            String sourceType,
            String keyword,
            Integer page,
            Integer pageSize
    ) {
        return listOpenListIngestTasks(view, productType, sourceType, keyword, page, pageSize, null, null);
    }

    public OpenListIngestTaskCenterListResponse listOpenListIngestTasks(
            String view, String productType, String sourceType, String keyword,
            Integer page, Integer pageSize, String state, String step) {
        User user = authService.requireCurrentUser();
        String normalizedView = normalizeView(view);
        String normalizedProductType = normalizeProductType(productType);
        String normalizedSourceType = normalizeSourceType(sourceType);
        String normalizedKeyword = normalizeKeyword(keyword);
        int normalizedPageSize = normalizePageSize(pageSize);

        boolean canUseFilteredListing = !StringUtils.hasText(normalizedKeyword)
                && ALL_FILTER.equals(normalizedSourceType);
        // 必须先折叠尝试链再筛状态，否则旧失败会掩盖最新尝试，并让各视图计数失真。
        TaskListingFetches taskListingFetches = taskListingFetches(
                user,
                canUseFilteredListing ? normalizedProductType : ALL_FILTER
        );
        List<MovieMagnetIngestTask> movieTasks = taskListingFetches.movieTasks();
        List<SeriesMagnetIngestTask> seriesTasks = taskListingFetches.seriesTasks();
        List<AnimeMagnetIngestTask> animeTasks = taskListingFetches.animeTasks();
        List<AdultMagnetIngestTask> adultTasks = taskListingFetches.adultTasks();
        Map<Long, User> creatorsById = creatorsById(movieTasks, seriesTasks, animeTasks, adultTasks);
        List<TaskCenterListingCandidate> candidates = new ArrayList<>();

        candidates.addAll(movieTasks.stream()
                .map(task -> movieItem(task, creatorsById))
                .toList());
        candidates.addAll(seriesTasks.stream()
                .map(task -> seriesItem(task, creatorsById))
                .toList());
        candidates.addAll(animeTasks.stream()
                .map(task -> animeItem(task, creatorsById))
                .toList());
        candidates.addAll(adultTasks.stream()
                .map(task -> adultItem(task, creatorsById))
                .toList());
        List<TaskCenterListingCandidate> latestAttemptCandidates = groupPackages(collapseAttemptChains(candidates), seriesTasks);

        List<TaskCenterListingCandidate> searchableItems = latestAttemptCandidates.stream()
                .filter(item -> matchesProductType(item, normalizedProductType))
                .filter(item -> matchesSourceType(item, normalizedSourceType))
                .filter(item -> matchesKeyword(item, normalizedKeyword))
                .toList();
        var filtered = searchableItems.stream()
                .filter(item -> state == null || state.equals(item.response().display().state()))
                .filter(item -> step == null || step.equals(item.response().display().step()))
                .filter(item -> matchesView(item, normalizedView))
                .toList();
        int total = filtered.size();
        int normalizedPage = normalizePage(page, total, normalizedPageSize);
        int offset = (normalizedPage - 1) * normalizedPageSize;
        List<OpenListIngestTaskCenterItemResponse> pageItems = filtered.stream()
                .sorted(NEEDS_ATTENTION_VIEW.equals(normalizedView)
                        ? Comparator.comparing((TaskCenterListingCandidate item) -> !"WAITING".equals(item.response().display().state()))
                            .thenComparing(taskCenterOrdering())
                        : taskCenterOrdering())
                .skip(offset)
                .limit(normalizedPageSize)
                .map(TaskCenterListingCandidate::response)
                .toList();

        return new OpenListIngestTaskCenterListResponse(
                pageItems,
                total,
                normalizedPage,
                normalizedPageSize,
                searchableItems.size(),
                countByView(searchableItems, IN_PROGRESS_VIEW),
                countByView(searchableItems, NEEDS_ATTENTION_VIEW),
                countByView(searchableItems, SUCCEEDED_VIEW),
                searchableItems.stream().collect(Collectors.groupingBy(item -> item.response().display().state(), Collectors.counting()))
        );
    }

    @org.springframework.beans.factory.annotation.Autowired
    private SeasonDelivery seasonDelivery;

    @org.springframework.beans.factory.annotation.Autowired
    private OfflineIngestScheduler offlineScheduler;

    public SeasonDelivery.Stock taskStock(String taskType, String id) {
        User user = authService.requireCurrentUser();
        String type = normalizeTaskType(taskType);
        Task task;
        String category;
        if (SERIES_TASK_TYPE.equals(type)) {
            var series = getAccessibleSeriesTask(id, user);
            task = new Task(series);
            category = "ANIME".equals(series.getTaskProductType()) ? "ANIME" : "TV";
        } else if (ANIME_TASK_TYPE.equals(type)) {
            task = new Task(getAccessibleAnimeTask(id, user));
            category = "ANIME";
        } else throw taskNotFoundException();
        if (task.tmdbId() == null || task.season() == null) throw badRequest("缺少季度绑定");
        var stock = seasonDelivery.checkDirectory(new SeasonDelivery.Target(task.tmdbId(), task.season(), category, "原任务", null),
                task.target());
        return isAdmin(user) ? stock : new SeasonDelivery.Stock(stock.checked(), stock.blocked(), null, stock.episodes());
    }

    public String inspectPublication(String taskType, String id) {
        User user = authService.requireCurrentUser();
        String type = normalizeTaskType(taskType);
        switch (type) {
            case MOVIE_TASK_TYPE -> getAccessibleMovieTask(id, user);
            case SERIES_TASK_TYPE -> getAccessibleSeriesTask(id, user);
            case ANIME_TASK_TYPE -> getAccessibleAnimeTask(id, user);
            default -> throw taskNotFoundException();
        }
        return journal.inspectPublication(type.toLowerCase(Locale.ROOT), id);
    }

    public String poster(String taskType, String id) {
        User user = authService.requireCurrentUser();
        Task task = switch (normalizeTaskType(taskType)) {
            case MOVIE_TASK_TYPE -> new Task(getAccessibleMovieTask(id, user));
            case SERIES_TASK_TYPE -> new Task(getAccessibleSeriesTask(id, user));
            case ANIME_TASK_TYPE -> new Task(getAccessibleAnimeTask(id, user));
            default -> throw taskNotFoundException();
        };
        return execution.poster(task);
    }

    public OpenListIngestTaskCenterDetailResponse getOpenListIngestTaskDetail(
            String taskType,
            String taskId
    ) {
        return getOpenListIngestTaskDetail(taskType, taskId, DEFAULT_LOG_LIMIT);
    }

    public OpenListIngestTaskCenterDetailResponse getOpenListIngestTaskDetail(
            String taskType,
            String taskId,
            Integer logLimit
    ) {
        User user = authService.requireCurrentUser();
        String normalizedTaskType = normalizeTaskType(taskType);
        int normalizedLogLimit = normalizeDetailLogLimit(logLimit);
        return switch (normalizedTaskType) {
            case MOVIE_TASK_TYPE -> movieDetail(getAccessibleMovieTask(taskId, user), user, normalizedLogLimit);
            case SERIES_TASK_TYPE -> seriesDetail(getAccessibleSeriesTask(taskId, user), user, normalizedLogLimit);
            case ANIME_TASK_TYPE -> animeDetail(getAccessibleAnimeTask(taskId, user), user, normalizedLogLimit);
            case ADULT_TASK_TYPE -> adultDetail(getAccessibleAdultTask(taskId, user), user, normalizedLogLimit);
            default -> throw taskNotFoundException();
        };
    }

    public OpenListIngestTaskCenterDetailResponse decide(String taskType, String taskId, OpenListIngestDecisionRequest request) {
        User user = authService.requireCurrentUser();
        Task task = switch (normalizeTaskType(taskType)) {
            case MOVIE_TASK_TYPE -> new Task(getAccessibleMovieTask(taskId, user));
            case SERIES_TASK_TYPE -> new Task(getAccessibleSeriesTask(taskId, user));
            case ANIME_TASK_TYPE -> new Task(getAccessibleAnimeTask(taskId, user));
            case ADULT_TASK_TYPE -> new Task(getAccessibleAdultTask(taskId, user));
            default -> throw taskNotFoundException();
        };
        var ops = execution.operations(task, user.getId(), downloadTimes(task));
        if ("REVERIFY".equals(request.action()) && (!isAdmin(user) || !task.owner(user.getId()) || !"series".equals(task.type())
                || !"ORGANIZING".equals(task.status()) || !"review".equals(task.stage())
                || !Objects.equals(task.tmdbId(), 226529) || !Objects.equals(task.season(), 1))) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "仅原管理员可复验指定的未回滚任务", HttpStatus.FORBIDDEN);
        }
        if (!task.owner(user.getId()) && !Set.of("RECHECK", "RESUME").contains(request.action())) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "仅原发起人可以确认或拒绝", HttpStatus.FORBIDDEN);
        }
        if ("CANCEL_DOWNLOAD".equals(request.action()) && !ops.actions().contains(request.action())) {
            throw new BusinessException(ErrorCode.CONFLICT, "仅可取消有上游回执且仍在下载的任务，请刷新", HttpStatus.CONFLICT);
        }
        if (!ops.actions().contains(request.action()) || !Objects.equals(ops.revision(), request.revision())) {
            throw new BusinessException(ErrorCode.CONFLICT, "任务状态已变化，请刷新后操作", HttpStatus.CONFLICT);
        }
        if ("CANCEL_DOWNLOAD".equals(request.action())) {
            try {
                offlineScheduler.cancelDownload(task.type() + ":" + task.id(), task.upstreamId(), () -> markCancelled(task));
            } catch (OpenListClientException unavailable) {
                throw new BusinessException(ErrorCode.CONFLICT, "上游未确认取消，请刷新任务后重试", HttpStatus.CONFLICT);
            } catch (IllegalStateException refused) {
                throw new BusinessException(ErrorCode.CONFLICT, "下载已结束、正在取消或状态已变化，请刷新后重试", HttpStatus.CONFLICT);
            }
            return getOpenListIngestTaskDetail(task.type(), task.id());
        }
        try {
            if ("REQUEUE".equals(request.action())) {
                var original = getAccessibleSeriesTask(taskId, user);
                if (!Objects.equals(task.updatedAt(), original.getUpdatedAt())) throw new IllegalStateException();
                var stock = taskStock("series", taskId);
                if (stock.blocked() != null || !stock.episodes().isEmpty())
                    throw badRequest("季度已有占用或库存，禁止重新下载，请先核查原任务");
                magnetIngestService.requeueSeries(original);
            } else if (ops.manual() != null) {
                journal.decide(task.type(), task.id(), request.action(), request.revision());
            } else if (task.adult()) {
                if ("RECHECK".equals(request.action())) adultMagnetIngestService.recheckPublication(task.id());
                else deliveryRecovery.recoverAdult(task.id());
            } else {
                magnetIngestService.recoverOrganization(task.type(), task.id());
            }
        } catch (IllegalStateException refused) {
            throw new BusinessException(ErrorCode.CONFLICT, "原任务暂不可续接，请刷新并核对最新日志", HttpStatus.CONFLICT);
        }
        return getOpenListIngestTaskDetail(task.type(), task.id());
    }

    private void markCancelled(Task task) {
        BaseMapper<?> mapper = switch (task.type()) {
            case "movie" -> movieTaskMapper;
            case "series" -> seriesTaskMapper;
            case "anime" -> animeTaskMapper;
            default -> throw new IllegalStateException();
        };
        markCancelled(mapper, task);
    }

    private <T> void markCancelled(BaseMapper<T> mapper, Task task) {
        var now = LocalDateTime.now();
        if (mapper.update(new UpdateWrapper<T>()
                .eq("id", task.id()).eq("openlist_task_id", task.upstreamId())
                .eq("status", "DOWNLOADING").eq("stage", "downloading")
                .set("status", "CANCELLED").set("stage", "cancelled")
                .set("finished_at", now).set("updated_at", now)) != 1) throw new IllegalStateException();
    }

    public OrganizationRecoveryJournal.RecoveryStatus recoverOrganization(String taskType, String taskId) {
        User user = authService.requireCurrentUser();
        String type = normalizeTaskType(taskType);
        if (MOVIE_TASK_TYPE.equals(type)) getAccessibleMovieTask(taskId, user);
        else if (SERIES_TASK_TYPE.equals(type)) {
            getAccessibleSeriesTask(taskId, user);
        } else throw badRequest("整理恢复仅支持电影和剧集");
        String key = type.toLowerCase(Locale.ROOT);
        if (journal.manualStatus(key, taskId) != null) throw badRequest("请在当前任务详情核对并续接整理");
        return magnetIngestService.recoverOrganization(key, taskId);
    }

    public OrganizationRecoveryJournal.RecoveryStatus organizationRecoveryStatus(String taskType, String taskId) {
        // Reuse exactly the same owner/admin visibility policy as task detail, not journal existence as authorization.
        getOpenListIngestTaskDetail(taskType, taskId, 0);
        return magnetIngestService.organizationRecoveryStatus(normalizeTaskType(taskType), taskId);
    }

    public OpenListIngestTaskCenterLogsResponse getOpenListIngestTaskLogs(
            String taskType,
            String taskId,
            Long beforeId,
            Long afterId,
            Integer limit
    ) {
        if (beforeId != null && afterId != null) {
            throw badRequest("before_id 和 after_id 不能同时使用");
        }
        User user = authService.requireCurrentUser();
        String normalizedTaskType = normalizeTaskType(taskType);
        int normalizedLimit = normalizeLogLimit(limit);
        return switch (normalizedTaskType) {
            case MOVIE_TASK_TYPE -> {
                MovieMagnetIngestTask task = getAccessibleMovieTask(taskId, user);
                yield toLogsResponse(movieLogWindow(task.getId(), beforeId, afterId, normalizedLimit));
            }
            case SERIES_TASK_TYPE -> {
                SeriesMagnetIngestTask task = getAccessibleSeriesTask(taskId, user);
                yield toLogsResponse(seriesLogWindow(task.getId(), beforeId, afterId, normalizedLimit));
            }
            case ANIME_TASK_TYPE -> {
                AnimeMagnetIngestTask task = getAccessibleAnimeTask(taskId, user);
                yield toLogsResponse(animeLogWindow(task.getId(), beforeId, afterId, normalizedLimit));
            }
            case ADULT_TASK_TYPE -> {
                AdultMagnetIngestTask task = getAccessibleAdultTask(taskId, user);
                yield toLogsResponse(adultLogWindow(task.getId(), beforeId, afterId, normalizedLimit));
            }
            default -> throw taskNotFoundException();
        };
    }

    public OpenListManualMagnetRetryResponse reuseOriginalManualMagnet(
            String taskType,
            String taskId
    ) {
        User user = authService.requireCurrentUser();
        String normalizedTaskType = normalizeTaskType(taskType);
        return switch (normalizedTaskType) {
            case MOVIE_TASK_TYPE -> retryMovieWithOriginalMagnet(getAccessibleMovieTask(taskId, user));
            case SERIES_TASK_TYPE -> retrySeriesWithOriginalMagnet(getAccessibleSeriesTask(taskId, user));
            case ANIME_TASK_TYPE -> retryAnimeWithOriginalMagnet(getAccessibleAnimeTask(taskId, user));
            default -> throw manualMagnetRetryNotSupportedException();
        };
    }

    public OpenListManualMagnetRetryResponse replaceManualMagnet(
            String taskType,
            String taskId,
            OpenListManualMagnetRetryRequest request
    ) {
        if (request == null || !StringUtils.hasText(request.magnet())) {
            throw badRequest("magnet 链接不能为空");
        }
        User user = authService.requireCurrentUser();
        String normalizedTaskType = normalizeTaskType(taskType);
        return switch (normalizedTaskType) {
            case MOVIE_TASK_TYPE -> retryMovieWithSelectedMagnet(getAccessibleMovieTask(taskId, user), request);
            case SERIES_TASK_TYPE -> retrySeriesWithSelectedMagnet(getAccessibleSeriesTask(taskId, user), request);
            case ANIME_TASK_TYPE -> retryAnimeWithSelectedMagnet(getAccessibleAnimeTask(taskId, user), request);
            default -> throw manualMagnetRetryNotSupportedException();
        };
    }

    public OpenListReleaseRetryContextResponse getReleaseRetryContext(
            String taskType,
            String taskId
    ) {
        User user = authService.requireCurrentUser();
        String normalizedTaskType = normalizeTaskType(taskType);
        return switch (normalizedTaskType) {
            case MOVIE_TASK_TYPE -> movieReleaseRetryContext(getAccessibleMovieTask(taskId, user));
            case SERIES_TASK_TYPE -> seriesReleaseRetryContext(getAccessibleSeriesTask(taskId, user));
            case ANIME_TASK_TYPE -> animeReleaseRetryContext(getAccessibleAnimeTask(taskId, user));
            default -> throw releaseRetryNotSupportedException();
        };
    }

    public OpenListManualMagnetRetryResponse retryWithSelectedRelease(
            String taskType,
            String taskId,
            OpenListReleaseRetryRequest request
    ) {
        User user = authService.requireCurrentUser();
        String normalizedTaskType = normalizeTaskType(taskType);
        return switch (normalizedTaskType) {
            case MOVIE_TASK_TYPE -> retryMovieWithSelectedRelease(
                    getAccessibleMovieTask(taskId, user),
                    request
            );
            case SERIES_TASK_TYPE -> retrySeriesWithSelectedRelease(
                    getAccessibleSeriesTask(taskId, user),
                    request
            );
            case ANIME_TASK_TYPE -> retryAnimeWithSelectedRelease(
                    getAccessibleAnimeTask(taskId, user),
                    request
            );
            default -> throw releaseRetryNotSupportedException();
        };
    }

    public OpenListManualMagnetRetryResponse retryAdultBatch(
            String taskId,
            OpenListAdultBatchRetryRequest request
    ) {
        if (request == null || request.downloadLinks() == null || request.downloadLinks().isEmpty()) {
            throw badRequest("下载链接列表不能为空");
        }
        User user = authService.requireCurrentUser();
        AdultMagnetIngestTask originalTask = getAccessibleAdultTask(taskId, user);
        if ("LTX".equals(originalTask.getSourceType())) {
            throw badRequest("LTX 任务仅支持从原位替换页核实续接，不支持普通 Adult 重试");
        }
        if (ForumTaskLedger.SOURCE.equals(originalTask.getSourceType())) {
            throw badRequest("色花堂任务请在色花堂自动化页点击重试");
        }
        ensureRecoverableStatus(new Task(originalTask));
        if (JAVDB_AUTOMATION_SOURCE.equals(sourceType(originalTask.getSourceType()))) {
            throw badRequest("JAVDB 自动化任务不支持手动更换磁力");
        }
        String newTaskId = adultMagnetIngestService.createRetryTask(
                originalTask.getCategory(),
                request.downloadLinks(),
                retryReference(ADULT_TASK_TYPE, originalTask.getId(), originalTask.getAttemptGroupId())
        ).id();
        return retryResponse(ADULT_TASK_TYPE, newTaskId);
    }

    private OpenListManualMagnetRetryResponse retryMovieWithSelectedMagnet(
            MovieMagnetIngestTask originalTask,
            OpenListManualMagnetRetryRequest request
    ) {
        ensureMagnetReplacementAllowed(new Task(originalTask), sourceType(originalTask.getSourceType()));
        MovieMagnetIngestTaskResponse response = magnetIngestService.createMovieRetryTask(
                originalTask,
                request.magnet(),
                ReleaseIngestMetadata.manual().withUnverifiedRisk(request.acceptUnverifiedRisk()),
                retryReference(MOVIE_TASK_TYPE, originalTask.getId(), originalTask.getAttemptGroupId())
        );
        return retryResponse(MOVIE_TASK_TYPE, response.id());
    }

    private OpenListManualMagnetRetryResponse retryMovieWithOriginalMagnet(MovieMagnetIngestTask originalTask) {
        ensureMagnetReplacementAllowed(new Task(originalTask), sourceType(originalTask.getSourceType()));
        var response = magnetIngestService.createMovieRetryTask(originalTask, originalTask.getMagnet(),
                new ReleaseIngestMetadata(sourceType(originalTask.getSourceType()), originalTask.getReleaseTitle(),
                        originalTask.getReleaseIndexer(), originalTask.getReleaseSize(), originalTask.getReleaseIndexerId(),
                        originalTask.getReleaseGuid(), splitTags(originalTask.getResolutionTags()), splitTags(originalTask.getDynamicRangeTags())),
                retryReference(MOVIE_TASK_TYPE, originalTask.getId(), originalTask.getAttemptGroupId()));
        return retryResponse(MOVIE_TASK_TYPE, response.id());
    }

    private OpenListManualMagnetRetryResponse retrySeriesWithSelectedMagnet(
            SeriesMagnetIngestTask originalTask,
            OpenListManualMagnetRetryRequest request
    ) {
        ensureMagnetReplacementAllowed(new Task(originalTask), sourceType(originalTask.getSourceType()));
        SeriesMagnetIngestTaskResponse response = magnetIngestService.createSeriesRetryTask(
                originalTask,
                request.magnet(),
                ReleaseIngestMetadata.manual().withUnverifiedRisk(request.acceptUnverifiedRisk()),
                retryReference(SERIES_TASK_TYPE, originalTask.getId(), originalTask.getAttemptGroupId())
        );
        return retryResponse(SERIES_TASK_TYPE, response.id());
    }

    private OpenListManualMagnetRetryResponse retrySeriesWithOriginalMagnet(SeriesMagnetIngestTask originalTask) {
        ensureMagnetReplacementAllowed(new Task(originalTask), sourceType(originalTask.getSourceType()));
        var response = magnetIngestService.createSeriesRetryTask(originalTask, originalTask.getMagnet(),
                new ReleaseIngestMetadata(sourceType(originalTask.getSourceType()), originalTask.getReleaseTitle(),
                        originalTask.getReleaseIndexer(), originalTask.getReleaseSize(), originalTask.getReleaseIndexerId(),
                        originalTask.getReleaseGuid(), splitTags(originalTask.getResolutionTags()), splitTags(originalTask.getDynamicRangeTags())),
                retryReference(SERIES_TASK_TYPE, originalTask.getId(), originalTask.getAttemptGroupId()));
        return retryResponse(SERIES_TASK_TYPE, response.id());
    }

    private OpenListManualMagnetRetryResponse retryAnimeWithOriginalMagnet(AnimeMagnetIngestTask originalTask) {
        ensureRecoverableStatus(new Task(originalTask));
        var response = animeMagnetIngestTaskService.createRetryTask(originalTask, originalTask.getMagnet(),
                new ReleaseIngestMetadata(sourceType(originalTask.getSourceType()), originalTask.getReleaseTitle(),
                        originalTask.getReleaseIndexer(), originalTask.getReleaseSize(), originalTask.getReleaseIndexerId(),
                        originalTask.getReleaseGuid(), splitTags(originalTask.getResolutionTags()), splitTags(originalTask.getDynamicRangeTags())),
                retryReference(ANIME_TASK_TYPE, originalTask.getId(), originalTask.getAttemptGroupId()));
        return retryResponse(ANIME_TASK_TYPE, response.id());
    }

    private OpenListManualMagnetRetryResponse retryAnimeWithSelectedMagnet(
            AnimeMagnetIngestTask originalTask,
            OpenListManualMagnetRetryRequest request
    ) {
        ensureRecoverableStatus(new Task(originalTask));
        AnimeMagnetIngestTaskResponse response = animeMagnetIngestTaskService.createRetryTask(
                originalTask,
                request.magnet(),
                ReleaseIngestMetadata.manual().withUnverifiedRisk(request.acceptUnverifiedRisk()),
                retryReference(ANIME_TASK_TYPE, originalTask.getId(), originalTask.getAttemptGroupId())
        );
        return retryResponse(ANIME_TASK_TYPE, response.id());
    }

    private void ensureMagnetReplacementAllowed(Task task, String sourceType) {
        ensureRecoverableStatus(task);
        if (!MANUAL_MAGNET_SOURCE.equals(sourceType) && !PROWLARR_RELEASE_SOURCE.equals(sourceType)
                && !PANSOU_SOURCE.equals(sourceType)) {
            throw badRequest("当前任务来源不支持手动提供 magnet");
        }
    }

    private OpenListReleaseRetryContextResponse movieReleaseRetryContext(MovieMagnetIngestTask task) {
        ensureReleaseSelectionAllowed(new Task(task), sourceType(task.getSourceType()));
        ReleaseRetryTitles titles = movieReleaseRetryTitles(task);
        return new OpenListReleaseRetryContextResponse(
                MOVIE_TASK_TYPE,
                task.getId(),
                MOVIE_PRODUCT_TYPE,
                titles.title(),
                titles.originalTitle(),
                task.getYear(),
                null,
                task.getQualityTag(),
                safe(task.getReleaseTitle()),
                safe(task.getReleaseIndexer()),
                task.getReleaseSize(),
                splitTags(task.getResolutionTags()),
                splitTags(task.getDynamicRangeTags()),
                task.getTmdbId()
        );
    }

    private OpenListReleaseRetryContextResponse seriesReleaseRetryContext(SeriesMagnetIngestTask task) {
        ensureReleaseSelectionAllowed(new Task(task), sourceType(task.getSourceType()));
        ReleaseRetryTitles titles = seriesReleaseRetryTitles(task);
        return new OpenListReleaseRetryContextResponse(
                SERIES_TASK_TYPE,
                task.getId(),
                seriesProductType(task.getTaskProductType()),
                titles.title(),
                titles.originalTitle(),
                null,
                task.getSeasonNumber(),
                task.getQualityTag(),
                safe(task.getReleaseTitle()),
                safe(task.getReleaseIndexer()),
                task.getReleaseSize(),
                splitTags(task.getResolutionTags()),
                splitTags(task.getDynamicRangeTags()),
                task.getTmdbId(), task.getSelectedEpisodes()
        );
    }

    private ReleaseRetryTitles movieReleaseRetryTitles(MovieMagnetIngestTask task) {
        ReleaseRetryTitles storedTitles = new ReleaseRetryTitles(
                task.getTitle(),
                trimToNull(task.getOriginalTitle())
        );
        if (!shouldEnrichReleaseRetryTitles(storedTitles)) {
            return storedTitles;
        }
        return enrichMovieReleaseRetryTitles(task, storedTitles);
    }

    private ReleaseRetryTitles seriesReleaseRetryTitles(SeriesMagnetIngestTask task) {
        ReleaseRetryTitles storedTitles = new ReleaseRetryTitles(
                task.getTitle(),
                trimToNull(task.getOriginalTitle())
        );
        if (!shouldEnrichReleaseRetryTitles(storedTitles)) {
            return storedTitles;
        }
        return enrichSeriesReleaseRetryTitles(storedTitles);
    }

    private boolean shouldEnrichReleaseRetryTitles(ReleaseRetryTitles titles) {
        String title = trimToNull(titles.title());
        String originalTitle = trimToNull(titles.originalTitle());
        return StringUtils.hasText(originalTitle) && normalizeTitle(title).equals(normalizeTitle(originalTitle));
    }

    private ReleaseRetryTitles enrichMovieReleaseRetryTitles(
            MovieMagnetIngestTask task,
            ReleaseRetryTitles fallback
    ) {
        String searchTerm = firstText(fallback.originalTitle(), fallback.title());
        if (!StringUtils.hasText(searchTerm)) {
            return fallback;
        }
        try {
            return resourceSearchService.searchMovies(searchTerm).items().stream()
                    .filter(item -> task.getYear() == null || task.getYear().equals(item.year()))
                    .filter(item -> matchesKnownTitle(item.title(), fallback)
                            || matchesKnownTitle(item.originalTitle(), fallback)
                            || item.alternateTitles() != null
                            && item.alternateTitles().stream().anyMatch(title -> matchesKnownTitle(title, fallback)))
                    .findFirst()
                    .map(item -> new ReleaseRetryTitles(
                            firstText(item.title(), fallback.title()),
                            firstText(item.originalTitle(), fallback.originalTitle())
                    ))
                    .orElse(fallback);
        } catch (RuntimeException ignored) {
            return fallback;
        }
    }

    private ReleaseRetryTitles enrichSeriesReleaseRetryTitles(ReleaseRetryTitles fallback) {
        String searchTerm = firstText(fallback.originalTitle(), fallback.title());
        if (!StringUtils.hasText(searchTerm)) {
            return fallback;
        }
        try {
            return resourceSearchService.searchSeries(searchTerm).items().stream()
                    .filter(item -> matchesKnownTitle(item.title(), fallback)
                            || matchesKnownTitle(item.originalTitle(), fallback))
                    .findFirst()
                    .map(item -> new ReleaseRetryTitles(
                            firstText(item.title(), fallback.title()),
                            firstText(item.originalTitle(), fallback.originalTitle())
                    ))
                    .orElse(fallback);
        } catch (RuntimeException ignored) {
            return fallback;
        }
    }

    private boolean matchesKnownTitle(String candidate, ReleaseRetryTitles knownTitles) {
        String normalizedCandidate = normalizeTitle(candidate);
        return StringUtils.hasText(normalizedCandidate)
                && (normalizedCandidate.equals(normalizeTitle(knownTitles.title()))
                || normalizedCandidate.equals(normalizeTitle(knownTitles.originalTitle())));
    }

    private String normalizeTitle(String value) {
        String normalized = trimToNull(value);
        return normalized == null ? "" : normalized.toLowerCase(Locale.ROOT);
    }

    private String firstText(String first, String second) {
        String normalizedFirst = trimToNull(first);
        if (StringUtils.hasText(normalizedFirst)) {
            return normalizedFirst;
        }
        return trimToNull(second);
    }

    private OpenListReleaseRetryContextResponse animeReleaseRetryContext(AnimeMagnetIngestTask task) {
        ensureReleaseSelectionAllowed(new Task(task), sourceType(task.getSourceType()));
        return new OpenListReleaseRetryContextResponse(
                ANIME_TASK_TYPE,
                task.getId(),
                ANIME_PRODUCT_TYPE,
                task.getTitle(),
                task.getName(),
                null,
                task.getSeasonNumber(),
                task.getQualityTag(),
                safe(task.getReleaseTitle()),
                safe(task.getReleaseIndexer()),
                task.getReleaseSize(),
                splitTags(task.getResolutionTags()),
                splitTags(task.getDynamicRangeTags()),
                task.getTmdbId()
        );
    }

    private OpenListManualMagnetRetryResponse retryMovieWithSelectedRelease(
            MovieMagnetIngestTask originalTask,
            OpenListReleaseRetryRequest request
    ) {
        ensureReleaseSelectionAllowed(new Task(originalTask), sourceType(originalTask.getSourceType()));
        MovieMagnetIngestTaskResponse response = prowlarrReleaseIngestService.ingestSelectedMovieRetry(
                originalTask,
                request,
                retryReference(MOVIE_TASK_TYPE, originalTask.getId(), originalTask.getAttemptGroupId())
        );
        return retryResponse(MOVIE_TASK_TYPE, response.id());
    }

    private OpenListManualMagnetRetryResponse retrySeriesWithSelectedRelease(
            SeriesMagnetIngestTask originalTask,
            OpenListReleaseRetryRequest request
    ) {
        ensureReleaseSelectionAllowed(new Task(originalTask), sourceType(originalTask.getSourceType()));
        SeriesMagnetIngestTaskResponse response = prowlarrReleaseIngestService.ingestSelectedSeriesRetry(
                originalTask,
                request,
                retryReference(SERIES_TASK_TYPE, originalTask.getId(), originalTask.getAttemptGroupId())
        );
        return retryResponse(SERIES_TASK_TYPE, response.id());
    }

    private OpenListManualMagnetRetryResponse retryAnimeWithSelectedRelease(
            AnimeMagnetIngestTask originalTask,
            OpenListReleaseRetryRequest request
    ) {
        ensureReleaseSelectionAllowed(new Task(originalTask), sourceType(originalTask.getSourceType()));
        AnimeMagnetIngestTaskResponse response = prowlarrReleaseIngestService.ingestSelectedAnimeRetry(
                originalTask,
                request,
                retryReference(ANIME_TASK_TYPE, originalTask.getId(), originalTask.getAttemptGroupId())
        );
        return retryResponse(ANIME_TASK_TYPE, response.id());
    }

    private void ensureReleaseSelectionAllowed(Task task, String sourceType) {
        ensureRecoverableStatus(task);
        if (!MANUAL_MAGNET_SOURCE.equals(sourceType) && !PROWLARR_RELEASE_SOURCE.equals(sourceType)
                && !PANSOU_SOURCE.equals(sourceType)) {
            throw badRequest("当前任务来源不支持重新选择发布资源");
        }
    }

    private void ensureRecoverableStatus(Task task) {
        if (!NEEDS_ATTENTION_STATUSES.contains(task.status())) {
            throw badRequest("当前任务状态不支持重试");
        }
        if (blocksRedownload(task, () -> downloadTimes(task))) {
            throw badRequest("请核对原任务的整理或交付结果，不能重新下载");
        }
    }

    private boolean blocksRedownload(Task task, java.util.function.Supplier<Map<String, Long>> times) {
        return needsDecision(task.stage()) || "strm_delivery".equals(task.stage())
                || "stopped".equals(task.stage()) || "rejected".equals(task.stage())
                || !task.adult() && (journal.manualStatus(task.type(), task.id()) != null
                    || journal.status(task.type(), task.id()) != null || times.get().containsKey("T2"));
    }

    private List<String> retryActions(Task task, String source, Map<String, Long> times) {
        if (!NEEDS_ATTENTION_STATUSES.contains(task.status()) || blocksRedownload(task, () -> times)) return List.of();
        if (task.adult()) return "LTX".equals(source) || JAVDB_AUTOMATION_SOURCE.equals(source)
                || ForumTaskLedger.SOURCE.equals(source)
                ? List.of() : List.of("ADULT_BATCH");
        return MANUAL_MAGNET_SOURCE.equals(source) || PROWLARR_RELEASE_SOURCE.equals(source) || PANSOU_SOURCE.equals(source)
                ? List.of("MAGNET", "RELEASE") : List.of();
    }

    private TaskRetryReference retryReference(
            String taskType,
            String taskId,
            String attemptGroupId
    ) {
        return new TaskRetryReference(
                effectiveAttemptGroupId(taskType, taskId, attemptGroupId),
                taskType,
                taskId
        );
    }

    private OpenListManualMagnetRetryResponse retryResponse(String taskType, String taskId) {
        return new OpenListManualMagnetRetryResponse(
                taskType,
                taskId,
                taskCenterDetailPath(taskType, taskId)
        );
    }

    private OpenListIngestTaskCenterDetailResponse movieDetail(MovieMagnetIngestTask task, User user, int logLimit) {
        Map<Long, User> creatorsById = currentUserById(user);
        TaskLogWindow logs = movieLogWindow(task.getId(), null, null, logLimit);
        var current = new Task(task);
        var times = downloadTimes(current);
        return new OpenListIngestTaskCenterDetailResponse(
                MOVIE_TASK_TYPE,
                task.getId(),
                MOVIE_PRODUCT_TYPE,
                task.getCreatedByUserId(),
                creatorUsername(creatorsById, task.getCreatedByUserId()),
                safe(movieDisplayTitle(task)),
                task.getStatus(),
                task.getStage(),
                sourceType(task.getSourceType()),
                safe(task.getReleaseTitle()),
                safe(task.getReleaseIndexer()),
                task.getReleaseSize(),
                splitTags(task.getResolutionTags()),
                task.getQualityTag(),
                splitTags(task.getDynamicRangeTags()),
                progressSummary(task.getOrganizedCount(), task.getSkippedCount()),
                organizedProgress(task.getOrganizedCount(), task.getSkippedCount()),
                safe(task.getErrorMessage()),
                logLimit <= 0 ? null : lastWarningOrErrorLog(logs.logs(), () -> movieLastWarningOrErrorLog(task.getId())),
                logs.logs(),
                logs.hasOlder(),
                logs.hasNewer(),
                isActive(task.getStatus()),
                pendingExplanation(task.getStatus()),
                null,
                List.of(),
                attemptChain(movieSnapshot(task, creatorsById), user, creatorsById),
                task.getCreatedAt(),
                task.getUpdatedAt(),
                task.getFinishedAt(),
                execution.read(current, user.getId(), times),
                retryActions(current, sourceType(task.getSourceType()), times)
        );
    }

    private OpenListIngestTaskCenterDetailResponse seriesDetail(SeriesMagnetIngestTask task, User user, int logLimit) {
        Map<Long, User> creatorsById = currentUserById(user);
        TaskLogWindow logs = seriesLogWindow(task.getId(), null, null, logLimit);
        var current = new Task(task);
        var times = downloadTimes(current);
        return new OpenListIngestTaskCenterDetailResponse(
                SERIES_TASK_TYPE,
                task.getId(),
                seriesProductType(task.getTaskProductType()),
                task.getCreatedByUserId(),
                creatorUsername(creatorsById, task.getCreatedByUserId()),
                safe(seriesDisplayTitle(task)),
                task.getStatus(),
                task.getStage(),
                sourceType(task.getSourceType()),
                safe(task.getReleaseTitle()),
                safe(task.getReleaseIndexer()),
                task.getReleaseSize(),
                splitTags(task.getResolutionTags()),
                task.getQualityTag(),
                splitTags(task.getDynamicRangeTags()),
                progressSummary(task.getOrganizedCount(), task.getSkippedCount()),
                organizedProgress(task.getOrganizedCount(), task.getSkippedCount()),
                safe(task.getErrorMessage()),
                logLimit <= 0 ? null : lastWarningOrErrorLog(logs.logs(), () -> seriesLastWarningOrErrorLog(task.getId())),
                logs.logs(),
                logs.hasOlder(),
                logs.hasNewer(),
                isActive(task.getStatus()),
                pendingExplanation(task.getStatus()),
                null,
                List.of(),
                attemptChain(seriesSnapshot(task, creatorsById), user, creatorsById),
                task.getCreatedAt(),
                task.getUpdatedAt(),
                task.getFinishedAt(),
                execution.read(current, user.getId(), times),
                retryActions(current, sourceType(task.getSourceType()), times).stream()
                        .filter(action -> task.getSelectedEpisodes() == null || !"MAGNET".equals(action)).toList()
        );
    }

    private OpenListIngestTaskCenterDetailResponse animeDetail(AnimeMagnetIngestTask task, User user, int logLimit) {
        Map<Long, User> creatorsById = currentUserById(user);
        TaskLogWindow logs = animeLogWindow(task.getId(), null, null, logLimit);
        var current = new Task(task);
        var times = downloadTimes(current);
        if (task.getCreatedAt() != null)
            times.put("T0", task.getCreatedAt().atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli());
        return new OpenListIngestTaskCenterDetailResponse(
                ANIME_TASK_TYPE,
                task.getId(),
                ANIME_PRODUCT_TYPE,
                task.getCreatedByUserId(),
                creatorUsername(creatorsById, task.getCreatedByUserId()),
                safe(animeDisplayTitle(task)),
                task.getStatus(),
                task.getStage(),
                sourceType(task.getSourceType()),
                safe(task.getReleaseTitle()),
                safe(task.getReleaseIndexer()),
                task.getReleaseSize(),
                splitTags(task.getResolutionTags()),
                task.getQualityTag(),
                splitTags(task.getDynamicRangeTags()),
                progressSummary(task.getOrganizedCount(), task.getSkippedCount()),
                organizedProgress(task.getOrganizedCount(), task.getSkippedCount()),
                safe(task.getErrorMessage()),
                logLimit <= 0 ? null : lastWarningOrErrorLog(logs.logs(), () -> animeLastWarningOrErrorLog(task.getId())),
                logs.logs(),
                logs.hasOlder(),
                logs.hasNewer(),
                isActive(task.getStatus()),
                pendingExplanation(task.getStatus()),
                null,
                List.of(),
                attemptChain(animeSnapshot(task, creatorsById), user, creatorsById),
                task.getCreatedAt(),
                task.getUpdatedAt(),
                task.getFinishedAt(),
                execution.read(current, user.getId(), times),
                retryActions(current, sourceType(task.getSourceType()), times)
        );
    }

    @org.springframework.beans.factory.annotation.Autowired
    private com.medianexus.orchestrator.service.ltx.LtxRunLedger ltxLedger;

    private OpenListIngestTaskCenterDetailResponse adultDetail(AdultMagnetIngestTask task, User user, int logLimit) {
        Map<Long, User> creatorsById = currentUserById(user);
        TaskLogWindow logs = adultLogWindow(task.getId(), null, null, logLimit);
        var current = new Task(task);
        var times = "LTX".equals(task.getSourceType()) ? ltxLedger.taskTimes(task.getId()) : downloadTimes(current);
        return new OpenListIngestTaskCenterDetailResponse(
                ADULT_TASK_TYPE,
                task.getId(),
                ADULT_PRODUCT_TYPE,
                task.getCreatedByUserId(),
                creatorUsername(creatorsById, task.getCreatedByUserId()),
                safe(adultTitle(task)),
                task.getStatus(),
                task.getStage(),
                sourceType(task.getSourceType()),
                null,
                null,
                null,
                List.of(),
                null,
                List.of(),
                adultProgressSummary(task),
                adultProgress(task),
                safe(task.getErrorMessage()),
                logLimit <= 0 ? null : lastWarningOrErrorLog(logs.logs(), () -> adultLastWarningOrErrorLog(task.getId())),
                logs.logs(),
                logs.hasOlder(),
                logs.hasNewer(),
                isActive(task.getStatus()),
                pendingExplanation(task.getStatus()),
                "LTX".equals(task.getSourceType()) || ForumTaskLedger.SOURCE.equals(task.getSourceType())
                        ? null : adultDownloadLinks(task.getDownloadLinksJson()),
                failedAdultMagnets(task.getFailedMagnetsJson()),
                attemptChain(adultSnapshot(task, creatorsById), user, creatorsById),
                task.getCreatedAt(),
                task.getUpdatedAt(),
                task.getFinishedAt(),
                execution.read(current, user.getId(), times),
                retryActions(current, sourceType(task.getSourceType()), times)
        );
    }

    private OpenListIngestTaskCenterAttemptChainResponse attemptChain(
            TaskAttemptSnapshot current,
            User user
    ) {
        return attemptChain(current, user, new LinkedHashMap<>());
    }

    private OpenListIngestTaskCenterAttemptChainResponse attemptChain(
            TaskAttemptSnapshot current,
            User user,
            Map<Long, User> creatorsById
    ) {
        Map<TaskAttemptKey, TaskAttemptSnapshot> uniqueSnapshots = new LinkedHashMap<>();
        collectAttemptChainSnapshots(current, user, creatorsById).stream()
                .sorted(attemptOrdering())
                .forEach(snapshot -> uniqueSnapshots.putIfAbsent(snapshot.key(), snapshot));

        Set<TaskAttemptKey> visibleKeys = uniqueSnapshots.keySet();
        List<OpenListIngestTaskCenterAttemptResponse> attempts = uniqueSnapshots.values().stream()
                .map(snapshot -> attemptResponse(snapshot, current.key(), visibleKeys))
                .toList();
        OpenListIngestTaskCenterAttemptResponse currentAttempt = attempts.stream()
                .filter(attempt -> current.taskType().equals(attempt.taskType()) && current.id().equals(attempt.id()))
                .findFirst()
                .orElseGet(() -> attemptResponse(current, current.key(), visibleKeys));
        OpenListIngestTaskCenterAttemptResponse retryOf = attempts.stream()
                .filter(attempt -> current.retryOfKey()
                        .map(key -> key.matches(attempt.taskType(), attempt.id()))
                        .orElse(false))
                .findFirst()
                .orElse(null);

        return new OpenListIngestTaskCenterAttemptChainResponse(
                current.attemptGroupId(),
                currentAttempt,
                retryOf,
                attempts
        );
    }

    private List<TaskAttemptSnapshot> collectAttemptChainSnapshots(TaskAttemptSnapshot current, User user) {
        return collectAttemptChainSnapshots(current, user, new LinkedHashMap<>());
    }

    private List<TaskAttemptSnapshot> collectAttemptChainSnapshots(
            TaskAttemptSnapshot current,
            User user,
            Map<Long, User> creatorsById
    ) {
        Map<TaskAttemptKey, TaskAttemptSnapshot> uniqueSnapshots = new LinkedHashMap<>();
        List<TaskAttemptSnapshot> pendingSnapshots = new ArrayList<>();
        Map<String, List<TaskAttemptSnapshot>> attemptSnapshotsByGroup = new LinkedHashMap<>();
        addAttemptSnapshot(uniqueSnapshots, pendingSnapshots, current, user);
        addAttemptSnapshots(
                uniqueSnapshots,
                pendingSnapshots,
                accessibleAttemptSnapshots(current.attemptGroupId(), user, attemptSnapshotsByGroup, creatorsById),
                user
        );

        for (int index = 0; index < pendingSnapshots.size(); index++) {
            TaskAttemptSnapshot snapshot = pendingSnapshots.get(index);
            addAttemptSnapshots(
                    uniqueSnapshots,
                    pendingSnapshots,
                    accessibleAttemptSnapshots(snapshot.attemptGroupId(), user, attemptSnapshotsByGroup, creatorsById),
                    user
            );
            snapshot.retryOfKey()
                    .filter(key -> !uniqueSnapshots.containsKey(key))
                    .flatMap(key -> accessibleAttemptSnapshot(key, user, creatorsById))
                    .ifPresent(source -> addAttemptSnapshot(uniqueSnapshots, pendingSnapshots, source, user));
        }
        return List.copyOf(uniqueSnapshots.values());
    }

    private void addAttemptSnapshots(
            Map<TaskAttemptKey, TaskAttemptSnapshot> uniqueSnapshots,
            List<TaskAttemptSnapshot> pendingSnapshots,
            List<TaskAttemptSnapshot> snapshots,
            User user
    ) {
        snapshots.forEach(snapshot -> addAttemptSnapshot(uniqueSnapshots, pendingSnapshots, snapshot, user));
    }

    private void addAttemptSnapshot(
            Map<TaskAttemptKey, TaskAttemptSnapshot> uniqueSnapshots,
            List<TaskAttemptSnapshot> pendingSnapshots,
            TaskAttemptSnapshot snapshot,
            User user
    ) {
        if (snapshot == null || !canAccessAttempt(user, snapshot) || uniqueSnapshots.containsKey(snapshot.key())) {
            return;
        }
        uniqueSnapshots.put(snapshot.key(), snapshot);
        pendingSnapshots.add(snapshot);
    }

    private List<TaskAttemptSnapshot> accessibleAttemptSnapshots(
            String attemptGroupId,
            User user,
            Map<Long, User> creatorsById
    ) {
        if (!StringUtils.hasText(attemptGroupId)) {
            return List.of();
        }
        CompletableFuture<List<MovieMagnetIngestTask>> movieTasksFuture =
                CompletableFuture.supplyAsync(() -> selectMovieAttempts(attemptGroupId, user));
        CompletableFuture<List<SeriesMagnetIngestTask>> seriesTasksFuture =
                CompletableFuture.supplyAsync(() -> selectSeriesAttempts(attemptGroupId, user));
        CompletableFuture<List<AnimeMagnetIngestTask>> animeTasksFuture =
                CompletableFuture.supplyAsync(() -> selectAnimeAttempts(attemptGroupId, user));
        CompletableFuture<List<AdultMagnetIngestTask>> adultTasksFuture =
                CompletableFuture.supplyAsync(() -> isAdmin(user) ? selectAdultAttempts(attemptGroupId) : List.of());

        List<MovieMagnetIngestTask> movieTasks = joinTaskList(movieTasksFuture);
        List<SeriesMagnetIngestTask> seriesTasks = joinTaskList(seriesTasksFuture);
        List<AnimeMagnetIngestTask> animeTasks = joinTaskList(animeTasksFuture);
        List<AdultMagnetIngestTask> adultTasks = joinTaskList(adultTasksFuture);
        addAttemptCreators(creatorsById, movieTasks, seriesTasks, animeTasks, adultTasks);

        List<TaskAttemptSnapshot> snapshots = new ArrayList<>();
        snapshots.addAll(movieTasks.stream()
                .map(task -> movieSnapshot(task, creatorsById))
                .toList());
        snapshots.addAll(seriesTasks.stream()
                .map(task -> seriesSnapshot(task, creatorsById))
                .toList());
        snapshots.addAll(animeTasks.stream()
                .map(task -> animeSnapshot(task, creatorsById))
                .toList());
        snapshots.addAll(adultTasks.stream()
                .map(task -> adultSnapshot(task, creatorsById))
                .toList());
        return snapshots;
    }

    private List<TaskAttemptSnapshot> accessibleAttemptSnapshots(
            String attemptGroupId,
            User user,
            Map<String, List<TaskAttemptSnapshot>> attemptSnapshotsByGroup,
            Map<Long, User> creatorsById
    ) {
        if (!StringUtils.hasText(attemptGroupId)) {
            return List.of();
        }
        return attemptSnapshotsByGroup.computeIfAbsent(
                attemptGroupId,
                key -> accessibleAttemptSnapshots(key, user, creatorsById)
        );
    }

    private java.util.Optional<TaskAttemptSnapshot> accessibleAttemptSnapshot(
            TaskAttemptKey key,
            User user,
            Map<Long, User> creatorsById
    ) {
        TaskAttemptSnapshot snapshot = switch (key.taskType()) {
            case MOVIE_TASK_TYPE -> {
                MovieMagnetIngestTask task = movieTaskMapper.selectById(key.taskId());
                addAttemptCreator(creatorsById, task == null ? null : task.getCreatedByUserId());
                yield task == null ? null : movieSnapshot(task, creatorsById);
            }
            case SERIES_TASK_TYPE -> {
                SeriesMagnetIngestTask task = seriesTaskMapper.selectById(key.taskId());
                addAttemptCreator(creatorsById, task == null ? null : task.getCreatedByUserId());
                yield task == null ? null : seriesSnapshot(task, creatorsById);
            }
            case ANIME_TASK_TYPE -> {
                AnimeMagnetIngestTask task = animeTaskMapper.selectById(key.taskId());
                addAttemptCreator(creatorsById, task == null ? null : task.getCreatedByUserId());
                yield task == null ? null : animeSnapshot(task, creatorsById);
            }
            case ADULT_TASK_TYPE -> {
                if (!isAdmin(user)) {
                    yield null;
                }
                AdultMagnetIngestTask task = adultTaskMapper.selectById(key.taskId());
                addAttemptCreator(creatorsById, task == null ? null : task.getCreatedByUserId());
                yield task == null ? null : adultSnapshot(task, creatorsById);
            }
            default -> null;
        };
        if (snapshot == null || !canAccessAttempt(user, snapshot)) {
            return java.util.Optional.empty();
        }
        return java.util.Optional.of(snapshot);
    }

    private List<MovieMagnetIngestTask> selectMovieAttempts(String attemptGroupId, User user) {
        LambdaQueryWrapper<MovieMagnetIngestTask> queryWrapper = new LambdaQueryWrapper<MovieMagnetIngestTask>()
                .select(
                        MovieMagnetIngestTask::getId,
                        MovieMagnetIngestTask::getStatus,
                        MovieMagnetIngestTask::getStage,
                        MovieMagnetIngestTask::getTitle,
                        MovieMagnetIngestTask::getOriginalTitle,
                        MovieMagnetIngestTask::getYear,
                        MovieMagnetIngestTask::getSourceType,
                        MovieMagnetIngestTask::getAttemptGroupId,
                        MovieMagnetIngestTask::getRetryOfTaskType,
                        MovieMagnetIngestTask::getRetryOfTaskId,
                        MovieMagnetIngestTask::getCreatedByUserId,
                        MovieMagnetIngestTask::getCreatedAt,
                        MovieMagnetIngestTask::getUpdatedAt
                )
                .eq(MovieMagnetIngestTask::getAttemptGroupId, attemptGroupId);
        if (!isAdmin(user)) {
            queryWrapper.eq(MovieMagnetIngestTask::getCreatedByUserId, user.getId());
        }
        List<MovieMagnetIngestTask> tasks = movieTaskMapper.selectList(queryWrapper);
        return tasks == null ? List.of() : tasks;
    }

    private List<SeriesMagnetIngestTask> selectSeriesAttempts(String attemptGroupId, User user) {
        LambdaQueryWrapper<SeriesMagnetIngestTask> queryWrapper = new LambdaQueryWrapper<SeriesMagnetIngestTask>()
                .select(
                        SeriesMagnetIngestTask::getId,
                        SeriesMagnetIngestTask::getStatus,
                        SeriesMagnetIngestTask::getStage,
                        SeriesMagnetIngestTask::getTitle,
                        SeriesMagnetIngestTask::getOriginalTitle,
                        SeriesMagnetIngestTask::getSeasonNumber,
                        SeriesMagnetIngestTask::getTaskProductType,
                        SeriesMagnetIngestTask::getSourceType,
                        SeriesMagnetIngestTask::getSeriesName,
                        SeriesMagnetIngestTask::getSeasonFolder,
                        SeriesMagnetIngestTask::getAttemptGroupId,
                        SeriesMagnetIngestTask::getRetryOfTaskType,
                        SeriesMagnetIngestTask::getRetryOfTaskId,
                        SeriesMagnetIngestTask::getCreatedByUserId,
                        SeriesMagnetIngestTask::getCreatedAt,
                        SeriesMagnetIngestTask::getUpdatedAt
                )
                .eq(SeriesMagnetIngestTask::getAttemptGroupId, attemptGroupId);
        if (!isAdmin(user)) {
            queryWrapper.eq(SeriesMagnetIngestTask::getCreatedByUserId, user.getId());
        }
        List<SeriesMagnetIngestTask> tasks = seriesTaskMapper.selectList(queryWrapper);
        return tasks == null ? List.of() : tasks;
    }

    private List<AnimeMagnetIngestTask> selectAnimeAttempts(String attemptGroupId, User user) {
        LambdaQueryWrapper<AnimeMagnetIngestTask> queryWrapper = new LambdaQueryWrapper<AnimeMagnetIngestTask>()
                .select(
                        AnimeMagnetIngestTask::getId,
                        AnimeMagnetIngestTask::getStatus,
                        AnimeMagnetIngestTask::getStage,
                        AnimeMagnetIngestTask::getTitle,
                        AnimeMagnetIngestTask::getNameCn,
                        AnimeMagnetIngestTask::getName,
                        AnimeMagnetIngestTask::getSeasonNumber,
                        AnimeMagnetIngestTask::getSourceType,
                        AnimeMagnetIngestTask::getAttemptGroupId,
                        AnimeMagnetIngestTask::getRetryOfTaskType,
                        AnimeMagnetIngestTask::getRetryOfTaskId,
                        AnimeMagnetIngestTask::getCreatedByUserId,
                        AnimeMagnetIngestTask::getCreatedAt,
                        AnimeMagnetIngestTask::getUpdatedAt
                )
                .eq(AnimeMagnetIngestTask::getAttemptGroupId, attemptGroupId);
        if (!isAdmin(user)) {
            queryWrapper.eq(AnimeMagnetIngestTask::getCreatedByUserId, user.getId());
        }
        List<AnimeMagnetIngestTask> tasks = animeTaskMapper.selectList(queryWrapper);
        return tasks == null ? List.of() : tasks;
    }

    private List<AdultMagnetIngestTask> selectAdultAttempts(String attemptGroupId) {
        List<AdultMagnetIngestTask> tasks = adultTaskMapper.selectList(new LambdaQueryWrapper<AdultMagnetIngestTask>()
                .select(
                        AdultMagnetIngestTask::getId,
                        AdultMagnetIngestTask::getCreatedByUserId,
                        AdultMagnetIngestTask::getCategory,
                        AdultMagnetIngestTask::getSourceType,
                        AdultMagnetIngestTask::getAutomationRunId,
                        AdultMagnetIngestTask::getStatus,
                        AdultMagnetIngestTask::getStage,
                        AdultMagnetIngestTask::getDateFolder,
                        AdultMagnetIngestTask::getAttemptGroupId,
                        AdultMagnetIngestTask::getRetryOfTaskType,
                        AdultMagnetIngestTask::getRetryOfTaskId,
                        AdultMagnetIngestTask::getCreatedAt,
                        AdultMagnetIngestTask::getUpdatedAt
                )
                .eq(AdultMagnetIngestTask::getAttemptGroupId, attemptGroupId));
        return tasks == null ? List.of() : tasks;
    }

    private void addAttemptCreators(
            Map<Long, User> creatorsById,
            List<MovieMagnetIngestTask> movieTasks,
            List<SeriesMagnetIngestTask> seriesTasks,
            List<AnimeMagnetIngestTask> animeTasks,
            List<AdultMagnetIngestTask> adultTasks
    ) {
        Set<Long> creatorIds = new HashSet<>();
        movieTasks.stream()
                .map(MovieMagnetIngestTask::getCreatedByUserId)
                .filter(id -> id != null && !creatorsById.containsKey(id))
                .forEach(creatorIds::add);
        seriesTasks.stream()
                .map(SeriesMagnetIngestTask::getCreatedByUserId)
                .filter(id -> id != null && !creatorsById.containsKey(id))
                .forEach(creatorIds::add);
        animeTasks.stream()
                .map(AnimeMagnetIngestTask::getCreatedByUserId)
                .filter(id -> id != null && !creatorsById.containsKey(id))
                .forEach(creatorIds::add);
        adultTasks.stream()
                .map(AdultMagnetIngestTask::getCreatedByUserId)
                .filter(id -> id != null && !creatorsById.containsKey(id))
                .forEach(creatorIds::add);
        if (!creatorIds.isEmpty()) {
            userMapper.selectBatchIds(creatorIds).forEach(creator -> creatorsById.put(creator.getId(), creator));
        }
    }

    private void addAttemptCreator(Map<Long, User> creatorsById, Long creatorId) {
        if (creatorId == null || creatorsById.containsKey(creatorId)) {
            return;
        }
        User creator = userMapper.selectById(creatorId);
        if (creator != null) {
            creatorsById.put(creator.getId(), creator);
        }
    }

    private OpenListIngestTaskCenterAttemptResponse attemptResponse(
            TaskAttemptSnapshot snapshot,
            TaskAttemptKey currentKey,
            Set<TaskAttemptKey> visibleKeys
    ) {
        TaskAttemptKey retryOfKey = snapshot.retryOfKey()
                .filter(visibleKeys::contains)
                .orElse(null);
        return new OpenListIngestTaskCenterAttemptResponse(
                snapshot.taskType(),
                snapshot.id(),
                snapshot.productType(),
                snapshot.title(),
                snapshot.status(),
                snapshot.stage(),
                snapshot.sourceType(),
                snapshot.createdByUserId(),
                snapshot.createdByUsername(),
                retryOfKey == null ? null : retryOfKey.taskType(),
                retryOfKey == null ? null : retryOfKey.taskId(),
                snapshot.key().equals(currentKey),
                taskCenterDetailPath(snapshot.taskType(), snapshot.id()),
                snapshot.createdAt(),
                snapshot.updatedAt()
        );
    }

    private Comparator<TaskAttemptSnapshot> attemptOrdering() {
        Comparator<TaskAttemptSnapshot> byCreatedAt =
                Comparator.comparing(this::effectiveAttemptCreatedAt);
        Comparator<TaskAttemptSnapshot> byUpdatedAt =
                Comparator.comparing(this::effectiveAttemptUpdatedAt);
        return byCreatedAt
                .thenComparing(byUpdatedAt)
                .thenComparing(TaskAttemptSnapshot::taskType)
                .thenComparing(TaskAttemptSnapshot::id);
    }

    private LocalDateTime effectiveAttemptCreatedAt(TaskAttemptSnapshot attempt) {
        LocalDateTime createdAt = attempt.createdAt();
        return createdAt == null ? LocalDateTime.MIN : createdAt;
    }

    private LocalDateTime effectiveAttemptUpdatedAt(TaskAttemptSnapshot attempt) {
        LocalDateTime updatedAt = attempt.updatedAt();
        return updatedAt == null ? LocalDateTime.MIN : updatedAt;
    }

    private MovieMagnetIngestTask getAccessibleMovieTask(String taskId, User user) {
        MovieMagnetIngestTask task = movieTaskMapper.selectById(taskId);
        if (task == null || !canAccessTask(user, task.getCreatedByUserId())) {
            throw taskNotFoundException();
        }
        return task;
    }

    private SeriesMagnetIngestTask getAccessibleSeriesTask(String taskId, User user) {
        SeriesMagnetIngestTask task = seriesTaskMapper.selectById(taskId);
        if (task == null || !canAccessTask(user, task.getCreatedByUserId())) {
            throw taskNotFoundException();
        }
        return task;
    }

    private AnimeMagnetIngestTask getAccessibleAnimeTask(String taskId, User user) {
        AnimeMagnetIngestTask task = animeTaskMapper.selectById(taskId);
        if (task == null || !canAccessTask(user, task.getCreatedByUserId())) {
            throw taskNotFoundException();
        }
        return task;
    }

    private AdultMagnetIngestTask getAccessibleAdultTask(String taskId, User user) {
        if (!isAdmin(user)) {
            throw taskNotFoundException();
        }
        AdultMagnetIngestTask task = adultTaskMapper.selectById(taskId);
        if (task == null) {
            throw taskNotFoundException();
        }
        return task;
    }

    private boolean canAccessTask(User user, Long createdByUserId) {
        return isAdmin(user) || (createdByUserId != null && createdByUserId.equals(user.getId()));
    }

    /** 独立于日志窗口，轮询摘要与翻页都能看到同一批接单、提交和下载确认时间。 */
    private Map<String, Long> downloadTimes(Task task) {
        return switch (task.type()) {
            case "movie" -> downloadTimes(movieTaskLogMapper, task.id(), MovieMagnetIngestTaskLog::getTaskId,
                    MovieMagnetIngestTaskLog::getStage, MovieMagnetIngestTaskLog::getMessage,
                    MovieMagnetIngestTaskLog::getId, this::movieLogResponse);
            case "series" -> downloadTimes(seriesTaskLogMapper, task.id(), SeriesMagnetIngestTaskLog::getTaskId,
                    SeriesMagnetIngestTaskLog::getStage, SeriesMagnetIngestTaskLog::getMessage,
                    SeriesMagnetIngestTaskLog::getId, this::seriesLogResponse);
            case "anime" -> downloadTimes(animeTaskLogMapper, task.id(), AnimeMagnetIngestTaskLog::getTaskId,
                    AnimeMagnetIngestTaskLog::getStage, AnimeMagnetIngestTaskLog::getMessage,
                    AnimeMagnetIngestTaskLog::getId, this::animeLogResponse);
            case "adult" -> downloadTimes(adultTaskLogMapper, task.id(), AdultMagnetIngestTaskLog::getTaskId,
                    AdultMagnetIngestTaskLog::getStage, AdultMagnetIngestTaskLog::getMessage,
                    AdultMagnetIngestTaskLog::getId, this::adultLogResponse);
            default -> throw taskNotFoundException();
        };
    }

    private <T> Map<String, Long> downloadTimes(BaseMapper<T> logs, String taskId, SFunction<T, String> task,
            SFunction<T, String> stage, SFunction<T, String> message, SFunction<T, Long> id,
            Function<T, OpenListIngestTaskCenterLogResponse> response) {
        var query = new LambdaQueryWrapper<T>().eq(task, taskId)
                .and(q -> q.in(stage, "created", "submitted", "succeeded", "delivery", "strm_delivery").or().eq(message, "文件整理完成").or().likeRight(message, "确认下载成功")
                        .or().eq(message, "离线下载完成，开始整理文件"))
                .orderByAsc(id);
        return OpenListIngestExecution.downloadTimes(logs.selectList(query).stream().map(response).toList());
    }

    private TaskLogWindow movieLogWindow(String taskId, Long beforeId, Long afterId, int limit) {
        return logWindow(
                movieTaskLogMapper,
                taskId,
                beforeId,
                afterId,
                limit,
                MovieMagnetIngestTaskLog::getTaskId,
                MovieMagnetIngestTaskLog::getId,
                this::movieLogResponse
        );
    }

    private TaskLogWindow seriesLogWindow(String taskId, Long beforeId, Long afterId, int limit) {
        return logWindow(
                seriesTaskLogMapper,
                taskId,
                beforeId,
                afterId,
                limit,
                SeriesMagnetIngestTaskLog::getTaskId,
                SeriesMagnetIngestTaskLog::getId,
                this::seriesLogResponse
        );
    }

    private TaskLogWindow animeLogWindow(String taskId, Long beforeId, Long afterId, int limit) {
        return logWindow(
                animeTaskLogMapper,
                taskId,
                beforeId,
                afterId,
                limit,
                AnimeMagnetIngestTaskLog::getTaskId,
                AnimeMagnetIngestTaskLog::getId,
                this::animeLogResponse
        );
    }

    private TaskLogWindow adultLogWindow(String taskId, Long beforeId, Long afterId, int limit) {
        return logWindow(
                adultTaskLogMapper,
                taskId,
                beforeId,
                afterId,
                limit,
                AdultMagnetIngestTaskLog::getTaskId,
                AdultMagnetIngestTaskLog::getId,
                this::adultLogResponse
        );
    }

    private <T> TaskLogWindow logWindow(
            BaseMapper<T> mapper,
            String taskId,
            Long beforeId,
            Long afterId,
            int limit,
            SFunction<T, String> taskIdColumn,
            SFunction<T, Long> idColumn,
            Function<T, OpenListIngestTaskCenterLogResponse> responseMapper
    ) {
        if (limit <= 0) {
            return new TaskLogWindow(List.of(), false, false);
        }
        boolean ascending = afterId != null;
        LambdaQueryWrapper<T> query = new LambdaQueryWrapper<T>()
                .eq(taskIdColumn, taskId);
        if (beforeId != null) {
            query.lt(idColumn, beforeId).orderByDesc(idColumn);
        } else if (afterId != null) {
            query.gt(idColumn, afterId).orderByAsc(idColumn);
        } else {
            query.orderByDesc(idColumn);
        }
        query.last("LIMIT " + (limit + 1));

        List<T> rows = new ArrayList<>(mapper.selectList(query));
        boolean hasExtra = rows.size() > limit;
        if (hasExtra) {
            rows = new ArrayList<>(rows.subList(0, limit));
        }
        if (!ascending) {
            Collections.reverse(rows);
        }
        List<OpenListIngestTaskCenterLogResponse> logs = rows.stream()
                .map(responseMapper)
                .toList();
        boolean hasOlder = beforeId != null || afterId == null ? hasExtra : false;
        boolean hasNewer = afterId != null ? hasExtra : false;
        return new TaskLogWindow(logs, hasOlder, hasNewer);
    }

    private OpenListIngestTaskCenterLogsResponse toLogsResponse(TaskLogWindow window) {
        return new OpenListIngestTaskCenterLogsResponse(
                window.logs(),
                window.hasOlder(),
                window.hasNewer(),
                window.logs().isEmpty() ? null : window.logs().get(0).id(),
                window.logs().isEmpty() ? null : window.logs().get(window.logs().size() - 1).id()
        );
    }

    private Map<Long, User> currentUserById(User user) {
        if (user == null || user.getId() == null) {
            return new LinkedHashMap<>();
        }
        Map<Long, User> usersById = new LinkedHashMap<>();
        usersById.put(user.getId(), user);
        return usersById;
    }

    private OpenListIngestTaskCenterLogResponse lastWarningOrErrorLog(
            List<OpenListIngestTaskCenterLogResponse> logs,
            Supplier<OpenListIngestTaskCenterLogResponse> fallback
    ) {
        for (int index = logs.size() - 1; index >= 0; index--) {
            OpenListIngestTaskCenterLogResponse log = logs.get(index);
            if ("WARN".equalsIgnoreCase(log.level()) || "ERROR".equalsIgnoreCase(log.level())) {
                return log;
            }
        }
        return fallback.get();
    }

    private OpenListIngestTaskCenterLogResponse movieLastWarningOrErrorLog(String taskId) {
        return lastWarningOrErrorLog(
                movieTaskLogMapper,
                taskId,
                MovieMagnetIngestTaskLog::getTaskId,
                MovieMagnetIngestTaskLog::getId,
                MovieMagnetIngestTaskLog::getLevel,
                this::movieLogResponse
        );
    }

    private OpenListIngestTaskCenterLogResponse seriesLastWarningOrErrorLog(String taskId) {
        return lastWarningOrErrorLog(
                seriesTaskLogMapper,
                taskId,
                SeriesMagnetIngestTaskLog::getTaskId,
                SeriesMagnetIngestTaskLog::getId,
                SeriesMagnetIngestTaskLog::getLevel,
                this::seriesLogResponse
        );
    }

    private OpenListIngestTaskCenterLogResponse animeLastWarningOrErrorLog(String taskId) {
        return lastWarningOrErrorLog(
                animeTaskLogMapper,
                taskId,
                AnimeMagnetIngestTaskLog::getTaskId,
                AnimeMagnetIngestTaskLog::getId,
                AnimeMagnetIngestTaskLog::getLevel,
                this::animeLogResponse
        );
    }

    private OpenListIngestTaskCenterLogResponse adultLastWarningOrErrorLog(String taskId) {
        return lastWarningOrErrorLog(
                adultTaskLogMapper,
                taskId,
                AdultMagnetIngestTaskLog::getTaskId,
                AdultMagnetIngestTaskLog::getId,
                AdultMagnetIngestTaskLog::getLevel,
                this::adultLogResponse
        );
    }

    private <T> OpenListIngestTaskCenterLogResponse lastWarningOrErrorLog(
            BaseMapper<T> mapper,
            String taskId,
            SFunction<T, String> taskIdColumn,
            SFunction<T, Long> idColumn,
            SFunction<T, String> levelColumn,
            Function<T, OpenListIngestTaskCenterLogResponse> responseMapper
    ) {
        return mapper.selectList(new LambdaQueryWrapper<T>()
                        .eq(taskIdColumn, taskId)
                        .in(levelColumn, "WARN", "ERROR", "warn", "error")
                        .orderByDesc(idColumn)
                        .last("LIMIT 1"))
                .stream()
                .findFirst()
                .map(responseMapper)
                .orElse(null);
    }

    private OpenListIngestTaskCenterLogResponse movieLogResponse(MovieMagnetIngestTaskLog log) {
        return new OpenListIngestTaskCenterLogResponse(
                log.getId(),
                log.getTaskId(),
                log.getLevel(),
                log.getStage(),
                safe(log.getMessage()),
                safe(log.getDetail()),
                log.getCreatedAt()
        );
    }

    private OpenListIngestTaskCenterLogResponse seriesLogResponse(SeriesMagnetIngestTaskLog log) {
        return new OpenListIngestTaskCenterLogResponse(
                log.getId(),
                log.getTaskId(),
                log.getLevel(),
                log.getStage(),
                safe(log.getMessage()),
                safe(log.getDetail()),
                log.getCreatedAt()
        );
    }

    private OpenListIngestTaskCenterLogResponse animeLogResponse(AnimeMagnetIngestTaskLog log) {
        return new OpenListIngestTaskCenterLogResponse(
                log.getId(),
                log.getTaskId(),
                log.getLevel(),
                log.getStage(),
                safe(log.getMessage()),
                safe(log.getDetail()),
                log.getCreatedAt()
        );
    }

    private OpenListIngestTaskCenterLogResponse adultLogResponse(AdultMagnetIngestTaskLog log) {
        return new OpenListIngestTaskCenterLogResponse(
                log.getId(),
                log.getTaskId(),
                log.getLevel(),
                log.getStage(),
                safe(log.getMessage()),
                safe(log.getDetail()),
                log.getCreatedAt()
        );
    }

    private OpenListIngestTaskCenterProgressResponse organizedProgress(
            Integer organizedCount,
            Integer skippedCount
    ) {
        return new OpenListIngestTaskCenterProgressResponse(
                safeCount(organizedCount),
                safeCount(skippedCount),
                null,
                null,
                null,
                null,
                null,
                null
        );
    }

    private OpenListIngestTaskCenterProgressResponse adultProgress(AdultMagnetIngestTask task) {
        return new OpenListIngestTaskCenterProgressResponse(
                null,
                null,
                safeCount(task.getSubmittedCount()),
                safeCount(task.getSucceededCount()),
                safeCount(task.getFailedCount()),
                safeCount(task.getDuplicateCount()),
                safeCount(task.getKeptCount()),
                safeCount(task.getDeletedCount())
        );
    }

    private int normalizeDetailLogLimit(Integer limit) {
        if (limit == null) {
            return DEFAULT_LOG_LIMIT;
        }
        return Math.max(0, Math.min(limit, MAX_LOG_LIMIT));
    }

    private int normalizeLogLimit(Integer limit) {
        if (limit == null) {
            return DEFAULT_LOG_LIMIT;
        }
        return Math.max(1, Math.min(limit, MAX_LOG_LIMIT));
    }

    private boolean isActive(String status) {
        return IN_PROGRESS_STATUSES.contains(status);
    }

    private String pendingExplanation(String status) {
        if (!"PENDING".equals(status)) {
            return null;
        }
        return "任务已创建，正在等待对应任务执行器处理。";
    }

    private List<String> splitTags(String value) {
        if (!StringUtils.hasText(value)) {
            return List.of();
        }
        return Arrays.stream(value.split(","))
                .map(String::trim)
                .filter(StringUtils::hasText)
                .toList();
    }

    private String creatorUsername(Long creatorId) {
        User creator = creatorId == null ? null : userMapper.selectById(creatorId);
        return creator == null ? null : creator.getUsername();
    }

    private String normalizeTaskType(String taskType) {
        return StringUtils.hasText(taskType) ? taskType.trim().toUpperCase(Locale.ROOT) : "";
    }

    private BusinessException taskNotFoundException() {
        return new BusinessException(ErrorCode.BAD_REQUEST, "任务不存在", HttpStatus.NOT_FOUND);
    }

    private BusinessException badRequest(String message) {
        return new BusinessException(ErrorCode.BAD_REQUEST, message);
    }

    private BusinessException manualMagnetRetryNotSupportedException() {
        return badRequest("当前任务类型不支持手动 magnet 重试");
    }

    private BusinessException releaseRetryNotSupportedException() {
        return badRequest("当前任务类型不支持重新选择发布资源");
    }

    private LambdaQueryWrapper<MovieMagnetIngestTask> ownedMovieTasks(User user) {
        LambdaQueryWrapper<MovieMagnetIngestTask> queryWrapper = new LambdaQueryWrapper<>();
        if (!isAdmin(user)) {
            queryWrapper.eq(MovieMagnetIngestTask::getCreatedByUserId, user.getId());
        }
        return queryWrapper;
    }

    private TaskListingFetches taskListingFetches(User user, String productType) {
        CompletableFuture<List<MovieMagnetIngestTask>> movieTasksFuture =
                CompletableFuture.supplyAsync(() -> movieTasksForListing(user, productType));
        CompletableFuture<List<SeriesMagnetIngestTask>> seriesTasksFuture =
                CompletableFuture.supplyAsync(() -> seriesTasksForListing(user, productType));
        CompletableFuture<List<AnimeMagnetIngestTask>> animeTasksFuture =
                CompletableFuture.supplyAsync(() -> animeTasksForListing(user, productType));
        CompletableFuture<List<AdultMagnetIngestTask>> adultTasksFuture =
                CompletableFuture.supplyAsync(() -> adultTasksForListing(user, productType));

        return new TaskListingFetches(
                joinTaskList(movieTasksFuture),
                joinTaskList(seriesTasksFuture),
                joinTaskList(animeTasksFuture),
                joinTaskList(adultTasksFuture)
        );
    }

    private <T> List<T> joinTaskList(CompletableFuture<List<T>> future) {
        try {
            return future.join();
        } catch (CompletionException exception) {
            Throwable cause = exception.getCause();
            if (cause instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw exception;
        }
    }

    private List<MovieMagnetIngestTask> movieTasksForListing(
            User user,
            String productType
    ) {
        if (!ALL_FILTER.equals(productType) && !MOVIE_PRODUCT_TYPE.equals(productType)) {
            return List.of();
        }
        LambdaQueryWrapper<MovieMagnetIngestTask> queryWrapper = ownedMovieTasks(user)
                .select(
                        MovieMagnetIngestTask::getId,
                        MovieMagnetIngestTask::getTmdbId,
                        MovieMagnetIngestTask::getStatus,
                        MovieMagnetIngestTask::getStage,
                        MovieMagnetIngestTask::getMagnetHash,
                        MovieMagnetIngestTask::getTitle,
                        MovieMagnetIngestTask::getOriginalTitle,
                        MovieMagnetIngestTask::getYear,
                        MovieMagnetIngestTask::getSourceType,
                        MovieMagnetIngestTask::getReleaseTitle,
                        MovieMagnetIngestTask::getAttemptGroupId,
                        MovieMagnetIngestTask::getRetryOfTaskType,
                        MovieMagnetIngestTask::getRetryOfTaskId,
                        MovieMagnetIngestTask::getCreatedByUserId,
                        MovieMagnetIngestTask::getOrganizedCount,
                        MovieMagnetIngestTask::getSkippedCount,
                        MovieMagnetIngestTask::getCreatedAt,
                        MovieMagnetIngestTask::getUpdatedAt
                );
        return nullToEmpty(movieTaskMapper.selectList(queryWrapper));
    }

    private LambdaQueryWrapper<SeriesMagnetIngestTask> ownedSeriesTasks(User user) {
        LambdaQueryWrapper<SeriesMagnetIngestTask> queryWrapper = new LambdaQueryWrapper<>();
        if (!isAdmin(user)) {
            queryWrapper.eq(SeriesMagnetIngestTask::getCreatedByUserId, user.getId());
        }
        return queryWrapper;
    }

    private List<SeriesMagnetIngestTask> seriesTasksForListing(
            User user,
            String productType
    ) {
        if (MOVIE_PRODUCT_TYPE.equals(productType) || ADULT_PRODUCT_TYPE.equals(productType)) {
            return List.of();
        }
        LambdaQueryWrapper<SeriesMagnetIngestTask> queryWrapper = ownedSeriesTasks(user)
                .select(
                        SeriesMagnetIngestTask::getId,
                        SeriesMagnetIngestTask::getTmdbId,
                        SeriesMagnetIngestTask::getStatus,
                        SeriesMagnetIngestTask::getStage,
                        SeriesMagnetIngestTask::getMagnetHash,
                        SeriesMagnetIngestTask::getTitle,
                        SeriesMagnetIngestTask::getOriginalTitle,
                        SeriesMagnetIngestTask::getSeasonNumber,
                        SeriesMagnetIngestTask::getTaskProductType,
                        SeriesMagnetIngestTask::getSourceType,
                        SeriesMagnetIngestTask::getReleaseTitle,
                        SeriesMagnetIngestTask::getSeriesName,
                        SeriesMagnetIngestTask::getSeasonFolder,
                        SeriesMagnetIngestTask::getAttemptGroupId,
                        SeriesMagnetIngestTask::getRetryOfTaskType,
                        SeriesMagnetIngestTask::getRetryOfTaskId,
                        SeriesMagnetIngestTask::getCreatedByUserId,
                        SeriesMagnetIngestTask::getOrganizedCount,
                        SeriesMagnetIngestTask::getSkippedCount,
                        SeriesMagnetIngestTask::getCombinationId,
                        SeriesMagnetIngestTask::getSelectedEpisodes,
                        SeriesMagnetIngestTask::getErrorMessage,
                        SeriesMagnetIngestTask::getCreatedAt,
                        SeriesMagnetIngestTask::getUpdatedAt
                );
        if (SERIES_PRODUCT_TYPE.equals(productType)) {
            queryWrapper.and(wrapper -> wrapper
                    .ne(SeriesMagnetIngestTask::getTaskProductType, ANIME_PRODUCT_TYPE)
                    .or()
                    .isNull(SeriesMagnetIngestTask::getTaskProductType)
            );
        } else if (ANIME_PRODUCT_TYPE.equals(productType)) {
            queryWrapper.eq(SeriesMagnetIngestTask::getTaskProductType, ANIME_PRODUCT_TYPE);
        }
        return nullToEmpty(seriesTaskMapper.selectList(queryWrapper));
    }

    private LambdaQueryWrapper<AnimeMagnetIngestTask> ownedAnimeTasks(User user) {
        LambdaQueryWrapper<AnimeMagnetIngestTask> queryWrapper = new LambdaQueryWrapper<>();
        if (!isAdmin(user)) {
            queryWrapper.eq(AnimeMagnetIngestTask::getCreatedByUserId, user.getId());
        }
        return queryWrapper;
    }

    private List<AnimeMagnetIngestTask> animeTasksForListing(
            User user,
            String productType
    ) {
        if (!ALL_FILTER.equals(productType) && !ANIME_PRODUCT_TYPE.equals(productType)) {
            return List.of();
        }
        LambdaQueryWrapper<AnimeMagnetIngestTask> queryWrapper = ownedAnimeTasks(user)
                .select(
                        AnimeMagnetIngestTask::getId,
                        AnimeMagnetIngestTask::getTmdbId,
                        AnimeMagnetIngestTask::getStatus,
                        AnimeMagnetIngestTask::getStage,
                        AnimeMagnetIngestTask::getMagnetHash,
                        AnimeMagnetIngestTask::getTitle,
                        AnimeMagnetIngestTask::getNameCn,
                        AnimeMagnetIngestTask::getName,
                        AnimeMagnetIngestTask::getSeasonNumber,
                        AnimeMagnetIngestTask::getSourceType,
                        AnimeMagnetIngestTask::getReleaseTitle,
                        AnimeMagnetIngestTask::getAttemptGroupId,
                        AnimeMagnetIngestTask::getRetryOfTaskType,
                        AnimeMagnetIngestTask::getRetryOfTaskId,
                        AnimeMagnetIngestTask::getCreatedByUserId,
                        AnimeMagnetIngestTask::getOrganizedCount,
                        AnimeMagnetIngestTask::getSkippedCount,
                        AnimeMagnetIngestTask::getCreatedAt,
                        AnimeMagnetIngestTask::getUpdatedAt
                );
        return nullToEmpty(animeTaskMapper.selectList(queryWrapper));
    }

    private List<AdultMagnetIngestTask> adultTasksVisibleTo(User user) {
        if (!isAdmin(user)) {
            return List.of();
        }
        return adultTaskMapper.selectList(new LambdaQueryWrapper<>());
    }

    private List<AdultMagnetIngestTask> adultTasksForListing(
            User user,
            String productType
    ) {
        if (!isAdmin(user) || (!ALL_FILTER.equals(productType) && !ADULT_PRODUCT_TYPE.equals(productType))) {
            return List.of();
        }
        LambdaQueryWrapper<AdultMagnetIngestTask> queryWrapper = new LambdaQueryWrapper<AdultMagnetIngestTask>()
                .select(
                        AdultMagnetIngestTask::getId,
                        AdultMagnetIngestTask::getCreatedByUserId,
                        AdultMagnetIngestTask::getCategory,
                        AdultMagnetIngestTask::getSourceType,
                        AdultMagnetIngestTask::getAutomationRunId,
                        AdultMagnetIngestTask::getStatus,
                        AdultMagnetIngestTask::getStage,
                        AdultMagnetIngestTask::getDateFolder,
                        AdultMagnetIngestTask::getTargetPath,
                        AdultMagnetIngestTask::getAttemptGroupId,
                        AdultMagnetIngestTask::getRetryOfTaskType,
                        AdultMagnetIngestTask::getRetryOfTaskId,
                        AdultMagnetIngestTask::getSubmittedCount,
                        AdultMagnetIngestTask::getSucceededCount,
                        AdultMagnetIngestTask::getFailedCount,
                        AdultMagnetIngestTask::getDuplicateCount,
                        AdultMagnetIngestTask::getKeptCount,
                        AdultMagnetIngestTask::getDeletedCount,
                        AdultMagnetIngestTask::getCreatedAt,
                        AdultMagnetIngestTask::getUpdatedAt
                );
        return nullToEmpty(adultTaskMapper.selectList(queryWrapper));
    }

    private record TaskListingFetches(
            List<MovieMagnetIngestTask> movieTasks,
            List<SeriesMagnetIngestTask> seriesTasks,
            List<AnimeMagnetIngestTask> animeTasks,
            List<AdultMagnetIngestTask> adultTasks
    ) {
    }

    private <T> List<T> nullToEmpty(List<T> items) {
        return items == null ? List.of() : items;
    }

    private TaskCenterListingCandidate movieItem(
            MovieMagnetIngestTask task,
            Map<Long, User> creatorsById
    ) {
        OpenListIngestTaskCenterItemResponse response = new OpenListIngestTaskCenterItemResponse(
                MOVIE_TASK_TYPE,
                task.getId(),
                MOVIE_PRODUCT_TYPE,
                task.getCreatedByUserId(),
                creatorUsername(creatorsById, task.getCreatedByUserId()),
                safe(movieDisplayTitle(task)),
                task.getStatus(),
                task.getStage(),
                sourceType(task.getSourceType()),
                safe(task.getReleaseTitle()),
                progressSummary(task.getOrganizedCount(), task.getSkippedCount()),
                1,
                taskCenterDetailPath(MOVIE_TASK_TYPE, task.getId()),
                task.getCreatedAt(),
                task.getUpdatedAt(),
                null, task.getTmdbId() != null && task.getTmdbId() > 0
        );
        return listingCandidate(
                response,
                task.getMagnetHash(),
                task.getAttemptGroupId(),
                task.getRetryOfTaskType(),
                task.getRetryOfTaskId(),
                task.getTitle(),
                task.getOriginalTitle()
        );
    }

    private TaskCenterListingCandidate seriesItem(
            SeriesMagnetIngestTask task,
            Map<Long, User> creatorsById
    ) {
        OpenListIngestTaskCenterItemResponse response = new OpenListIngestTaskCenterItemResponse(
                SERIES_TASK_TYPE,
                task.getId(),
                seriesProductType(task.getTaskProductType()),
                task.getCreatedByUserId(),
                creatorUsername(creatorsById, task.getCreatedByUserId()),
                safe(seriesDisplayTitle(task)),
                task.getStatus(),
                task.getStage(),
                sourceType(task.getSourceType()),
                safe(task.getReleaseTitle()),
                progressSummary(task.getOrganizedCount(), task.getSkippedCount()),
                1,
                taskCenterDetailPath(SERIES_TASK_TYPE, task.getId()),
                task.getCreatedAt(),
                task.getUpdatedAt(),
                task.getSeasonNumber(), task.getTmdbId() != null && task.getTmdbId() > 0
        );
        return listingCandidate(
                response,
                task.getMagnetHash(),
                task.getAttemptGroupId(),
                task.getRetryOfTaskType(),
                task.getRetryOfTaskId(),
                task.getTitle(),
                task.getOriginalTitle(),
                task.getSeriesName()
        );
    }

    private TaskCenterListingCandidate animeItem(
            AnimeMagnetIngestTask task,
            Map<Long, User> creatorsById
    ) {
        OpenListIngestTaskCenterItemResponse response = new OpenListIngestTaskCenterItemResponse(
                ANIME_TASK_TYPE,
                task.getId(),
                ANIME_PRODUCT_TYPE,
                task.getCreatedByUserId(),
                creatorUsername(creatorsById, task.getCreatedByUserId()),
                safe(animeDisplayTitle(task)),
                task.getStatus(),
                task.getStage(),
                sourceType(task.getSourceType()),
                safe(task.getReleaseTitle()),
                progressSummary(task.getOrganizedCount(), task.getSkippedCount()),
                1,
                taskCenterDetailPath(ANIME_TASK_TYPE, task.getId()),
                task.getCreatedAt(),
                task.getUpdatedAt(),
                task.getSeasonNumber(), task.getTmdbId() != null && task.getTmdbId() > 0
        );
        return listingCandidate(
                response,
                task.getMagnetHash(),
                task.getAttemptGroupId(),
                task.getRetryOfTaskType(),
                task.getRetryOfTaskId(),
                task.getTitle(),
                task.getNameCn(),
                task.getName()
        );
    }

    private TaskCenterListingCandidate adultItem(
            AdultMagnetIngestTask task,
            Map<Long, User> creatorsById
    ) {
        OpenListIngestTaskCenterItemResponse response = new OpenListIngestTaskCenterItemResponse(
                ADULT_TASK_TYPE,
                task.getId(),
                ADULT_PRODUCT_TYPE,
                task.getCreatedByUserId(),
                creatorUsername(creatorsById, task.getCreatedByUserId()),
                safe(adultTitle(task)),
                task.getStatus(),
                task.getStage(),
                sourceType(task.getSourceType()),
                null,
                adultProgressSummary(task),
                1,
                taskCenterDetailPath(ADULT_TASK_TYPE, task.getId()),
                task.getCreatedAt(),
                task.getUpdatedAt(),
                null, false
        );
        return listingCandidate(
                response,
                null,
                task.getAttemptGroupId(),
                task.getRetryOfTaskType(),
                task.getRetryOfTaskId()
        );
    }

    private TaskAttemptSnapshot movieSnapshot(MovieMagnetIngestTask task) {
        return movieSnapshot(task, null);
    }

    private TaskAttemptSnapshot movieSnapshot(MovieMagnetIngestTask task, Map<Long, User> creatorsById) {
        return new TaskAttemptSnapshot(
                MOVIE_TASK_TYPE,
                task.getId(),
                effectiveAttemptGroupId(MOVIE_TASK_TYPE, task.getId(), task.getAttemptGroupId()),
                MOVIE_PRODUCT_TYPE,
                safe(movieDisplayTitle(task)),
                task.getStatus(),
                task.getStage(),
                sourceType(task.getSourceType()),
                task.getCreatedByUserId(),
                creatorsById == null
                        ? creatorUsername(task.getCreatedByUserId())
                        : creatorUsername(creatorsById, task.getCreatedByUserId()),
                normalizeTaskType(task.getRetryOfTaskType()),
                task.getRetryOfTaskId(),
                task.getCreatedAt(),
                task.getUpdatedAt()
        );
    }

    private TaskAttemptSnapshot seriesSnapshot(SeriesMagnetIngestTask task) {
        return seriesSnapshot(task, null);
    }

    private TaskAttemptSnapshot seriesSnapshot(SeriesMagnetIngestTask task, Map<Long, User> creatorsById) {
        return new TaskAttemptSnapshot(
                SERIES_TASK_TYPE,
                task.getId(),
                effectiveAttemptGroupId(SERIES_TASK_TYPE, task.getId(), task.getAttemptGroupId()),
                seriesProductType(task.getTaskProductType()),
                safe(seriesDisplayTitle(task)),
                task.getStatus(),
                task.getStage(),
                sourceType(task.getSourceType()),
                task.getCreatedByUserId(),
                creatorsById == null
                        ? creatorUsername(task.getCreatedByUserId())
                        : creatorUsername(creatorsById, task.getCreatedByUserId()),
                normalizeTaskType(task.getRetryOfTaskType()),
                task.getRetryOfTaskId(),
                task.getCreatedAt(),
                task.getUpdatedAt()
        );
    }

    private TaskAttemptSnapshot animeSnapshot(AnimeMagnetIngestTask task) {
        return animeSnapshot(task, null);
    }

    private TaskAttemptSnapshot animeSnapshot(AnimeMagnetIngestTask task, Map<Long, User> creatorsById) {
        return new TaskAttemptSnapshot(
                ANIME_TASK_TYPE,
                task.getId(),
                effectiveAttemptGroupId(ANIME_TASK_TYPE, task.getId(), task.getAttemptGroupId()),
                ANIME_PRODUCT_TYPE,
                safe(animeDisplayTitle(task)),
                task.getStatus(),
                task.getStage(),
                sourceType(task.getSourceType()),
                task.getCreatedByUserId(),
                creatorsById == null
                        ? creatorUsername(task.getCreatedByUserId())
                        : creatorUsername(creatorsById, task.getCreatedByUserId()),
                normalizeTaskType(task.getRetryOfTaskType()),
                task.getRetryOfTaskId(),
                task.getCreatedAt(),
                task.getUpdatedAt()
        );
    }

    private TaskAttemptSnapshot adultSnapshot(AdultMagnetIngestTask task) {
        return adultSnapshot(task, null);
    }

    private TaskAttemptSnapshot adultSnapshot(AdultMagnetIngestTask task, Map<Long, User> creatorsById) {
        return new TaskAttemptSnapshot(
                ADULT_TASK_TYPE,
                task.getId(),
                effectiveAttemptGroupId(ADULT_TASK_TYPE, task.getId(), task.getAttemptGroupId()),
                ADULT_PRODUCT_TYPE,
                safe(adultTitle(task)),
                task.getStatus(),
                task.getStage(),
                sourceType(task.getSourceType()),
                task.getCreatedByUserId(),
                creatorsById == null
                        ? creatorUsername(task.getCreatedByUserId())
                        : creatorUsername(creatorsById, task.getCreatedByUserId()),
                normalizeTaskType(task.getRetryOfTaskType()),
                task.getRetryOfTaskId(),
                task.getCreatedAt(),
                task.getUpdatedAt()
        );
    }

    private String effectiveAttemptGroupId(String taskType, String taskId, String attemptGroupId) {
        if (StringUtils.hasText(attemptGroupId)) {
            return attemptGroupId;
        }
        return "LEGACY:%s:%s".formatted(taskType, taskId);
    }

    private boolean canAccessAttempt(User user, TaskAttemptSnapshot snapshot) {
        if (ADULT_TASK_TYPE.equals(snapshot.taskType())) {
            return isAdmin(user);
        }
        return canAccessTask(user, snapshot.createdByUserId());
    }

    private String taskCenterDetailPath(String taskType, String taskId) {
        return "/tasks/%s/%s".formatted(taskType.toLowerCase(Locale.ROOT), taskId);
    }

    private TaskCenterListingCandidate listingCandidate(
            OpenListIngestTaskCenterItemResponse response,
            String magnetHash,
            String attemptGroupId,
            String retryOfTaskType,
            String retryOfTaskId,
            String... extraSearchValues
    ) {
        TaskAttemptKey taskKey = new TaskAttemptKey(response.taskType(), response.id());
        TaskAttemptKey retryOfKey = taskAttemptKey(retryOfTaskType, retryOfTaskId);
        return new TaskCenterListingCandidate(
                response,
                effectiveAttemptGroupId(response.taskType(), response.id(), attemptGroupId),
                searchValues(response, magnetHash, extraSearchValues),
                taskKey,
                retryOfKey,
                response.sourceType()
        );
    }

    private List<TaskCenterListingCandidate> groupPackages(List<TaskCenterListingCandidate> latest,
                                                           List<SeriesMagnetIngestTask> tasks) {
        var owners = new java.util.HashMap<String, SeriesMagnetIngestTask>();
        var byId = new java.util.HashMap<String, SeriesMagnetIngestTask>();
        for (var task : tasks) {
            byId.put(task.getId(), task);
            if (task.getCombinationId() != null) owners.put(task.getAttemptGroupId(), task);
        }
        if (owners.isEmpty()) return latest;
        var result = new ArrayList<TaskCenterListingCandidate>();
        var groups = new LinkedHashMap<String, List<TaskCenterListingCandidate>>();
        for (var candidate : latest) {
            var owner = owners.get(candidate.attemptGroupId());
            if (owner == null) result.add(candidate);
            else groups.computeIfAbsent(owner.getCombinationId(), key -> new ArrayList<>()).add(candidate);
        }
        for (var group : groups.entrySet()) {
            var parts = group.getValue();
            parts.sort(Comparator.comparing(TaskCenterListingCandidate::attemptGroupId));
            var packages = parts.stream().map(part -> {
                var item = part.response();
                var task = byId.get(item.id());
                return new OpenListIngestTaskCenterItemResponse.PackageProgress(item.id(), item.releaseTitle(),
                        owners.get(part.attemptGroupId()).getSelectedEpisodes(), item.display(),
                        task == null ? null : safe(task.getErrorMessage()), item.detailPath());
            }).toList();
            long done = packages.stream().filter(part -> "DONE".equals(part.display().state())).count();
            var priority = List.of("WAITING", "ERROR", "STOPPED", "RUNNING", "DONE");
            var active = parts.stream().map(TaskCenterListingCandidate::response)
                    .min(Comparator.comparingInt(item -> priority.indexOf(item.display().state()))).orElseThrow();
            var first = parts.get(0).response();
            var response = new OpenListIngestTaskCenterItemResponse(SERIES_TASK_TYPE, group.getKey(), first.productType(),
                    first.createdByUserId(), first.createdByUsername(), first.title(), active.status(), active.stage(),
                    first.sourceType(), "组合入库", "已完成 " + done + " / " + parts.size() + " 个资源包", 1,
                    active.detailPath(), first.createdAt(), parts.stream().map(part -> part.response().updatedAt())
                    .filter(java.util.Objects::nonNull).max(Comparator.naturalOrder()).orElse(first.createdAt()),
                    first.season(), first.hasArtwork(), packages);
            result.add(new TaskCenterListingCandidate(response, group.getKey(),
                    parts.stream().flatMap(part -> part.searchValues().stream()).toList(),
                    new TaskAttemptKey(SERIES_TASK_TYPE, group.getKey()), null, parts.stream()
                            .map(TaskCenterListingCandidate::originSourceType).distinct().collect(Collectors.joining(","))));
        }
        return result;
    }

    private List<TaskCenterListingCandidate> collapseAttemptChains(List<TaskCenterListingCandidate> candidates) {
        Map<String, List<TaskCenterListingCandidate>> candidatesByAttemptGroup = candidates.stream()
                .collect(Collectors.groupingBy(
                        TaskCenterListingCandidate::attemptGroupId,
                        LinkedHashMap::new,
                        Collectors.toList()
                ));

        return candidatesByAttemptGroup.values().stream()
                .map(this::latestAttemptCandidate)
                .toList();
    }

    private TaskCenterListingCandidate latestAttemptCandidate(List<TaskCenterListingCandidate> attempts) {
        TaskCenterListingCandidate latestAttempt = attempts.stream()
                .sorted(taskCenterOrdering())
                .findFirst()
                .orElseThrow();
        List<String> searchValues = attempts.stream()
                .flatMap(attempt -> attempt.searchValues().stream())
                .distinct()
                .toList();
        Map<TaskAttemptKey, TaskCenterListingCandidate> attemptsByKey = attempts.stream()
                .collect(Collectors.toMap(TaskCenterListingCandidate::taskKey, Function.identity()));
        return new TaskCenterListingCandidate(
                withAttemptCount(latestAttempt.response(), attempts.size()),
                latestAttempt.attemptGroupId(),
                searchValues,
                latestAttempt.taskKey(),
                latestAttempt.retryOfKey(),
                originSourceType(latestAttempt, attemptsByKey)
        );
    }

    private String originSourceType(
            TaskCenterListingCandidate latestAttempt,
            Map<TaskAttemptKey, TaskCenterListingCandidate> attemptsByKey
    ) {
        TaskCenterListingCandidate current = latestAttempt;
        Set<TaskAttemptKey> visited = new HashSet<>();
        while (current.retryOfKey() != null && visited.add(current.taskKey())) {
            TaskCenterListingCandidate parent = attemptsByKey.get(current.retryOfKey());
            if (parent == null) {
                break;
            }
            current = parent;
        }
        return current.response().sourceType();
    }

    private TaskAttemptKey taskAttemptKey(String taskType, String taskId) {
        if (!StringUtils.hasText(taskType) || !StringUtils.hasText(taskId)) {
            return null;
        }
        return new TaskAttemptKey(normalizeTaskType(taskType), taskId);
    }

    private OpenListIngestTaskCenterItemResponse withAttemptCount(
            OpenListIngestTaskCenterItemResponse response,
            int attemptCount
    ) {
        return new OpenListIngestTaskCenterItemResponse(
                response.taskType(),
                response.id(),
                response.productType(),
                response.createdByUserId(),
                response.createdByUsername(),
                response.title(),
                response.status(),
                response.stage(),
                response.sourceType(),
                response.releaseTitle(),
                response.progressSummary(),
                attemptCount,
                response.detailPath(),
                response.createdAt(),
                response.updatedAt(),
                response.season(), response.hasArtwork()
        );
    }

    private List<String> searchValues(
            OpenListIngestTaskCenterItemResponse response,
            String magnetHash,
            String... extraSearchValues
    ) {
        List<String> values = new ArrayList<>();
        addSearchValue(values, response.id());
        addSearchValue(values, response.title());
        addSearchValue(values, response.releaseTitle());
        addSearchValue(values, magnetHash);
        if (extraSearchValues != null) {
            Arrays.stream(extraSearchValues).forEach(value -> addSearchValue(values, value));
        }
        return List.copyOf(values);
    }

    private void addSearchValue(List<String> values, String value) {
        if (StringUtils.hasText(value)) {
            values.add(value);
        }
    }

    private Comparator<TaskCenterListingCandidate> taskCenterOrdering() {
        Comparator<TaskCenterListingCandidate> byUpdatedAt =
                Comparator.comparing(this::effectiveUpdatedAt);
        Comparator<TaskCenterListingCandidate> byCreatedAt =
                Comparator.comparing(this::effectiveCreatedAt);
        return byUpdatedAt.reversed()
                .thenComparing(byCreatedAt.reversed())
                .thenComparing(item -> item.response().taskType())
                .thenComparing(item -> item.response().id());
    }

    private LocalDateTime effectiveUpdatedAt(TaskCenterListingCandidate item) {
        LocalDateTime updatedAt = item.response().updatedAt() == null
                ? item.response().createdAt()
                : item.response().updatedAt();
        return updatedAt == null ? LocalDateTime.MIN : updatedAt;
    }

    private LocalDateTime effectiveCreatedAt(TaskCenterListingCandidate item) {
        LocalDateTime createdAt = item.response().createdAt();
        return createdAt == null ? LocalDateTime.MIN : createdAt;
    }

    private String sourceType(String sourceType) {
        return StringUtils.hasText(sourceType) ? sourceType : MANUAL_MAGNET_SOURCE;
    }

    private String seriesProductType(String taskProductType) {
        if (!StringUtils.hasText(taskProductType)) {
            return SERIES_PRODUCT_TYPE;
        }
        return ANIME_PRODUCT_TYPE.equals(taskProductType) ? ANIME_PRODUCT_TYPE : SERIES_PRODUCT_TYPE;
    }

    private String progressSummary(Integer organizedCount, Integer skippedCount) {
        int organized = organizedCount == null ? 0 : organizedCount;
        int skipped = skippedCount == null ? 0 : skippedCount;
        return "已整理 %d，跳过 %d".formatted(organized, skipped);
    }

    private String adultTitle(AdultMagnetIngestTask task) {
        if (ForumTaskLedger.SOURCE.equals(task.getSourceType())) {
            String target = task.getTargetPath();
            int slash = target == null ? -1 : target.lastIndexOf('/');
            String leaf = slash < 0 ? target : target.substring(slash + 1);
            if (leaf != null) leaf = leaf.replaceFirst("(?i)\\.(mp4|mkv|mov|avi|ts|m2ts|wmv|webm|flv|mpg|mpeg)$", "");
            return "色花堂 · " + (StringUtils.hasText(leaf) ? leaf : safe(task.getDateFolder()));
        }
        if ("LTX".equals(task.getSourceType())) {
            String target = task.getTargetPath();
            int slash = target == null ? -1 : target.lastIndexOf('/');
            String folder = slash <= 0 ? task.getDateFolder() : target.substring(0, slash);
            int parent = folder == null ? -1 : folder.lastIndexOf('/');
            return "LTX 原位替换 · " + (parent < 0 ? folder : folder.substring(parent + 1));
        }
        String category = StringUtils.hasText(task.getCategory()) ? task.getCategory() : ADULT_PRODUCT_TYPE;
        if (!StringUtils.hasText(task.getDateFolder())) {
            return "%s 批量任务".formatted(category);
        }
        return "%s 批量任务 %s".formatted(category, task.getDateFolder());
    }

    private String movieDisplayTitle(MovieMagnetIngestTask task) {
        String title = preferredChineseText(task.getTitle(), task.getOriginalTitle());
        String fallbackTitle = StringUtils.hasText(title) ? title : "电影任务";
        return task.getYear() == null ? fallbackTitle : "%s (%s)".formatted(fallbackTitle, task.getYear());
    }

    private String seriesDisplayTitle(SeriesMagnetIngestTask task) {
        String title = preferredChineseText(task.getTitle(), task.getSeriesName(), task.getOriginalTitle());
        String fallbackTitle = StringUtils.hasText(title) ? title : "剧集任务";
        String seasonFolder = trimToNull(task.getSeasonFolder());
        return seasonFolder == null ? fallbackTitle : "%s %s".formatted(fallbackTitle, seasonFolder);
    }

    private String animeDisplayTitle(AnimeMagnetIngestTask task) {
        String title = preferredChineseText(task.getNameCn(), task.getTitle(), task.getName());
        String fallbackTitle = StringUtils.hasText(title) ? title : "动漫任务";
        Integer seasonNumber = task.getSeasonNumber();
        return seasonNumber == null ? fallbackTitle : "%s S%02d".formatted(fallbackTitle, seasonNumber);
    }

    private String preferredChineseText(String... values) {
        String fallback = null;
        for (String value : values) {
            String candidate = trimToNull(value);
            if (!StringUtils.hasText(candidate)) {
                continue;
            }
            if (fallback == null) {
                fallback = candidate;
            }
            if (containsChinese(candidate)) {
                return candidate;
            }
        }
        return fallback;
    }

    private boolean containsChinese(String value) {
        return StringUtils.hasText(value) && value.codePoints().anyMatch(codePoint ->
                codePoint >= 0x4E00 && codePoint <= 0x9FFF
        );
    }

    private String adultProgressSummary(AdultMagnetIngestTask task) {
        return "已提交 %d，成功 %d，失败 %d，重复 %d，保留 %d，删除 %d".formatted(
                safeCount(task.getSubmittedCount()),
                safeCount(task.getSucceededCount()),
                safeCount(task.getFailedCount()),
                safeCount(task.getDuplicateCount()),
                safeCount(task.getKeptCount()),
                safeCount(task.getDeletedCount())
        );
    }

    private List<String> adultDownloadLinks(String downloadLinksJson) {
        if (!StringUtils.hasText(downloadLinksJson)) {
            return null;
        }
        try {
            return objectMapper.readValue(downloadLinksJson, new TypeReference<List<String>>() { });
        } catch (Exception exception) {
            return null;
        }
    }

    private List<AdultMagnetFailureResponse> failedAdultMagnets(String failedMagnetsJson) {
        if (!StringUtils.hasText(failedMagnetsJson)) {
            return List.of();
        }
        try {
            return objectMapper.readValue(
                    failedMagnetsJson,
                    new TypeReference<List<AdultMagnetFailureResponse>>() { }
            );
        } catch (Exception ignored) {
            return List.of();
        }
    }

    private int safeCount(Integer count) {
        return count == null ? 0 : count;
    }

    private boolean matchesProductType(TaskCenterListingCandidate item, String productType) {
        return ALL_FILTER.equals(productType) || productType.equals(item.response().productType());
    }

    private boolean matchesSourceType(TaskCenterListingCandidate item, String sourceType) {
        // Preserve historical manual Adult filtering while exposing explicit automation and LTX sources.
        if (ADULT_PRODUCT_TYPE.equals(item.response().productType())) {
            return ALL_FILTER.equals(sourceType)
                    || ((JAVDB_AUTOMATION_SOURCE.equals(sourceType) || "LTX".equals(sourceType)
                    || ForumTaskLedger.SOURCE.equals(sourceType))
                    && sourceType.equals(item.originSourceType()));
        }
        if (!item.response().packages().isEmpty())
            return ALL_FILTER.equals(sourceType) || java.util.Arrays.asList(item.originSourceType().split(",")).contains(sourceType);
        return ALL_FILTER.equals(sourceType) || sourceType.equals(item.originSourceType());
    }

    private boolean needsDecision(String stage) {
        return stage != null && ATTENTION_STAGES.contains(stage);
    }

    private boolean matchesView(TaskCenterListingCandidate item, String view) {
        String state = item.response().display().state();
        return switch (view) {
            case IN_PROGRESS_VIEW -> "RUNNING".equals(state);
            case NEEDS_ATTENTION_VIEW -> "WAITING".equals(state) || "ERROR".equals(state);
            case SUCCEEDED_VIEW -> "DONE".equals(state);
            default -> true;
        };
    }

    private boolean matchesKeyword(TaskCenterListingCandidate item, String keyword) {
        if (!StringUtils.hasText(keyword)) {
            return true;
        }
        return item.searchValues().stream()
                .anyMatch(value -> containsIgnoreCase(value, keyword));
    }

    private boolean containsIgnoreCase(String value, String keyword) {
        return StringUtils.hasText(value)
                && value.toLowerCase(Locale.ROOT).contains(keyword);
    }

    private int countByView(List<TaskCenterListingCandidate> items, String view) {
        return (int) items.stream()
                .filter(item -> matchesView(item, view))
                .count();
    }

    private String normalizeView(String view) {
        return normalizeToken(view);
    }

    private String normalizeProductType(String productType) {
        return normalizeToken(productType);
    }

    private String normalizeSourceType(String sourceType) {
        return normalizeToken(sourceType);
    }

    private String normalizeToken(String value) {
        return StringUtils.hasText(value) ? value.trim().toUpperCase(Locale.ROOT) : ALL_FILTER;
    }

    private String normalizeKeyword(String keyword) {
        return StringUtils.hasText(keyword) ? keyword.trim().toLowerCase(Locale.ROOT) : "";
    }

    private String trimToNull(String value) {
        return StringUtils.hasText(value) ? value.trim() : null;
    }

    private int normalizePage(Integer page, int total, int pageSize) {
        int requestedPage = page == null ? DEFAULT_PAGE : page;
        if (total <= 0) {
            return DEFAULT_PAGE;
        }
        int maxPage = (int) Math.ceil((double) total / pageSize);
        return Math.min(requestedPage, maxPage);
    }

    private int normalizePageSize(Integer pageSize) {
        return pageSize == null ? DEFAULT_PAGE_SIZE : pageSize;
    }

    private Map<Long, User> creatorsById(
            List<MovieMagnetIngestTask> movieTasks,
            List<SeriesMagnetIngestTask> seriesTasks,
            List<AnimeMagnetIngestTask> animeTasks,
            List<AdultMagnetIngestTask> adultTasks
    ) {
        Set<Long> creatorIds = new HashSet<>();
        movieTasks.stream()
                .map(MovieMagnetIngestTask::getCreatedByUserId)
                .filter(id -> id != null)
                .forEach(creatorIds::add);
        seriesTasks.stream()
                .map(SeriesMagnetIngestTask::getCreatedByUserId)
                .filter(id -> id != null)
                .forEach(creatorIds::add);
        animeTasks.stream()
                .map(AnimeMagnetIngestTask::getCreatedByUserId)
                .filter(id -> id != null)
                .forEach(creatorIds::add);
        adultTasks.stream()
                .map(AdultMagnetIngestTask::getCreatedByUserId)
                .filter(id -> id != null)
                .forEach(creatorIds::add);
        if (creatorIds.isEmpty()) {
            return Map.of();
        }
        return userMapper.selectBatchIds(creatorIds).stream()
                .collect(Collectors.toMap(User::getId, Function.identity()));
    }

    private String creatorUsername(Map<Long, User> creatorsById, Long creatorId) {
        User creator = creatorId == null ? null : creatorsById.get(creatorId);
        return creator == null ? null : creator.getUsername();
    }

    private boolean isAdmin(User user) {
        return user != null && ADMIN_ROLE.equalsIgnoreCase(user.getRole());
    }

    private record TaskCenterListingCandidate(
            OpenListIngestTaskCenterItemResponse response,
            String attemptGroupId,
            List<String> searchValues,
            TaskAttemptKey taskKey,
            TaskAttemptKey retryOfKey,
            String originSourceType
    ) {
    }

    private record TaskAttemptSnapshot(
            String taskType,
            String id,
            String attemptGroupId,
            String productType,
            String title,
            String status,
            String stage,
            String sourceType,
            Long createdByUserId,
            String createdByUsername,
            String retryOfTaskType,
            String retryOfTaskId,
            LocalDateTime createdAt,
            LocalDateTime updatedAt
    ) {
        TaskAttemptKey key() {
            return new TaskAttemptKey(taskType, id);
        }

        java.util.Optional<TaskAttemptKey> retryOfKey() {
            if (!StringUtils.hasText(retryOfTaskType) || !StringUtils.hasText(retryOfTaskId)) {
                return java.util.Optional.empty();
            }
            return java.util.Optional.of(new TaskAttemptKey(retryOfTaskType, retryOfTaskId));
        }
    }

    private record TaskAttemptKey(
            String taskType,
            String taskId
    ) {
        boolean matches(String otherTaskType, String otherTaskId) {
            return taskType.equals(otherTaskType) && taskId.equals(otherTaskId);
        }
    }

    private record TaskLogWindow(
            List<OpenListIngestTaskCenterLogResponse> logs,
            boolean hasOlder,
            boolean hasNewer
    ) {
    }

    private record ReleaseRetryTitles(
            String title,
            String originalTitle
    ) {
    }
}
