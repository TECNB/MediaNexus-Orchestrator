package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.medianexus.orchestrator.mapper.AnimeMagnetIngestTaskLogMapper;
import com.medianexus.orchestrator.model.AnimeMagnetIngestTaskLog;
import com.medianexus.orchestrator.mapper.MovieMagnetIngestTaskLogMapper;
import com.medianexus.orchestrator.mapper.SeriesMagnetIngestTaskLogMapper;
import com.medianexus.orchestrator.model.MovieMagnetIngestTaskLog;
import com.medianexus.orchestrator.model.SeriesMagnetIngestTaskLog;
import java.time.LocalDateTime;
import java.util.*;
import org.springframework.stereotype.Component;

/** Diagnostic collection cannot authorize retries or fail an already accepted external operation. */
@Component
public class IngestTaskEvents {
    private static final Set<String> FIELDS = Set.of("schema_version", "provider", "method", "endpoint", "duration_ms",
            "http_status", "result", "request_id", "operation_id", "count", "attempt", "reason", "next_check_at",
            "file_id", "source_path", "target_path", "parent_id");
    private final MovieMagnetIngestTaskLogMapper movies;
    private final SeriesMagnetIngestTaskLogMapper series;
    private final ObjectMapper json;
    @org.springframework.beans.factory.annotation.Autowired
    private AnimeMagnetIngestTaskLogMapper anime;
    public IngestTaskEvents(MovieMagnetIngestTaskLogMapper movies, SeriesMagnetIngestTaskLogMapper series, ObjectMapper json) {
        this.movies = movies; this.series = series; this.json = json;
    }
    @jakarta.annotation.PostConstruct void installTimingCollector() {
        IngestStageTiming.collectDiagnostics((context, fields) -> debug(context.taskType().toLowerCase(Locale.ROOT),
                context.taskId(), "stage", fields));
    }
    @jakarta.annotation.PreDestroy void removeTimingCollector() { IngestStageTiming.collectDiagnostics(null); }

    public void debugCurrent(String event, Map<String, ?> fields) {
        var context = IngestStageTiming.context();
        if (context != null && context.taskType() != null && context.taskId() != null)
            debug(context.taskType().toLowerCase(Locale.ROOT), context.taskId(), event, fields);
    }
    public void debug(String type, String id, String event, Map<String, ?> fields) {
        try {
            if (!event.matches("[a-z0-9_.]+")) return;
            Map<String,Object> safe = new LinkedHashMap<>(); safe.put("schema_version", 1);
            safe.put("event_at", java.time.Instant.now().toString());
            for (var entry : fields.entrySet()) {
                String key = entry.getKey(); Object value = entry.getValue();
                if (!FIELDS.contains(key) || value == null) continue;
                if (value instanceof Number || value instanceof Boolean) safe.put(key, value);
                else if (value instanceof String text) {
                    if (key.equals("endpoint")) {
                        if (!text.startsWith("/") || text.startsWith("//")) continue;
                        text = text.split("[?#]", 2)[0];
                    } else if (key.equals("source_path") || key.equals("target_path")) {
                        if (!text.startsWith("/") || text.startsWith("//") || text.length() > 4096
                                || text.contains("://") || text.contains("?") || text.contains("#")
                                || text.chars().anyMatch(Character::isISOControl)) continue;
                    } else if (!text.matches("[A-Za-z0-9_.:/-]{1,256}")) continue;
                    safe.put(key, text);
                }
            }
            insert(type, id, "DEBUG", "debug." + event, event, json.writeValueAsString(safe));
        } catch (Exception unavailable) { reportUnavailable(); }
    }
    public void milestone(String type, String id, String stage, String message, String detail) {
        try {
            if (type.equals("movie")) {
                if (movies.selectCount(new LambdaQueryWrapper<MovieMagnetIngestTaskLog>().eq(MovieMagnetIngestTaskLog::getTaskId, id)
                        .eq(MovieMagnetIngestTaskLog::getStage, stage).eq(MovieMagnetIngestTaskLog::getMessage, message)) > 0) return;
            } else if (type.equals("series")) {
                if (series.selectCount(new LambdaQueryWrapper<SeriesMagnetIngestTaskLog>().eq(SeriesMagnetIngestTaskLog::getTaskId, id)
                        .eq(SeriesMagnetIngestTaskLog::getStage, stage).eq(SeriesMagnetIngestTaskLog::getMessage, message)) > 0) return;
            } else if (type.equals("anime")) {
                if (anime.selectCount(new LambdaQueryWrapper<AnimeMagnetIngestTaskLog>().eq(AnimeMagnetIngestTaskLog::getTaskId, id)
                        .eq(AnimeMagnetIngestTaskLog::getStage, stage).eq(AnimeMagnetIngestTaskLog::getMessage, message)) > 0) return;
            } else return;
            insert(type, id, "INFO", stage, message, detail);
        } catch (RuntimeException unavailable) { reportUnavailable(); }
    }
    private void insert(String type, String id, String level, String stage, String message, String detail) {
        if (type.equals("movie")) {
            var row = new MovieMagnetIngestTaskLog(); row.setTaskId(id); row.setLevel(level); row.setStage(stage);
            row.setMessage(message); row.setDetail(detail); row.setCreatedAt(LocalDateTime.now()); movies.insert(row);
        } else if (type.equals("series")) {
            var row = new SeriesMagnetIngestTaskLog(); row.setTaskId(id); row.setLevel(level); row.setStage(stage);
            row.setMessage(message); row.setDetail(detail); row.setCreatedAt(LocalDateTime.now()); series.insert(row);
        } else if (type.equals("anime") && "INFO".equals(level)) {
            var row = new AnimeMagnetIngestTaskLog(); row.setTaskId(id); row.setLevel(level); row.setStage(stage);
            row.setMessage(message); row.setDetail(detail); row.setCreatedAt(LocalDateTime.now()); anime.insert(row);
        }
    }
    private void reportUnavailable() { org.slf4j.LoggerFactory.getLogger(getClass()).warn("任务日志采集暂不可用；不重放外部写入"); }
}
