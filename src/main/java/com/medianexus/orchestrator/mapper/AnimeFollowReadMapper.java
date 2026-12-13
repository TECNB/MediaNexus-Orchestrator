package com.medianexus.orchestrator.mapper;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Set;
import java.util.HashSet;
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
                   r.created_at AS firstReceivedAt,t.id AS taskId,t.status,
                   CASE WHEN j.phase='FILES' THEN 'organizing'
                        WHEN j.phase IN ('REFRESH','VERIFY') THEN 'strm_delivery' ELSE t.stage END AS stage,t.release_title AS releaseTitle,
                   t.error_message AS errorMessage,t.created_at AS taskCreatedAt,t.finished_at AS finishedAt,
                   CASE WHEN t.release_guid LIKE 'anime-backfill:%' THEN 'BACKFILL' ELSE 'AUTO' END AS source,
                   CASE WHEN t.release_guid LIKE 'anime-backfill:%' THEN t.release_indexer END AS sourceGroup,
                   CASE WHEN t.release_guid LIKE 'anime-backfill:%' THEN SUBSTRING_INDEX(t.release_guid,':',-1) END AS batchId,
                   EXISTS (SELECT 1 FROM autobangumi_episode_attempts a WHERE a.parent_id=t.id) AS superseded,
                   m.submitted,m.organizing,m.delivery,m.resumed
            FROM autobangumi_release_receipts r
            LEFT JOIN anime_magnet_ingest_tasks t
              ON t.id=r.task_id OR t.attempt_group_id=r.task_id
            LEFT JOIN library_organization_journal j ON j.task_type='anime' AND j.task_id=t.id
            LEFT JOIN (
                SELECT task_id, MIN(CASE WHEN stage='submitted' THEN created_at END) AS submitted,
                    MIN(CASE WHEN stage='organizing' AND message='离线下载完成，开始整理文件'
                             OR message LIKE '确认下载成功%' THEN created_at END) AS organizing,
                    MIN(CASE WHEN stage IN ('delivery','strm_delivery') OR message='文件整理完成' THEN created_at END) AS delivery,
                    MAX(CASE WHEN stage IN ('organization_recovery','download_recovery') THEN created_at END) AS resumed
                FROM anime_magnet_ingest_task_logs WHERE level='INFO'
                  AND (stage IN ('submitted','organizing','delivery','strm_delivery','organization_recovery','download_recovery')
                       OR message LIKE '确认下载成功%') GROUP BY task_id
            ) m ON m.task_id=t.id
            WHERE r.instance_id='oracle-ab'
            ORDER BY r.created_at DESC,t.created_at DESC,t.id DESC
            """)
    List<EpisodeRow> episodes();

    /** 从完成交付的计划只投影正片集号，不把文件路径或发布元数据带到看板。 */
    @Select("""
            SELECT t.tmdb_id AS tmdbId,t.season_number AS season,t.id AS taskId,
                   JSON_ARRAYAGG(video.episode) AS episodes
            FROM anime_magnet_ingest_tasks t
            JOIN library_organization_journal j ON j.task_type='anime' AND j.task_id=t.id
            JOIN JSON_TABLE(IF(JSON_VALID(j.payload),j.payload,'{}'),
                    '$.decision.plan.publication.entries[*]' COLUMNS (
                        kind VARCHAR(24) PATH '$.kind', episode INT PATH '$.episode'
                    )) AS video ON video.kind='VIDEO' AND video.episode>0
            WHERE j.phase='MANUAL' AND j.status='COMPLETE' AND t.status='SUCCEEDED'
              AND t.tmdb_id>0 AND COALESCE(t.source_type,'')!='AUTOBANGUMI'
            GROUP BY t.tmdb_id,t.season_number,t.id,t.finished_at
            ORDER BY t.finished_at DESC,t.id DESC
            """)
    List<Publication> publications();

    record Publication(int tmdbId, int season, String taskId, String episodes) {
        public Set<Integer> videoNumbers(ObjectMapper json) {
            Set<Integer> videos = new HashSet<>();
            try {
                for (var entry : json.readTree(episodes)) videos.add(entry.asInt());
            } catch (com.fasterxml.jackson.core.JsonProcessingException unreadable) {
                throw new IllegalStateException("交付集号清单无法解析", unreadable);
            }
            return videos;
        }
    }
    record BindingRow(Integer ruleId, String intentJson, LocalDateTime createdAt) {}
    record EpisodeRow(String ruleId, String receiptTaskId, int episode, LocalDateTime firstReceivedAt,
                      String taskId, String status, String stage, String releaseTitle, String errorMessage,
                      LocalDateTime taskCreatedAt, LocalDateTime finishedAt, String source, String sourceGroup, String batchId, boolean superseded,
                      LocalDateTime submitted, LocalDateTime organizing, LocalDateTime delivery, LocalDateTime resumed) {}
}
