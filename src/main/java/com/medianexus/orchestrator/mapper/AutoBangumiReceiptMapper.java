package com.medianexus.orchestrator.mapper;

import org.apache.ibatis.annotations.*;
import com.medianexus.orchestrator.model.AnimeMagnetIngestTask;
import java.util.List;

@Mapper
public interface AutoBangumiReceiptMapper {
    @Update("""
        CREATE TABLE IF NOT EXISTS autobangumi_release_receipts (
          task_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
          instance_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
          rule_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
          btih CHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
          raw_episode INT NOT NULL, episode_offset INT NOT NULL, expected_episode INT NOT NULL,
          tmdb_id INT NOT NULL, season_number INT NOT NULL,
          created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
          UNIQUE KEY uk_ab_hash(instance_id, rule_id, btih),
          UNIQUE KEY uk_ab_episode(tmdb_id, season_number, expected_episode)
        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
        """)
    void createTableIfNotExists();

    // 原表保留每集唯一占位。后续尝试有自己的 hash 和偏移，不能借用原资源凭据。
    @Update("""
        CREATE TABLE IF NOT EXISTS autobangumi_episode_attempts (
          task_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
          parent_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
          instance_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
          rule_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
          btih CHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
          raw_episode INT NOT NULL, episode_offset INT NOT NULL, expected_episode INT NOT NULL,
          tmdb_id INT NOT NULL, season_number INT NOT NULL
        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
        """)
    void createAttempts();

    @Insert("""
        INSERT INTO autobangumi_episode_attempts
        (task_id,parent_id,instance_id,rule_id,btih,raw_episode,episode_offset,expected_episode,tmdb_id,season_number)
        VALUES (#{r.taskId},#{parent},#{r.instanceId},#{r.ruleId},#{r.btih},#{r.rawEpisode},#{r.episodeOffset},
                #{r.expectedEpisode},#{r.tmdbId},#{r.seasonNumber})
        """)
    int insertAttempt(@Param("r") Receipt receipt, @Param("parent") String parent);

    @Update("""
        UPDATE anime_magnet_ingest_tasks SET attempt_group_id=#{root}, retry_of_task_type='ANIME', retry_of_task_id=#{parent}
        WHERE id=#{id}
        """)
    int linkAttempt(@Param("id") String id, @Param("root") String root, @Param("parent") String parent);

    @Insert("""
        INSERT INTO autobangumi_release_receipts
        (task_id,instance_id,rule_id,btih,raw_episode,episode_offset,expected_episode,tmdb_id,season_number)
        VALUES (#{taskId},#{instanceId},#{ruleId},#{btih},#{rawEpisode},#{episodeOffset},#{expectedEpisode},#{tmdbId},#{seasonNumber})
        """)
    int insert(Receipt receipt);

    @Select("""
        SELECT task_id AS taskId, instance_id AS instanceId, rule_id AS ruleId, btih,
               raw_episode AS rawEpisode, episode_offset AS episodeOffset, expected_episode AS expectedEpisode,
               tmdb_id AS tmdbId, season_number AS seasonNumber
        FROM autobangumi_release_receipts WHERE task_id=#{id}
        UNION ALL SELECT task_id,instance_id,rule_id,btih,raw_episode,episode_offset,expected_episode,tmdb_id,season_number
        FROM autobangumi_episode_attempts WHERE task_id=#{id}
        """)
    Receipt find(@Param("id") String id);
    @Update("""
        UPDATE anime_magnet_ingest_tasks SET release_indexer=#{group}, release_guid=CONCAT('anime-backfill:',#{operationId})
        WHERE id=#{id} AND source_type='AUTOBANGUMI'
        """)
    int markBackfill(@Param("id") String id, @Param("group") String group, @Param("operationId") String operationId);

    @Select("""
        SELECT COUNT(*) FROM anime_magnet_ingest_tasks t
        JOIN (
          SELECT task_id FROM autobangumi_release_receipts
          WHERE tmdb_id=#{tmdbId} AND season_number=#{season} AND expected_episode=#{episode}
          UNION ALL
          SELECT task_id FROM autobangumi_episode_attempts
          WHERE tmdb_id=#{tmdbId} AND season_number=#{season} AND expected_episode=#{episode}
        ) r ON r.task_id=t.id
        WHERE t.status='FAILED'
        """)
    int failedAttempts(@Param("tmdbId") int tmdbId, @Param("season") int season, @Param("episode") int episode);

    @Select("""
        SELECT task_id FROM autobangumi_release_receipts
        WHERE tmdb_id=#{tmdbId} AND season_number=#{season} AND expected_episode=#{episode}
        """)
    String episodeTask(@Param("tmdbId") int tmdbId, @Param("season") int season, @Param("episode") int episode);

    @Select("""
        SELECT id, CASE WHEN EXISTS (SELECT 1 FROM library_organization_journal j
                WHERE j.task_type='anime' AND j.task_id=t.id AND j.status NOT IN ('COMPLETE','ISOLATED'))
                THEN 'ORGANIZING' ELSE status END AS status,
                stage,error_message AS errorMessage,openlist_task_id AS openlistTaskId FROM anime_magnet_ingest_tasks t
        WHERE id=#{id} OR attempt_group_id=#{id}
        ORDER BY created_at DESC, EXISTS (SELECT 1 FROM autobangumi_episode_attempts a WHERE a.parent_id=t.id), id DESC FOR UPDATE
        """)
    List<AnimeMagnetIngestTask> attempts(@Param("id") String id);

    record Receipt(String taskId, String instanceId, String ruleId, String btih, int rawEpisode,
                   int episodeOffset, int expectedEpisode, int tmdbId, int seasonNumber) {}
}
