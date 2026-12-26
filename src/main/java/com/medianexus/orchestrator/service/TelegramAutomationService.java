package com.medianexus.orchestrator.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.medianexus.orchestrator.integration.clouddrive.TelegramCloudInboxMover.ExpectedVideo;
import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import com.medianexus.orchestrator.dto.telegram.TelegramAutomationContract.BackfillRequest;
import com.medianexus.orchestrator.dto.telegram.TelegramAutomationContract.ChannelConfig;
import com.medianexus.orchestrator.dto.telegram.TelegramAutomationContract.ChannelInput;
import com.medianexus.orchestrator.dto.telegram.TelegramAutomationContract.ChannelRunResponse;
import com.medianexus.orchestrator.dto.telegram.TelegramAutomationContract.ConfigResponse;
import com.medianexus.orchestrator.dto.telegram.TelegramAutomationContract.ConfigUpdateRequest;
import com.medianexus.orchestrator.dto.telegram.TelegramAutomationContract.OverviewResponse;
import com.medianexus.orchestrator.dto.telegram.TelegramAutomationContract.ResolvedSourceResponse;
import com.medianexus.orchestrator.dto.telegram.TelegramAutomationContract.RunListResponse;
import com.medianexus.orchestrator.dto.telegram.TelegramAutomationContract.RunProgressResponse;
import com.medianexus.orchestrator.dto.telegram.TelegramAutomationContract.RunResponse;
import com.medianexus.orchestrator.integration.clouddrive.TelegramCloudInboxMover;
import com.medianexus.orchestrator.integration.telegram.TelegramWorkerClient;
import com.medianexus.orchestrator.integration.telegram.TelegramWorkerClientException;
import com.medianexus.orchestrator.mapper.SystemSettingMapper;
import com.medianexus.orchestrator.mapper.TelegramAutomationRunMapper;
import com.medianexus.orchestrator.model.TelegramAutomationRun;
import com.medianexus.orchestrator.model.User;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

@Service
public class TelegramAutomationService {

    private static final Logger log = LoggerFactory.getLogger(TelegramAutomationService.class);
    private static final String CONFIG_KEY = "telegram_automation_config";
    private static final String TIMEZONE = "Asia/Shanghai";
    private static final String SCHEDULE_TIME = "00:00";
    private static final Duration RETRY_INTERVAL = Duration.ofMinutes(15);
    private static final int MAX_ATTEMPTS = 3;

