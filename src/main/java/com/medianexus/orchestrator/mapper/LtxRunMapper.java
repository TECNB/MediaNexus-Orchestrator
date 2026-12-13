package com.medianexus.orchestrator.mapper;

import com.medianexus.orchestrator.service.ltx.LtxRunLedger.RunRow;
import com.medianexus.orchestrator.service.ltx.LtxRunLedger.ItemRow;
import java.util.List;
import org.apache.ibatis.annotations.*;

@Mapper
public interface LtxRunMapper {
    @Update("""
        CREATE TABLE IF NOT EXISTS ltx_replacement_runs (
          id VARCHAR(36) PRIMARY KEY, scope VARCHAR(16) NOT NULL, status VARCHAR(32) NOT NULL,
          started_at VARCHAR(40) NOT NULL, finished_at VARCHAR(40) NULL,
          daily_days INT NOT NULL, weekly_days INT NOT NULL,
          scan_complete BOOLEAN NOT NULL DEFAULT FALSE,
          KEY idx_ltx_run_started (started_at)
        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci
        """)
    void createRuns();

    @Update("""
        CREATE TABLE IF NOT EXISTS ltx_replacement_items (
          id VARCHAR(36) PRIMARY KEY, run_id VARCHAR(36) NOT NULL, date_dir VARCHAR(32) NOT NULL,
          folder VARCHAR(1024) NOT NULL, is_temp BOOLEAN NOT NULL DEFAULT FALSE,
          outcome VARCHAR(16) NOT NULL, reason_code VARCHAR(64) NOT NULL,
          reason_label VARCHAR(128) NOT NULL, detail TEXT NOT NULL,
          task_id VARCHAR(36) NULL, task_status VARCHAR(32) NULL,
          stage VARCHAR(64) NOT NULL, candidate_key VARCHAR(64) NULL,
          progress_json LONGTEXT NULL,
          KEY idx_ltx_item_run (run_id, id), KEY idx_ltx_candidate (candidate_key)
        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci
        """)
    void createItems();

    @Update("""
        CREATE TABLE IF NOT EXISTS ltx_run_feedback (
          run_id VARCHAR(36) PRIMARY KEY, trigger_type VARCHAR(16), planned_count INT,
          finished_at VARCHAR(40), summary_json TEXT, report_json LONGTEXT,
          KEY idx_ltx_history (finished_at, run_id)
        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci
        """)
    void createFeedback();

    @Insert("""
        INSERT INTO ltx_run_feedback (run_id,trigger_type,planned_count)
        VALUES (#{id},#{triggerType},#{plannedCount})
        ON DUPLICATE KEY UPDATE planned_count=VALUES(planned_count)
        """)
    void plan(RunRow run);

    @Insert("""
        INSERT INTO ltx_run_feedback (run_id,finished_at,summary_json,report_json)
        VALUES (#{id},#{finished},#{summary},#{report})
        ON DUPLICATE KEY UPDATE summary_json=IFNULL(summary_json,VALUES(summary_json)),
          finished_at=IFNULL(finished_at,VALUES(finished_at)),report_json=IFNULL(report_json,VALUES(report_json))
        """)
    void archive(String id, String finished, String summary, String report);

    @Select("SELECT report_json FROM ltx_run_feedback WHERE run_id=#{id}")
    String report(String id);

    @Select("SELECT COUNT(*) FROM ltx_run_feedback WHERE finished_at IS NOT NULL")
    int historySize();

    @Select("""
        SELECT summary_json FROM ltx_run_feedback WHERE finished_at IS NOT NULL
        ORDER BY finished_at DESC, run_id DESC LIMIT 5 OFFSET #{offset}
        """)
    List<String> history(long offset);

    @Select("""
        SELECT l.task_id, l.stage, l.created_at FROM adult_magnet_ingest_task_logs l
        JOIN ltx_replacement_items i ON i.task_id=l.task_id
        WHERE i.run_id=#{runId} AND l.stage LIKE 'LTX_%' ORDER BY l.id
        """)
    List<com.medianexus.orchestrator.model.AdultMagnetIngestTaskLog> timeline(String runId);

    String RUNS = "SELECT r.*, f.trigger_type, f.planned_count FROM ltx_replacement_runs r "
            + "LEFT JOIN ltx_run_feedback f ON f.run_id=r.id ";

    @Select(RUNS + "WHERE r.finished_at IS NOT NULL AND f.report_json IS NULL")
    List<RunRow> missingReports();

    @Select(RUNS + "ORDER BY r.started_at DESC, r.id DESC")
    List<RunRow> runs();
    @Select(RUNS + "WHERE r.id=#{id}")
    RunRow run(String id);
    @Select("SELECT * FROM ltx_replacement_items WHERE task_id IS NOT NULL AND stage <> 'DONE' ORDER BY run_id,id")
    List<ItemRow> unresolvedItems();

    @Select("SELECT * FROM ltx_replacement_items WHERE run_id=#{runId} ORDER BY date_dir, folder, id")
    List<ItemRow> items(String runId);
    @Select("SELECT * FROM ltx_replacement_items WHERE candidate_key=#{key}")
    List<ItemRow> candidateItems(String key);
    @Select("SELECT * FROM ltx_replacement_items WHERE task_id=#{taskId}")
    ItemRow taskItem(String taskId);

    @Insert("""
        INSERT INTO ltx_replacement_runs
          (id,scope,status,started_at,finished_at,daily_days,weekly_days,scan_complete)
        VALUES (#{id},#{scope},#{status},#{startedAt},#{finishedAt},#{dailyDays},#{weeklyDays},#{scanComplete})
        ON DUPLICATE KEY UPDATE status=VALUES(status),finished_at=VALUES(finished_at),scan_complete=VALUES(scan_complete)
        """)
    void saveRun(RunRow row);

    @Insert("""
        INSERT INTO ltx_replacement_items
          (id,run_id,date_dir,folder,is_temp,outcome,reason_code,reason_label,detail,task_id,task_status,stage,candidate_key,progress_json)
        VALUES (#{id},#{runId},#{dateDir},#{folder},#{isTemp},#{outcome},#{reasonCode},#{reasonLabel},#{detail},
          #{taskId},#{taskStatus},#{stage},#{candidateKey},#{progressJson})
        ON DUPLICATE KEY UPDATE outcome=VALUES(outcome),reason_code=VALUES(reason_code),reason_label=VALUES(reason_label),
          detail=VALUES(detail),task_id=VALUES(task_id),task_status=VALUES(task_status),stage=VALUES(stage),
          candidate_key=VALUES(candidate_key),progress_json=VALUES(progress_json)
        """)
    void saveItem(ItemRow row);
}
