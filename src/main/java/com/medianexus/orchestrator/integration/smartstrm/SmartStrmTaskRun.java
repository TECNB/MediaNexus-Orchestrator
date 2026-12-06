package com.medianexus.orchestrator.integration.smartstrm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import com.medianexus.orchestrator.integration.autosymlink.AutoSymlinkClientException.NotSubmitted;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** 管理员运行已存在任务；请求去重与任务互斥不覆盖上游自己的定时调度。 */
@Component
public class SmartStrmTaskRun {
    private static final int MAX_REQUESTS = 4096;
    private final SmartStrmClient client;
    private final SmartStrmAccountClient accounts;
    private final SmartStrmGeneration generation;
    private final Clock clock;
    private final Map<UUID, Attempt> requests = new HashMap<>();
    private final Set<String> activeTasks = new HashSet<>();
    private final Map<String, Completion> awaitingCompletion = new HashMap<>();

    @Autowired
    public SmartStrmTaskRun(SmartStrmClient client, SmartStrmAccountClient accounts, SmartStrmGeneration generation) {
        this(client, accounts, generation, Clock.systemDefaultZone());
    }

    SmartStrmTaskRun(SmartStrmClient client, SmartStrmAccountClient accounts, SmartStrmGeneration generation, Clock clock) {
        this.client = client;
        this.accounts = accounts;
        this.generation = generation;
        this.clock = clock;
    }

    public Result run(Request request) {
        UUID requestId = UUID.fromString(request.requestId());
        Attempt attempt;
        synchronized (requests) {
            Attempt previous = requests.get(requestId);
            if (previous != null) {
                if (!previous.taskId.equals(request.taskId())) throw conflict("requestId 已用于另一任务");
                if (previous.result == null) throw conflict("此运行请求仍在提交，请稍后核对原请求");
                return previous.result;
            }
            if (activeTasks.contains(request.taskId())) throw conflict("此任务已有运行请求正在提交");
            // 不淘汰写入证据；容量满时拒绝新请求，避免旧 requestId 再次产生写入。
            if (requests.size() >= MAX_REQUESTS)
                throw new BusinessException(ErrorCode.TOO_MANY_REQUESTS, "运行请求去重容量已满，未提交", HttpStatus.TOO_MANY_REQUESTS);
            attempt = new Attempt(request.taskId());
            requests.put(requestId, attempt);
            activeTasks.add(request.taskId());
        }
        try {
            Result result = submit(request.taskId());
            synchronized (requests) { attempt.result = result; }
            return result;
        } catch (BusinessException rejected) {
            // 读取门禁拒绝也保留 requestId，不允许此请求稍后变成一次新的写入。
            synchronized (requests) { attempt.result = skipped(request.taskId()); }
            throw rejected;
        } finally {
            synchronized (requests) { activeTasks.remove(request.taskId()); }
        }
    }

    private Result submit(String taskId) {
        Runnable submission;
        Completion baseline;
        try {
            JsonNode tasks = client.tasks();
            if (tasks == null || !tasks.isObject()) return skipped(taskId);
            JsonNode task = tasks.get(taskId);
            if (task == null || !task.isObject())
                throw new BusinessException(ErrorCode.NOT_FOUND, "STRM 任务不存在", HttpStatus.NOT_FOUND);
            JsonNode running = task.path("running");
            if (!running.isBoolean()) throw conflict("任务运行状态未知，未提交");
            if (running.booleanValue()) throw conflict("任务正在运行，未重复提交");
            String taskLog = client.taskLog(taskId);
            baseline = completion(taskLog);
            Completion previous;
            synchronized (requests) { previous = awaitingCompletion.get(taskId); }
            if (previous != null) {
                // 排队时 running=false 不是完成证据；日志不确定或回滚时仅阻止该任务。
                if (!baseline.newerThan(previous)) throw conflict("上次运行仍待完成核实，未重复提交");
                synchronized (requests) { awaitingCompletion.remove(taskId); }
            }
            JsonNode config = task.path("config");
            if (!config.isObject()) return skipped(taskId);
            if (config.has("legacy_form")) {
                if (!config.path("legacy_form").isObject()) return skipped(taskId);
                ObjectNode form = accounts.readConfiguration(taskId);
                submission = () -> generation.submit(taskId, form);
            } else {
                ObjectNode nativeRun = nativeConfiguration(taskId, (ObjectNode) config);
                submission = taskId.equals("Quark-Anime")
                        ? () -> generation.submitQuarkAnime(nativeRun.path("storage_path").asText())
                        : () -> client.run(nativeRun);
            }
        } catch (BusinessException rejected) {
            throw rejected;
        } catch (RuntimeException unsent) {
            return skipped(taskId);
        }
        try {
            synchronized (requests) { awaitingCompletion.put(taskId, baseline); }
            submission.run();
            return new Result(taskId, "SUBMITTED", "已受理运行请求；不代表生成完成，请查看任务状态与日志");
        } catch (NotSubmitted unsent) {
            synchronized (requests) { awaitingCompletion.remove(taskId); }
            return skipped(taskId);
        } catch (RuntimeException unknown) {
            return new Result(taskId, "UNKNOWN", "运行请求结果待核实，未自动重试；请查看原任务状态与日志，勿重复运行");
        }
    }

