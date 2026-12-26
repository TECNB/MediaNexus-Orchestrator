package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.config.AutoSymlinkProperties;
import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import com.medianexus.orchestrator.integration.autosymlink.AutoSymlinkClient;
import com.medianexus.orchestrator.integration.autosymlink.AutoSymlinkClientException;
import com.medianexus.orchestrator.service.settings.targets.IngestTargetRegistry;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * Submits configured AutoSymlink refresh tasks after media files are accepted into the library.
 * Refresh failures are reported to callers and must not roll back the completed ingest task.
 */
@Service
public class AutoSymlinkRefreshService {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AdultPlaybackMount adultPlayback;


    private static final Logger log = LoggerFactory.getLogger(AutoSymlinkRefreshService.class);

    private final IngestTargetRegistry targetRegistry;
    private final AutoSymlinkProperties properties;
    private final AutoSymlinkClient autoSymlinkClient;
    private final ObjectMapper objectMapper;

    public AutoSymlinkRefreshService(
            AutoSymlinkProperties properties,
            AutoSymlinkClient autoSymlinkClient,
            ObjectMapper objectMapper,
            IngestTargetRegistry targetRegistry
    ) {
        this.targetRegistry = targetRegistry;
        this.properties = properties;
        this.autoSymlinkClient = autoSymlinkClient;
        this.objectMapper = objectMapper;
    }
    @org.springframework.beans.factory.annotation.Autowired
    private com.medianexus.orchestrator.integration.onboarding.CloudDriveAccountClient cloudDrive;
    @org.springframework.beans.factory.annotation.Autowired
    private com.medianexus.orchestrator.config.CloudDrive2Properties cloudDriveProperties;
    @org.springframework.beans.factory.annotation.Autowired
    private com.medianexus.orchestrator.integration.smartstrm.SmartStrmGeneration smartGeneration;

    public void requireDeliverySources(String category, String savePath, java.util.Map<String, Long> mountedFiles) {
        var binding = targetRegistry.bindingForPath(category, savePath).orElseThrow();
        smartGeneration.requirePublishedSources(binding.asUuid(), mountedFiles);
    }

    /** A durable delivery manifest, not the directory observer, owns completion and notification. */
    public RefreshOutcome submitDeliveryRefresh(String category, String savePath) {
        IngestTargetRegistry.CategoryBinding binding;
        com.fasterxml.jackson.databind.node.ObjectNode body;
        try {
            binding = targetRegistry.bindingForPath(category, savePath).orElseThrow();
            if (!autoSymlinkClient.isSmartStrmEnabled()) return RefreshOutcome.skipped("正式交付需要启用 SmartStrm");
            body = (com.fasterxml.jackson.databind.node.ObjectNode) objectMapper.readTree(binding.asRequestBodyJson());
            String media = body.path("media_dir").asText().replaceAll("/+$", "")
                    + savePath.substring(binding.rootPath().length());
            if (adultPlayback != null && "ADULT".equals(category)) adultPlayback.requireDirectory(media);
            body.put("media_dir", media);
        } catch (RuntimeException | JsonProcessingException unavailable) {
            return RefreshOutcome.skipped("正式源配置不可用，尚未提交生成");
        }
        try {
            smartGeneration.submitPublished(binding.asUuid(), body);
            return RefreshOutcome.submitted("正式交付生成已提交，等待清单验收");
        } catch (AutoSymlinkClientException.NotSubmitted unsent) {
            return RefreshOutcome.skipped("正式交付准备不可用，尚未提交生成");
        } catch (RuntimeException unknown) {
            return RefreshOutcome.failed("正式交付生成结果未知，仅允许核验输出");
        }
    }


    /** Submits the configured movie refresh without changing the completed ingest task. */
    public RefreshOutcome refreshMovie() {
        return refresh("movie", properties.getMovie());
    }

    /** Submits the configured series refresh without changing the completed ingest task. */
    public RefreshOutcome refreshSeries() {
        return refresh("tv", properties.getTv());
    }

    /** Submits the configured anime refresh without changing the completed ingest task. */
    public RefreshOutcome refreshAnime() {
        return refresh("anime", properties.getAnime());
    }

    /** Submits the configured Adult refresh without changing the completed ingest task. */
    public RefreshOutcome refreshAdult() {
        return refresh("adult", properties.getAdult());
    }

