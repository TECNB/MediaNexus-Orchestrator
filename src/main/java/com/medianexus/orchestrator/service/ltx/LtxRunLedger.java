package com.medianexus.orchestrator.service.ltx;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.mapper.*;
import com.medianexus.orchestrator.model.AdultMagnetIngestTask;
import com.medianexus.orchestrator.model.AdultMagnetIngestTaskLog;
import java.time.*;
import java.util.*;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.DependsOn;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** SQL ownership of LTX runs, write evidence and the associated task-center projection. */
@Component
@DependsOn("databaseInitializer")
public class LtxRunLedger implements ApplicationRunner {
    private final LtxRunMapper mapper;
    private final AdultMagnetIngestTaskMapper tasks;
    private volatile boolean ready;
    private final AdultMagnetIngestTaskLogMapper logs;
    private final ObjectMapper json;

    public LtxRunLedger(LtxRunMapper mapper, AdultMagnetIngestTaskMapper tasks,
            AdultMagnetIngestTaskLogMapper logs, ObjectMapper json) {
        this.mapper = mapper; this.tasks = tasks; this.logs = logs; this.json = json;
    }

    @Override public void run(ApplicationArguments args) {
        mapper.createRuns();
        mapper.createItems();
        mapper.createFeedback();
        for (RunRow row : mapper.missingReports()) archive(row);
        ready = true;
    }
    public boolean isReady() { return ready; }
    public RunRow current() { return mapper.runs().stream().filter(r -> r.finishedAt == null).findFirst().orElse(null); }
    public RunRow last() { return mapper.runs().stream().filter(r -> r.finishedAt != null)
            .max(Comparator.comparing(r -> r.finishedAt)).orElse(null); }
    public RunRow find(String id) { return mapper.run(id); }
    public List<ItemRow> items(String id) { return mapper.items(id); }
    public void save(RunRow row) { mapper.saveRun(row); }
    public void save(ItemRow row) { mapper.saveItem(row); }
    public List<ItemRow> unresolved() { return mapper.unresolvedItems(); }
    public ItemRow taskItem(String taskId) { return mapper.taskItem(taskId); }

    public RunRow begin(String scope, LtxReplacement.Settings config) {
        return begin(scope, config, "MANUAL");
    }

    @Transactional
    public RunRow begin(String scope, LtxReplacement.Settings config, String trigger) {
        RunRow row = new RunRow(); row.id = UUID.randomUUID().toString(); row.scope = scope;
        row.status = "PENDING"; row.startedAt = Instant.now().toString();
        row.dailyDays = config.dailyDays(); row.weeklyDays = config.weeklyDays(); row.triggerType = trigger;
        save(row);
        mapper.plan(row);
        return row;
    }

    public void scanned(RunRow row, int total) {
        row.plannedCount = total;
        mapper.plan(row);
    }

    public ItemRow inspect(RunRow run, String date, String folder, boolean temporary) {
        ItemRow row = new ItemRow(); row.id = UUID.randomUUID().toString(); row.runId = run.id;
        row.dateDir = date; row.folder = folder; row.isTemp = temporary; row.outcome = "PROCESSING";
        row.reasonCode = "CHECKING"; row.reasonLabel = "检查中"; row.detail = "正在检查替换条件";
        row.stage = "PREFLIGHT"; save(row); return row;
    }

    /** An unresolved prior write blocks only the same target/candidate, not unrelated tasks. */
    public ItemRow previousCandidate(String key, String currentId) {
        return mapper.candidateItems(key).stream().filter(i -> !i.id.equals(currentId))
                .filter(i -> "REPLACED".equals(i.outcome) || !"DONE".equals(i.stage))
                .findFirst().orElse(null);
    }

    @Transactional
    public void attachTask(ItemRow item, Progress progress) {
        item.taskId = UUID.randomUUID().toString(); item.taskStatus = "PENDING";
        AdultMagnetIngestTask task = new AdultMagnetIngestTask();
        task.setId(item.taskId); task.setCategory("JAV"); task.setSourceType("LTX");
        task.setAutomationRunId(item.runId); task.setAttemptGroupId(item.taskId);
        task.setStatus("PENDING"); task.setStage("LTX_READY"); task.setDateFolder(item.dateDir);
        task.setTargetPath(progress.ingestFile); task.setMagnetHashes(progress.candidateKey);
        task.setMagnetCount(1); task.setSubmittedCount(0); task.setSucceededCount(0);
        task.setFailedCount(0); task.setDuplicateCount(0); task.setKeptCount(0); task.setDeletedCount(0);
        task.setCreatedAt(LocalDateTime.now()); task.setUpdatedAt(task.getCreatedAt());
        tasks.insert(task);
        checkpoint(item, progress, "READY", "PENDING", "已选定单文件 LTX 源，等待提交");
    }

