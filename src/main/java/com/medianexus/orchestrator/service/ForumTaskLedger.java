package com.medianexus.orchestrator.service;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.medianexus.orchestrator.model.AdultMagnetIngestTask;
import com.medianexus.orchestrator.model.AdultMagnetIngestTaskLog;
import com.medianexus.orchestrator.mapper.AdultMagnetIngestTaskLogMapper;
import com.medianexus.orchestrator.mapper.AdultMagnetIngestTaskMapper;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/** Projects ForumDelivery job lifecycle into adult_magnet_ingest_tasks so Sehuatang runs appear natively in Task Center. */
@Component
public class ForumTaskLedger {
    public static final String SOURCE = "SEHUATANG";

    private final AdultMagnetIngestTaskMapper tasks;
    private final AdultMagnetIngestTaskLogMapper logs;

    ForumTaskLedger(AdultMagnetIngestTaskMapper tasks, AdultMagnetIngestTaskLogMapper logs) {
        this.tasks = tasks;
        this.logs = logs;
    }

    public static String taskId(long tid) {
        return UUID.nameUUIDFromBytes(("forum-job:" + tid).getBytes(StandardCharsets.UTF_8)).toString();
    }

    void sync(long tid, String batch, boolean manual, String day, String title,
              String state, String rawStage, String detail, ForumDelivery.Plan plan) {
        if (tasks == null || logs == null) return;
        String id = taskId(tid);
        String status = mapStatus(state, rawStage);
        String stage = mapStage(state, rawStage);
        String targetPath = targetPath(day, title, plan);
        int totalSources = plan == null || plan.sources == null ? 0 : plan.sources.size();
        int submitted = plan == null || plan.sources == null ? 0
                : (int) plan.sources.stream().filter(s -> s.task != null && !s.task.isBlank()).count();
        int videos = plan == null || plan.videos == null ? 0 : plan.videos.size();
        int succeeded = "DONE".equals(state) ? Math.max(1, videos) : 0;
        int kept = "DONE".equals(state) ? videos : 0;
        int failed = "FAILED".equals(state) || "ART_FAILED".equals(state) ? 1 : 0;
        String upstreamIds = plan == null || plan.sources == null ? null
                : plan.sources.stream().map(s -> s.task).filter(t -> t != null && !t.isBlank())
                        .collect(Collectors.joining("\n"));
        if (upstreamIds != null && upstreamIds.isBlank()) upstreamIds = null;
        String magnetHashes = plan == null || plan.sources == null ? ""
                : plan.sources.stream().map(s -> s.key).filter(k -> k != null && !k.isBlank())
                        .collect(Collectors.joining("\n"));
        if (magnetHashes.isBlank()) magnetHashes = "forum:" + tid;
        String error = ("FAILED".equals(state) || "ART_FAILED".equals(state) || "MANUAL".equals(state))
                ? formatMessage(rawStage, detail, manual) : null;
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime finished = "DONE".equals(state) || "FAILED".equals(state) || "ART_FAILED".equals(state) ? now : null;

        AdultMagnetIngestTask existing = tasks.selectById(id);
        if (existing == null) {
            AdultMagnetIngestTask task = new AdultMagnetIngestTask();
            task.setId(id);
            task.setCategory("Other");
            task.setSourceType(SOURCE);
            task.setAutomationRunId(batch);
            task.setAttemptGroupId(id);
            task.setStatus(status);
            task.setStage(stage);
            task.setDateFolder(day == null || day.isBlank() ? "unknown" : day);
            task.setTargetPath(targetPath);
            task.setMagnetHashes(magnetHashes);
            task.setOpenlistTaskIds(upstreamIds);
            task.setMagnetCount(Math.max(1, totalSources));
            task.setSubmittedCount(submitted);
            task.setSucceededCount(succeeded);
            task.setFailedCount(failed);
            task.setDuplicateCount(0);
            task.setKeptCount(kept);
            task.setDeletedCount(0);
            task.setErrorMessage(error);
            task.setCreatedAt(now);
            task.setUpdatedAt(now);
            task.setFinishedAt(finished);
            tasks.insert(task);
        } else if (SOURCE.equals(existing.getSourceType())) {
            tasks.update(null, new LambdaUpdateWrapper<AdultMagnetIngestTask>()
                    .eq(AdultMagnetIngestTask::getId, id)
                    .eq(AdultMagnetIngestTask::getSourceType, SOURCE)
                    .set(AdultMagnetIngestTask::getAutomationRunId, batch)
                    .set(AdultMagnetIngestTask::getStatus, status)
                    .set(AdultMagnetIngestTask::getStage, stage)
                    .set(AdultMagnetIngestTask::getDateFolder, day)
                    .set(AdultMagnetIngestTask::getTargetPath, targetPath)
                    .set(AdultMagnetIngestTask::getMagnetHashes, magnetHashes)
                    .set(AdultMagnetIngestTask::getOpenlistTaskIds, upstreamIds)
                    .set(AdultMagnetIngestTask::getMagnetCount, Math.max(1, totalSources))
                    .set(AdultMagnetIngestTask::getSubmittedCount, submitted)
                    .set(AdultMagnetIngestTask::getSucceededCount, succeeded)
                    .set(AdultMagnetIngestTask::getFailedCount, failed)
                    .set(AdultMagnetIngestTask::getKeptCount, kept)
                    .set(AdultMagnetIngestTask::getErrorMessage, error)
                    .set(AdultMagnetIngestTask::getUpdatedAt, now)
                    .set(AdultMagnetIngestTask::getFinishedAt, finished));
        } else {
            return;
        }

        String message = formatMessage(rawStage, detail, manual);
        String level = error != null ? "WARN" : "INFO";
        boolean changed = existing == null
                || !Objects.equals(existing.getStage(), stage)
                || !Objects.equals(existing.getStatus(), status)
                || !Objects.equals(existing.getErrorMessage(), error);
        if (changed) {
            AdultMagnetIngestTaskLog log = new AdultMagnetIngestTaskLog();
            log.setTaskId(id);
            log.setStage(stage);
            log.setLevel(level);
            log.setMessage(message);
            log.setCreatedAt(now);
            logs.insert(log);
        }
    }

