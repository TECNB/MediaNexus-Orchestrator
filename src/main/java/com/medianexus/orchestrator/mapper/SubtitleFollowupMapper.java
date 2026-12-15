package com.medianexus.orchestrator.mapper;

import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.*;

@Mapper
public interface SubtitleFollowupMapper {
    record Job(String kind, String taskId, long owner, String title, Integer season, String state,
               String message, String workId, LocalDateTime updatedAt) {}

    @Update("""
        CREATE TABLE IF NOT EXISTS subtitle_followups (
          kind VARCHAR(16) NOT NULL, task_id VARCHAR(64) NOT NULL, owner BIGINT NOT NULL,
          title VARCHAR(512) NOT NULL, season INT, state VARCHAR(16) NOT NULL,
          message VARCHAR(255) NOT NULL, work_id VARCHAR(128),
          updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
          PRIMARY KEY(kind,task_id), INDEX subtitle_queue(state,updated_at), INDEX subtitle_owner(owner,state)
        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
        """)
    void createTable();

    @Insert("""
        INSERT INTO subtitle_followups(kind,task_id,owner,title,season,state,message)
        VALUES(#{kind},#{taskId},#{owner},#{title},#{season},'WAITING','等待搜寻字幕')
        ON DUPLICATE KEY UPDATE task_id=task_id
        """)
    void enqueue(Job job);

    String COLUMNS = "s.kind,s.task_id AS taskId,s.owner,s.title,s.season,s.state,s.message,s.work_id AS workId,s.updated_at AS updatedAt";

    @Select("SELECT " + COLUMNS + " FROM subtitle_followups s WHERE (s.state='WAITING' "
            + "OR (s.state='PROBE1' AND s.updated_at <= NOW(3) - INTERVAL 12 SECOND) "
            + "OR (s.state='PROBE2' AND s.updated_at <= NOW(3) - INTERVAL 30 SECOND) "
            + "OR (s.state='PROBE3' AND s.updated_at <= NOW(3) - INTERVAL 60 SECOND)) "
            + "AND EXISTS (SELECT 1 FROM strm_delivery d WHERE d.task_type IN (s.kind,CONCAT('manual_',s.kind)) "
            + "AND d.task_id=s.task_id AND d.phase='COMPLETE') AND ("
            + "(s.kind='series' AND EXISTS (SELECT 1 FROM series_magnet_ingest_tasks t WHERE t.id=s.task_id AND t.status='SUCCEEDED')) OR "
            + "(s.kind='movie' AND EXISTS (SELECT 1 FROM movie_magnet_ingest_tasks t WHERE t.id=s.task_id AND t.status='SUCCEEDED')) OR "
            + "(s.kind='anime' AND EXISTS (SELECT 1 FROM anime_magnet_ingest_tasks t WHERE t.id=s.task_id AND t.status='SUCCEEDED'))) "
            + "ORDER BY s.updated_at LIMIT 1")
    Job next();

    @Select("SELECT " + COLUMNS + " FROM subtitle_followups s WHERE kind=#{kind} AND task_id=#{id}")
    Job get(@Param("kind") String kind, @Param("id") String id);

    @Select("SELECT " + COLUMNS + " FROM subtitle_followups s WHERE owner=#{owner} AND state='MANUAL' ORDER BY updated_at DESC")
    List<Job> reminders(long owner);

    @Select("SELECT " + COLUMNS + " FROM subtitle_followups s WHERE state='MANUAL' AND work_id IS NOT NULL "
            + "AND message LIKE '已补充 0/%' AND updated_at BETWEEN NOW() - INTERVAL 1 DAY AND NOW() - INTERVAL 3 MINUTE "
            + "ORDER BY updated_at DESC LIMIT 20")
    List<Job> recentUnfilled();

    @Update("""
        UPDATE subtitle_followups SET state=#{state},message=#{message},work_id=#{work},updated_at=NOW(3)
        WHERE kind=#{job.kind} AND task_id=#{job.taskId} AND state=#{job.state}
        """)
    int transition(@Param("job") Job job, @Param("state") String state, @Param("message") String message, @Param("work") String work);

    @Update("""
        UPDATE subtitle_followups SET state='MANUAL',message='字幕处理曾中断，请核对已有字幕',updated_at=NOW(3)
        WHERE state='RUNNING' AND updated_at < NOW() - INTERVAL 15 MINUTE
        """)
    void interrupted();
}
