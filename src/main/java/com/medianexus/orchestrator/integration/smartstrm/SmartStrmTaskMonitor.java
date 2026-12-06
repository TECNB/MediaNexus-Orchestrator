package com.medianexus.orchestrator.integration.smartstrm;

import com.fasterxml.jackson.databind.JsonNode;
import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** 管理员只读任务视图；不暴露 storage/config，不改变任务编号或执行状态。 */
@Component
public class SmartStrmTaskMonitor {
    private static final Duration CACHE_TTL = Duration.ofSeconds(2);
    private final SmartStrmClient client;
    private final Clock clock;
    private TaskList cachedTasks;

    private final Map<String, TaskLog> cachedLogs = new LinkedHashMap<>();
    @Autowired
    public SmartStrmTaskMonitor(SmartStrmClient client) { this(client, Clock.systemUTC()); }
    SmartStrmTaskMonitor(SmartStrmClient client, Clock clock) { this.client = client; this.clock = clock; }

    public synchronized TaskList tasks() {
        if (cachedTasks != null && clock.instant().isBefore(cachedTasks.fetchedAt().plus(CACHE_TTL))) return cachedTasks;
        JsonNode source = client.tasks();
        if (!source.isObject() || source.size() > 256) throw unavailable();
        List<Task> tasks = new ArrayList<>();
        cachedLogs.keySet().removeIf(id -> !source.has(id));
        source.fields().forEachRemaining(entry -> {
            String id = entry.getKey();
            JsonNode task = entry.getValue();
            if (id.isBlank() || id.length() > 256 || id.chars().anyMatch(Character::isISOControl) || !task.isObject()) throw unavailable();
            JsonNode form = task.path("config").path("legacy_form");
            String group;
            String title;
            if (form.isObject()) {
                String name = form.path("task_name").asText();
                String sourcePath = form.path("media_dir").asText();
                String output = form.path("symlink_dir").asText();
                group = name.contains("媒体盘 B") || (name.isBlank() && sourcePath.contains("PikPak-Media-B")) ? "媒体盘 B" : "原账号";
                title = switch (output.substring(output.lastIndexOf('/') + 1).toUpperCase(java.util.Locale.ROOT)) {
                    case "MOVIE" -> "电影";
                    case "TV" -> "剧集";
                    case "ANIME" -> "动漫";
                    case "ADULT" -> "成人";
                    default -> name.matches(".*[\\p{IsHan}].*") ? name : "任务 " + (tasks.size() + 1);
                };
            } else if (id.equals("Quark") || id.equals("Quark-TV") || id.equals("Quark-Variety") || id.equals("Quark-Anime")) {
                group = "夸克";
                title = switch (id) { case "Quark" -> "国产剧"; case "Quark-TV" -> "剧集"; case "Quark-Anime" -> "动漫"; default -> "综艺"; };
            } else {
                group = "其他";
                title = id.matches(".*[\\p{IsHan}].*") ? id : "任务 " + (tasks.size() + 1);
            }
            Boolean running = task.path("running").isBoolean() ? task.path("running").booleanValue() : null;
            String label = (group + " · " + title).replaceAll("[\\p{Cntrl}]", "");
            String sourcePath = displayPath(form.isObject() ? form.path("media_dir") : task.path("config").path("storage_path"));
            String outputPath = form.isObject() ? displayPath(form.path("symlink_dir")) : null;
            tasks.add(new Task(id, label.substring(0, Math.min(120, label.length())), group, running, sourcePath, outputPath));
        });
        tasks.sort(Comparator.comparingInt((Task t) -> List.of("原账号", "媒体盘 B", "夸克", "其他").indexOf(t.group())));
        cachedTasks = new TaskList(List.copyOf(tasks), clock.instant());
        return cachedTasks;
    }

    /** 先确认任务存在再读取日志；过期后上游失败必须报错，不能返回旧成功快照。 */
    public synchronized TaskLog log(String taskId) {
        if (taskId == null || tasks().tasks().stream().noneMatch(task -> task.id().equals(taskId)))
            throw new BusinessException(ErrorCode.NOT_FOUND, "STRM 任务不存在", HttpStatus.NOT_FOUND);
        TaskLog cached = cachedLogs.get(taskId);
        if (cached != null && clock.instant().isBefore(cached.fetchedAt().plus(CACHE_TTL))) return cached;
        String raw = client.taskLog(taskId);
        String text = raw.replaceAll("(?<!^)(?<!\\n)(?=\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2})", "\n")
                .replaceAll("[\\p{Cntrl}&&[^\\n\\t]]", "")
                .replaceAll("(?i)https?://[^\\s<>]+", "[链接已隐藏]")
                .replaceAll("(?im)((?:set-cookie|cookie|authorization)\\s*[=:]).*$", "$1 [已隐藏]")
                .replaceAll("(?i)([\"']?(?:access[_-]?token|refresh[_-]?token|token|password|passwd|secret|api[_-]?key|session)[\"']?\\s*[=:]\\s*)(?:\"[^\"]*\"|'[^']*'|[^\\s,;]+)", "$1[已隐藏]");
        boolean truncated = text.length() > 65536;
        if (truncated) text = text.substring(text.length() - 65536);
        TaskLog result = new TaskLog(taskId, text, truncated, clock.instant());
        // ponytail: 最多缓存 32 个日志；超出时淘汰最早读取的任务。
        if (!cachedLogs.containsKey(taskId) && cachedLogs.size() >= 32) cachedLogs.remove(cachedLogs.keySet().iterator().next());
        cachedLogs.put(taskId, result);
        return result;
    }

    private static String displayPath(JsonNode value) {
        if (!value.isTextual()) return null;
        String path = value.asText();
        if (!path.startsWith("/") || path.startsWith("//") || path.length() > 4096
                || path.chars().anyMatch(Character::isISOControl)) return null;
        return path;
    }

    private static BusinessException unavailable() {
        return new BusinessException(ErrorCode.BAD_GATEWAY, "SmartStrm 任务状态无法读取", HttpStatus.BAD_GATEWAY);
    }

    @Schema(description = "STRM 任务状态快照")
    public record TaskList(List<Task> tasks, Instant fetchedAt) {}
    @Schema(description = "中文任务摘要，不包含上游配置或凭据")
    public record Task(String id, String label, String group,
                       @Schema(description = "是否运行；上游状态缺失时为 null", nullable = true) Boolean running,
                       @Schema(description = "实际扫描根路径；迁移任务来自 media_dir，原生任务来自 storage_path，缺失或非本地路径时为 null", nullable = true) String sourcePath,
                       @Schema(description = "迁移任务输出根路径；原生任务或无法确认时为 null", nullable = true) String outputPath) {
        public Task(String id, String label, String group, Boolean running) {
            this(id, label, group, running, null, null);
        }
    }
    @Schema(description = "最近任务日志，已脱敏并限制长度")
    public record TaskLog(String taskId, String text, boolean truncated, Instant fetchedAt) {}
}
