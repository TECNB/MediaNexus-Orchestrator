package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import com.medianexus.orchestrator.service.AnimeFollowBackfill.Batch;
import com.medianexus.orchestrator.service.AnimeFollowBackfill.Item;
import java.util.*;
import com.medianexus.orchestrator.mapper.AnimeFollowReadMapper;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
public class AnimeBackfillBatches implements ApplicationRunner {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final AnimeEpisodeRenameService episodes;
    private final AnimeFollowReadMapper reads;
    private final String runId = UUID.randomUUID().toString();

    public AnimeBackfillBatches(JdbcTemplate jdbc, ObjectMapper json, AnimeEpisodeRenameService episodes, AnimeFollowReadMapper reads) {
        this.reads = reads;
        this.jdbc = jdbc;
        this.json = json;
        this.episodes = episodes;
    }

    public void run(ApplicationArguments args) {
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS anime_follow_backfill_batches (
              operation_id CHAR(36) NOT NULL PRIMARY KEY, rule_id INT NOT NULL, owner_id BIGINT NOT NULL,
              run_id CHAR(36) NOT NULL, response LONGTEXT NULL, created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """);
    }

    boolean begin(UUID operation, int ruleId, long owner) {
        try {
            jdbc.update("INSERT INTO anime_follow_backfill_batches(operation_id,rule_id,owner_id,run_id) VALUES (?,?,?,?)",
                    operation.toString(), ruleId, owner, runId);
            return true;
        } catch (DuplicateKeyException duplicate) {
            return false;
        }
    }

    void save(Batch batch) {
        try {
            jdbc.update("UPDATE anime_follow_backfill_batches SET response=? WHERE operation_id=?",
                    json.writeValueAsString(batch), batch.operationId().toString());
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw new IllegalStateException("无法保存补集结果");
        }
    }

    Batch read(UUID operation, int ruleId, long owner) {
        record Row(int rule, long user, String run, String response) {}
        var rows = jdbc.query("SELECT rule_id,owner_id,run_id,response FROM anime_follow_backfill_batches WHERE operation_id=?",
                (rs, n) -> new Row(rs.getInt(1), rs.getLong(2), rs.getString(3), rs.getString(4)), operation.toString());
        if (rows.isEmpty()) return new Batch(operation, true, "未查到接单记录，请刷新追更记录后核实。", List.of());
        var row = rows.get(0);
        if (row.rule() != ruleId || row.user() != owner)
            throw new BusinessException(ErrorCode.CONFLICT, "操作编号与当前订阅或管理员不匹配", HttpStatus.CONFLICT);
        Batch batch;
        try {
            batch = row.response() == null ? new Batch(operation, false, "正在核查库存和来源", List.of())
                    : json.readValue(row.response(), Batch.class);
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw new IllegalStateException("补集结果不可读");
        }
        if (batch.complete() || runId.equals(row.run())) return batch;
        // A crash can leave a committed receipt without a corresponding response. Never replay that write.
        var results = new TreeMap<Integer, Item>();
        batch.results().forEach(item -> results.put(item.episode(), item));
        jdbc.query("""
            SELECT r.expected_episode,t.id,t.release_indexer FROM anime_magnet_ingest_tasks t
            JOIN autobangumi_release_receipts r ON t.attempt_group_id=r.task_id WHERE t.release_guid=?
            """, (org.springframework.jdbc.core.RowCallbackHandler) rs -> {
            int episode = rs.getInt(1);
            results.putIfAbsent(episode, new Item(episode, "SUBMITTED", "已核实接单，请查看任务进度",
                    rs.getString(3), null, rs.getString(2)));
        }, "anime-backfill:" + operation);
        return new Batch(operation, true, "批次被中断，已恢复可核实的结果。请先核对其余集的追更记录。", List.copyOf(results.values()));
    }

    /** Unnumbered manual and whole-season downloads may cover every episode of the season. */
    Map<Integer, Item> otherTasks(int tmdb, int season, List<Integer> wanted) {
        var blockers = new HashMap<Integer, Item>();
        jdbc.query("""
            SELECT id,release_title,status FROM anime_magnet_ingest_tasks
            WHERE tmdb_id=? AND season_number=? AND (source_type IS NULL OR source_type <> 'AUTOBANGUMI')
            ORDER BY created_at DESC,id DESC
            """, (org.springframework.jdbc.core.RowCallbackHandler) rs -> {
            var number = episodes.regularEpisode(rs.getString(2));
            boolean active = Set.of("PENDING","SUBMITTED","DOWNLOADING","ORGANIZING").contains(rs.getString(3));
            if (!active && number.isEmpty()) return;
            for (int episode : wanted) {
                if (number.isPresent() && number.get() != episode) continue;
                blockers.putIfAbsent(episode, new Item(episode, active ? "SKIPPED" : "VERIFY",
                        active ? "本季另有处理中的任务" : "请先核查原任务及媒体库同步", null, null, rs.getString(1)));
            }
        }, tmdb, season);
        for (var publication : reads.publications()) {
            if (publication.tmdbId() != tmdb || publication.season() != season) continue;
            for (int episode : publication.videoNumbers(json)) {
                if (wanted.contains(episode)) blockers.putIfAbsent(episode, new Item(episode, "VERIFY",
                        "原任务有正片交付记录，请核查媒体库同步", null, null, publication.taskId()));
            }
        }
        return blockers;
    }
}