    /** Telegram 只允许对已绑定的电报目录发起增量扫描。 */
    public RefreshOutcome refreshTelegramDirectory(String directory) {
        if (!autoSymlinkClient.isSmartStrmEnabled())
            return RefreshOutcome.skipped("电报目录未启用 SmartStrm，未提交刷新");
        var path = java.nio.file.Path.of(directory);
        if (!path.normalize().toString().equals(directory))
            return RefreshOutcome.skipped("电报目录无效，未提交刷新");
        // 搬运回执使用 CloudDrive 路径，绑定查询使用入库路径，两者的前缀可能不同。
        for (String root : targetRegistry.rootsForExistingMedia("ADULT", null)) {
            String cloudRoot = targetRegistry.toCloudDrivePath(root, null, null);
            if (!path.startsWith(java.nio.file.Path.of(cloudRoot, "Other", "电报"))) continue;
            var binding = targetRegistry.bindingForPath("ADULT", root).orElseThrow();
            com.fasterxml.jackson.databind.node.ObjectNode body;
            try {
                body = (com.fasterxml.jackson.databind.node.ObjectNode) objectMapper.readTree(binding.asRequestBodyJson());
                String media = body.path("media_dir").asText().replaceAll("/+$", "")
                        + directory.substring(cloudRoot.length());
                if (adultPlayback != null) adultPlayback.requireDirectory(media);
                body.put("media_dir", media);
            } catch (JsonProcessingException | RuntimeException unavailable) {
                return RefreshOutcome.skipped("电报播放目录或刷新配置不可用，未提交刷新");
            }
            try {
                autoSymlinkClient.submitSyncTask(binding.asUuid(), body);
                return RefreshOutcome.submitted("电报子目录刷新已提交");
            } catch (AutoSymlinkClientException.NotSubmitted unsent) {
                return RefreshOutcome.skipped("SmartStrm 刷新准备失败，未提交刷新");
            } catch (RuntimeException unknown) {
                return RefreshOutcome.failed("电报目录刷新结果未知，请核验输出");
            }
        }
        return RefreshOutcome.skipped("未匹配已登记的电报目录，未提交刷新");
    }

    /** 既有媒体按稳定保存路径选绑定；只有未接管时才沿用全局任务。 */
    public RefreshOutcome refreshForPath(String category, String savePath) {
        var binding = targetRegistry.bindingForPath(category, savePath);
        if (binding.isPresent()) {
            var task = new AutoSymlinkProperties.SyncTask();
            task.setUuid(binding.get().asUuid());
            task.setRequestBodyJson(binding.get().asRequestBodyJson());
            String relative = savePath.substring(binding.get().rootPath().length());
            return refreshMountedPath(category.toLowerCase(java.util.Locale.ROOT), task, relative);
        }
        return switch (category) {
            case "MOVIE" -> refreshMovie();
            case "TV" -> refreshSeries();
            case "ANIME" -> refreshAnime();
            case "ADULT" -> refreshAdult();
            default -> throw new IllegalArgumentException("不支持的媒体类别: " + category);
        };
    }

    /** 上传字幕必须触发单次辅助文件复制，即使任务平时关闭元数据复制。 */
    public RefreshOutcome refreshAfterSubtitleUpload(String category, String savePath) {
        if (!autoSymlinkClient.isSmartStrmEnabled()) return refreshForPath(category, savePath);
        var binding = targetRegistry.bindingForPath(category, savePath)
                .orElseThrow(() -> new IllegalStateException("SmartStrm 字幕刷新需要登记的目标绑定"));
        try {
            var body = (com.fasterxml.jackson.databind.node.ObjectNode) objectMapper.readTree(binding.asRequestBodyJson());
            String relative = savePath.substring(binding.rootPath().length());
            String media = body.path("media_dir").asText().replaceAll("/+$", "") + relative;
            if (cloudDriveProperties != null && cloudDriveProperties.isOrganizationEnabled())
                cloudDrive.refreshMountedDirectory(cloudDriveProperties, media);
            body.put("media_dir", media).put("metadata_copyer", true).put("metadata_ext", ".ass,.srt,.sup");
            autoSymlinkClient.submitSyncTask(binding.asUuid(), body);
            return new RefreshOutcome(Status.SUBMITTED, "SmartStrm 字幕刷新任务已提交", null);
        } catch (JsonProcessingException invalid) {
            return RefreshOutcome.skipped("SmartStrm 字幕刷新配置无效，未提交");
        } catch (RuntimeException unavailable) {
            return RefreshOutcome.failed("SmartStrm 字幕刷新未确认，未重复提交");
        }
    }

