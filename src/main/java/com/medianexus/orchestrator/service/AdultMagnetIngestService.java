package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import com.medianexus.orchestrator.config.OpenListProperties;
import com.medianexus.orchestrator.dto.magnet.request.AdultMagnetIngestTaskCreateRequest;
import com.medianexus.orchestrator.dto.magnet.response.AdultMagnetIngestTaskListResponse;
import com.medianexus.orchestrator.dto.magnet.response.AdultMagnetIngestTaskLogListResponse;
import com.medianexus.orchestrator.dto.magnet.response.AdultMagnetIngestTaskLogResponse;
import com.medianexus.orchestrator.dto.magnet.response.AdultMagnetIngestTaskResponse;
import com.medianexus.orchestrator.dto.magnet.response.AdultMagnetFailureResponse;
import com.medianexus.orchestrator.integration.openlist.Ed2kFileLink;
import com.medianexus.orchestrator.integration.openlist.OpenListClient;
import com.medianexus.orchestrator.integration.openlist.OpenListClientException;
import com.medianexus.orchestrator.integration.openlist.OpenListDirectoryPrepareException;
import com.medianexus.orchestrator.integration.openlist.OpenListFileInfo;
import com.medianexus.orchestrator.integration.openlist.OpenListLibraryOrganizer;
import com.medianexus.orchestrator.integration.openlist.OpenListOfflineTaskInfo;
import com.medianexus.orchestrator.mapper.AdultMagnetIngestTaskLogMapper;
import com.medianexus.orchestrator.mapper.AdultMagnetIngestTaskMapper;
import com.medianexus.orchestrator.mapper.AdultPublicationMapper;
import com.medianexus.orchestrator.integration.pikpak.PikPakPatClient;
import com.medianexus.orchestrator.model.AdultMagnetIngestTask;
import com.medianexus.orchestrator.model.AdultMagnetIngestTaskLog;
import com.medianexus.orchestrator.model.User;
import com.medianexus.orchestrator.service.organization.LibraryOrganizer;
import com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan;
import com.medianexus.orchestrator.service.settings.targets.IngestTargetRegistry;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

@Service
public class AdultMagnetIngestService {

