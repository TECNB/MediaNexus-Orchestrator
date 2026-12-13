package com.medianexus.orchestrator.service.ltx;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.medianexus.orchestrator.dto.taskcenter.response.IngestDisplay;
import com.medianexus.orchestrator.model.AdultMagnetIngestTaskLog;
import com.medianexus.orchestrator.service.ltx.LtxRunLedger.ItemRow;
import com.medianexus.orchestrator.service.ltx.LtxRunLedger.RunRow;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.ZoneId;
import java.util.*;

@Schema(description = "原位替换轮次的展示快照，不含远端操作凭据")
public record LtxRunReport(Summary summary, List<Entry> items) {
    @Schema(description = "本轮保存的窗口与实际进度")
    public record Summary(LtxReplacementService.Run run,
            @Schema(description = "MANUAL、SCHEDULED，旧记录未保存来源时为 null", nullable = true)
            @JsonProperty("trigger_type") String triggerType,
            @JsonProperty("daily_days") int dailyDays, @JsonProperty("weekly_days") int weeklyDays,
            @Schema(description = "扫描尚未确定范围时为 null", nullable = true) Integer total) {}

    @Schema(description = "单项进度，阶段时间来自任务中心日志")
    public record Entry(String id, @JsonProperty("date_dir") String dateDir, String folder,
            @Schema(description = "PROCESSING、REPLACED、FAILED 或 SKIPPED") String outcome,
            @JsonProperty("reason_label") String reasonLabel, String detail,
            @Schema(description = "未创建任务时为 null", nullable = true)
            @JsonProperty("detail_path") String detailPath,
            @Schema(description = "未创建任务时为 null", nullable = true) IngestDisplay display,
            @Schema(description = "各阶段首次进入时间戳（毫秒），缺失阶段不推测") Map<String, Long> milestones,
            @Schema(description = "终态日志时间戳（毫秒），运行中或缺少日志时为 null", nullable = true)
            @JsonProperty("ended_at") Long endedAt) {}

    @Schema(description = "已结束的轮次，按结束时间倒序，每页五条")
    public record History(List<Summary> items, int total, int page) {}

    static LtxRunReport capture(RunRow row, LtxReplacementService.Run run, List<ItemRow> items,
                                List<AdultMagnetIngestTaskLog> logs) {
        Map<String, Timeline> timelines = new HashMap<>();
        for (var log : logs) timelines.computeIfAbsent(log.getTaskId(), id -> new Timeline()).record(log);
        Integer total = row.plannedCount;
        if (row.scanComplete) total = items.size();
        var summary = new Summary(run, row.triggerType, row.dailyDays, row.weeklyDays, total);
        return new LtxRunReport(summary, items.stream().map(item ->
                timelines.getOrDefault(item.taskId, new Timeline()).entry(item)).toList());
    }

    private static class Timeline {
        private final Map<String, Long> starts = new LinkedHashMap<>();
        private String lastStep;
        private Long latest;

        void record(AdultMagnetIngestTaskLog log) {
            latest = log.getCreatedAt().atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
            // DONE is also logged on failure. Preserve the last actual business step in that case.
            if ("LTX_DONE".equals(log.getStage())) return;
            lastStep = IngestDisplay.of("ORGANIZING", log.getStage()).step();
            starts.putIfAbsent(lastStep, latest);
        }

        Entry entry(ItemRow item) {
            IngestDisplay display = null;
            String path = null;
            if (item.taskId != null) {
                path = "/tasks/adult/" + item.taskId;
                display = IngestDisplay.of(item.taskStatus, "LTX_" + item.stage);
                if ("FAILED".equals(item.outcome) && "DONE".equals(item.stage))
                    display = new IngestDisplay("ERROR", lastStep == null ? "UNKNOWN" : lastStep);
            }
            return new Entry(item.id, item.dateDir, item.folder, item.outcome, item.reasonLabel,
                    item.detail, path, display, starts, "PROCESSING".equals(item.outcome) ? null : latest);
        }
    }
}