    /** One POST only. FAILED means outcome unknown; SKIPPED proves no POST was issued. */
    public RefreshOutcome submitOrganizationRefresh(String category, String savePath) {
        var binding = targetRegistry.bindingForPath(category, savePath)
                .orElseThrow(() -> new IllegalStateException("持久整理刷新需要登记的目标绑定"));
        var task = new AutoSymlinkProperties.SyncTask();
        task.setUuid(binding.asUuid());
        task.setRequestBodyJson(binding.asRequestBodyJson());
        if (incompleteConfigurationMessage(category, task) != null) return RefreshOutcome.skipped("刷新配置不完整，未提交");
        JsonNode body;
        try {
            body = objectMapper.readTree(task.getRequestBodyJson());
            if (!body.isObject()) return RefreshOutcome.skipped("刷新配置无效，未提交");
            String relative = savePath.substring(binding.rootPath().length());
            String media = body.path("media_dir").asText("");
            if (!media.startsWith("/") || java.util.Arrays.stream(relative.split("/")).anyMatch(p -> p.equals("..")))
                return RefreshOutcome.skipped("播放路径无效，未提交");
            cloudDrive.refreshMountedDirectory(cloudDriveProperties, media.replaceAll("/+$", "") + relative);
            if (autoSymlinkClient.isSmartStrmEnabled()) {
                ((com.fasterxml.jackson.databind.node.ObjectNode) body).put("media_dir", media.replaceAll("/+$", "") + relative);
                if ("MOVIE".equals(category)) ((com.fasterxml.jackson.databind.node.ObjectNode) body)
                        .put("media_exclude_regex", MovieSeriesFileRenameService.MOVIE_SAMPLE_FILE_REGEX);
            }
        } catch (RuntimeException | JsonProcessingException unavailable) {
            return RefreshOutcome.skipped("刷新准备不可用，未提交");
        }
        try {
            autoSymlinkClient.submitSyncTask(task.getUuid(), body);
            return RefreshOutcome.submitted("持久整理刷新已提交");
        } catch (AutoSymlinkClientException.NotSubmitted notSubmitted) {
            return RefreshOutcome.skipped("刷新准备不可用，未提交");
        } catch (RuntimeException unknown) {
            return RefreshOutcome.failed("刷新结果未知，仅允许观察");
        }
    }

    /** 手动指定稳定目标 ID；不通过当前默认或任意服务器路径选择目标。 */
    public RefreshOutcome refreshForTarget(String category, String targetId) {
        for (String root : targetRegistry.rootsForExistingMedia(category, null)) {
            var binding = targetRegistry.bindingForPath(category, root);
            if (binding.isPresent() && binding.get().targetId().equals(targetId)) {
                return refreshForPath(category, root);
            }
        }
        throw new BusinessException(ErrorCode.CONFLICT,
                "下载目标未关联此类别的 AutoSymlink 任务", HttpStatus.CONFLICT);
    }

    private RefreshOutcome refreshMountedPath(String taskKey, AutoSymlinkProperties.SyncTask task, String relative) {
        if (adultPlayback != null && "adult".equals(taskKey)) {
            try {
                if (!autoSymlinkClient.isSmartStrmEnabled()) return RefreshOutcome.skipped("Adult 播放需要 SmartSTRM");
                String media = objectMapper.readTree(task.getRequestBodyJson()).path("media_dir").asText();
                adultPlayback.requireDirectory(media.replaceAll("/+$", "") + relative);
            } catch (RuntimeException | JsonProcessingException unavailable) {
                return RefreshOutcome.skipped("Adult 只读挂载不可用，未提交刷新");
            }
        } else if (cloudDriveProperties != null && cloudDriveProperties.isOrganizationEnabled()) {
            try {
                JsonNode body = objectMapper.readTree(task.getRequestBodyJson());
                String mediaDirectory = body.path("media_dir").asText("");
                if (!mediaDirectory.startsWith("/") || java.util.Arrays.stream(relative.split("/")).anyMatch(part -> part.equals("..")))
                    return RefreshOutcome.failed("播放目录配置无效，未提交刷新");
                cloudDrive.refreshMountedDirectory(cloudDriveProperties, mediaDirectory.replaceAll("/+$", "") + relative);
            } catch (RuntimeException | JsonProcessingException failure) {
                log.warn("Playback directory refresh unavailable taskKey={}", taskKey);
                return RefreshOutcome.failed("播放挂载目录刷新失败，尚未提交 AutoSymlink 刷新");
            }
        }
        if (autoSymlinkClient.isSmartStrmEnabled()) {
            try {
                JsonNode body = objectMapper.readTree(task.getRequestBodyJson());
                if (!body.isObject() || !body.path("media_dir").asText().startsWith("/")
                        || java.util.Arrays.stream(relative.split("/")).anyMatch(part -> part.equals("..") || part.equals(".")))
                    return RefreshOutcome.skipped("播放路径无效，未提交");
                ((com.fasterxml.jackson.databind.node.ObjectNode) body).put("media_dir", body.path("media_dir").asText().replaceAll("/+$", "") + relative);
                autoSymlinkClient.submitSyncTask(task.getUuid(), body);
                return new RefreshOutcome(Status.SUBMITTED, "SmartStrm 刷新任务已提交", "SmartStrm 子目录刷新已提交");
            } catch (JsonProcessingException invalid) {
                return RefreshOutcome.skipped("刷新配置无效，未提交");
            } catch (AutoSymlinkClientException.NotSubmitted unsent) {
                return RefreshOutcome.skipped("SmartStrm 刷新准备失败，未提交");
            } catch (AutoSymlinkClientException unknown) {
                return RefreshOutcome.failed("SmartStrm 刷新结果未知，未重复提交");
            }
        }
        return refresh(taskKey, task);
    }

