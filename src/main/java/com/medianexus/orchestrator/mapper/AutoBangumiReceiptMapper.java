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
        """)
    Receipt find(@Param("id") String id);
    @Update("""
        UPDATE anime_magnet_ingest_tasks SET release_indexer=#{group}, release_guid=CONCAT('anime-backfill:',#{operationId})
        WHERE id=#{id} AND source_type='AUTOBANGUMI'
        """)
    int markBackfill(@Param("id") String id, @Param("group") String group, @Param("operationId") String operationId);

    @Select("""
        SELECT task_id FROM autobangumi_release_receipts
        WHERE tmdb_id=#{tmdbId} AND season_number=#{season} AND expected_episode=#{episode}
        """)
    String episodeTask(@Param("tmdbId") int tmdbId, @Param("season") int season, @Param("episode") int episode);

    @Select("""
        SELECT id,status,stage,openlist_task_id AS openlistTaskId FROM anime_magnet_ingest_tasks
        WHERE id=#{id} OR attempt_group_id=#{id} ORDER BY created_at DESC,id DESC
        """)
    List<AnimeMagnetIngestTask> attempts(@Param("id") String id);

    record Receipt(String taskId, String instanceId, String ruleId, String btih, int rawEpisode,
                   int episodeOffset, int expectedEpisode, int tmdbId, int seasonNumber) {}
}
