package com.medianexus.orchestrator.mapper;

import java.util.List;
import org.apache.ibatis.annotations.*;

@Mapper
public interface OrganizationJournalMapper {
    @Update("""
        CREATE TABLE IF NOT EXISTS library_organization_journal (
          task_type VARCHAR(16) NOT NULL, task_id VARCHAR(64) NOT NULL,
          payload LONGTEXT NOT NULL, phase VARCHAR(16) NOT NULL, status VARCHAR(16) NOT NULL,
          version BIGINT NOT NULL DEFAULT 0, owner_token VARCHAR(80) NOT NULL,
          next_check BIGINT NOT NULL DEFAULT 0, attempt INT NOT NULL DEFAULT 0,
          last_error VARCHAR(256), PRIMARY KEY(task_type, task_id), INDEX recovery_due(status,next_check)
        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
        """)
    void createTable();

    record Row(String taskType, String taskId, String payload, String phase, String status,
               long version, String ownerToken, long nextCheck, int attempt, String lastError) {}

    @Insert("""
        INSERT INTO library_organization_journal(task_type,task_id,payload,phase,status,owner_token)
        VALUES(#{type},#{id},#{payload},'FILES','RUNNING',#{owner})
        """)
    int insert(@Param("type") String type, @Param("id") String id, @Param("payload") String payload, @Param("owner") String owner);

    @Insert("""
        INSERT INTO library_organization_journal(task_type,task_id,payload,phase,status,owner_token)
        VALUES(#{type},#{id},#{payload},'MANUAL','RUNNING',#{owner})
        """)
    int insertManual(@Param("type") String type, @Param("id") String id, @Param("payload") String payload,
                     @Param("owner") String owner);

    @Update("""
        <script>
        UPDATE <choose>
          <when test="type == 'movie'">movie_magnet_ingest_tasks</when>
          <when test="type == 'series'">series_magnet_ingest_tasks</when>
          <otherwise>anime_magnet_ingest_tasks</otherwise>
        </choose>
        SET stage=#{stage}, status=#{status}, error_message=#{error}, updated_at=NOW(),
            finished_at=IF(#{status}='FAILED', NOW(), NULL)
        WHERE id=#{id} AND status='ORGANIZING'
        </script>
        """)
    int manualStage(@Param("type") String type, @Param("id") String id, @Param("stage") String stage,
                    @Param("status") String status, @Param("error") String error);

    @Update("""
        UPDATE series_magnet_ingest_tasks t
        LEFT JOIN series_magnet_ingest_tasks n ON n.id != t.id AND
          (n.retry_of_task_id=t.id OR (n.attempt_group_id=t.attempt_group_id AND n.created_at>=t.created_at)
           OR (n.save_path=t.save_path AND n.created_at>=t.created_at))
        SET t.stage='organizing', t.status='ORGANIZING', t.error_message=NULL, t.finished_at=NULL, t.updated_at=NOW()
        WHERE t.id=#{id} AND t.created_by_user_id=#{user} AND t.magnet_hash=#{hash}
          AND t.temp_path=#{temp} AND t.save_path=#{target} AND t.tmdb_id=#{tmdb} AND t.season_number=#{season}
          AND t.status='FAILED' AND t.stage='stopped' AND n.id IS NULL
        """)
    int reopenReceipt(@Param("id") String id, @Param("user") Long user, @Param("hash") String hash,
                      @Param("temp") String temp, @Param("target") String target,
                      @Param("tmdb") Integer tmdb, @Param("season") Integer season);

    /** 通知回执不改变确认版本，也不能覆盖并发确认后的调度时间。 */
    @Update("""
        UPDATE library_organization_journal SET next_check=9223372036854775807
        WHERE task_type=#{row.taskType} AND task_id=#{row.taskId} AND phase='MANUAL' AND status='WAITING'
          AND version=#{row.version} AND owner_token=#{row.ownerToken} AND next_check=0
        """)
    int finishMissingNotice(@Param("row") Row row);