    private RefreshOutcome refresh(String taskKey, AutoSymlinkProperties.SyncTask task) {
        String configurationMessage = incompleteConfigurationMessage(taskKey, task);
        if (configurationMessage != null) {
            return RefreshOutcome.skipped(configurationMessage);
        }

        JsonNode requestBody;
        try {
            requestBody = objectMapper.readTree(task.getRequestBodyJson());
        } catch (JsonProcessingException exception) {
            log.warn("AutoSymlink request body json is invalid taskKey={}", taskKey, exception);
            return RefreshOutcome.skipped("AutoSymlink 刷新请求体配置解析失败，已跳过");
        }
        if (!requestBody.isObject()) {
            return RefreshOutcome.skipped("AutoSymlink 刷新请求体必须是 JSON 对象，已跳过");
        }

        if (adultPlayback != null && "adult".equals(taskKey)) {
            if (!autoSymlinkClient.isSmartStrmEnabled()) return RefreshOutcome.skipped("Adult 播放需要 SmartSTRM");
            try { adultPlayback.requireDirectory(requestBody.path("media_dir").asText()); }
            catch (RuntimeException unavailable) { return RefreshOutcome.skipped("Adult 只读挂载不可用，未提交刷新"); }
        }
        int maxAttempts = autoSymlinkClient.isSmartStrmEnabled() ? 1 : properties.getMaxAttempts();
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                autoSymlinkClient.submitSyncTask(task.getUuid(), requestBody);
                return autoSymlinkClient.isSmartStrmEnabled()
                        ? new RefreshOutcome(Status.SUBMITTED, "SmartStrm 刷新任务已提交", "task=" + taskKey)
                        : RefreshOutcome.submitted("task=" + taskKey + ", attempt=" + attempt);
            } catch (AutoSymlinkClientException exception) {
                if (attempt >= maxAttempts) {
                    log.warn(
                            "AutoSymlink refresh failed taskKey={} attempt={} maxAttempts={}",
                            taskKey,
                            attempt,
                            maxAttempts,
                            exception
                    );
                    return RefreshOutcome.failed(autoSymlinkClient.isSmartStrmEnabled()
                            ? "SmartStrm 刷新结果未知，未重复提交" : "AutoSymlink 刷新任务提交失败，已跳过");
                }
                log.warn("AutoSymlink refresh attempt failed taskKey={} attempt={}", taskKey, attempt, exception);
                if (!sleep(retryInterval())) {
                    return RefreshOutcome.failed("AutoSymlink 刷新重试被中断，已跳过");
                }
            }
        }
        return RefreshOutcome.failed("AutoSymlink 刷新任务提交失败，已跳过");
    }

    private String incompleteConfigurationMessage(String taskKey, AutoSymlinkProperties.SyncTask task) {
        if (!autoSymlinkClient.isSmartStrmEnabled() && (!StringUtils.hasText(properties.getBaseUrl())
                || !StringUtils.hasText(properties.getCookie()))) {
            return "AutoSymlink 刷新未配置，已跳过";
        }
        if (task == null
                || !StringUtils.hasText(task.getUuid())
                || !StringUtils.hasText(task.getRequestBodyJson())) {
            return "AutoSymlink " + taskKey + " 刷新任务未配置，已跳过";
        }
        return null;
    }

    private Duration retryInterval() {
        return properties.getRetryInterval();
    }

    private boolean sleep(Duration duration) {
        try {
            Thread.sleep(duration.toMillis());
            return true;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    public record RefreshOutcome(Status status, String message, String detail) {

        static RefreshOutcome submitted(String detail) {
            return new RefreshOutcome(Status.SUBMITTED, "AutoSymlink 刷新任务已提交", detail);
        }

        static RefreshOutcome skipped(String message) {
            return new RefreshOutcome(Status.SKIPPED, message, null);
        }

        static RefreshOutcome failed(String message) {
            return new RefreshOutcome(Status.FAILED, message, null);
        }
    }

    public enum Status {
        SUBMITTED,
        SKIPPED,
        FAILED
    }
}