    private static ObjectNode nativeConfiguration(String taskId, ObjectNode config) {
        String storage = config.path("storage").asText();
        String root = config.path("storage_path").asText();
        Path path = Path.of(root);
        if (storage.isBlank() || !config.path("plugins").isObject() || !path.isAbsolute()
                || !path.normalize().toString().equals(root) || root.chars().anyMatch(Character::isISOControl)
                || (config.has("name") && !config.path("name").asText().equals(taskId)))
            throw SmartStrmClient.failure("原生任务配置无法核验，未提交");
        return config.deepCopy().put("name", taskId).put("incremental", true).put("keep_local_asset", true);
    }

    private Completion completion(String text) {
        var matcher = java.util.regex.Pattern.compile("(?:[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2} )?任务完成").matcher(text);
        int count = 0;
        String last = "";
        while (matcher.find()) { count++; last = matcher.group(); }
        return new Completion(count, completionTime(last));
    }

    private LocalDateTime completionTime(String last) {
        if (last.length() != "12-31 23:59:59 任务完成".length()) return null;
        LocalDateTime now = LocalDateTime.now(clock);
        var format = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss").withResolverStyle(ResolverStyle.STRICT);
        // 上游日志不含年份；取服务端时钟之前最近一次有效日期，不能把回滚的十二月误当作未来日志。
        for (int year = now.getYear(); year >= now.getYear() - 4; year--) {
            try {
                LocalDateTime completed = LocalDateTime.parse(year + "-" + last.substring(0, 14), format);
                if (!completed.isAfter(now)) return completed;
            } catch (DateTimeParseException invalid) {
                // 二月二十九日仅在最近的闰年有效；非法日期保持无时间证据。
            }
        }
        return null;
    }

    private record Completion(int count, LocalDateTime completedAt) {
        boolean newerThan(Completion previous) {
            return count > previous.count || (completedAt != null
                    && (previous.completedAt == null || completedAt.isAfter(previous.completedAt)));
        }
    }

    private static Result skipped(String taskId) {
        return new Result(taskId, "SKIPPED", "未提交：任务读取、配置核验或运行准备未通过，请核对任务配置与服务就绪状态");
    }

    private static BusinessException conflict(String message) {
        return new BusinessException(ErrorCode.CONFLICT, message, HttpStatus.CONFLICT);
    }

    private static final class Attempt {
        final String taskId;
        Result result;
        Attempt(String taskId) { this.taskId = taskId; }
    }

    @Schema(description = "运行已存在的单个 STRM 任务；不接受扫描路径或配置覆盖")
    public record Request(
            @Schema(description = "任务列表返回的真实任务编号")
            @NotBlank @Size(max = 256) @Pattern(regexp = "[^\\p{Cntrl}]+") String taskId,
            @Schema(description = "本次操作的 UUID；重发必须沿用原值，内存去重在进程重启后清空")
            @NotBlank @Pattern(regexp = "(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}") String requestId) {}

    @Schema(description = "单任务运行提交结果，不代表任务执行完成")
    public record Result(String taskId,
            @Schema(description = "提交状态：SUBMITTED 已受理、UNKNOWN 结果待核实、SKIPPED 确认未提交") String status,
            @Schema(description = "提交说明与后续核对提示") String message) {}
}