    private static final Logger log = LoggerFactory.getLogger(AdultMagnetIngestService.class);
    private static final Pattern MAGNET_HASH_PATTERN =
            Pattern.compile("xt=urn:btih:([a-zA-Z0-9]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern DUPLICATE_NAME_SUFFIX_PATTERN = Pattern.compile("\\(\\d+\\)$");
    private static final Pattern ADULT_NUMBER_PATTERN = Pattern.compile("(?i)([A-Z0-9]{2,12}-\\d{2,10}(?:-[A-Z0-9]+)?)");
    private static final DateTimeFormatter DATE_FOLDER_FORMATTER = DateTimeFormatter.ofPattern("M.d");
    private static final List<String> UNFINISHED_STATUSES = List.of("PENDING", "SUBMITTED", "DOWNLOADING", "ORGANIZING");
    private static final List<String> TERMINAL_STATUSES = List.of("SUCCEEDED", "PARTIAL_SUCCESS", "FAILED", "INTERRUPTED");
    private static final int MAX_MAGNETS_PER_BATCH = 50;
    private static final String MANUAL_MAGNET_SOURCE = "MANUAL_MAGNET";
    private static final String JAVDB_AUTOMATION_SOURCE = "JAVDB_AUTOMATION";

    private final IngestTargetRegistry targetRegistry;
    private final AdultMagnetIngestTaskMapper taskMapper;
    private final AdultMagnetIngestTaskLogMapper taskLogMapper;
    private final OpenListClient openListClient;
    private final OpenListProperties openListProperties;
    private final MovieSeriesFileRenameService renameService;
    private final LibraryOrganizer adultLibraryOrganizer;
    private final AuthService authService;
    private final AutoSymlinkRefreshService autoSymlinkRefreshService;
    private final ObjectMapper objectMapper;
    private final ExecutorService executorService;
    private final Object countLock = new Object();
    private final Map<String, Object> promotionLocks = new ConcurrentHashMap<>();
    private volatile boolean tablesReady;

    @Autowired
    private OfflineIngestScheduler offlineScheduler;

    @Autowired
    private JavMetadataCompletion javMetadataCompletion;

    @Autowired
    private com.medianexus.orchestrator.config.JavMetadataProperties javMetadataProperties;

    @Autowired
    private StrmDeliveryService strmDeliveryService;

    @Autowired
    private AdultRclonePilot rclonePilot;

    @Autowired
    private AdultPublication publication;

    private final java.util.concurrent.ScheduledExecutorService publicationTimer =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                var thread = new Thread(r, "adult-publication-timer");
                thread.setDaemon(true);
                return thread;
            });

    @jakarta.annotation.PreDestroy
    void stopPublicationTimer() { publicationTimer.shutdownNow(); }

    private final Set<String> activePublications = ConcurrentHashMap.newKeySet();

    @Autowired
    private org.springframework.transaction.support.TransactionTemplate transactions;

    @Autowired
    public AdultMagnetIngestService(
            AdultMagnetIngestTaskMapper taskMapper,
            AdultMagnetIngestTaskLogMapper taskLogMapper,
            OpenListClient openListClient,
            OpenListProperties openListProperties,
            MovieSeriesFileRenameService renameService,
            @Qualifier("adultLibraryOrganizer") LibraryOrganizer adultLibraryOrganizer,
            AuthService authService,
            AutoSymlinkRefreshService autoSymlinkRefreshService,
            ObjectMapper objectMapper,
            IngestTargetRegistry targetRegistry
    ) {
        this.targetRegistry = targetRegistry;
        this.taskMapper = taskMapper;
        this.taskLogMapper = taskLogMapper;
        this.openListClient = openListClient;
        this.openListProperties = openListProperties;
        this.renameService = renameService;
        this.adultLibraryOrganizer = adultLibraryOrganizer;
        this.authService = authService;
        this.autoSymlinkRefreshService = autoSymlinkRefreshService;
        this.objectMapper = objectMapper;
        this.executorService = new java.util.concurrent.ThreadPoolExecutor(1, 1, 0L, java.util.concurrent.TimeUnit.MILLISECONDS,
                new java.util.concurrent.ArrayBlockingQueue<>(128), new AdultWorkerThreadFactory());
    }

    AdultMagnetIngestService(
            AdultMagnetIngestTaskMapper taskMapper,
            AdultMagnetIngestTaskLogMapper taskLogMapper,
            OpenListClient openListClient,
            OpenListProperties openListProperties,
            MovieSeriesFileRenameService renameService,
            LibraryOrganizer adultLibraryOrganizer,
            AuthService authService,
            AutoSymlinkRefreshService autoSymlinkRefreshService,
            ObjectMapper objectMapper,
            ExecutorService executorService,
            ExecutorService organizeExecutorService,
            IngestTargetRegistry targetRegistry
    ) {
        this.targetRegistry = targetRegistry;
        this.taskMapper = taskMapper;
        this.taskLogMapper = taskLogMapper;
        this.openListClient = openListClient;
        this.openListProperties = openListProperties;
        this.renameService = renameService;
        this.adultLibraryOrganizer = adultLibraryOrganizer;
        this.authService = authService;
        this.autoSymlinkRefreshService = autoSymlinkRefreshService;
        this.objectMapper = objectMapper;
        this.executorService = executorService;
    }

    AdultMagnetIngestService(
            AdultMagnetIngestTaskMapper taskMapper,
            AdultMagnetIngestTaskLogMapper taskLogMapper,
            OpenListClient openListClient,
            OpenListProperties openListProperties,
            MovieSeriesFileRenameService renameService,
            AuthService authService,
            AutoSymlinkRefreshService autoSymlinkRefreshService,
            ObjectMapper objectMapper,
            IngestTargetRegistry targetRegistry
    ) {
        this(
                taskMapper,
                taskLogMapper,
                openListClient,
                openListProperties,
                renameService,
                new OpenListLibraryOrganizer(openListClient),
                authService,
                autoSymlinkRefreshService,
                objectMapper,
                targetRegistry
        );
    }

    AdultMagnetIngestService(
            AdultMagnetIngestTaskMapper taskMapper,
            AdultMagnetIngestTaskLogMapper taskLogMapper,
            OpenListClient openListClient,
            OpenListProperties openListProperties,
            MovieSeriesFileRenameService renameService,
            AuthService authService,
            AutoSymlinkRefreshService autoSymlinkRefreshService,
            ObjectMapper objectMapper,
            ExecutorService executorService,
            ExecutorService organizeExecutorService,
            IngestTargetRegistry targetRegistry
    ) {
        this(
                taskMapper,
                taskLogMapper,
                openListClient,
                openListProperties,
                renameService,
                new OpenListLibraryOrganizer(openListClient),
                authService,
                autoSymlinkRefreshService,
                objectMapper,
                executorService,
                organizeExecutorService,
                targetRegistry
        );
    }

    @org.springframework.core.annotation.Order(100)
    @EventListener(ApplicationReadyEvent.class)
    public void markUnfinishedTasksInterrupted() {
        ensureTablesReady();
        for (var task : taskMapper.selectList(new LambdaQueryWrapper<AdultMagnetIngestTask>()
                .notInSql(AdultMagnetIngestTask::getId, AdultPublicationMapper.TASK_IDS)
                .notIn(AdultMagnetIngestTask::getSourceType, "LTX", AdultRclonePilot.SOURCE, ForumTaskLedger.SOURCE)
                .ne(AdultMagnetIngestTask::getStage, "strm_delivery")
                .and(query -> query.in(AdultMagnetIngestTask::getStatus, List.of("SUBMITTED", "DOWNLOADING", "ORGANIZING"))
                        .or().like(AdultMagnetIngestTask::getErrorMessage, "OFFLINE_UNRESOLVED")))) {
            if ("LTX".equals(task.getSourceType()) || AdultRclonePilot.SOURCE.equals(task.getSourceType())
                    || ForumTaskLedger.SOURCE.equals(task.getSourceType())
                    || "strm_delivery".equals(task.getStage())) continue;
            if (!OfflineIngestScheduler.uncertainRestartWrite(task.getStatus(), task.getErrorMessage())) continue;
            String hashes = task.getMagnetHashes();
            for (String hash : hashes == null || hashes.isBlank() ? List.of("") : hashes.lines().toList()) {
                offlineScheduler.retainRestartClaim("adult:" + task.getId(), task.getTargetPath(), hash);
            }
        }
        int interruptedCount = taskMapper.update(new LambdaUpdateWrapper<AdultMagnetIngestTask>()
                .notInSql(AdultMagnetIngestTask::getId, AdultPublicationMapper.TASK_IDS)
                .notIn(AdultMagnetIngestTask::getSourceType, "LTX", AdultRclonePilot.SOURCE, ForumTaskLedger.SOURCE)
                .in(AdultMagnetIngestTask::getStatus, UNFINISHED_STATUSES)
                .ne(AdultMagnetIngestTask::getStage, "strm_delivery")
                .setSql(OfflineIngestScheduler.RESTART_INTERRUPTION_ERROR)
                .set(AdultMagnetIngestTask::getStatus, "INTERRUPTED")
                .set(AdultMagnetIngestTask::getStage, "interrupted")
                .set(AdultMagnetIngestTask::getFinishedAt, LocalDateTime.now()));
        if (interruptedCount > 0) {
            log.info("Marked unfinished adult magnet ingest tasks interrupted count={}", interruptedCount);
        }
    }


    public synchronized AdultMagnetIngestTaskResponse createTask(AdultMagnetIngestTaskCreateRequest request) {
        ensureTablesReady();
        User admin = authService.requireAdminUser();
        return createTaskRecord(request, null, admin.getId(), MANUAL_MAGNET_SOURCE, null);
    }

    public synchronized AdultMagnetIngestTaskResponse createRclonePilotTask(AdultMagnetIngestTaskCreateRequest request) {
        User admin = authService.requireAdminUser();
        if (!rclonePilot.enabled()) throw serviceUnavailable("Adult/JAV rclone 试点尚未启用");
        ensureTablesReady();
        String id = UUID.randomUUID().toString();
        AdultTaskPlan plan = buildTaskPlan(request, id);
        if (!"JAV".equals(plan.category()) || plan.duplicateCount() != 0 || request.magnets().size() != 5
                || plan.items().stream().anyMatch(item -> !isEd2kDownloadLink(item.magnet()) && !singleBtih(item.magnet(), item.magnetHash()))
                || !rclonePilot.allows(plan.items().stream().map(AdultMagnetItem::magnetHash).toList()))
            throw badRequest("rclone 试点仅允许登记的五条 JAV 下载链接，每条恰好一次");
        Set<String> keys = plan.items().stream().map(AdultMagnetItem::magnetHash)
                .map(com.medianexus.orchestrator.integration.pikpak.PikPakPatClient::canonicalBtih)
                .collect(java.util.stream.Collectors.toSet());
        for (var prior : taskMapper.selectList(new LambdaQueryWrapper<AdultMagnetIngestTask>()
                .eq(AdultMagnetIngestTask::getCategory, "JAV")
                .and(q -> q.in(AdultMagnetIngestTask::getStatus, UNFINISHED_STATUSES)
                        .or().eq(AdultMagnetIngestTask::getSourceType, AdultRclonePilot.SOURCE)))) {
            if (prior.getMagnetHashes() != null && prior.getMagnetHashes().lines()
                    .map(com.medianexus.orchestrator.integration.pikpak.PikPakPatClient::canonicalBtih).anyMatch(keys::contains))
                throw badRequest("登记资源已有活动或试点任务，请核实原任务，不要重复提交");
        }
        AdultRclonePilot.Route route;
        try {
            route = rclonePilot.prepare(plan.targetPath());
        } catch (RuntimeException unavailable) {
            throw serviceUnavailable("Adult/JAV rclone 挂载或 SmartSTRM 试点配置未通过核验");
        }
        var created = transactions.execute(status -> insertTask(plan, id, null, admin.getId(), AdultRclonePilot.SOURCE, null, task -> {
            rclonePilot.persistRoute(id, route);
            for (var item : plan.items()) rclonePilot.newDownload(id, item.index(), item.magnetHash(), item.tempPath());
        }));
        try {
            executorService.submit(() -> runRclonePilot(getExistingTask(id), plan));
        } catch (java.util.concurrent.RejectedExecutionException stopped) {
            recordPilotWaiting(id, new IllegalStateException("ADULT_PILOT_LOCAL_QUEUE_UNAVAILABLE"));
        }
        return created;
    }

    /**
     * Internal system entry point used by JAVDB automation. It deliberately
     * does not read the current HTTP principal and leaves the creator empty so
     * the task center can identify it as a system generated task.
     */
    public synchronized AdultMagnetIngestTaskResponse createAutomationTask(
            List<String> downloadLinks,
            String automationRunId
    ) {
        ensureTablesReady();
        return createTaskRecord(
                new AdultMagnetIngestTaskCreateRequest("JAV", downloadLinks),
                null,
                null,
                JAVDB_AUTOMATION_SOURCE,
                automationRunId
        );
    }

    /** Exact-original recovery for the historical scheduler refusal before any upstream submit.
     * The monitor covers the persisted child lookup and insert on this single backend process.
     */
    public synchronized AdultMagnetIngestTaskResponse retryPreSubmitRefusedTask(String taskId, List<String> magnetHashes) {
        authService.requireAdminUser();
        ensureTablesReady();
        AdultMagnetIngestTask original = getExistingTask(taskId);
        if (!JAVDB_AUTOMATION_SOURCE.equals(original.getSourceType()) || !"JAV".equals(original.getCategory())
                || !"FAILED".equals(original.getStatus()) || !"failed".equals(original.getStage())
                || original.getFinishedAt() == null
                || !Integer.valueOf(0).equals(original.getSubmittedCount())
                || !Integer.valueOf(0).equals(original.getSucceededCount())
                || !StringUtils.hasText(original.getAutomationRunId())
                || !Integer.valueOf(0).equals(original.getKeptCount())
                || StringUtils.hasText(original.getOpenlistTaskIds())
                || !StringUtils.hasText(original.getDateFolder()) || !StringUtils.hasText(original.getTargetPath())
                || original.getMagnetCount() == null || original.getMagnetCount() < 1
                || original.getMagnetCount() > MAX_MAGNETS_PER_BATCH
                || !original.getMagnetCount().equals(original.getFailedCount())
                || !confirmedPreSubmitRefusal(original)) {
            throw badRequest("仅支持证据完整的 JAVDB 提交前拒绝任务");
        }
        LinkedHashMap<String, String> links = exactPersistedMagnets(original);
        validateFullRefusalCoverage(original, links);
        if (magnetHashes == null || magnetHashes.isEmpty() || magnetHashes.size() > MAX_MAGNETS_PER_BATCH) {
            throw badRequest("magnet_hashes 不能为空且最多 50 条");
        }
        Set<String> selected = new HashSet<>();
        for (String hash : magnetHashes) {
            if (hash == null || !links.containsKey(hash) || !selected.add(hash)) {
                throw badRequest("仅可选择不重复的原任务 magnet hash");
            }
        }
        String group = StringUtils.hasText(original.getAttemptGroupId()) ? original.getAttemptGroupId() : original.getId();
        List<AdultMagnetIngestTask> children = taskMapper.selectList(new LambdaQueryWrapper<AdultMagnetIngestTask>()
                .eq(AdultMagnetIngestTask::getRetryOfTaskType, "ADULT")
                .eq(AdultMagnetIngestTask::getRetryOfTaskId, original.getId()));
        AdultMagnetIngestTask identical = null;
        for (AdultMagnetIngestTask child : children) {
            LinkedHashMap<String, String> childLinks = exactPersistedMagnets(child);
            if (!links.entrySet().containsAll(childLinks.entrySet())
                    || !JAVDB_AUTOMATION_SOURCE.equals(child.getSourceType())
                    || !java.util.Objects.equals(original.getAutomationRunId(), child.getAutomationRunId())
                    || !java.util.Objects.equals(original.getCategory(), child.getCategory())
                    || !java.util.Objects.equals(original.getTargetPath(), child.getTargetPath())
                    || !java.util.Objects.equals(original.getDateFolder(), child.getDateFolder())
                    || !java.util.Objects.equals(original.getCreatedByUserId(), child.getCreatedByUserId())
                    || !java.util.Objects.equals(group, child.getAttemptGroupId())) {
                throw badRequest("已有重试尝试证据不匹配，需人工核实");
            }
            if (!java.util.Collections.disjoint(selected, childLinks.keySet())) {
                if (!selected.equals(childLinks.keySet()) || identical != null) {
                    throw badRequest("所选 hash 与已有重试部分重叠，请勿重复提交");
                }
                identical = child;
            }
        }
        if (identical != null) return toResponse(identical);
        List<String> exactLinks = links.entrySet().stream().filter(e -> selected.contains(e.getKey()))
                .map(Map.Entry::getValue).toList();
        return createTaskRecord(new AdultMagnetIngestTaskCreateRequest(original.getCategory(), exactLinks),
                new TaskRetryReference(group, "ADULT", original.getId()), original.getCreatedByUserId(),
                original.getSourceType(), original.getAutomationRunId());
    }

    private boolean confirmedPreSubmitRefusal(AdultMagnetIngestTask task) {
        if ("OpenList 存在未接管离线/传输任务，需人工核实后重启调度".equals(task.getErrorMessage())) return true;
        // 批次错误只保留最后一次异常，不能单凭它判断整批可安全重试。
        if (!"PAT 请求失败: HTTP 401".equals(task.getErrorMessage())) return false;
        var failures = taskLogMapper.selectList(new LambdaQueryWrapper<AdultMagnetIngestTaskLog>()
                .eq(AdultMagnetIngestTaskLog::getTaskId, task.getId())
                .eq(AdultMagnetIngestTaskLog::getStage, "failed")
                .eq(AdultMagnetIngestTaskLog::getMessage, "Adult 下载链接未完成"));
        return failures.size() == task.getMagnetCount()
                && failures.stream().allMatch(log -> task.getErrorMessage().equals(log.getDetail()));
    }

    private LinkedHashMap<String, String> exactPersistedMagnets(AdultMagnetIngestTask task) {
        LinkedHashMap<String, String> links = new LinkedHashMap<>();
        try {
            var json = objectMapper.readTree(task.getDownloadLinksJson() == null ? "" : task.getDownloadLinksJson());
            if (json == null || !json.isArray() || json.isEmpty() || json.size() > MAX_MAGNETS_PER_BATCH) {
                throw badRequest("原下载链接证据无效");
            }
            for (var node : json) {
                if (!node.isTextual()) throw badRequest("原下载链接证据无效");
                String link = node.textValue();
                // Keep exact persisted links, never a caller-supplied replacement or a trimmed variant.
                if (!link.equals(normalizeAdultDownloadLink(link))) throw badRequest("原下载链接证据无效");
                String hash = extractAdultDownloadKey(link);
                if (!isEd2kDownloadLink(link)) {
                    if (!singleBtih(link, hash)) throw badRequest("原 magnet hash 证据不唯一");
                }
                if (links.putIfAbsent(hash, link) != null) {
                    throw badRequest("原下载链接 hash 证据不唯一");
                }
            }
            if (!Integer.valueOf(links.size()).equals(task.getMagnetCount())
                    || !String.join("\n", links.keySet()).equals(task.getMagnetHashes())) {
                throw badRequest("原 magnet hash 与下载链接不匹配");
            }
        } catch (JsonProcessingException exception) {
            throw badRequest("原下载链接证据无法解析");
        }
        return links;
    }

    private boolean singleBtih(String link, String hash) {
        var matches = Pattern.compile("(?i)(?:[?&])xt=urn:btih:([0-9a-f]{40}|[a-z2-7]{32})(?=&|$)").matcher(link);
        return matches.find() && hash.equalsIgnoreCase(matches.group(1)) && !matches.find();
    }

    private void validateFullRefusalCoverage(AdultMagnetIngestTask task, Map<String, String> links) {
        try {
            var failures = objectMapper.readTree(task.getFailedMagnetsJson() == null ? "" : task.getFailedMagnetsJson());
            if (failures == null || !failures.isArray() || failures.size() != links.size()) {
                throw badRequest("失败磁力证据必须完整覆盖原任务");
            }
            Set<String> remaining = new HashSet<>(links.values());
            for (var failure : failures) {
                if (!failure.isObject() || !failure.path("magnet").isTextual()
                        || !failure.path("number").isTextual() || !StringUtils.hasText(failure.path("number").textValue())
                        || !remaining.remove(failure.path("magnet").textValue())) {
                    throw badRequest("失败磁力证据与原任务不匹配");
                }
            }
            if (!remaining.isEmpty()) throw badRequest("失败磁力证据未完整覆盖原任务");
        } catch (JsonProcessingException exception) {
            throw badRequest("失败磁力证据无法解析");
        }
    }

    public AdultMagnetIngestTaskResponse createRetryTask(
            String category,
            List<String> downloadLinks,
            TaskRetryReference retryReference
    ) {
        if (retryReference == null) {
            throw badRequest("重试来源不能为空");
        }
        AdultMagnetIngestTask original = taskMapper.selectById(retryReference.taskId());
        if (original != null && AdultRclonePilot.SOURCE.equals(original.getSourceType()))
            throw badRequest("试点任务必须沿原路线核实或恢复，不允许发起新的下载");
        if (original != null && MANUAL_MAGNET_SOURCE.equals(original.getSourceType()) && "review".equals(original.getStage()))
            throw badRequest("请在原任务核查下载或整理结果，不允许重新下载");
        if (original != null && ("strm_delivery".equals(original.getStage()) || "delivery_failed".equals(original.getStage())))
            throw badRequest("视频已发布，请恢复交付验收，无需重新下载");
        return createTask(new AdultMagnetIngestTaskCreateRequest(category, downloadLinks), retryReference);
    }

    private synchronized AdultMagnetIngestTaskResponse createTask(
            AdultMagnetIngestTaskCreateRequest request,
            TaskRetryReference retryReference
    ) {
        ensureTablesReady();
        User admin = authService.requireAdminUser();
        return createTaskRecord(request, retryReference, admin.getId(), MANUAL_MAGNET_SOURCE, null);
    }

    private AdultMagnetIngestTaskResponse createTaskRecord(
            AdultMagnetIngestTaskCreateRequest request,
            TaskRetryReference retryReference,
            Long createdByUserId,
            String sourceType,
            String automationRunId
    ) {
        String taskId = UUID.randomUUID().toString();
        AdultTaskPlan plan = retryReference == null
                ? buildTaskPlan(request, taskId)
                : buildRetryPlan(request, taskId, retryReference);
        if (rclonePilot != null) rejectPilotReplay(plan);
        if (retryReference != null && publication != null && MANUAL_MAGNET_SOURCE.equals(sourceType)) {
            var claimed = publication.claimedKeys(retryReference.taskId()).stream()
                    .map(PikPakPatClient::canonicalBtih).collect(java.util.stream.Collectors.toSet());
            if (plan.items().stream().map(AdultMagnetItem::magnetHash).map(PikPakPatClient::canonicalBtih)
                    .anyMatch(claimed::contains))
                throw badRequest("原批次已受理或发布的资源不能重复下载，请仅重试失败项");
        }
        if (MANUAL_MAGNET_SOURCE.equals(sourceType) && publication != null && publication.enabled()) {
            Set<String> keys = new HashSet<>();
            for (var item : plan.items()) {
                if (!isEd2kDownloadLink(item.magnet()) && !singleBtih(item.magnet(), item.magnetHash())
                        || !keys.add(PikPakPatClient.canonicalBtih(item.magnetHash())))
                    throw badRequest("Adult 下载资源标识无效或重复");
            }
            var created = transactions.execute(status -> insertTask(plan, taskId, retryReference, createdByUserId,
                    sourceType, automationRunId, task -> {
                        for (var item : plan.items()) publication.create(task, item.index(), item.magnetHash());
                    }));
            schedulePublication(getExistingTask(taskId));
            return created;
        }
        return insertTask(plan, taskId, retryReference, createdByUserId, sourceType, automationRunId,
                task -> executorService.submit(() -> runTask(taskId, plan.items(), plan.rootPath())));
    }

    private void rejectPilotReplay(AdultTaskPlan plan) {
        Set<String> keys = plan.items().stream().map(AdultMagnetItem::magnetHash)
                .map(com.medianexus.orchestrator.integration.pikpak.PikPakPatClient::canonicalBtih)
                .collect(java.util.stream.Collectors.toSet());
        for (var prior : taskMapper.selectList(new LambdaQueryWrapper<AdultMagnetIngestTask>()
                .eq(AdultMagnetIngestTask::getSourceType, AdultRclonePilot.SOURCE))) {
            if (prior.getMagnetHashes() != null && prior.getMagnetHashes().lines()
                    .map(com.medianexus.orchestrator.integration.pikpak.PikPakPatClient::canonicalBtih).anyMatch(keys::contains))
                throw badRequest("链接已属于原 rclone 试点任务，不允许通过旧入口重复下载");
        }
    }

    private AdultMagnetIngestTaskResponse insertTask(AdultTaskPlan plan, String taskId, TaskRetryReference retryReference,
            Long createdByUserId, String sourceType, String automationRunId,
            java.util.function.Consumer<AdultMagnetIngestTask> schedule) {
        if (plan.items().isEmpty()) throw badRequest("没有可提交的 Adult 下载链接");
        LocalDateTime now = LocalDateTime.now();
        AdultMagnetIngestTask task = new AdultMagnetIngestTask();
        task.setId(taskId);
        task.setCreatedByUserId(createdByUserId);
        task.setCategory(plan.category());
        task.setSourceType(sourceType);
        task.setAutomationRunId(automationRunId);
        task.setStatus("PENDING");
        task.setStage("created");
        task.setDateFolder(plan.dateFolder());
        task.setTargetPath(plan.targetPath());
        task.setMagnetHashes(String.join("\n", plan.items().stream().map(AdultMagnetItem::magnetHash).toList()));
        task.setDownloadLinksJson(serializeDownloadLinks(plan.items().stream().map(AdultMagnetItem::magnet).toList()));
        task.setOpenlistTaskIds("");
        task.setAttemptGroupId(retryReference == null ? taskId : retryReference.attemptGroupId());
        task.setRetryOfTaskType(retryReference == null ? null : retryReference.taskType());
        task.setRetryOfTaskId(retryReference == null ? null : retryReference.taskId());
        task.setMagnetCount(plan.items().size());
        task.setSubmittedCount(0);
        task.setSucceededCount(0);
        task.setFailedCount(0);
        task.setDuplicateCount(plan.duplicateCount());
        task.setKeptCount(0);
        task.setDeletedCount(0);
        task.setCreatedAt(now);
        task.setUpdatedAt(now);
        taskMapper.insert(task);

        try {
            writeLog(taskId, "INFO", "created", "已创建 Adult 批量磁力任务", "targetPath=" + plan.targetPath());
            if (plan.duplicateCount() > 0) {
                writeLog(taskId, "WARN", "created", "已忽略本批次内重复的 Adult 下载链接", "count=" + plan.duplicateCount());
            }
            schedule.accept(task);
        } catch (RuntimeException exception) {
            if (AdultRclonePilot.SOURCE.equals(sourceType)) rclonePilot.deleteUnscheduled(taskId);
            removeUnscheduledTask(taskId);
            throw serviceUnavailable("Adult 批量任务调度失败，请稍后重试");
        }
        return toResponse(getExistingTask(taskId));
    }

    private String serializeDownloadLinks(List<String> downloadLinks) {
        try {
            return objectMapper.writeValueAsString(downloadLinks);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Adult download links could not be serialized", exception);
        }
    }

    private void persistFailedMagnets(String taskId, List<AdultMagnetItem> items) {
        List<AdultMagnetFailureResponse> failedMagnets = items.stream()
                .filter(AdultMagnetItem::failed)
                .map(item -> new AdultMagnetFailureResponse(adultNumber(item.magnet(), item.index()), item.magnet()))
                .toList();
        try {
            taskMapper.update(new LambdaUpdateWrapper<AdultMagnetIngestTask>()
                    .eq(AdultMagnetIngestTask::getId, taskId)
                    .set(AdultMagnetIngestTask::getFailedMagnetsJson, objectMapper.writeValueAsString(failedMagnets)));
        } catch (JsonProcessingException exception) {
            log.warn("Failed to persist Adult failed magnets taskId={}", taskId, exception);
        }
    }

    private String adultNumber(String magnet, int index) {
        Matcher matcher = ADULT_NUMBER_PATTERN.matcher(magnet == null ? "" : magnet);
        return matcher.find() ? matcher.group(1).toUpperCase(Locale.ROOT) : "磁力 " + index;
    }

    private void removeUnscheduledTask(String taskId) {
        try {
            taskLogMapper.delete(new LambdaQueryWrapper<AdultMagnetIngestTaskLog>()
                    .eq(AdultMagnetIngestTaskLog::getTaskId, taskId));
        } finally {
            taskMapper.deleteById(taskId);
        }
    }

    public AdultMagnetIngestTaskListResponse listTasks() {
        ensureTablesReady();
        authService.requireAdminUser();
        List<AdultMagnetIngestTaskResponse> items = taskMapper.selectList(new LambdaQueryWrapper<AdultMagnetIngestTask>()
                        .eq(AdultMagnetIngestTask::getSourceType, MANUAL_MAGNET_SOURCE)
                        .orderByDesc(AdultMagnetIngestTask::getCreatedAt)
                        .last("LIMIT 20"))
                .stream()
                .map(this::toResponse)
                .toList();
        return new AdultMagnetIngestTaskListResponse(items, items.size());
    }

    public AdultMagnetIngestTaskResponse getTask(String taskId) {
        ensureTablesReady();
        authService.requireAdminUser();
        return toResponse(getExistingTask(taskId));
    }

    public AdultMagnetIngestTaskLogListResponse getTaskLogs(String taskId) {
        ensureTablesReady();
        authService.requireAdminUser();
        getExistingTask(taskId);
        List<AdultMagnetIngestTaskLogResponse> items = taskLogMapper.selectList(new LambdaQueryWrapper<AdultMagnetIngestTaskLog>()
                        .eq(AdultMagnetIngestTaskLog::getTaskId, taskId)
                        .orderByAsc(AdultMagnetIngestTaskLog::getId))
                .stream()
                .map(this::toLogResponse)
                .toList();
        return new AdultMagnetIngestTaskLogListResponse(items, items.size());
    }

    private void ensureTablesReady() {
        if (tablesReady) {
            return;
        }
        synchronized (this) {
            if (tablesReady) {
                return;
            }
            taskMapper.createTableIfNotExists();
            Integer sourceTypeColumnCount = taskMapper.countSourceTypeColumn();
            if (sourceTypeColumnCount == null || sourceTypeColumnCount == 0) {
                taskMapper.addSourceTypeColumns();
            }
            Integer failedMagnetsColumnCount = taskMapper.countFailedMagnetsJsonColumn();
            if (failedMagnetsColumnCount == null || failedMagnetsColumnCount == 0) {
                taskMapper.addFailedMagnetsJsonColumn();
            }
            taskLogMapper.createTableIfNotExists();
            if (rclonePilot != null) rclonePilot.initialize();
            tablesReady = true;
        }
    }

    @org.springframework.core.annotation.Order(101)
    @EventListener(ApplicationReadyEvent.class)
    public void resumePublications() {
        var tasks = taskMapper.selectList(new LambdaQueryWrapper<AdultMagnetIngestTask>()
                .eq(AdultMagnetIngestTask::getSourceType, MANUAL_MAGNET_SOURCE)
                .inSql(AdultMagnetIngestTask::getId, AdultPublicationMapper.TASK_IDS)
                .in(AdultMagnetIngestTask::getStatus, UNFINISHED_STATUSES)
                .ne(AdultMagnetIngestTask::getStage, "strm_delivery")
                .orderByAsc(AdultMagnetIngestTask::getCreatedAt));
        // 先恢复已有远端写入的认领，纯排队批次由调度器依序取得目录，避免同日互锁。
        for (var task : tasks) {
            // 离线下载只占专属暂存目录。正式目录仍在调度器的串行整理阶段逐项核验。
            String owner = "adult:" + task.getId();
            try {
                publication.restartClaims(task).forEach((key, staging) -> offlineScheduler.retainRestartClaim(owner, staging, key));
            } catch (RuntimeException unavailable) {
                task.getMagnetHashes().lines().forEach(key -> offlineScheduler.retainRestartClaim(owner, task.getTargetPath(), key));
            }
        }
        tasks.forEach(this::schedulePublication);
    }

    public void recheckPublication(String taskId) {
        authService.requireAdminUser();
        var task = getExistingTask(taskId);
        if (!MANUAL_MAGNET_SOURCE.equals(task.getSourceType()) || !"ORGANIZING".equals(task.getStatus())
                || !"review".equals(task.getStage())) throw badRequest("当前 Adult 任务无需核查");
        schedulePublication(task);
    }

    private void schedulePublication(AdultMagnetIngestTask task) {
        String id = task.getId();
        if (!activePublications.add(id)) return;
        try {
            executorService.submit(() -> runPublication(task));
        } catch (java.util.concurrent.RejectedExecutionException unavailable) {
            activePublications.remove(id);
            reviewPublication(id, "离线调度队列不可用，请核查原任务");
        }
    }

    private void runPublication(AdultMagnetIngestTask task) {
        String id = task.getId();
        try (var timing = IngestStageTiming.task("adult", id)) {
            var links = exactPersistedMagnets(task);
            var items = publication.items(task, List.copyOf(links.keySet()));
            var previouslyPublished = items.stream().filter(AdultPublication.Item::published).toList();
            var requests = new ArrayList<OfflineIngestScheduler.DownloadRequest>();
            for (var item : items) {
                String link = links.get(item.key);
                if ("CANCEL_SENT".equals(item.phase())) {
                    try { item.reconcileCancellation(message -> writeLog(id, "INFO", "scheduling", message, "index=" + item.index)); }
                    catch (RuntimeException unavailable) { publicationLog(item, "取消结果仍待核查，保留原下载"); }
                }
                switch (item.phase()) {
                    case "QUEUED", "ACCEPTED" -> requests.add(publicationDownload(item, link));
                    case "DOWNLOADED", "PLANNED", "FILES" -> requests.add(OfflineIngestScheduler.DownloadRequest.finished(
                            task.getTargetPath(), item.key, () -> publishItem(item, link)));
                    case "SUBMIT_SENT", "CANCEL_SENT", "PUBLISHED", "FAILED", "ISOLATED" -> { }
                    default -> throw new IllegalStateException("Adult 条目状态未知");
                }
            }
            var completions = offlineScheduler.enqueueBatch(requests);
            offlineScheduler.finishBatchAfter(completions, () -> finishPublication(task, links, previouslyPublished));
        } catch (RuntimeException unavailable) {
            activePublications.remove(id);
            reviewPublication(id, "无法确认原批次的账号、清单或调度状态，请核查原任务");
        }
    }

    private OfflineIngestScheduler.DownloadRequest publicationDownload(AdultPublication.Item item, String link) {
        String id = item.task.getId();
        String target = item.task.getTargetPath();
        return new OfflineIngestScheduler.DownloadRequest(target, item.key, openListProperties.getAdultOfflineTimeout(),
                openListProperties.getPollInterval(), new OfflineIngestScheduler.DiscardableDownload() {
                    public void prepare() {
                        item.prepare();
                        updateStatus(id, "SUBMITTED", "submitted", null);
                    }
                    public String submit() {
                        offlineScheduler.retainRestartClaim("adult:" + id, item.staging, item.key);
                        return item.submit(link);
                    }
                    public void submitted(String upstreamId) {
                        item.accepted(upstreamId);
                        updateStatus(id, "DOWNLOADING", "downloading", null);
                        writeLog(id, "INFO", "submitted", "Adult 离线任务已保存上游 ID", "index=" + item.index);
                    }
                    public void recoverSubmittedCheckpoint(String upstreamId) { item.recoverAccepted(upstreamId); }
                    public void progress(OpenListOfflineTaskInfo snapshot) {}
                    public void organize(String upstreamId) {
                        try { item.transition("DOWNLOADED"); }
                        catch (RuntimeException unavailable) {
                            publicationLog(item, "下载确认记录待核查，保留原上游 ID");
                            return;
                        }
                        publishItem(item, link);
                    }
                    public String discard(String upstreamId) {
                        item.transition("CANCEL_SENT");
                        openListClient.cancelOfflineTask(upstreamId);
                        item.reconcileCancellation(this::stage);
                        return "已请求取消，保留暂存目录";
                    }
                    public void failed(RuntimeException failure) {
                        recoverFailureCheckpoint(failure);
                        writeLog(id, "WARN", "downloading", item.failed() ? "Adult 下载未完成" : "下载或整理结果待核查，未重发",
                                "index=" + item.index + ", phase=" + item.phase());
                    }
                    public void recoverFailureCheckpoint(RuntimeException failure) {
                        if ("QUEUED".equals(item.phase()) || "ACCEPTED".equals(item.phase())
                                && safeMessage(failure).startsWith("OpenList 离线任务终止: state=7,")) item.transition("FAILED");
                    }
                    public void stage(String message) {
                        writeLog(id, "INFO", "scheduling", message, "index=" + item.index);
                    }
                }, item.upstreamId());
    }

    private void publicationLog(AdultPublication.Item item, String message) {
        writeLog(item.task.getId(), "INFO", "organizing", message, "index=" + item.index);
    }

    private void publishItem(AdultPublication.Item item, String link) {
        String id = item.task.getId();
        try {
            updateStatus(id, "ORGANIZING", "organizing", null);
            boundedPublication(() -> item.publish(link, message -> publicationLog(item, message)));
        } catch (RuntimeException unavailable) {
            writeLog(id, "WARN", "organizing", "CD2 整理尚未核实，保留原清单和操作记录",
                    "index=" + item.index + ", phase=" + item.phase());
        }
    }

    private void boundedPublication(Runnable operation) {
        try (var context = io.grpc.Context.current().withDeadlineAfter(10, java.util.concurrent.TimeUnit.SECONDS, publicationTimer)) {
            context.run(operation);
        }
    }

    private void finishPublication(AdultMagnetIngestTask task, Map<String, String> links,
                                   List<AdultPublication.Item> previouslyPublished) {
        String id = task.getId();
        boolean deferred = false;
        try {
            var items = publication.items(task, List.copyOf(links.keySet()));
            int retrySeconds = 0;
            for (var item : items) {
                if (item.organizing()) {
                    retrySeconds = Math.max(retrySeconds, item.deferOrIsolate());
                } else if (item.published() && previouslyPublished.stream().anyMatch(old -> old.index == item.index)) {
                    try {
                        boundedPublication(item::verifyPublished);
                        continue;
                    } catch (RuntimeException unavailable) {
                        retrySeconds = Math.max(retrySeconds, item.deferOrIsolate());
                    }
                } else continue;
                if (item.failed()) {
                    writeLog(id, "WARN", "organizing", "CD2 自动复核已达上限，隔离本项并保留原断点", "index=" + item.index);
                }
            }
            if (retrySeconds > 0) {
                updateStatus(id, "ORGANIZING", "organizing", null);
                publicationTimer.schedule(() -> {
                    try { executorService.submit(() -> runPublication(task)); }
                    catch (java.util.concurrent.RejectedExecutionException stopped) { activePublications.remove(id); }
                }, retrySeconds, java.util.concurrent.TimeUnit.SECONDS);
                deferred = true;
                return;
            }
            var failures = items.stream().filter(AdultPublication.Item::failed).map(item -> {
                String link = links.get(item.key);
                return new AdultMagnetFailureResponse(adultNumber(link, item.index), link);
            }).toList();
            var accepted = items.stream().filter(item -> item.upstreamId() != null)
                    .map(item -> item.key + "=" + item.upstreamId()).toList();
            var published = items.stream().filter(AdultPublication.Item::published).toList();
            var videos = published.stream().flatMap(item -> item.videos().stream()).toList();
            updateCounts(id, accepted.size(), published.size(), failures.size(), videos.size(),
                    published.stream().mapToInt(AdultPublication.Item::deleted).sum(), String.join("\n", accepted));
            taskMapper.update(new LambdaUpdateWrapper<AdultMagnetIngestTask>().eq(AdultMagnetIngestTask::getId, id)
                    .set(AdultMagnetIngestTask::getFailedMagnetsJson, objectMapper.writeValueAsString(failures)));
            if (published.size() + failures.size() != items.size()) {
                // 调度器会释放已结束轮询的认领，缺失回执仍须保护原任务。
                for (var item : items) {
                    if ("ACCEPTED".equals(item.phase()) || "CANCEL_SENT".equals(item.phase()))
                        offlineScheduler.retainRestartClaim("adult:" + id, item.staging, item.key);
                }
                reviewPublication(id, "部分下载或整理结果待核查，保留暂存目录，待全批确认后交付");
                return;
            }
            if (videos.isEmpty()) {
                markFinished(id, "FAILED", "stopped", "本批次没有可交付的正式视频");
            } else {
                if ("JAV".equals(task.getCategory()) && javMetadataCompletion != null && javMetadataProperties.isEnabled()) {
                    for (var item : published) registerPublication(item, links.get(item.key));
                }
                String terminal = failures.isEmpty() ? "SUCCEEDED" : "PARTIAL_SUCCESS";
                strmDeliveryService.enqueueAndCheckpoint("ADULT", task.getTargetPath(), videos,
                        new StrmDeliveryService.Completion("adult", id, terminal, 0, 0), () -> {
                            if (taskMapper.update(new LambdaUpdateWrapper<AdultMagnetIngestTask>()
                                    .eq(AdultMagnetIngestTask::getId, id).in(AdultMagnetIngestTask::getStatus, UNFINISHED_STATUSES)
                                    .ne(AdultMagnetIngestTask::getStage, "strm_delivery")
                                    .set(AdultMagnetIngestTask::getStatus, "ORGANIZING")
                                    .set(AdultMagnetIngestTask::getStage, "strm_delivery")
                                    .set(AdultMagnetIngestTask::getErrorMessage, null)) != 1)
                                throw new IllegalStateException("Adult 交付状态已变化");
                            writeLog(id, "INFO", "strm_delivery", "CD2 发布已核对，等待全批 STRM 与 Emby 交付", "videos=" + videos.size());
                        });
            }
            for (var item : items) offlineScheduler.completeRestartClaim("adult:" + id, item.key);
        } catch (RuntimeException | JsonProcessingException unavailable) {
            reviewPublication(id, "全批发布清单或交付状态待核查，请在原任务继续");
        } finally {
            if (!deferred) activePublications.remove(id);
        }
    }

    private void registerPublication(AdultPublication.Item item, String link) {
        String id = item.task.getId();
        try {
            javMetadataCompletion.registerDownload(id, item.key, link, null);
            for (var video : item.videos()) javMetadataCompletion.publishedFile(id, item.key, link, null, video.path());
        } catch (RuntimeException failure) {
            writeLog(id, "WARN", "jav_metadata", "资料补全目标登记失败，视频交付继续", "index=" + item.index);
        }
    }

    private void reviewPublication(String id, String reason) {
        if (taskMapper.update(new LambdaUpdateWrapper<AdultMagnetIngestTask>()
                .eq(AdultMagnetIngestTask::getId, id).in(AdultMagnetIngestTask::getStatus, UNFINISHED_STATUSES)
                .ne(AdultMagnetIngestTask::getStage, "strm_delivery")
                .set(AdultMagnetIngestTask::getStatus, "ORGANIZING")
                .set(AdultMagnetIngestTask::getStage, "review")
                .set(AdultMagnetIngestTask::getErrorMessage, reason)) == 1)
            writeLog(id, "WARN", "review", reason, null);
    }

    @org.springframework.core.annotation.Order(org.springframework.core.Ordered.LOWEST_PRECEDENCE)
    @EventListener(ApplicationReadyEvent.class)
    public void resumeRclonePilots() {
        if (rclonePilot == null) return;
        for (var task : taskMapper.selectList(new LambdaQueryWrapper<AdultMagnetIngestTask>()
                .eq(AdultMagnetIngestTask::getSourceType, AdultRclonePilot.SOURCE)
                .and(q -> q.in(AdultMagnetIngestTask::getStatus, UNFINISHED_STATUSES)
                        .or().like(AdultMagnetIngestTask::getErrorMessage, "ADULT_PILOT_REMOTE_STATE_UNSETTLED")))) {
            if (!AdultRclonePilot.SOURCE.equals(task.getSourceType()) || "strm_delivery".equals(task.getStage())) continue;
            try {
                var links = exactPersistedMagnets(task);
                for (String hash : links.keySet())
                    offlineScheduler.retainRestartClaim("adult:" + task.getId(), task.getTargetPath(), hash);
                var plan = buildTaskItems(new AdultMagnetIngestTaskCreateRequest("JAV", List.copyOf(links.values())),
                        task.getId(), "JAV", rclonePilot.route(task.getId()).root(), task.getDateFolder(), task.getTargetPath());
                executorService.submit(() -> runRclonePilot(task, plan));
            } catch (RuntimeException unavailable) {
                recordPilotWaiting(task.getId(), unavailable);
            }
        }
    }

    private void runRclonePilot(AdultMagnetIngestTask task, AdultTaskPlan plan) {
        String id = task.getId();
        try (var timing = IngestStageTiming.task("adult", id)) {
            rclonePilot.validate(plan.targetPath(), rclonePilot.route(id));
            var current = rclonePilot.items(id).stream().collect(java.util.stream.Collectors.toMap(
                    com.medianexus.orchestrator.mapper.AdultRclonePilotMapper.Item::itemIndex, java.util.function.Function.identity()));
            if (current.size() != plan.items().size()) throw new IllegalStateException("ADULT_PILOT_ITEM_CHECKPOINT_MISSING");
            var requests = new ArrayList<OfflineIngestScheduler.DownloadRequest>();
            for (var item : plan.items()) {
                var row = current.get(item.index());
                var saved = rclonePilot.download(row);
                if (!saved.key().equals(item.magnetHash()) || !saved.staging().equals(item.tempPath()))
                    throw new IllegalStateException("ADULT_PILOT_ITEM_CHECKPOINT_CONFLICT");
                switch (row.phase()) {
                    case "QUEUED", "ACCEPTED" -> requests.add(pilotDownload(task, plan, item, row));
                    case "FILES", "DOWNLOADED" -> {
                        // Run the frozen file operation in the same single organization lane as downloads.
                        requests.add(OfflineIngestScheduler.DownloadRequest.finished(plan.targetPath(), item.magnetHash(),
                                () -> publishPilotItem(id, item, row)));
                    }
                    case "CANCEL_SENT" -> {
                        var stopped = openListClient.offlineTaskInfo(saved.upstreamId());
                        if (saved.upstreamId().equals(stopped.id()) && List.of(4, 7).contains(stopped.state()))
                            rclonePilot.checkpoint(id, row, "FAILED", saved);
                        else if (saved.upstreamId().equals(stopped.id()) && Integer.valueOf(2).equals(stopped.state())
                                && Integer.valueOf(100).equals(stopped.progress())) {
                            var downloaded = rclonePilot.checkpoint(id, row, "DOWNLOADED", saved);
                            requests.add(OfflineIngestScheduler.DownloadRequest.finished(plan.targetPath(), item.magnetHash(),
                                    () -> publishPilotItem(id, item, downloaded)));
                        }
                    }
                    case "SUBMIT_SENT", "PUBLISHED", "FAILED" -> { }
                    default -> throw new IllegalStateException("ADULT_PILOT_PHASE_INVALID");
                }
            }
            var completions = offlineScheduler.enqueueBatch(requests);
            offlineScheduler.finishBatchAfter(completions, () -> finishRclonePilot(id));
        } catch (RuntimeException unavailable) {
            recordPilotWaiting(id, unavailable);
        }
    }

    private OfflineIngestScheduler.DownloadRequest pilotDownload(AdultMagnetIngestTask task, AdultTaskPlan plan,
            AdultMagnetItem item, com.medianexus.orchestrator.mapper.AdultRclonePilotMapper.Item savedRow) {
        String id = task.getId();
        var saved = rclonePilot.download(savedRow);
        return new OfflineIngestScheduler.DownloadRequest(plan.targetPath(), item.magnetHash(),
                openListProperties.getAdultOfflineTimeout(), openListProperties.getPollInterval(),
                new OfflineIngestScheduler.DiscardableDownload() {
                    private com.medianexus.orchestrator.mapper.AdultRclonePilotMapper.Item row = savedRow;
                    public void prepare() {
                        rclonePilot.validate(plan.targetPath(), rclonePilot.route(id));
                        prepareTargetDirectories(task, List.of(item), plan.rootPath());
                        updateStatus(id, "SUBMITTED", "submitted", null);
                    }
                    public String submit() {
                        row = rclonePilot.checkpoint(id, row, "SUBMIT_SENT", saved);
                        return openListClient.addOfflineDownload(item.tempPath(), item.magnet(), offlineToolForAdultLink(item.magnet()));
                    }
                    public void submitted(String upstreamId) {
                        row = rclonePilot.checkpoint(id, row, "ACCEPTED", new AdultRclonePilot.Download(saved.key(), saved.staging(), upstreamId, null));
                        updateStatus(id, "DOWNLOADING", "downloading", null);
                        writeLog(id, "INFO", "submitted", "Adult 试点离线任务已保存上游 ID", "index=" + item.index() + ", upstreamId=" + upstreamId);
                    }
                    public void recoverSubmittedCheckpoint(String upstreamId) {
                        if (row.phase().equals("ACCEPTED")) return;
                        var latest = rclonePilot.items(id).stream().filter(current -> current.itemIndex() == item.index()).findFirst().orElseThrow();
                        if (latest.phase().equals("ACCEPTED") && upstreamId.equals(rclonePilot.download(latest).upstreamId())) row = latest;
                        else row = rclonePilot.checkpoint(id, row, "ACCEPTED", new AdultRclonePilot.Download(saved.key(), saved.staging(), upstreamId, null));
                    }
                    public void progress(OpenListOfflineTaskInfo snapshot) {}
                    public void organize(String upstreamId) {
                        row = rclonePilot.checkpoint(id, row, "DOWNLOADED", rclonePilot.download(row));
                        publishPilotItem(id, item, row);
                    }
                    public String discard(String upstreamId) {
                        row = rclonePilot.checkpoint(id, row, "CANCEL_SENT", rclonePilot.download(row));
                        offlineScheduler.retainRestartClaim("adult:" + id, item.targetPath(), item.magnetHash());
                        openListClient.cancelOfflineTask(upstreamId);
                        var stopped = openListClient.offlineTaskInfo(upstreamId);
                        if (upstreamId.equals(stopped.id()) && List.of(4, 7).contains(stopped.state())) {
                            row = rclonePilot.checkpoint(id, row, "FAILED", rclonePilot.download(row));
                            offlineScheduler.completeRestartClaim("adult:" + id, item.magnetHash());
                        }
                        return "cancel=ACKNOWLEDGED; 保留源目录";
                    }
                    public void failed(RuntimeException failure) {
                        if (row.phase().equals("QUEUED") || row.phase().equals("ACCEPTED") && safeMessage(failure).contains("离线任务终止"))
                            row = rclonePilot.checkpoint(id, row, "FAILED", rclonePilot.download(row));
                        else if (row.phase().equals("SUBMIT_SENT") || row.phase().equals("ACCEPTED"))
                            offlineScheduler.retainRestartClaim("adult:" + id, item.targetPath(), item.magnetHash());
                        writeLog(id, "WARN", "download_unsettled", "Adult 试点下载未完成，未重发", "index=" + item.index());
                    }
                    public void stage(String message) { writeLog(id, "INFO", "scheduling", message, "index=" + item.index()); }
                }, saved.upstreamId());
    }

    private void publishPilotItem(String taskId, AdultMagnetItem item, com.medianexus.orchestrator.mapper.AdultRclonePilotMapper.Item row) {
        try {
            rclonePilot.validate(item.targetPath(), rclonePilot.route(taskId));
            rclonePilot.publish(taskId, row, item.targetPath(), plan -> {
                writeLog(taskId, "INFO", "organizing", "PAT 正式发布清单已按文件 ID 核实",
                        "index=" + item.index() + ", videos=" + plan.videos().size());
                if (javMetadataCompletion != null && javMetadataProperties.isEnabled()) {
                    try {
                        javMetadataCompletion.registerDownload(taskId, item.magnetHash(), item.magnet(), null);
                        for (var file : plan.videos()) javMetadataCompletion.publishedFile(taskId, item.magnetHash(), item.magnet(), null, file.path());
                    } catch (RuntimeException failure) {
                        writeLog(taskId, "WARN", "jav_metadata", "资料补全目标登记失败，视频发布继续", failure.getClass().getSimpleName());
                    }
                }
            });
        } catch (RuntimeException unavailable) {
            offlineScheduler.retainRestartClaim("adult:" + taskId, item.targetPath(), item.magnetHash());
            recordPilotWaiting(taskId, unavailable);
        }
    }

    private void finishRclonePilot(String id) {
        try {
            var task = getExistingTask(id);
            var rows = rclonePilot.items(id);
            if (rows.size() != safeInt(task.getMagnetCount())) throw new IllegalStateException("ADULT_PILOT_ITEM_CHECKPOINT_MISSING");
            var failedLinks = exactPersistedMagnets(task);
            var failures = rows.stream().filter(row -> !row.phase().equals("PUBLISHED")
                            || rclonePilot.download(row).publication().plan().videos().isEmpty())
                    .map(row -> {
                        String link = failedLinks.get(rclonePilot.download(row).key());
                        return new AdultMagnetFailureResponse(adultNumber(link, row.itemIndex()), link);
                    }).toList();
            taskMapper.update(new LambdaUpdateWrapper<AdultMagnetIngestTask>().eq(AdultMagnetIngestTask::getId, id)
                    .set(AdultMagnetIngestTask::getFailedMagnetsJson, objectMapper.writeValueAsString(failures)));
            var published = rows.stream().filter(row -> row.phase().equals("PUBLISHED"))
                    .map(row -> rclonePilot.download(row).publication().plan()).toList();
            List<StrmDeliveryService.Video> videos = published.stream().flatMap(p -> p.videos().stream())
                    .map(v -> new StrmDeliveryService.Video(v.path(), v.bytes())).toList();
            int succeeded = (int) published.stream().filter(p -> !p.videos().isEmpty()).count();
            String upstreamIds = rows.stream().map(rclonePilot::download).filter(d -> d.upstreamId() != null)
                    .map(d -> d.key() + "=" + d.upstreamId()).collect(java.util.stream.Collectors.joining("\n"));
            updateCounts(id, (int) rows.stream().map(rclonePilot::download).filter(d -> d.upstreamId() != null).count(),
                    succeeded, rows.size() - succeeded, published.stream().mapToInt(com.medianexus.orchestrator.integration.pikpak.AdultPatPublication.Plan::kept).sum(),
                    published.stream().mapToInt(com.medianexus.orchestrator.integration.pikpak.AdultPatPublication.Plan::deleted).sum(), upstreamIds);
            for (var row : rows) {
                var evidence = rclonePilot.download(row);
                if (List.of("SUBMIT_SENT", "CANCEL_SENT", "DOWNLOADED", "FILES", "ACCEPTED").contains(row.phase()))
                    offlineScheduler.retainRestartClaim("adult:" + id, task.getTargetPath(), evidence.key());
                else offlineScheduler.completeRestartClaim("adult:" + id, evidence.key());
            }
            if (rows.stream().anyMatch(row -> !List.of("FAILED", "PUBLISHED").contains(row.phase()))) {
                recordPilotWaiting(id, new IllegalStateException("ADULT_PILOT_REMOTE_STATE_UNSETTLED"));
                return;
            }
            if (videos.isEmpty()) {
                markFinished(id, "FAILED", "failed", "试点没有新发布的正式视频");
                return;
            }
            String terminal = succeeded == rows.size() ? "SUCCEEDED" : "PARTIAL_SUCCESS";
            strmDeliveryService.enqueueAdultPilot(task.getTargetPath(), videos,
                    new StrmDeliveryService.Completion("adult", id, terminal, 0, 0), rclonePilot.route(id), () -> {
                        updateStatus(id, "ORGANIZING", "strm_delivery", null);
                        writeLog(id, "INFO", "strm_delivery", "PAT 发布已核对，等待 rclone、正式 STRM 与 Emby 交付", "videos=" + videos.size());
                    });
        } catch (RuntimeException | JsonProcessingException unavailable) {
            recordPilotWaiting(id, new IllegalStateException(safeMessage(unavailable)));
        }
    }

    private void recordPilotWaiting(String id, RuntimeException unavailable) {
        String reason = safeMessage(unavailable);
        if (!reason.matches("ADULT_[A-Z_]+")) reason = "ADULT_PILOT_CHECK_PENDING";
        updateStatus(id, "ORGANIZING", "pilot_reconciliation", reason);
        writeLog(id, "WARN", "pilot_reconciliation", "Adult 试点原任务保留待核实，未重放远端写入", reason);
    }

    void ensureTablesReadyForInternalUse() {
        ensureTablesReady();
    }

    private void runTask(String taskId, List<AdultMagnetItem> items, String rootPath) {
        try (var timing = IngestStageTiming.task("adult", taskId)) {
            AdultMagnetIngestTask task = getExistingTask(taskId);
            if ("JAV".equals(task.getCategory()) && javMetadataCompletion != null && javMetadataProperties.isEnabled()) {
                for (AdultMagnetItem item : items) {
                    try {
                        javMetadataCompletion.registerDownload(taskId, item.magnetHash(), item.magnet(), task.getAutomationRunId());
                    } catch (RuntimeException failure) {
                        writeLog(taskId, "WARN", "jav_metadata", "资料准备登记失败，下载继续", failure.getClass().getSimpleName());
                    }
                }
            }
            Set<String> batchTempPaths = items.stream().map(AdultMagnetItem::tempPath)
                    .collect(java.util.stream.Collectors.toSet());
            items.forEach(item -> item.batchTempPaths = batchTempPaths);
            List<OfflineIngestScheduler.DownloadRequest> requests = items.stream().map(item ->
                    new OfflineIngestScheduler.DownloadRequest(task.getTargetPath(), item.magnetHash(),
                            openListProperties.getAdultOfflineTimeout(), openListProperties.getPollInterval(),
                            new OfflineIngestScheduler.DiscardableDownload() {
                                public void prepare() {
                                    prepareTargetDirectories(task, List.of(item), rootPath);
                                    updateStatus(taskId, "SUBMITTED", "submitted", null);
                                }
                                public String submit() {
                                    return openListClient.addOfflineDownload(item.tempPath(), item.magnet(), offlineToolForAdultLink(item.magnet()));
                                }
                                public void submitted(String id) {
                                    item.markSubmitted(id);
                                    persistSubmittedItem(taskId, item);
                                }
                                public void progress(OpenListOfflineTaskInfo snapshot) {}
                                public void organize(String id) {
                                    safeDeleteOpenListTask(taskId, id);
                                    item.markOrganizing();
                                    prepareCompletedItemSafely(taskId, item);
                                    promotePreparedItems(taskId, List.of(item));
                                }
                                public String discard(String id) {
                                    return openListClient.discardTimedOutDownload(id, task.getTargetPath(), item.tempPath());
                                }
                                public void failed(RuntimeException failure) {
                                    persistDownloadFailure(taskId, items, item, failure);
                                    writeLog(taskId, "ERROR", "failed", "Adult 下载链接未完成", safeMessage(failure));
                                }
                                public void recoverFailureCheckpoint(RuntimeException failure) {
                                    persistDownloadFailure(taskId, items, item, failure);
                                }
                                public void stage(String message) { writeLog(taskId, "INFO", "scheduling", message, "index=" + item.index()); }
                            })).toList();
            List<java.util.concurrent.CompletableFuture<Void>> completions = offlineScheduler.enqueueBatch(requests);
            offlineScheduler.finishBatchAfter(completions, () -> finishBatch(taskId, items));
        } catch (Exception exception) {
            log.warn("Adult magnet ingest scheduling failed id={}", taskId, exception);
            items.forEach(AdultMagnetItem::markFailed);
            persistFailedMagnets(taskId, items);
            markFinished(taskId, "FAILED", "failed", safeMessage(exception));
        }
    }

    private void persistDownloadFailure(String taskId, List<AdultMagnetItem> items,
                                        AdultMagnetItem item, RuntimeException failure) {
        synchronized (countLock) {
            item.markFailed();
            var update = new LambdaUpdateWrapper<AdultMagnetIngestTask>()
                    .eq(AdultMagnetIngestTask::getId, taskId)
                    .set(AdultMagnetIngestTask::getFailedCount, (int) items.stream().filter(AdultMagnetItem::failed).count());
            String message = safeMessage(failure);
            String existing = getExistingTask(taskId).getErrorMessage();
            if (!StringUtils.hasText(existing) || message.contains("OFFLINE_UNRESOLVED")
                    || !existing.contains("OFFLINE_UNRESOLVED")
                    && (!existing.startsWith("[DOWNLOAD_TIMEOUT]") || message.startsWith("[DOWNLOAD_TIMEOUT]"))) {
                update.set(AdultMagnetIngestTask::getErrorMessage, truncate(message, 1000));
            }
            if (taskMapper.update(update) != 1)
                throw new IllegalStateException("Adult 下载失败检查点未保存");
        }
    }

    private void finishBatch(String taskId, List<AdultMagnetItem> items) {
        try {
            persistFailedMagnets(taskId, items);
            AdultMagnetIngestTask finished = getExistingTask(taskId);
            List<StrmDeliveryService.Video> videos = items.stream()
                    .filter(item -> item.succeeded && !item.failed())
                    .flatMap(item -> item.publishedVideos.stream()).toList();
            if (videos.isEmpty()) {
                markFinished(taskId, "FAILED", "failed", StringUtils.hasText(finished.getErrorMessage())
                        ? finished.getErrorMessage()
                        : safeInt(finished.getKeptCount()) > 0
                        ? "本批次没有新发布的视频（同名内容已跳过），不能确认交付成功"
                        : "没有保留到 100MB 以上的视频文件");
                return;
            }
            String desiredTerminal = safeInt(finished.getSucceededCount()) > 0
                    && safeInt(finished.getFailedCount()) == 0 ? "SUCCEEDED" : "PARTIAL_SUCCESS";
            strmDeliveryService.enqueueAndCheckpoint("ADULT", finished.getTargetPath(), videos,
                    new StrmDeliveryService.Completion("adult", taskId, desiredTerminal, 0, 0), () -> {
                        updateStatus(taskId, "ORGANIZING", "strm_delivery", null);
                        writeLog(taskId, "INFO", "strm_delivery", "视频已发布，等待正式 STRM 与 Emby 交付验收", "videos=" + videos.size());
                    });
        } catch (RuntimeException exception) {
            log.warn("Adult batch finalization failed id={}", taskId, exception);
            markFinished(taskId, "FAILED", "strm_delivery".equals(getExistingTask(taskId).getStage())
                    ? "delivery_failed" : "failed", safeMessage(exception));
        }
    }

    @EventListener
    public void onStrmDelivered(StrmDeliveryService.Delivered event) {
        StrmDeliveryService.Completion completion = event.completion();
        if (!"adult".equals(completion.type())) return;
        synchronized (countLock) {
            AdultMagnetIngestTask task = taskMapper.selectById(completion.taskId());
            if (!awaitingDelivery(task)) return;
            if (!List.of("SUCCEEDED", "PARTIAL_SUCCESS").contains(completion.terminalStatus())) return;
            writeLog(task.getId(), "INFO", "strm_delivery", "正式 STRM 与 Emby 交付验收成功", null);
            if ("JAV".equals(task.getCategory()) && javMetadataCompletion != null) {
                try {
                    javMetadataCompletion.activateTask(task.getId());
                } catch (RuntimeException failure) {
                    writeLog(task.getId(), "WARN", "jav_metadata", "交付已完成，资料补全激活失败，不改变交付结果", failure.getClass().getSimpleName());
                }
            }
            boolean partial = "PARTIAL_SUCCESS".equals(completion.terminalStatus());
            markFinished(task.getId(), completion.terminalStatus(), partial ? "partial_success" : "succeeded",
                    partial ? "部分 Adult 下载链接未成功完成" : null);
        }
    }

    @EventListener
    public void onStrmDeliveryFailed(StrmDeliveryService.Failed event) {
        if (!"adult".equals(event.completion().type())) return;
        synchronized (countLock) {
            AdultMagnetIngestTask task = taskMapper.selectById(event.completion().taskId());
            if (!awaitingDelivery(task)) return;
            writeLog(task.getId(), "ERROR", "delivery_failed", "STRM 或 Emby 交付验收失败，保留已发布视频，不重新下载或移动", event.reason());
            markFinished(task.getId(), "FAILED", "delivery_failed", event.reason());
        }
    }

    private boolean awaitingDelivery(AdultMagnetIngestTask task) {
        return task != null && (("ORGANIZING".equals(task.getStatus()) && "strm_delivery".equals(task.getStage()))
                || "INTERRUPTED".equals(task.getStatus()));
    }

    private void persistSubmittedItem(String taskId, AdultMagnetItem item) {
        synchronized (countLock) {
            AdultMagnetIngestTask task = getExistingTask(taskId);
            String ids = StringUtils.hasText(task.getOpenlistTaskIds()) ? task.getOpenlistTaskIds() + "\n" : "";
            updateCounts(taskId, safeInt(task.getSubmittedCount()) + 1, safeInt(task.getSucceededCount()),
                    safeInt(task.getFailedCount()), safeInt(task.getKeptCount()), safeInt(task.getDeletedCount()),
                    ids + item.magnetHash() + "=" + item.openListTaskId());
            updateStatus(taskId, "DOWNLOADING", "downloading", null);
            writeLog(taskId, "INFO", "submitted", "Adult 下载链接已提交并保存上游 ID", item.openListTaskId());
        }
    }

    private void prepareTargetDirectories(AdultMagnetIngestTask task, List<AdultMagnetItem> items, String rootPath) {
        writeLog(task.getId(), "INFO", "created", "正在准备 Adult 保存目录: " + task.getTargetPath(), task.getTargetPath());
        try {
            openListClient.ensureDirectoryReady(task.getTargetPath(), rootPath);
            for (AdultMagnetItem item : items) {
                writeLog(
                        task.getId(),
                        "INFO",
                        "created",
                        "正在准备 Adult 临时目录: " + item.tempPath(),
                        "index=" + item.index() + ", hash=" + item.magnetHash()
                );
            }
            openListClient.ensureChildDirectoriesReady(
                    task.getTargetPath(),
                    items.stream().map(item -> pathName(item.tempPath())).toList()
            );
        } catch (OpenListDirectoryPrepareException exception) {
            throw mapDirectoryPrepareException(exception);
        }
        writeLog(task.getId(), "INFO", "created", "Adult 保存目录准备完成: " + task.getTargetPath(), task.getTargetPath());
    }


    private void prepareCompletedItemSafely(String taskId, AdultMagnetItem item) {
        try {
            prepareCompletedItem(taskId, item);
        } catch (RuntimeException exception) {
            item.markFailed();
            incrementFailed(taskId);
            writeLog(
                    taskId,
                    "ERROR",
                    "organizing",
                    "Adult 临时目录清理失败",
                    "index=" + item.index() + ", hash=" + item.magnetHash()
                            + ", tempPath=" + item.tempPath()
                            + ", error=" + safeMessage(exception)
            );
        }
    }

    private void prepareCompletedItem(String taskId, AdultMagnetItem item) {
        writeLog(taskId, "INFO", "organizing", "开始清理 Adult 临时目录", item.tempPath());
        AdultPreparedItem preparedItem = prepareTempDirectory(taskId, item);
        item.markPrepared(preparedItem);
        writeLog(
                taskId,
                "INFO",
                "organizing",
                "Adult 临时目录清理完成，等待批量发布",
                "index=" + item.index() + ", kept=" + preparedItem.keptCount()
                        + ", deleted=" + preparedItem.deletedCount()
                        + ", removedDuplicateDirectories=" + preparedItem.removedDuplicateDirectoryCount()
        );
    }

    private AdultPreparedItem prepareTempDirectory(String taskId, AdultMagnetItem item) {
        List<OpenListFileInfo> files = openListClient.findFiles(item.tempPath(), true);
        List<OpenListFileInfo> qualifiedFiles = new ArrayList<>();
        Map<String, List<String>> deleteNamesByPath = new LinkedHashMap<>();
        for (OpenListFileInfo file : files) {
            if (isQualifiedVideo(file)) {
                qualifiedFiles.add(file);
                continue;
            }
            deleteNamesByPath.computeIfAbsent(file.path(), ignored -> new ArrayList<>()).add(file.name());
        }

        int deletedCount = deleteNamesByPath.values().stream().mapToInt(List::size).sum();
        LibraryOrganizationPlan cleanupPlan = LibraryOrganizationPlan.fromGroupedOperations(
                item.tempPath(),
                Map.of(),
                Map.of(),
                deleteNamesByPath,
                Set.of(),
                Set.of()
        );
        adultLibraryOrganizer.organize(cleanupPlan, (message, detail) ->
                writeLog(taskId, "INFO", "organizing", message, detail));
        if (deletedCount > 0) {
            writeLog(taskId, "INFO", "organizing", "不合格文件删除完成", "count=" + deletedCount);
        }

        AdultDuplicateCleanupResult duplicateCleanupResult = planDuplicateTopLevelContent(item, qualifiedFiles);
        return new AdultPreparedItem(
                duplicateCleanupResult.keptQualifiedVideoCount(),
                deletedCount,
                duplicateCleanupResult.removedDirectoryCount(),
                duplicateCleanupResult.duplicateTopLevelNames()
        );
    }

    private void promotePreparedItems(String taskId, List<AdultMagnetItem> items) {
        List<AdultMagnetItem> preparedItems = items.stream()
                .filter(AdultMagnetItem::preparedForPromotion)
                .sorted(Comparator.comparingInt(AdultMagnetItem::index))
                .toList();
        if (preparedItems.isEmpty()) {
            return;
        }

        String targetPath = preparedItems.get(0).targetPath();
        String normalizedTargetPath = openListClient.normalizePath(targetPath);
        synchronized (promotionLocks.computeIfAbsent(normalizedTargetPath, ignored -> new Object())) {
            updateStatus(taskId, "ORGANIZING", "organizing", null);
            writeLog(
                    taskId,
                    "INFO",
                    "organizing",
                    "开始批量发布 Adult 临时目录",
                    "items=" + preparedItems.size() + ", targetPath=" + targetPath
            );
            AdultPromotionBatch batch;
            try {
                batch = planPromotionBatch(taskId, targetPath, preparedItems);
                for (AdultPromotionDecision decision : batch.decisions()) registerJavPublication(taskId, decision);
                if (!batch.plan().moves().isEmpty() || !batch.plan().deletions().isEmpty()) {
                    adultLibraryOrganizer.organize(batch.plan(), (message, detail) ->
                            writeLog(taskId, "INFO", "organizing", message, detail));
                }
            } catch (RuntimeException exception) {
                failPromotionBatch(taskId, preparedItems, exception);
                return;
            }
            completePromotedItems(taskId, batch.decisions());
        }
    }

    private AdultPromotionBatch planPromotionBatch(
            String taskId,
            String targetPath,
            List<AdultMagnetItem> preparedItems
    ) {
        Set<String> reservedNames = targetNames(targetPath);
        Set<String> expectedTargetNames = new HashSet<>();
        Map<String, List<String>> moveByDirectory = new LinkedHashMap<>();
        Map<String, List<String>> deleteByDirectory = new LinkedHashMap<>();
        List<AdultPromotionDecision> decisions = new ArrayList<>();

        for (AdultMagnetItem item : preparedItems) {
            AdultPreparedItem preparedItem = item.preparedItem();
            List<String> duplicateNames = preparedItem.duplicateTopLevelNames();
            List<OpenListFileInfo> currentChildren = openListClient.listFiles(item.tempPath(), true);
            List<String> promoteNames = new ArrayList<>();
            int skippedDuplicateCount = 0;
            for (OpenListFileInfo child : currentChildren) {
                if (duplicateNames.contains(child.name())) {
                    continue;
                }
                if (!reservedNames.add(child.name())) {
                    skippedDuplicateCount++;
                    writeLog(
                            taskId,
                            "WARN",
                            "organizing",
                            "目标同名内容已存在，跳过提升并保留源内容",
                            "index=" + item.index() + ", name=" + child.name()
                    );
                    continue;
                }
                promoteNames.add(child.name());
                expectedTargetNames.add(child.name());
            }
            if (!promoteNames.isEmpty()) {
                moveByDirectory.put(item.tempPath(), promoteNames);
            }
            if (!duplicateNames.isEmpty()) {
                deleteByDirectory.put(item.tempPath(), duplicateNames);
            }
            if (currentChildren.isEmpty()) {
                deleteByDirectory
                        .computeIfAbsent(targetPath, ignored -> new ArrayList<>())
                        .add(pathName(item.tempPath()));
            }
            List<StrmDeliveryService.Video> videos = new ArrayList<>();
            for (OpenListFileInfo file : openListClient.findFiles(item.tempPath(), true)) {
                if (!isQualifiedVideo(file)) continue;
                String absolute = openListClient.joinPath(file.path(), file.name());
                String relative = absolute.substring(item.tempPath().length() + 1);
                if (promoteNames.contains(relative.split("/", 2)[0])) {
                    videos.add(new StrmDeliveryService.Video(openListClient.joinPath(item.targetPath(), relative), file.size()));
                }
            }
            decisions.add(new AdultPromotionDecision(item, promoteNames, skippedDuplicateCount, videos));
        }

        LibraryOrganizationPlan plan = LibraryOrganizationPlan.fromGroupedOperations(
                targetPath,
                Map.of(),
                moveByDirectory,
                deleteByDirectory,
                expectedTargetNames,
                preparedItems.get(0).batchTempPaths
        );
        return new AdultPromotionBatch(plan, decisions);
    }

    private void completePromotedItems(String taskId, List<AdultPromotionDecision> decisions) {
        for (AdultPromotionDecision decision : decisions) {
            AdultMagnetItem item = decision.item();
            AdultPreparedItem preparedItem = item.preparedItem();
            AdultOrganizeResult result = new AdultOrganizeResult(
                    preparedItem.keptCount(),
                    preparedItem.deletedCount(),
                    decision.promoteNames().size(),
                    decision.skippedDuplicateCount(),
                    preparedItem.removedDuplicateDirectoryCount()
            );
            item.publishedVideos = decision.videos();
            item.markSucceeded();
            incrementSucceeded(taskId, result);
            for (String duplicateName : preparedItem.duplicateTopLevelNames()) {
                writeLog(taskId, "WARN", "organizing", "删除重复下载目录", duplicateName);
            }
            writeLog(
                    taskId,
                    "INFO",
                    "organizing",
                    "Adult 临时目录批量发布完成",
                    "index=" + item.index() + ", kept=" + result.keptCount() + ", deleted=" + result.deletedCount()
                            + ", promoted=" + result.promotedCount()
                            + ", skippedDuplicates=" + result.skippedDuplicateCount()
                            + ", removedDuplicateDirectories=" + result.removedDuplicateDirectoryCount()
            );
        }
    }

    private void registerJavPublication(String taskId, AdultPromotionDecision decision) {
        AdultMagnetIngestTask task = getExistingTask(taskId);
        if (!"JAV".equals(task.getCategory()) || javMetadataCompletion == null || !javMetadataProperties.isEnabled()) return;
        try {
            AdultMagnetItem item = decision.item();
            for (StrmDeliveryService.Video video : decision.videos()) {
                javMetadataCompletion.publishedFile(taskId, item.magnetHash(), item.magnet(), task.getAutomationRunId(), video.path());
            }
        } catch (RuntimeException failure) {
            writeLog(taskId, "WARN", "jav_metadata", "资料补全目标登记失败，视频发布继续", failure.getClass().getSimpleName());
        }
    }

    private void failPromotionBatch(String taskId, List<AdultMagnetItem> preparedItems, RuntimeException exception) {
        for (AdultMagnetItem item : preparedItems) {
            item.markFailed();
            incrementFailed(taskId);
            writeLog(
                    taskId,
                    "ERROR",
                    "organizing",
                    "Adult 批量发布失败，未自动重放",
                    "index=" + item.index() + ", hash=" + item.magnetHash()
                            + ", tempPath=" + item.tempPath()
                            + ", error=" + safeMessage(exception)
            );
        }
    }

    private AdultDuplicateCleanupResult planDuplicateTopLevelContent(
            AdultMagnetItem item,
            List<OpenListFileInfo> qualifiedFiles
    ) {
        List<OpenListFileInfo> children = new ArrayList<>(openListClient.listFiles(item.tempPath(), true));
        children.sort(Comparator
                .comparingInt((OpenListFileInfo child) -> duplicateNameRank(child.name()))
                .thenComparing(OpenListFileInfo::name));

        Map<String, List<OpenListFileInfo>> qualifiedFilesByTopLevelName = qualifiedFilesByTopLevelName(item.tempPath(), qualifiedFiles);
        Map<String, String> keptNameBySignature = new LinkedHashMap<>();
        int removedCount = 0;
        int keptQualifiedVideoCount = 0;
        List<String> duplicateTopLevelNames = new ArrayList<>();
        for (OpenListFileInfo child : children) {
            List<OpenListFileInfo> childQualifiedFiles = qualifiedFilesByTopLevelName.getOrDefault(child.name(), List.of());
            String signature = qualifiedVideoSignature(childQualifiedFiles);
            if (!StringUtils.hasText(signature)) {
                continue;
            }
            String keptName = keptNameBySignature.putIfAbsent(signature, child.name());
            if (keptName == null) {
                keptQualifiedVideoCount += childQualifiedFiles.size();
                continue;
            }
            duplicateTopLevelNames.add(child.name());
            removedCount++;
        }
        return new AdultDuplicateCleanupResult(removedCount, keptQualifiedVideoCount, duplicateTopLevelNames);
    }

    private Map<String, List<OpenListFileInfo>> qualifiedFilesByTopLevelName(
            String tempPath,
            List<OpenListFileInfo> qualifiedFiles
    ) {
        Map<String, List<OpenListFileInfo>> filesByTopLevelName = new LinkedHashMap<>();
        for (OpenListFileInfo file : qualifiedFiles) {
            filesByTopLevelName
                    .computeIfAbsent(topLevelName(tempPath, file), ignored -> new ArrayList<>())
                    .add(file);
        }
        return filesByTopLevelName;
    }

    private String topLevelName(String tempPath, OpenListFileInfo file) {
        String normalizedTempPath = openListClient.normalizePath(tempPath);
        String normalizedParentPath = openListClient.normalizePath(file.path());
        if (normalizedParentPath.equals(normalizedTempPath)) {
            return file.name();
        }
        String tempPrefix = normalizedTempPath.endsWith("/") ? normalizedTempPath : normalizedTempPath + "/";
        if (!normalizedParentPath.startsWith(tempPrefix)) {
            return file.name();
        }
        String relativeParentPath = normalizedParentPath.substring(tempPrefix.length());
        int slashIndex = relativeParentPath.indexOf('/');
        return slashIndex < 0 ? relativeParentPath : relativeParentPath.substring(0, slashIndex);
    }

    private String qualifiedVideoSignature(List<OpenListFileInfo> files) {
        List<String> qualifiedVideos = files.stream()
                .filter(this::isQualifiedVideo)
                .map(file -> file.name() + "#" + file.size())
                .sorted()
                .toList();
        return String.join("|", qualifiedVideos);
    }

    private int duplicateNameRank(String name) {
        return DUPLICATE_NAME_SUFFIX_PATTERN.matcher(name).find() ? 1 : 0;
    }

    private AdultTaskPlan buildTaskPlan(AdultMagnetIngestTaskCreateRequest request, String taskId) {
        if (request == null) {
            throw badRequest("请求不能为空");
        }
        String category = normalizeCategory(request.category());
        String rootPath = configuredRootPath(targetRegistry.creationRoot("ADULT", openListProperties.getAdultRootPath()), "OpenList Adult 基础路径尚未配置");
        String dateFolder = LocalDate.now().format(DATE_FOLDER_FORMATTER);
        String targetPath = openListClient.joinPath(openListClient.joinPath(rootPath, categoryFolder(category)), dateFolder);
        return buildTaskItems(request, taskId, category, rootPath, dateFolder, targetPath);
    }

    private AdultTaskPlan buildRetryPlan(
            AdultMagnetIngestTaskCreateRequest request, String taskId, TaskRetryReference retryReference
    ) {
        AdultMagnetIngestTask original = getExistingTask(retryReference.taskId());
        String rootPath = targetRegistry.rootForExistingPath("ADULT", original.getTargetPath(), cleanConfigValue(openListProperties.getAdultRootPath()));
        return buildTaskItems(request, taskId, original.getCategory(), rootPath,
                original.getDateFolder(), original.getTargetPath());
    }

    private AdultTaskPlan buildTaskItems(
            AdultMagnetIngestTaskCreateRequest request, String taskId, String category,
            String rootPath, String dateFolder, String targetPath
    ) {
        List<String> rawMagnets = request.magnets() == null
                ? List.of()
                : request.magnets().stream()
                .filter(StringUtils::hasText)
                .map(String::trim)
                .toList();
        if (rawMagnets.size() > MAX_MAGNETS_PER_BATCH) {
            throw badRequest("单批最多提交 50 条下载链接");
        }

        LinkedHashMap<String, String> magnetByHash = new LinkedHashMap<>();
        int duplicateCount = 0;
        for (String rawMagnet : rawMagnets) {
            String magnet = normalizeAdultDownloadLink(rawMagnet);
            String hash = extractAdultDownloadKey(magnet);
            if (magnetByHash.containsKey(hash)) {
                duplicateCount++;
                continue;
            }
            magnetByHash.put(hash, magnet);
        }

        List<AdultMagnetItem> items = new ArrayList<>();
        int index = 1;
        String taskShortId = taskId.replace("-", "").substring(0, 8);
        for (Map.Entry<String, String> entry : magnetByHash.entrySet()) {
            String shortHash = shortDownloadKey(entry.getKey());
            String tempName = "adult-task-" + taskShortId + "-" + String.format(Locale.ROOT, "%02d", index) + "-" + shortHash;
            items.add(new AdultMagnetItem(index, entry.getValue(), entry.getKey(), targetPath, openListClient.joinPath(targetPath, tempName)));
            index++;
        }
        return new AdultTaskPlan(category, rootPath, dateFolder, targetPath, items, duplicateCount);
    }

    private String normalizeCategory(String category) {
        String normalized = category == null ? "" : category.trim().toUpperCase(Locale.ROOT);
        if (!List.of("JAV", "OTHER").contains(normalized)) {
            throw badRequest("Adult 分类无效");
        }
        return normalized;
    }

    private String categoryFolder(String category) {
        return "JAV".equals(category) ? "JAV" : "Other";
    }

    private String normalizeAdultDownloadLink(String link) {
        String normalized = link == null ? "" : link.trim();
        String lowerCaseLink = normalized.toLowerCase(Locale.ROOT);
        if (!lowerCaseLink.startsWith("magnet:?") && !lowerCaseLink.startsWith("ed2k://")) {
            throw badRequest("Adult 下载链接需以 magnet:? 或 ed2k:// 开头");
        }
        if (isEd2kDownloadLink(normalized) && Ed2kFileLink.parse(normalized).isEmpty()) {
            throw badRequest("ED2K 文件链接格式无效");
        }
        return normalized;
    }

    private String offlineToolForAdultLink(String link) {
        return isEd2kDownloadLink(link)
                ? openListProperties.getEd2kOfflineTool()
                : openListProperties.getOfflineTool();
    }

    private String extractAdultDownloadKey(String link) {
        if (isEd2kDownloadLink(link)) {
            return Ed2kFileLink.parse(link).orElseThrow(() -> badRequest("ED2K 文件链接格式无效")).downloadKey();
        }

        Matcher matcher = MAGNET_HASH_PATTERN.matcher(link);
        if (!matcher.find()) {
            throw badRequest("magnet 缺少 btih hash");
        }
        return matcher.group(1).toLowerCase(Locale.ROOT);
    }

    private boolean isEd2kDownloadLink(String link) {
        return link != null && link.toLowerCase(Locale.ROOT).startsWith("ed2k://");
    }

    private String shortDownloadKey(String key) {
        String compact = key.replaceAll("[^a-zA-Z0-9]", "");
        if (!StringUtils.hasText(compact)) {
            return UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        }
        return compact.substring(0, Math.min(8, compact.length()));
    }

    private boolean isQualifiedVideo(OpenListFileInfo file) {
        return file.size() != null && renameService.isMovieFeatureVideo(file.name(), file.size());
    }


    private Set<String> targetNames(String savePath) {
        return openListClient.listFiles(savePath, true).stream()
                .map(OpenListFileInfo::name)
                .collect(HashSet::new, HashSet::add, HashSet::addAll);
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

    private BusinessException mapDirectoryPrepareException(OpenListDirectoryPrepareException exception) {
        if (exception.getReason() == OpenListDirectoryPrepareException.Reason.ROOT_NOT_FOUND) {
            return serviceUnavailable("OpenList Adult 基础路径不存在");
        }
        return badRequest("OpenList Adult 目标路径无效");
    }

    private void safeDeleteOpenListTask(String taskId, String openListTaskId) {
        try {
            openListClient.deleteOfflineTask(openListTaskId);
        } catch (RuntimeException exception) {
            writeLog(taskId, "WARN", "downloading", "删除 OpenList 离线任务记录失败，继续后续整理", openListTaskId);
        }
    }


    private void updateStatus(String taskId, String status, String stage, String errorMessage) {
        LambdaUpdateWrapper<AdultMagnetIngestTask> updateWrapper = new LambdaUpdateWrapper<AdultMagnetIngestTask>()
                .eq(AdultMagnetIngestTask::getId, taskId)
                .set(AdultMagnetIngestTask::getStatus, status)
                .set(AdultMagnetIngestTask::getStage, stage);
        if (errorMessage != null) {
            updateWrapper.set(AdultMagnetIngestTask::getErrorMessage, truncate(errorMessage, 1000));
        }
        taskMapper.update(updateWrapper);
    }

    private void updateCounts(
            String taskId,
            int submittedCount,
            int succeededCount,
            int failedCount,
            int keptCount,
            int deletedCount,
            String openListTaskIds
    ) {
        LambdaUpdateWrapper<AdultMagnetIngestTask> updateWrapper = new LambdaUpdateWrapper<AdultMagnetIngestTask>()
                .eq(AdultMagnetIngestTask::getId, taskId)
                .set(AdultMagnetIngestTask::getSubmittedCount, submittedCount)
                .set(AdultMagnetIngestTask::getSucceededCount, succeededCount)
                .set(AdultMagnetIngestTask::getFailedCount, failedCount)
                .set(AdultMagnetIngestTask::getKeptCount, keptCount)
                .set(AdultMagnetIngestTask::getDeletedCount, deletedCount);
        if (openListTaskIds != null) {
            updateWrapper.set(AdultMagnetIngestTask::getOpenlistTaskIds, openListTaskIds);
        }
        taskMapper.update(updateWrapper);
    }

    private void incrementFailed(String taskId) {
        synchronized (countLock) {
            AdultMagnetIngestTask task = getExistingTask(taskId);
            updateCounts(
                    taskId,
                    safeInt(task.getSubmittedCount()),
                    safeInt(task.getSucceededCount()),
                    safeInt(task.getFailedCount()) + 1,
                    safeInt(task.getKeptCount()),
                    safeInt(task.getDeletedCount()),
                    null
            );
        }
    }

    private void incrementSucceeded(String taskId, AdultOrganizeResult result) {
        synchronized (countLock) {
            AdultMagnetIngestTask task = getExistingTask(taskId);
            updateCounts(
                    taskId,
                    safeInt(task.getSubmittedCount()),
                    safeInt(task.getSucceededCount()) + 1,
                    safeInt(task.getFailedCount()),
                    safeInt(task.getKeptCount()) + result.keptCount(),
                    safeInt(task.getDeletedCount()) + result.deletedCount(),
                    null
            );
        }
    }

    private void markFinished(String taskId, String status, String stage, String errorMessage) {
        String existingError = getExistingTask(taskId).getErrorMessage();
        if (existingError != null && (existingError.contains("OFFLINE_UNRESOLVED")
                || existingError.startsWith("[DOWNLOAD_TIMEOUT]"))) errorMessage = existingError;
        writeLog(
                taskId,
                TERMINAL_STATUSES.contains(status) && "FAILED".equals(status) ? "ERROR" : "INFO",
                stage,
                "Adult 批量任务结束",
                "status=" + status + (errorMessage == null ? "" : ", message=" + errorMessage)
        );
        LambdaUpdateWrapper<AdultMagnetIngestTask> updateWrapper = new LambdaUpdateWrapper<AdultMagnetIngestTask>()
                .eq(AdultMagnetIngestTask::getId, taskId)
                .set(AdultMagnetIngestTask::getStatus, status)
                .set(AdultMagnetIngestTask::getStage, stage)
                .set(AdultMagnetIngestTask::getFinishedAt, LocalDateTime.now());
        if (errorMessage != null) {
            updateWrapper.set(AdultMagnetIngestTask::getErrorMessage, truncate(errorMessage, 1000));
        }
        if (taskMapper.update(updateWrapper) != 1) {
            throw new IllegalStateException("Adult 任务终态未保存");
        }
    }

    private void refreshAutoSymlink(String taskId, String stage) {
        try {
            writeLog(taskId, "INFO", stage, "正在触发 AutoSymlink 刷新", null);
            AutoSymlinkRefreshService.RefreshOutcome outcome = autoSymlinkRefreshService.refreshForPath("ADULT", getExistingTask(taskId).getTargetPath());
            writeAutoSymlinkOutcome(taskId, stage, outcome);
        } catch (Exception exception) {
            log.warn("Adult AutoSymlink refresh logging failed taskId={}", taskId, exception);
            try {
                writeLog(taskId, "WARN", stage, "AutoSymlink 刷新任务提交失败，已跳过", null);
            } catch (Exception logException) {
                log.warn("Adult AutoSymlink refresh task log write failed taskId={}", taskId, logException);
            }
        }
    }

    private void writeAutoSymlinkOutcome(
            String taskId,
            String stage,
            AutoSymlinkRefreshService.RefreshOutcome outcome
    ) {
        String level = outcome.status() == AutoSymlinkRefreshService.Status.SUBMITTED ? "INFO" : "WARN";
        writeLog(taskId, level, stage, outcome.message(), outcome.detail());
    }

    private void writeLog(String taskId, String level, String stage, String message, String detail) {
        AdultMagnetIngestTaskLog taskLog = new AdultMagnetIngestTaskLog();
        taskLog.setTaskId(taskId);
        taskLog.setLevel(level);
        taskLog.setStage(stage);
        taskLog.setMessage(truncate(message, 1000));
        taskLog.setDetail(detail);
        taskLogMapper.insert(taskLog);
    }

    private AdultMagnetIngestTask getExistingTask(String taskId) {
        AdultMagnetIngestTask task = taskMapper.selectById(taskId);
        if (task == null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "任务不存在", HttpStatus.NOT_FOUND);
        }
        return task;
    }

    private AdultMagnetIngestTaskResponse toResponse(AdultMagnetIngestTask task) {
        return new AdultMagnetIngestTaskResponse(
                task.getId(),
                task.getCreatedByUserId(),
                task.getCategory(),
                task.getStatus(),
                task.getStage(),
                task.getDateFolder(),
                task.getTargetPath(),
                safeInt(task.getMagnetCount()),
                safeInt(task.getSubmittedCount()),
                safeInt(task.getSucceededCount()),
                safeInt(task.getFailedCount()),
                safeInt(task.getDuplicateCount()),
                safeInt(task.getKeptCount()),
                safeInt(task.getDeletedCount()),
                task.getErrorMessage(),
                parseFailedMagnets(task.getFailedMagnetsJson()),
                task.getCreatedAt(),
                task.getUpdatedAt(),
                task.getFinishedAt()
        );
    }

    private List<AdultMagnetFailureResponse> parseFailedMagnets(String json) {
        if (!StringUtils.hasText(json)) {
            return List.of();
        }
        try {
            return objectMapper.readValue(
                    json,
                    objectMapper.getTypeFactory().constructCollectionType(List.class, AdultMagnetFailureResponse.class)
            );
        } catch (JsonProcessingException exception) {
            log.warn("Failed to parse Adult failed magnets json", exception);
            return List.of();
        }
    }

    private AdultMagnetIngestTaskLogResponse toLogResponse(AdultMagnetIngestTaskLog taskLog) {
        return new AdultMagnetIngestTaskLogResponse(
                taskLog.getId(),
                taskLog.getTaskId(),
                taskLog.getLevel(),
                taskLog.getStage(),
                taskLog.getMessage(),
                taskLog.getDetail(),
                taskLog.getCreatedAt()
        );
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

    private int safeInt(Integer value) {
        return value == null ? 0 : value;
    }

    private String safeMessage(Exception exception) {
        String message = exception.getMessage();
        return StringUtils.hasText(message) ? message : exception.getClass().getSimpleName();
    }

    private String truncate(String value, int maxLength) {
        if (value == null || value.length() <= maxLength) {
            return value;
        }
        return value.substring(0, maxLength);
    }

    private BusinessException badRequest(String message) {
        return new BusinessException(ErrorCode.BAD_REQUEST, message);
    }

    private BusinessException serviceUnavailable(String message) {
        return new BusinessException(ErrorCode.INTERNAL_ERROR, message, HttpStatus.SERVICE_UNAVAILABLE);
    }


    private record AdultTaskPlan(
            String category,
            String rootPath,
            String dateFolder,
            String targetPath,
            List<AdultMagnetItem> items,
            int duplicateCount
    ) {
    }

    private record AdultOrganizeResult(
            int keptCount,
            int deletedCount,
            int promotedCount,
            int skippedDuplicateCount,
            int removedDuplicateDirectoryCount
    ) {
    }

    private record AdultPreparedItem(
            int keptCount,
            int deletedCount,
            int removedDuplicateDirectoryCount,
            List<String> duplicateTopLevelNames
    ) {
        private AdultPreparedItem {
            duplicateTopLevelNames = List.copyOf(duplicateTopLevelNames);
        }
    }

    private record AdultPromotionDecision(
            AdultMagnetItem item,
            List<String> promoteNames,
            int skippedDuplicateCount,
            List<StrmDeliveryService.Video> videos
    ) {
        private AdultPromotionDecision {
            promoteNames = List.copyOf(promoteNames);
            videos = List.copyOf(videos);
        }
    }

    private record AdultPromotionBatch(
            LibraryOrganizationPlan plan,
            List<AdultPromotionDecision> decisions
    ) {
        private AdultPromotionBatch {
            decisions = List.copyOf(decisions);
        }
    }

    private record AdultDuplicateCleanupResult(
            int removedDirectoryCount,
            int keptQualifiedVideoCount,
            List<String> duplicateTopLevelNames
    ) {
    }

    private static class AdultMagnetItem {
        private final int index;
        private final String magnet;
        private final String magnetHash;
        private final String targetPath;
        private final String tempPath;
        private Set<String> batchTempPaths = Set.of();
        private volatile String openListTaskId;
        private volatile Instant submittedAt;
        private volatile boolean submitted;
        private volatile boolean organizing;
        private volatile boolean succeeded;
        private volatile boolean failed;
        private volatile AdultPreparedItem preparedItem;
        private volatile List<StrmDeliveryService.Video> publishedVideos = List.of();

        AdultMagnetItem(int index, String magnet, String magnetHash, String targetPath, String tempPath) {
            this.index = index;
            this.magnet = magnet;
            this.magnetHash = magnetHash;
            this.targetPath = targetPath;
            this.tempPath = tempPath;
        }

        int index() {
            return index;
        }

        String magnet() {
            return magnet;
        }

        String magnetHash() {
            return magnetHash;
        }

        String targetPath() {
            return targetPath;
        }

        String tempPath() {
            return tempPath;
        }

        String openListTaskId() {
            return openListTaskId;
        }

        Instant submittedAt() {
            return submittedAt;
        }

        boolean submitted() {
            return submitted;
        }

        boolean pending() {
            return submitted && !organizing && !succeeded && !failed;
        }

        boolean failed() {
            return failed;
        }

        boolean preparedForPromotion() {
            return preparedItem != null && !succeeded && !failed;
        }

        AdultPreparedItem preparedItem() {
            return preparedItem;
        }

        void markSubmitted(String openListTaskId) {
            this.openListTaskId = openListTaskId;
            this.submittedAt = Instant.now();
            this.submitted = true;
        }

        void markOrganizing() {
            this.organizing = true;
        }

        void markPrepared(AdultPreparedItem preparedItem) {
            this.preparedItem = preparedItem;
        }

        void markSucceeded() {
            this.succeeded = true;
        }

        void markFailed() {
            this.failed = true;
        }
    }

    private static class AdultWorkerThreadFactory implements ThreadFactory {
        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable);
            thread.setName("adult-magnet-ingest-worker");
            thread.setDaemon(true);
            return thread;
        }
    }

}
