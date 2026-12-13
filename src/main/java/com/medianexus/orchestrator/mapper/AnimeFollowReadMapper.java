package com.medianexus.orchestrator.mapper;

import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface AnimeFollowReadMapper {
    @Select("SELECT rule_id AS ruleId,intent_json AS intentJson,created_at AS createdAt FROM autobangumi_bindings")
    List<BindingRow> bindings();

    @Select("""
            SELECT r.rule_id AS ruleId,r.task_id AS receiptTaskId,r.expected_episode AS episode,
                   r.created_at AS firstReceivedAt,t.id AS taskId,t.status,t.stage,t.release_title AS releaseTitle,
                   t.error_message AS errorMessage,t.created_at AS taskCreatedAt,t.finished_at AS finishedAt,
                   CASE WHEN original.release_guid LIKE 'anime-backfill:%' THEN 'BACKFILL' ELSE 'AUTO' END AS source,
                   CASE WHEN original.release_guid LIKE 'anime-backfill:%' THEN original.release_indexer END AS sourceGroup
            FROM autobangumi_release_receipts r
            LEFT JOIN anime_magnet_ingest_tasks original ON original.id=r.task_id
            LEFT JOIN anime_magnet_ingest_tasks t
              ON t.id=r.task_id OR t.attempt_group_id=r.task_id
            WHERE r.instance_id='oracle-ab'
            ORDER BY r.created_at DESC,t.created_at DESC,t.id DESC
            """)
    List<EpisodeRow> episodes();

    record BindingRow(Integer ruleId, String intentJson, LocalDateTime createdAt) {}
    record EpisodeRow(String ruleId, String receiptTaskId, int episode, LocalDateTime firstReceivedAt,
                      String taskId, String status, String stage, String releaseTitle, String errorMessage,
                      LocalDateTime taskCreatedAt, LocalDateTime finishedAt, String source, String sourceGroup) {}
}