    @Transactional
    public void checkpoint(ItemRow item, Progress progress, String stage, String status, String detail) {
        item.stage = stage; item.taskStatus = status; item.detail = detail;
        item.outcome = "PROCESSING"; item.reasonCode = "IN_PROGRESS"; item.reasonLabel = "处理中";
        item.progressJson = encode(progress); save(item);
        projectTask(item, detail);
    }

    @Transactional
    public void finish(ItemRow item, String outcome, String code, String label, String detail) {
        item.outcome = outcome; item.reasonCode = code; item.reasonLabel = label; item.detail = detail;
        item.stage = "DONE";
        if (item.taskId != null) item.taskStatus = "REPLACED".equals(outcome) ? "SUCCEEDED"
                : "FAILED".equals(outcome) ? "FAILED" : "PARTIAL_SUCCESS";
        save(item); projectTask(item, detail);
    }

    /** Preserve unresolved operation evidence and expose it in failed items without blocking unrelated runs. */
    @Transactional
    public void pause(ItemRow item, String detail) {
        item.outcome = "FAILED"; item.reasonCode = "RESULT_UNCONFIRMED";
        item.reasonLabel = "结果待核实"; item.detail = detail;
        if (item.taskId != null) item.taskStatus = "INTERRUPTED";
        save(item); projectTask(item, detail);
    }

    private void projectTask(ItemRow item, String detail) {
        if (item.taskId == null) return;
        AdultMagnetIngestTask task = tasks.selectById(item.taskId);
        if (task == null || !"LTX".equals(task.getSourceType()))
            throw new IllegalStateException("LTX 关联任务不存在，停止远端写入");
        task.setStatus(item.taskStatus); task.setStage("LTX_" + item.stage);
        Progress progress = progress(item);
        task.setSubmittedCount(progress != null && progress.remoteTaskId != null ? 1 : 0);
        task.setOpenlistTaskIds(progress == null ? null : progress.remoteTaskId);
        task.setSucceededCount("REPLACED".equals(item.outcome) ? 1 : 0);
        task.setKeptCount("REPLACED".equals(item.outcome) ? 1 : 0);
        task.setFailedCount("FAILED".equals(item.outcome) ? 1 : 0);
        task.setErrorMessage("FAILED".equals(item.outcome) || "INTERRUPTED".equals(item.taskStatus) ? detail : null);
        task.setUpdatedAt(LocalDateTime.now());
        task.setFinishedAt("DONE".equals(item.stage) ? task.getUpdatedAt() : null);
        // Entity NON_NULL strategy cannot clear stale nullable columns after a successful resume.
        tasks.update(null, new LambdaUpdateWrapper<AdultMagnetIngestTask>()
                .eq(AdultMagnetIngestTask::getId, item.taskId)
                .eq(AdultMagnetIngestTask::getSourceType, "LTX")
                .set(AdultMagnetIngestTask::getStatus, task.getStatus())
                .set(AdultMagnetIngestTask::getStage, task.getStage())
                .set(AdultMagnetIngestTask::getSubmittedCount, task.getSubmittedCount())
                .set(AdultMagnetIngestTask::getSucceededCount, task.getSucceededCount())
                .set(AdultMagnetIngestTask::getKeptCount, task.getKeptCount())
                .set(AdultMagnetIngestTask::getFailedCount, task.getFailedCount())
                .set(AdultMagnetIngestTask::getUpdatedAt, task.getUpdatedAt())
                .set(AdultMagnetIngestTask::getErrorMessage, task.getErrorMessage())
                .set(AdultMagnetIngestTask::getFinishedAt, task.getFinishedAt())
                .set(AdultMagnetIngestTask::getOpenlistTaskIds, task.getOpenlistTaskIds()));
        AdultMagnetIngestTaskLog log = new AdultMagnetIngestTaskLog(); log.setTaskId(item.taskId);
        log.setStage(task.getStage()); log.setLevel(task.getErrorMessage() == null ? "INFO" : "WARN");
        log.setMessage(detail); log.setCreatedAt(task.getUpdatedAt()); logs.insert(log);
    }

    public Progress progress(ItemRow item) {
        if (item.progressJson == null) return null;
        try { return json.readValue(item.progressJson, Progress.class); }
        catch (java.io.IOException invalid) { throw new IllegalStateException("LTX 恢复记录不可读，禁止写入", invalid); }
    }
    private String encode(Object value) {
        try { return json.writeValueAsString(value); }
        catch (java.io.IOException invalid) { throw new IllegalStateException("LTX 恢复记录无法保存", invalid); }
    }