    void appendWarn(long tid, String rawStage, String message) {
        if (tasks == null || logs == null) return;
        String id = taskId(tid);
        AdultMagnetIngestTask existing = tasks.selectById(id);
        if (existing == null || !SOURCE.equals(existing.getSourceType())) return;
        AdultMagnetIngestTaskLog log = new AdultMagnetIngestTaskLog();
        log.setTaskId(id);
        log.setStage(mapStage("WORK", rawStage));
        log.setLevel("WARN");
        log.setMessage(message);
        log.setCreatedAt(LocalDateTime.now());
        logs.insert(log);
    }

    static String mapStatus(String state, String rawStage) {
        if (state == null) return "PENDING";
        return switch (state) {
            case "DONE" -> "SUCCEEDED";
            case "FAILED", "ART_FAILED" -> "FAILED";
            case "MANUAL" -> "INTERRUPTED";
            case "QUEUED" -> "PENDING";
            case "ART" -> "ORGANIZING";
            case "WORK" -> {
                String s = rawStage == null ? "" : rawStage;
                if (s.startsWith("云端离线") || s.startsWith("云端解压")) yield "DOWNLOADING";
                if (s.startsWith("跨库查重") || s.startsWith("CD2 整理") || s.startsWith("等待 Adult")
                        || s.startsWith("生成 STRM") || s.startsWith("等待 STRM")
                        || s.startsWith("Emby 收录") || s.startsWith("封面")) yield "ORGANIZING";
                yield "PENDING";
            }
            default -> "PENDING";
        };
    }

    static String mapStage(String state, String rawStage) {
        if ("DONE".equals(state)) return "FORUM_DONE";
        if ("MANUAL".equals(state)) return "FORUM_MANUAL";
        String s = rawStage == null ? "" : rawStage;
        if (s.startsWith("云端离线")) return "FORUM_DOWNLOADING";
        if (s.startsWith("云端解压")) return "FORUM_EXTRACTING";
        if (s.startsWith("跨库查重")) return "FORUM_DEDUPLICATING";
        if (s.startsWith("CD2 整理")) return "FORUM_ORGANIZING";
        if (s.startsWith("等待 Adult")) return "FORUM_WAIT_MOUNT";
        if (s.startsWith("生成 STRM") || s.startsWith("等待 STRM")) return "FORUM_STRM";
        if (s.startsWith("Emby 收录")) return "FORUM_EMBY";
        if (s.startsWith("封面") || "ART".equals(state) || "ART_FAILED".equals(state)) return "FORUM_ARTWORK";
        if (s.startsWith("主楼") || s.startsWith("读取 TXT")) return "FORUM_READING";
        return "FORUM_QUEUED";
    }

    static String targetPath(String day, String title, ForumDelivery.Plan plan) {
        String cleanTitle = ForumDelivery.clean(title == null ? "" : title);
        if (plan != null && plan.directory != null && !plan.directory.isBlank()) {
            if (plan.videos != null && plan.videos.size() == 1 && plan.videos.get(0).name() != null) {
                return truncate(plan.directory + "/" + plan.videos.get(0).name(), 500);
            }
            return truncate(plan.directory, 500);
        }
        String safeDay = day == null || day.isBlank() ? "unknown" : day;
        String leaf = cleanTitle.isBlank() ? "forum-item" : cleanTitle;
        return truncate(ForumDelivery.ROOT + safeDay + "/" + leaf, 500);
    }

    private static String formatMessage(String rawStage, String detail, boolean manual) {
        String prefix = manual ? "[手动] " : "[自动] ";
        String stageText = rawStage == null || rawStage.isBlank() ? "排队" : rawStage;
        if (detail == null || detail.isBlank()) return prefix + stageText;
        return truncate(prefix + stageText + " · " + detail, 500);
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }
}