    private final AuthService authService;
    private final SystemSettingMapper settingMapper;
    private final TelegramAutomationRunMapper runMapper;
    private final TelegramWorkerClient workerClient;
    private final Optional<TelegramCloudInboxMover> cloudInboxMover;
    private final AutoSymlinkRefreshService autoSymlinkRefreshService;
    private final ObjectMapper objectMapper;
    private final TelegramForwardScoreSync forwardScores;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "telegram-automation-worker");
        thread.setDaemon(true);
        return thread;
    });
    private final ReentrantLock runCreationLock = new ReentrantLock();
    private final Map<String, ActiveWorkerRequest> activeWorkerRequests = new ConcurrentHashMap<>();
    private volatile boolean tablesReady;

    public TelegramAutomationService(
            AuthService authService,
            SystemSettingMapper settingMapper,
            TelegramAutomationRunMapper runMapper,
            TelegramWorkerClient workerClient,
            Optional<TelegramCloudInboxMover> cloudInboxMover,
            AutoSymlinkRefreshService autoSymlinkRefreshService,
            ObjectMapper objectMapper,
            TelegramForwardScoreSync forwardScores
    ) {
        this.authService = authService;
        this.settingMapper = settingMapper;
        this.runMapper = runMapper;
        this.workerClient = workerClient;
        this.cloudInboxMover = cloudInboxMover;
        this.autoSymlinkRefreshService = autoSymlinkRefreshService;
        this.objectMapper = objectMapper;
        this.forwardScores = forwardScores;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void markUnfinishedRunsInterrupted() {
        ensureTablesReady();
        runMapper.update(null, new LambdaUpdateWrapper<TelegramAutomationRun>()
                .eq(TelegramAutomationRun::getStatus, "RUNNING")
                .set(TelegramAutomationRun::getStatus, "INTERRUPTED")
                .set(TelegramAutomationRun::getStage, "INTERRUPTED")
                .set(TelegramAutomationRun::getErrorMessage, "服务重启，Telegram 自动化运行已中断")
                .set(TelegramAutomationRun::getFinishedAt, LocalDateTime.now()));
    }

    @Scheduled(cron = "0 0 0 * * *", zone = TIMEZONE)
    public void runDaily() {
        ConfigResponse config = loadConfig();
        if (!config.enabled()) {
            return;
        }
        try {
            startScheduledFollowRun(config);
        } catch (BusinessException exception) {
            log.info("Telegram scheduled run skipped: {}", exception.getMessage());
        }
    }

    public OverviewResponse overview() {
        authService.requireAdminUser();
        ensureTablesReady();
        TelegramAutomationRun latest = runMapper.selectOne(new LambdaQueryWrapper<TelegramAutomationRun>()
                .orderByDesc(TelegramAutomationRun::getStartedAt)
                .last("LIMIT 1"));
        TelegramAutomationRun current = currentRun();
        boolean available = false;
        boolean authorized = false;
        String version = null;
        try {
            JsonNode health = workerClient.health();
            available = "ok".equals(health.path("status").asText());
            authorized = health.path("authorized").asBoolean(false);
            version = health.path("workerVersion").asText(null);
        } catch (TelegramWorkerClientException exception) {
            log.debug("Telegram Worker health check failed: {}", exception.getMessage());
        }
        return new OverviewResponse(
                loadConfig(), available, authorized, version,
                latest == null ? null : toResponse(latest, false),
                current == null ? null : toResponse(current, false)
        );
    }

    public ResolvedSourceResponse resolveSource(String sourceRef) {
        authService.requireAdminUser();
        return resolveSourceWithoutAuthorization(sourceRef);
    }

    public ConfigResponse updateConfig(ConfigUpdateRequest request) {
        authService.requireAdminUser();
        ensureTablesReady();
        Map<String, ChannelConfig> existingById = new HashMap<>();
        for (ChannelConfig channel : loadConfig().channels()) {
            existingById.put(channel.id(), channel);
        }
        List<ChannelConfig> channels = new ArrayList<>();
        Set<Long> sourceIds = new HashSet<>();
        for (ChannelInput input : request.channels()) {
            ChannelConfig existing = existingById.get(input.id());
            ResolvedSourceResponse resolved = existing != null
                    && String.valueOf(existing.sourceId()).equals(input.sourceRef().trim())
                    ? new ResolvedSourceResponse(
                            existing.sourceId(), existing.sourceTitle(), existing.sourceUsername(), existing.forwardsRestricted()
                    )
                    : resolveSourceWithoutAuthorization(input.sourceRef());
            if (!sourceIds.add(resolved.sourceId())) {
                throw badRequest("频道重复：" + displaySource(resolved));
            }
            channels.add(new ChannelConfig(
                    StringUtils.hasText(input.id()) ? input.id().trim() : UUID.randomUUID().toString(),
                    resolved.sourceId(), resolved.title(), resolved.username(), resolved.forwardsRestricted(), input.enabled(),
                    input.percentile(), input.resourceMode(), input.minVideoDuration(),
                    input.minViews(), input.minForwards(), input.minAgeHours(),
                    normalizeDays(input.runWeekdays(), 1, 7), normalizeDays(input.runMonthDays(), 1, 31)
            ));
        }
        if (request.enabled() && channels.stream().noneMatch(ChannelConfig::enabled)) {
            throw badRequest("启用每日追更前至少需要启用一个频道");
        }
        ConfigResponse config = new ConfigResponse(
                request.enabled(), request.target().trim(), SCHEDULE_TIME, TIMEZONE, List.copyOf(channels)
        );
        settingMapper.upsertSetting(CONFIG_KEY, writeJson(config));
        return config;
    }

    public RunResponse requestFollowDryRun() {
        User admin = authService.requireAdminUser();
        ConfigResponse config = loadConfig();
        List<ChannelConfig> channels = enabledChannels(config);
        TelegramAutomationRun run = createRun("MANUAL", admin.getId(), "FOLLOW_DRY_RUN", channels.size());
        executor.submit(() -> executeFollowDryRun(run, config, channels));
        return toResponse(run, true);
    }

    public RunResponse requestFollowExecution() {
        User admin = authService.requireAdminUser();
        ConfigResponse config = loadConfig();
        List<ChannelConfig> channels = enabledChannels(config);
        Map<Long, String> reusable = latestDryRunRequests("FOLLOW_DRY_RUN");
        TelegramAutomationRun run = createRun("MANUAL", admin.getId(), "FOLLOW", channels.size());
        executor.submit(() -> executeFollow(run, config, channels, reusable));
        return toResponse(run, true);
    }

    public RunResponse requestBackfillDryRun(String channelId, BackfillRequest request) {
        User admin = authService.requireAdminUser();
        ConfigResponse config = loadConfig();
        ChannelConfig channel = channel(config, channelId);
        TelegramAutomationRun run = createRun("MANUAL", admin.getId(), "BACKFILL_DRY_RUN", 1);
        executor.submit(() -> executeBackfillDryRun(run, config, channel, request));
        return toResponse(run, true);
    }

    public RunResponse requestBackfillExecution(String channelId, BackfillRequest request) {
        User admin = authService.requireAdminUser();
        ConfigResponse config = loadConfig();
        ChannelConfig channel = channel(config, channelId);
        String reusable = latestDryRunRequests("BACKFILL_DRY_RUN").get(channel.sourceId());
        String mode = Boolean.TRUE.equals(request.forceResend()) ? "BACKFILL_FORCE" : "BACKFILL";
        TelegramAutomationRun run = createRun("MANUAL", admin.getId(), mode, 1);
        executor.submit(() -> executeBackfill(run, config, channel, request, reusable));
        return toResponse(run, true);
    }

    public RunListResponse listRuns(Integer page, Integer pageSize) {
        authService.requireAdminUser();
        ensureTablesReady();
        int normalizedPage = page == null ? 1 : Math.max(1, page);
        int normalizedPageSize = pageSize == null ? 20 : Math.min(50, Math.max(1, pageSize));
        int total = Math.toIntExact(runMapper.selectCount(null));
        int offset = (normalizedPage - 1) * normalizedPageSize;
        List<RunResponse> items = runMapper.selectList(new LambdaQueryWrapper<TelegramAutomationRun>()
                        .orderByDesc(TelegramAutomationRun::getStartedAt)
                        .last("LIMIT " + normalizedPageSize + " OFFSET " + offset))
                .stream().map(run -> toResponse(run, false)).toList();
        return new RunListResponse(items, total, normalizedPage, normalizedPageSize);
    }

    public RunResponse getRun(String runId) {
        authService.requireAdminUser();
        ensureTablesReady();
        TelegramAutomationRun run = runMapper.selectById(runId);
        if (run == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "Telegram 自动化运行记录不存在", HttpStatus.NOT_FOUND);
        }
        return toResponse(run, true);
    }

    public RunResponse requestInboxCheck() {
        User admin = authService.requireAdminUser();
        ConfigResponse config = loadConfig();
        TelegramAutomationRun run = createRun("MANUAL", admin.getId(), "INBOX", 0);
        executor.submit(() -> executeFollow(run, config, List.of(), Map.of()));
        return toResponse(run, true);
    }

    private void startScheduledFollowRun(ConfigResponse config) {
        List<ChannelConfig> channels = config.channels().stream().filter(ChannelConfig::enabled).filter(this::matchesSchedule).toList();
        TelegramAutomationRun run = createRun("SCHEDULED", null, "FOLLOW", channels.size());
        executor.submit(() -> executeFollow(run, config, channels, Map.of()));
    }

    private TelegramAutomationRun createRun(
            String triggerType,
            Long userId,
            String executionMode,
            int channelCount
    ) {
        ensureTablesReady();
        runCreationLock.lock();
        try {
            if (currentRun() != null) {
                throw new BusinessException(ErrorCode.BAD_REQUEST, "已有 Telegram 自动化任务正在运行");
            }
            TelegramAutomationRun run = new TelegramAutomationRun();
            run.setId(UUID.randomUUID().toString());
            run.setTriggerType(triggerType);
            run.setTriggeredByUserId(userId);
            run.setExecutionMode(executionMode);
            run.setStatus("RUNNING");
            run.setStage("QUEUED");
            run.setChannelCount(channelCount);
            run.setSucceededChannelCount(0);
            run.setFailedChannelCount(0);
            run.setSelectedResourceCount(0);
            run.setDuplicateResourceCount(0);
            run.setForwardedResourceCount(0);
            run.setForwardedMessageCount(0);
            run.setResultJson("[]");
            run.setStartedAt(LocalDateTime.now());
            run.setCreatedAt(LocalDateTime.now());
            runMapper.insert(run);
            return run;
        } finally {
            runCreationLock.unlock();
        }
    }

    private void executeFollowDryRun(
            TelegramAutomationRun run,
            ConfigResponse config,
            List<ChannelConfig> channels
    ) {
        List<ChannelRunResponse> results = new ArrayList<>();
        run.setStage("FORWARDING_CHANNELS");
        persist(run, results);
        for (ChannelConfig channel : channels) {
            String requestId = run.getId() + ":" + channel.id() + ":FOLLOW";
            ObjectNode body = followBody(config.target(), channel, requestId);
            body.put("dryRun", true);
            results.add(channelResult(channel,
                    callWorker(run, channel, requestId, () -> workerClient.forwardUnread(body))));
            persist(run, results);
        }
        finish(run, results);
    }

    private void executeFollow(
            TelegramAutomationRun run,
            ConfigResponse config,
            List<ChannelConfig> channels,
            Map<Long, String> reusableRequests
    ) {
        List<ChannelRunResponse> results = new ArrayList<>();
        try {
            initializeMediaDelivery(run);
            run.setStage("FORWARDING_CHANNELS");
            persist(run, results);
            for (ChannelConfig channel : channels) {
                String requestId = run.getId() + ":" + channel.id() + ":FOLLOW";
                ObjectNode body = followBody(config.target(), channel, requestId);
                body.put("dryRun", false);
                putIfText(body, "reuseRequestId", reusableRequests.get(channel.sourceId()));
                results.add(channelResult(channel,
                        callWorker(run, channel, requestId, () -> workerClient.forwardUnread(body))));
                persist(run, results);
            }
            recordForwardScores(run, results);
            try {
                completeMediaDelivery(run, results);
            } finally {
                attachScorePaths(run);
            }
            finish(run, results);
        } catch (RuntimeException exception) {
            failMediaDelivery(run, results, exception);
        }
    }

    private void executeBackfillDryRun(
            TelegramAutomationRun run,
            ConfigResponse config,
            ChannelConfig channel,
            BackfillRequest request
    ) {
        List<ChannelRunResponse> results = new ArrayList<>();
        run.setStage("BACKFILLING_CHANNEL");
        persist(run, results);
        String requestId = run.getId() + ":" + channel.id() + ":BACKFILL";
        ObjectNode body = backfillBody(config.target(), channel, request, requestId);
        body.put("dryRun", true);
        results.add(channelResult(channel,
                callWorker(run, channel, requestId, () -> workerClient.backfill(body))));
        finish(run, results);
    }

    private void executeBackfill(
            TelegramAutomationRun run,
            ConfigResponse config,
            ChannelConfig channel,
            BackfillRequest request,
            String reusableRequest
    ) {
        List<ChannelRunResponse> results = new ArrayList<>();
        try {
            initializeMediaDelivery(run);
            run.setStage("BACKFILLING_CHANNEL");
            persist(run, results);
            String requestId = run.getId() + ":" + channel.id() + ":BACKFILL";
            ObjectNode body = backfillBody(config.target(), channel, request, requestId);
            body.put("dryRun", false);
            putIfText(body, "reuseRequestId", reusableRequest);
            results.add(channelResult(channel,
                    callWorker(run, channel, requestId, () -> workerClient.backfill(body))));
            persist(run, results);
            recordForwardScores(run, results);
            try {
                completeMediaDelivery(run, results);
            } finally {
                attachScorePaths(run);
            }
            finish(run, results);
        } catch (RuntimeException exception) {
            failMediaDelivery(run, results, exception);
        }
    }

    private void initializeMediaDelivery(TelegramAutomationRun run) {
        ObjectNode report = objectMapper.createObjectNode();
        ArrayNode pending = report.putArray("pending_files");
        ArrayNode directories = report.putArray("refresh_directories");
        // The latest persisted inbox report carries unresolved metadata across days and service restarts.
        TelegramAutomationRun previous = runMapper.selectOne(new LambdaQueryWrapper<TelegramAutomationRun>()
                .ne(TelegramAutomationRun::getId, run.getId())
                .like(TelegramAutomationRun::getResultJson, "\"pending_files\"")
                .orderByDesc(TelegramAutomationRun::getStartedAt).last("LIMIT 1"));
        if (previous != null) {
            JsonNode previousReport = readMediaDelivery(previous.getResultJson());
            if (previousReport != null) {
                previousReport.path("pending_files").forEach(file -> pending.add(file.deepCopy()));
                if (previousReport.has("refresh_directories")) {
                    previousReport.path("refresh_directories").forEach(directories::add);
                } else if (previousReport.path("needs_refresh").asBoolean()) {
                    // 兼容只存布尔标记的旧报告，无法定位目录时也不扩大扫描范围。
                    for (JsonNode file : previousReport.path("files")) {
                        if ("MOVED".equals(file.path("status").asText()))
                            addVideoDirectory(directories, file.path("libraryPath").asText(null));
                    }
                }
                report.put("needs_refresh", !directories.isEmpty());
            }
        }
        report.putArray("files");
        report.putArray("received_keys");
        run.setMediaDelivery(report);
    }

    private void retainForwardedMetadata(TelegramAutomationRun run, List<ChannelRunResponse> results) {
        ObjectNode report = (ObjectNode) run.getMediaDelivery();
        ArrayNode pending = (ArrayNode) report.path("pending_files");
        ArrayNode received = (ArrayNode) report.path("received_keys");
        for (ChannelRunResponse channel : results) {
            if (channel.workerResponse() == null) continue;
            for (JsonNode resource : channel.workerResponse().path("selectedResources")) {
                for (JsonNode file : resource.path("mediaFiles")) {
                    String key = channel.sourceId() + ":" + file.path("messageId").asLong();
                    boolean known = false;
                    for (JsonNode stored : received) if (key.equals(stored.asText())) known = true;
                    if (known) continue;
                    received.add(key);
                    for (JsonNode stored : pending) if (key.equals(stored.path("key").asText())) known = true;
                    if (known) continue;
                    ObjectNode stored = pending.addObject();
                    stored.put("key", key);
                    stored.put("original_name", file.path("filename").asText());
                    stored.put("size", file.path("size").asLong());
                    stored.put("caption", file.path("caption").asText());
                    stored.put("sent_run_id", run.getId());
                    stored.put("status", "WAITING_SAVE");
                    stored.put("note", "本次尚未找到对应已保存文件，后续每日检查继续处理");
                }
            }
        }
    }

    private void completeMediaDelivery(TelegramAutomationRun run, List<ChannelRunResponse> results) {
        ObjectNode report = (ObjectNode) run.getMediaDelivery();
        ArrayNode pending = (ArrayNode) report.path("pending_files");
        ArrayNode files = (ArrayNode) report.path("files");
        report.put("forwarded_message_count", results.stream().mapToInt(ChannelRunResponse::forwardedMessageCount).sum());
        run.setMediaDelivery(report);
        run.setStage("MOVING_PIKPAK_FILES");
        persist(run, results);
        List<ExpectedVideo> videos = new ArrayList<>();
        for (JsonNode file : pending) videos.add(new ExpectedVideo(file.path("key").asText(),
                file.path("original_name").asText(), file.path("size").asLong(), file.path("caption").asText(),
                file.path("saved_name").asText(null)));
        TelegramCloudInboxMover.MoveOutcome outcome = cloudInboxMover().drainInbox(videos, delivery -> {
            files.add(objectMapper.valueToTree(delivery));
            if ("MOVED".equals(delivery.status())) {
                ArrayNode directories = (ArrayNode) report.path("refresh_directories");
                addVideoDirectory(directories, delivery.libraryPath());
                report.put("needs_refresh", !directories.isEmpty());
            }
            for (int index = pending.size() - 1; index >= 0; index--) {
                ObjectNode file = (ObjectNode) pending.get(index);
                if (!file.path("key").asText().equals(delivery.key())) continue;
                if ("MOVED".equals(delivery.status())) pending.remove(index);
                else {
                    file.put("saved_name", delivery.savedName());
                    file.put("status", "PENDING_MOVE");
                    file.put("note", delivery.note());
                }
            }
            // Persist each accepted item so a later failure does not lose recovery metadata.
            persist(run, results);
        });
        report.put("moved_entry_count", outcome.movedEntryCount());
        report.put("moved_file_count", outcome.movedFileCount());
        ArrayNode directories = (ArrayNode) report.path("refresh_directories");
        persist(run, results);
        if (directories.isEmpty()) return;
        run.setStage("REFRESHING_ADULT_AUTOSYMLINK");
        while (!directories.isEmpty()) {
            String directory = directories.remove(0).asText();
            // 提交结果不明时只保留核对线索，不在下一轮自动重放。
            report.put("refresh_in_flight", directory);
            report.put("needs_refresh", !directories.isEmpty());
            persist(run, results);
            var refresh = autoSymlinkRefreshService.refreshTelegramDirectory(directory);
            report.put("as_status", refresh.status().name());
            report.put("as_message", refresh.message());
            if (refresh.status() == AutoSymlinkRefreshService.Status.SKIPPED) {
                directories.add(directory);
                report.put("needs_refresh", true);
            }
            if (refresh.status() != AutoSymlinkRefreshService.Status.FAILED) report.remove("refresh_in_flight");
            if (refresh.status() != AutoSymlinkRefreshService.Status.SUBMITTED)
                throw new IllegalStateException(refresh.message());
        }
    }

    private static void addVideoDirectory(ArrayNode directories, String file) {
        if (!VideoFileExtensions.isVideo(file)) return;
        Path path = Path.of(file);
        if (!path.isAbsolute() || !path.normalize().toString().equals(file)) return;
        Path parent = path.getParent();
        for (JsonNode node : directories) {
            if (parent.startsWith(Path.of(node.asText()))) return;
        }
        for (int i = directories.size() - 1; i >= 0; i--) {
            if (Path.of(directories.get(i).asText()).startsWith(parent)) directories.remove(i);
        }
        directories.add(parent.toString());
    }

    private void recordForwardScores(TelegramAutomationRun run, List<ChannelRunResponse> results) {
        try {
            forwardScores.recordRun(run, results);
        } catch (RuntimeException exception) {
            log.warn("Telegram 转发评分未入账", exception);
        }
    }

    private void attachScorePaths(TelegramAutomationRun run) {
        try {
            forwardScores.attachPaths(run.getMediaDelivery());
        } catch (RuntimeException exception) {
            log.warn("Telegram 转发评分未入账", exception);
        }
    }

    private TelegramCloudInboxMover cloudInboxMover() {
        return cloudInboxMover.orElseThrow(() -> new IllegalStateException("Telegram 文件移动需要启用 CloudDrive2"));
    }

    private void failMediaDelivery(
            TelegramAutomationRun run,
            List<ChannelRunResponse> results,
            RuntimeException exception
    ) {
        boolean forwardingStarted = !results.isEmpty();
        run.setStatus("FAILED");
        run.setStage("MEDIA_DELIVERY_FAILED");
        run.setFinishedAt(LocalDateTime.now());
        run.setErrorMessage((forwardingStarted ? "Telegram 转发完成，但媒体入库失败：" : "媒体入库准备失败：")
                + exception.getMessage());
        persist(run, results);
        log.warn("Telegram media delivery failed runId={}", run.getId(), exception);
    }

    private CallOutcome callWithRetries(Supplier<JsonNode> call) {
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                return new CallOutcome(call.get(), null, attempt);
            } catch (TelegramWorkerClientException exception) {
                if (!exception.isRetryable() || attempt == MAX_ATTEMPTS) {
                    return new CallOutcome(null, exception.getMessage(), attempt);
                }
                long delaySeconds = Math.max(
                        RETRY_INTERVAL.toSeconds(),
                        exception.getRetryAfterSeconds() == null ? 0 : exception.getRetryAfterSeconds()
                );
                log.warn(
                        "Telegram Worker call failed, retrying attempt={}/{} delay={}s reason={}",
                        attempt, MAX_ATTEMPTS, delaySeconds, exception.getMessage()
                );
                try {
                    TimeUnit.SECONDS.sleep(delaySeconds);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return new CallOutcome(null, "Telegram 自动化重试等待被中断", attempt);
                }
            }
        }
        throw new IllegalStateException("unreachable");
    }

    private CallOutcome callWorker(
            TelegramAutomationRun run,
            ChannelConfig channel,
            String requestId,
            Supplier<JsonNode> call
    ) {
        activeWorkerRequests.put(run.getId(), new ActiveWorkerRequest(requestId, channel.sourceTitle()));
        try {
            return callWithRetries(call);
        } finally {
            activeWorkerRequests.remove(run.getId());
        }
    }

    private ChannelRunResponse channelResult(ChannelConfig channel, CallOutcome outcome) {
        JsonNode response = outcome.response();
        return new ChannelRunResponse(
                channel.id(), channel.sourceId(), channel.sourceTitle(),
                response == null ? "FAILED" : "SUCCEEDED", outcome.attemptCount(),
                intValue(response, "selectedResourceCount"),
                intValue(response, "duplicateResourceCount"),
                intValue(response, "forwardedResourceCount"),
                intValue(response, "forwardedMessageCount"),
                response != null && response.path("threshold").isNumber()
                        ? response.path("threshold").asDouble()
                        : null,
                response, outcome.errorMessage()
        );
    }

    private ObjectNode followBody(String target, ChannelConfig channel, String requestId) {
        ObjectNode body = baseBody(target, channel, requestId);
        body.put("percentile", channel.percentile());
        body.put("baselineSize", 100);
        body.put("minAgeHours", channel.minAgeHours());
        body.put("markRead", false);
        return body;
    }

    private ObjectNode backfillBody(
            String target,
            ChannelConfig channel,
            BackfillRequest request,
            String requestId
    ) {
        ObjectNode body = baseBody(target, channel, requestId);
        body.put("topResources", request.topResources());
        body.put("lookbackDays", request.lookbackDays());
        body.put("maxMessages", request.maxMessages());
        body.put("startMode", request.startMode());
        body.put("forceResend", Boolean.TRUE.equals(request.forceResend()));
        return body;
    }

    private ObjectNode baseBody(String target, ChannelConfig channel, String requestId) {
        ObjectNode body = objectMapper.createObjectNode();
        body.put("source", channel.sourceId());
        body.put("target", target);
        body.put("minVideoDuration", channel.minVideoDuration());
        body.put("minViews", channel.minViews());
        body.put("minForwards", channel.minForwards());
        body.put("resourceMode", channel.resourceMode());
        body.put("requestId", requestId);
        return body;
    }

    private void putIfText(ObjectNode body, String field, String value) {
        if (StringUtils.hasText(value)) {
            body.put(field, value);
        }
    }

    private List<ChannelConfig> enabledChannels(ConfigResponse config) {
        List<ChannelConfig> channels = config.channels().stream().filter(ChannelConfig::enabled).toList();
        if (channels.isEmpty()) {
            throw badRequest("没有已启用的 Telegram 频道");
        }
        return channels;
    }

    private boolean matchesSchedule(ChannelConfig channel) {
        LocalDate today = LocalDate.now(java.time.ZoneId.of(TIMEZONE));
        return (channel.runWeekdays() == null || channel.runWeekdays().isEmpty()
                || channel.runWeekdays().contains(today.getDayOfWeek().getValue()))
                && (channel.runMonthDays() == null || channel.runMonthDays().isEmpty()
                || channel.runMonthDays().contains(today.getDayOfMonth()));
    }

    private List<Integer> normalizeDays(List<Integer> values, int min, int max) {
        if (values == null) return List.of();
        return values.stream().filter(value -> value != null && value >= min && value <= max)
                .distinct().sorted().toList();
    }

    private ChannelConfig channel(ConfigResponse config, String channelId) {
        return config.channels().stream()
                .filter(candidate -> candidate.id().equals(channelId))
                .findFirst()
                .orElseThrow(() -> badRequest("Telegram 频道配置不存在"));
    }

    private void finish(TelegramAutomationRun run, List<ChannelRunResponse> results) {
        long succeeded = results.stream().filter(result -> "SUCCEEDED".equals(result.status())).count();
        String status = succeeded == results.size() ? "SUCCEEDED" : succeeded == 0 ? "FAILED" : "PARTIAL_SUCCESS";
        run.setStatus(status);
        run.setStage(status);
        run.setFinishedAt(LocalDateTime.now());
        if (!"SUCCEEDED".equals(status)) {
            run.setErrorMessage(results.stream()
                    .filter(result -> result.errorMessage() != null)
                    .map(result -> result.sourceTitle() + "：" + result.errorMessage())
                    .findFirst().orElse("部分 Telegram 频道处理失败"));
        }
        persist(run, results);
    }

    private void persist(TelegramAutomationRun run, List<ChannelRunResponse> results) {
        if (run.getMediaDelivery() != null) retainForwardedMetadata(run, results);
        run.setSucceededChannelCount((int) results.stream()
                .filter(result -> "SUCCEEDED".equals(result.status())).count());
        run.setFailedChannelCount((int) results.stream()
                .filter(result -> "FAILED".equals(result.status())).count());
        run.setSelectedResourceCount(results.stream().mapToInt(ChannelRunResponse::selectedResourceCount).sum());
        run.setDuplicateResourceCount(results.stream().mapToInt(ChannelRunResponse::duplicateResourceCount).sum());
        run.setForwardedResourceCount(results.stream().mapToInt(ChannelRunResponse::forwardedResourceCount).sum());
        run.setForwardedMessageCount(results.stream().mapToInt(ChannelRunResponse::forwardedMessageCount).sum());
        if (run.getMediaDelivery() == null) run.setResultJson(writeJson(results));
        else {
            ObjectNode envelope = objectMapper.createObjectNode();
            envelope.set("channels", objectMapper.valueToTree(results));
            envelope.set("media_delivery", run.getMediaDelivery());
            run.setResultJson(writeJson(envelope));
        }
        runMapper.updateById(run);
    }

    private ResolvedSourceResponse resolveSourceWithoutAuthorization(String sourceRef) {
        try {
            JsonNode source = workerClient.resolveSource(sourceRef);
            return new ResolvedSourceResponse(
                    source.path("sourceId").asLong(), source.path("title").asText(null),
                    source.path("username").asText(null), source.path("forwardsRestricted").asBoolean(false)
            );
        } catch (TelegramWorkerClientException exception) {
            if (exception.isRetryable()) {
                throw new BusinessException(
                        ErrorCode.SERVICE_UNAVAILABLE,
                        exception.getMessage(),
                        HttpStatus.SERVICE_UNAVAILABLE
                );
            }
            throw badRequest(exception.getMessage());
        }
    }

    private ConfigResponse loadConfig() {
        ensureTablesReady();
        String raw = settingMapper.selectSettingValue(CONFIG_KEY);
        if (!StringUtils.hasText(raw)) {
            return new ConfigResponse(false, "@PikPak_Bot", SCHEDULE_TIME, TIMEZONE, List.of());
        }
        try {
            JsonNode root = objectMapper.readTree(raw);
            List<ChannelConfig> channels = objectMapper.convertValue(
                    root.path("channels"), new TypeReference<List<ChannelConfig>>() { }
            );
            return new ConfigResponse(
                    root.path("enabled").asBoolean(false),
                    root.path("target").asText("@PikPak_Bot"),
                    SCHEDULE_TIME, TIMEZONE, channels == null ? List.of() : channels
            );
        } catch (JsonProcessingException | IllegalArgumentException exception) {
            log.warn("Invalid Telegram automation config, using defaults", exception);
            return new ConfigResponse(false, "@PikPak_Bot", SCHEDULE_TIME, TIMEZONE, List.of());
        }
    }

    private Map<Long, String> latestDryRunRequests(String executionMode) {
        ensureTablesReady();
        TelegramAutomationRun latest = runMapper.selectOne(new LambdaQueryWrapper<TelegramAutomationRun>()
                .orderByDesc(TelegramAutomationRun::getStartedAt)
                .last("LIMIT 1"));
        if (latest == null
                || !"SUCCEEDED".equals(latest.getStatus())
                || !executionMode.equals(latest.getExecutionMode())) {
            return Map.of();
        }
        Map<Long, String> requests = new HashMap<>();
        for (ChannelRunResponse channel : readChannelResults(latest.getResultJson())) {
            JsonNode response = channel.workerResponse();
            String requestId = response == null ? null : response.path("requestId").asText(null);
            if ("SUCCEEDED".equals(channel.status()) && StringUtils.hasText(requestId)) {
                requests.put(channel.sourceId(), requestId);
            }
        }
        return requests;
    }

    private RunProgressResponse progressFor(TelegramAutomationRun run) {
        if (!"RUNNING".equals(run.getStatus())) {
            return null;
        }
        ActiveWorkerRequest active = activeWorkerRequests.get(run.getId());
        if (active == null) {
            return new RunProgressResponse(
                    run.getStage(), null, 0, 0, 0, 0,
                    count(run.getSelectedResourceCount()), 0,
                    count(run.getForwardedResourceCount()), count(run.getForwardedMessageCount())
            );
        }
        try {
            JsonNode progress = workerClient.progress(active.requestId());
            if (progress == null) {
                return new RunProgressResponse(
                        run.getStage(), active.channelTitle(), 0, 0, 0, 0, 0, 0, 0, 0
                );
            }
            return new RunProgressResponse(
                    progress.path("phase").asText(run.getStage()), active.channelTitle(),
                    intValue(progress, "scannedMessages"),
                    intValue(progress, "baselineScannedMessages"),
                    intValue(progress, "discoveredResourceCount"),
                    intValue(progress, "eligibleResourceCount"),
                    intValue(progress, "selectedResourceCount"),
                    intValue(progress, "processedResourceCount"),
                    intValue(progress, "forwardedResourceCount"),
                    intValue(progress, "forwardedMessageCount")
            );
        } catch (TelegramWorkerClientException exception) {
            log.debug("Telegram Worker progress unavailable runId={}: {}", run.getId(), exception.getMessage());
            return new RunProgressResponse(
                    run.getStage(), active.channelTitle(), 0, 0, 0, 0, 0, 0, 0, 0
            );
        }
    }

    private RunResponse toResponse(TelegramAutomationRun run, boolean includeDetails) {
        List<ChannelRunResponse> channels = includeDetails
                ? readChannelResults(run.getResultJson())
                : List.of();
        return new RunResponse(
                run.getId(), run.getTriggerType(), run.getTriggeredByUserId(), run.getExecutionMode(),
                run.getStatus(), run.getStage(), count(run.getChannelCount()),
                count(run.getSucceededChannelCount()), count(run.getFailedChannelCount()),
                count(run.getSelectedResourceCount()), count(run.getDuplicateResourceCount()),
                count(run.getForwardedResourceCount()), count(run.getForwardedMessageCount()),
                run.getErrorMessage(), run.getStartedAt(), run.getFinishedAt(), channels,
                progressFor(run), readMediaDelivery(run.getResultJson())
        );
    }

    private List<ChannelRunResponse> readChannelResults(String value) {
        if (!StringUtils.hasText(value)) {
            return List.of();
        }
        try {
            JsonNode root = objectMapper.readTree(value);
            return objectMapper.convertValue(root.isArray() ? root : root.path("channels"),
                    new TypeReference<List<ChannelRunResponse>>() { });
        } catch (JsonProcessingException exception) {
            log.warn("Invalid Telegram automation run result runJsonLength={}", value.length());
            return List.of();
        }
    }

    private JsonNode readMediaDelivery(String value) {
        if (!StringUtils.hasText(value)) return null;
        try {
            JsonNode root = objectMapper.readTree(value);
            return root.isObject() ? root.get("media_delivery") : null;
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Telegram 入库记录无法读取", exception);
        }
    }

    private TelegramAutomationRun currentRun() {
        return runMapper.selectOne(new LambdaQueryWrapper<TelegramAutomationRun>()
                .eq(TelegramAutomationRun::getStatus, "RUNNING")
                .orderByDesc(TelegramAutomationRun::getStartedAt)
                .last("LIMIT 1"));
    }

    private void ensureTablesReady() {
        if (tablesReady) {
            return;
        }
        synchronized (this) {
            if (!tablesReady) {
                settingMapper.createTableIfNotExists();
                runMapper.createTableIfNotExists();
                tablesReady = true;
            }
        }
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Telegram 自动化数据序列化失败", exception);
        }
    }

    private int intValue(JsonNode node, String field) {
        return node == null ? 0 : node.path(field).asInt(0);
    }

    private int count(Integer value) {
        return value == null ? 0 : value;
    }

    private String displaySource(ResolvedSourceResponse source) {
        return StringUtils.hasText(source.title()) ? source.title() : String.valueOf(source.sourceId());
    }

    private BusinessException badRequest(String message) {
        return new BusinessException(ErrorCode.BAD_REQUEST, message);
    }

    private record CallOutcome(JsonNode response, String errorMessage, int attemptCount) {
    }

    private record ActiveWorkerRequest(String requestId, String channelTitle) {
    }
}