    public LtxReplacementService.Run summary(RunRow row) {
        if (row == null) return null;
        return summarize(row, items(row.id));
    }

    private LtxReplacementService.Run summarize(RunRow row, List<ItemRow> all) {
        int replaced = (int) all.stream().filter(i -> "REPLACED".equals(i.outcome)).count();
        int skipped = (int) all.stream().filter(i -> "SKIPPED".equals(i.outcome)).count();
        int failed = (int) all.stream().filter(i -> "FAILED".equals(i.outcome)).count();
        return new LtxReplacementService.Run(row.id, row.scope, row.status, row.startedAt, row.finishedAt,
                replaced, skipped, failed, true, List.of());
    }

    private <T> T decode(String value, Class<T> type) {
        try { return json.readValue(value, type); }
        catch (java.io.IOException invalid) { throw new IllegalStateException("LTX 历史快照不可读", invalid); }
    }

    public LtxRunReport.History history(int page) {
        var rows = mapper.history((page - 1L) * 5).stream()
                .map(value -> decode(value, LtxRunReport.Summary.class)).toList();
        return new LtxRunReport.History(rows, mapper.historySize(), page);
    }

    public LtxRunReport report(RunRow row) {
        if (row.finishedAt != null) {
            String report = mapper.report(row.id);
            if (report != null) return decode(report, LtxRunReport.class);
        }
        return capture(row);
    }

    /** 详情沿用同一轮次快照，避免用提交日志重新划分创建与下载。 */
    public Map<String, Long> taskTimes(String taskId) {
        ItemRow item = mapper.taskItem(taskId);
        if (item == null) return Map.of();
        RunRow row = find(item.runId);
        if (row == null) return Map.of();
        var times = new LinkedHashMap<String, Long>();
        report(row).items().stream().filter(i -> item.id.equals(i.id())).findFirst().ifPresent(entry -> {
            var keys = Map.of("CREATE", "T0", "DOWNLOAD", "T1", "ORGANIZE", "T2", "DELIVER", "T4");
            entry.milestones().forEach((step, at) -> {
                if (keys.containsKey(step)) times.put(keys.get(step), at);
            });
            if (entry.endedAt() != null) times.put("T8", entry.endedAt());
        });
        return times;
    }

    private LtxRunReport capture(RunRow row) {
        var all = items(row.id);
        return LtxRunReport.capture(row, summarize(row, all), all,
                all.stream().anyMatch(i -> i.taskId != null) ? mapper.timeline(row.id) : List.of());
    }

    private void archive(RunRow row) {
        var report = capture(row);
        mapper.archive(row.id, row.finishedAt, encode(report.summary()), encode(report));
    }

    @Transactional
    public void complete(RunRow row) {
        if (row.finishedAt != null || row.status.startsWith("PAUSED")) return;
        var summary = summary(row);
        if (!row.scanComplete || items(row.id).stream().anyMatch(i -> "PROCESSING".equals(i.outcome))) {
            row.status = "INTERRUPTED"; row.finishedAt = null;
        } else {
            row.status = summary.failed() == 0 ? "SUCCEEDED"
                    : summary.replaced() + summary.skipped() > 0 ? "PARTIAL_SUCCESS" : "FAILED";
            // A finished failed item retains unresolved evidence; only its own target is blocked.
            row.finishedAt = Instant.now().toString();
            archive(row);
        }
        save(row);
    }

    public static class RunRow {
        public String id, scope, status, startedAt, finishedAt;
        public int dailyDays, weeklyDays;
        public boolean scanComplete;
        public String triggerType;
        public Integer plannedCount;
    }
    public static class ItemRow {
        public String id, runId, dateDir, folder, outcome, reasonCode, reasonLabel, detail;
        public boolean isTemp;
        public String taskId, taskStatus, stage, candidateKey, progressJson;
    }
    /** Only operation evidence, never PAT tokens, cookies, or unredacted upstream responses. */
    public static class Progress {
        public String candidateKey, mountFile, ingestFile, cloudFile, tempIngest, tempCloud;
        public String downloadedPath, downloadedName, remoteTaskId, deliveryId;
        public String originalDigest, downloadDigest; // 仅兼容历史日志
        public String oldIdentity, stagedIdentity, stagedHash;
        public String sourceUrl;
        public Long originalBytes;
        public long expectedBytes;
    }
}