    @Select("""
        SELECT task_type AS taskType,task_id AS taskId,payload,phase,status,version,owner_token AS ownerToken,
               next_check AS nextCheck,attempt,last_error AS lastError
        FROM library_organization_journal WHERE task_type=#{type} AND task_id=#{id}
        """)
    Row get(@Param("type") String type, @Param("id") String id);

    @Select("""
        SELECT task_type AS taskType,task_id AS taskId,payload,phase,status,version,owner_token AS ownerToken,
               next_check AS nextCheck,attempt,last_error AS lastError
        FROM library_organization_journal WHERE status NOT IN ('COMPLETE','ISOLATED') AND next_check<=#{now}
        AND (task_type>#{afterType} OR (task_type=#{afterType} AND task_id>#{afterId}))
        ORDER BY task_type,task_id LIMIT 8
        """)
    List<Row> due(@Param("now") long now, @Param("afterType") String afterType, @Param("afterId") String afterId);

    @Select("""
        SELECT task_type AS taskType,task_id AS taskId,payload,phase,status,version,owner_token AS ownerToken,
               next_check AS nextCheck,attempt,last_error AS lastError
        FROM library_organization_journal WHERE status='COMPLETE' AND next_check BETWEEN 1 AND #{now}
          AND phase='MANUAL' AND task_type IN ('movie','series','anime') ORDER BY next_check LIMIT 1
        """)
    Row dueCleanup(@Param("now") long now);

    @Update("""
        UPDATE library_organization_journal SET owner_token=#{owner},version=version+1
        WHERE task_type=#{row.taskType} AND task_id=#{row.taskId} AND version=#{row.version} AND owner_token=#{row.ownerToken}
        """)
    int claim(@Param("row") Row row, @Param("owner") String owner);

    @Update("""
        UPDATE library_organization_journal SET owner_token=#{owner},version=version+1,
          phase=CASE WHEN phase='FILES' THEN 'REFRESH' ELSE phase END,status='WAITING',last_error=NULL,next_check=0
        WHERE task_type='anime' AND task_id=#{row.taskId} AND phase=#{row.phase}
          AND phase IN ('FILES','REFRESH','VERIFY') AND status NOT IN ('COMPLETE','ISOLATED')
          AND version=#{row.version} AND owner_token=#{row.ownerToken}
        """)
    int confirmObservedFiles(@Param("row") Row row,@Param("owner") String owner);

    /** Preserve the original failure and snapshot. Only a verified successor can retire its exclusion. */
    @Update("""
        UPDATE library_organization_journal SET phase='SUPERSEDED', version=version+1
        WHERE task_type=#{row.taskType} AND task_id=#{row.taskId} AND version=#{row.version}
          AND phase='VERIFY' AND status='ISOLATED' AND owner_token=#{row.ownerToken}
        """)
    int supersedeIsolated(@Param("row") Row row);

    @Update("""
        UPDATE library_organization_journal SET owner_token=CONCAT('RETIRED:',#{owner}),version=version+1
        WHERE owner_token=#{owner} AND status <> 'COMPLETE'
        """)
    int retireOwner(@Param("owner") String owner);

    @Select("""
        SELECT task_type AS taskType,task_id AS taskId,payload,phase,status,version,owner_token AS ownerToken,
               next_check AS nextCheck,attempt,last_error AS lastError
        FROM library_organization_journal WHERE status <> 'COMPLETE'
        """)
    List<Row> unfinished();

    @Update("""
        UPDATE library_organization_journal SET payload=#{payload},phase=#{phase},status=#{status},version=version+1,
               next_check=#{next},attempt=#{attempt},last_error=#{error}
        WHERE task_type=#{row.taskType} AND task_id=#{row.taskId} AND version=#{row.version} AND owner_token=#{row.ownerToken}
        """)
    int checkpoint(@Param("row") Row row, @Param("payload") String payload, @Param("phase") String phase,
                   @Param("status") String status, @Param("next") long next, @Param("attempt") int attempt,
                   @Param("error") String error);
}
