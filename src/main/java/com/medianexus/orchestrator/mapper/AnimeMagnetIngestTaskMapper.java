package com.medianexus.orchestrator.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.medianexus.orchestrator.model.AnimeMagnetIngestTask;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface AnimeMagnetIngestTaskMapper extends BaseMapper<AnimeMagnetIngestTask> {

    String EXPIRED_EPISODE = """
            source_type='AUTOBANGUMI' AND status='FAILED' AND stage='failed'
            AND openlist_task_id LIKE 'pat:%' AND organized_count=0
            AND (LOCATE('[OFFLINE_UNRESOLVED] 离线下载超时',error_message)=1
                 OR LOCATE('[OFFLINE_UNRESOLVED] 原下载记录缺失',error_message)=1)
            AND NOT EXISTS (SELECT 1 FROM library_organization_journal j
                             WHERE j.task_type='anime' AND j.task_id=anime_magnet_ingest_tasks.id)
            AND NOT EXISTS (SELECT 1 FROM autobangumi_episode_attempts a
                             WHERE a.parent_id=anime_magnet_ingest_tasks.id)
            """;

    @Select("SELECT id,tmdb_id,season_number,title,name,save_path,temp_path,magnet_hash,openlist_task_id,error_message "
            + "FROM anime_magnet_ingest_tasks WHERE " + EXPIRED_EPISODE)
    java.util.List<AnimeMagnetIngestTask> expiredEpisodes();

    @Update("""
            UPDATE anime_magnet_ingest_tasks
            SET error_message=CONCAT('[OFFLINE_EXPIRED] 已两次核实原任务缺失且无活动下载和暂存文件，原故障为 ',
                                     SUBSTRING(error_message,CHAR_LENGTH('[OFFLINE_UNRESOLVED] ')+1)), updated_at=NOW()
            WHERE id=#{id} AND BINARY openlist_task_id=#{openlistTaskId} AND magnet_hash=#{magnetHash}
              AND BINARY temp_path=#{tempPath} AND BINARY save_path=#{savePath}
              AND tmdb_id=#{tmdbId} AND season_number=#{seasonNumber} AND BINARY error_message=#{errorMessage} AND
            """ + EXPIRED_EPISODE)
    int confirmExpiredEpisode(AnimeMagnetIngestTask task);

    @Select("SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() "
            + "AND TABLE_NAME = 'anime_magnet_ingest_tasks' AND COLUMN_NAME = 'tmdb_seconds'")
    int countTmdbSecondsColumn();

    @Update("ALTER TABLE anime_magnet_ingest_tasks ADD COLUMN tmdb_seconds TEXT NULL")
    void addTmdbSecondsColumn();

    @Update("""
            UPDATE anime_magnet_ingest_tasks SET stage='strm_delivery'
             WHERE id=#{id} AND status='ORGANIZING' AND stage='organization_recovery'
               AND source_type='AUTOBANGUMI'
            """)
    int startEpisodeDelivery(String id);

    @Update("""
            CREATE TABLE IF NOT EXISTS anime_magnet_ingest_tasks (
                id VARCHAR(36) NOT NULL,
                status VARCHAR(32) NOT NULL,
                stage VARCHAR(64) NOT NULL,
                magnet TEXT NOT NULL,
                magnet_hash VARCHAR(64) NOT NULL,
                bgm_id VARCHAR(64) NULL,
                bgm_url VARCHAR(255) NULL,
                tmdb_id INT NULL,
                title VARCHAR(255) NOT NULL,
                name_cn VARCHAR(255) NULL,
                name VARCHAR(255) NULL,
                season_number INT NOT NULL,
                source_type VARCHAR(32) NULL,
                release_title VARCHAR(1024) NULL,
                release_indexer VARCHAR(255) NULL,
                release_size BIGINT NULL,
                release_indexer_id INT NULL,
                release_guid TEXT NULL,
                resolution_tags VARCHAR(255) NULL,
                quality_tag VARCHAR(32) NULL,
                dynamic_range_tags VARCHAR(255) NULL,
                save_path VARCHAR(1024) NOT NULL,
                temp_path VARCHAR(1024) NOT NULL,
                openlist_task_id VARCHAR(128) NULL,
                attempt_group_id VARCHAR(128) NULL,
                retry_of_task_type VARCHAR(32) NULL,
                retry_of_task_id VARCHAR(36) NULL,
                created_by_user_id BIGINT NULL,
                organized_count INT NOT NULL DEFAULT 0,
                skipped_count INT NOT NULL DEFAULT 0,
                error_message VARCHAR(1024) NULL,
                created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                finished_at DATETIME NULL,
                PRIMARY KEY (id),
                KEY idx_anime_magnet_tasks_hash_status (magnet_hash, status),
                KEY idx_anime_magnet_tasks_owner_created_at (created_by_user_id, created_at),
                KEY idx_anime_magnet_tasks_attempt_group (attempt_group_id, created_at),
                KEY idx_anime_magnet_tasks_created_at (created_at)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci
            """)
    void createTableIfNotExists();

    @Select("""
            SELECT COUNT(*)
            FROM information_schema.COLUMNS
            WHERE TABLE_SCHEMA = DATABASE()
              AND TABLE_NAME = 'anime_magnet_ingest_tasks'
              AND COLUMN_NAME = 'tmdb_id'
            """)
    Integer countCatalogIdentityColumns();

    @Update("""
            ALTER TABLE anime_magnet_ingest_tasks
            ADD COLUMN tmdb_id INT NULL AFTER bgm_url
            """)
    void addCatalogIdentityColumns();

    @Select("""
            SELECT COUNT(*)
            FROM information_schema.COLUMNS
            WHERE TABLE_SCHEMA = DATABASE()
              AND TABLE_NAME = 'anime_magnet_ingest_tasks'
              AND COLUMN_NAME = 'bgm_id'
              AND IS_NULLABLE = 'NO'
            """)
    Integer countRequiredBgmIdColumns();

    @Update("""
            ALTER TABLE anime_magnet_ingest_tasks
            MODIFY COLUMN bgm_id VARCHAR(64) NULL
            """)
    void makeBgmIdNullable();

    @Select("""
            SELECT COUNT(*)
            FROM information_schema.COLUMNS
            WHERE TABLE_SCHEMA = DATABASE()
              AND TABLE_NAME = 'anime_magnet_ingest_tasks'
              AND COLUMN_NAME = 'attempt_group_id'
            """)
    Integer countAttemptChainColumns();

    @Update("""
            ALTER TABLE anime_magnet_ingest_tasks
            ADD COLUMN attempt_group_id VARCHAR(128) NULL AFTER openlist_task_id,
            ADD COLUMN retry_of_task_type VARCHAR(32) NULL AFTER attempt_group_id,
            ADD COLUMN retry_of_task_id VARCHAR(36) NULL AFTER retry_of_task_type
            """)
    void addAttemptChainColumns();

    @Select("""
            SELECT COUNT(*)
            FROM information_schema.STATISTICS
            WHERE TABLE_SCHEMA = DATABASE()
              AND TABLE_NAME = 'anime_magnet_ingest_tasks'
              AND INDEX_NAME = 'idx_anime_magnet_tasks_attempt_group'
            """)
    Integer countAttemptGroupIndex();

    @Update("""
            CREATE INDEX idx_anime_magnet_tasks_attempt_group
            ON anime_magnet_ingest_tasks (attempt_group_id, created_at)
            """)
    void addAttemptGroupIndex();

    @Select("""
            SELECT COUNT(*)
            FROM information_schema.COLUMNS
            WHERE TABLE_SCHEMA = DATABASE()
              AND TABLE_NAME = 'anime_magnet_ingest_tasks'
              AND COLUMN_NAME = 'source_type'
            """)
    Integer countSourceTypeColumn();

    @Update("""
            ALTER TABLE anime_magnet_ingest_tasks
            ADD COLUMN source_type VARCHAR(32) NULL AFTER season_number,
            ADD COLUMN release_title VARCHAR(1024) NULL AFTER source_type,
            ADD COLUMN release_indexer VARCHAR(255) NULL AFTER release_title,
            ADD COLUMN release_size BIGINT NULL AFTER release_indexer,
            ADD COLUMN release_indexer_id INT NULL AFTER release_size,
            ADD COLUMN release_guid TEXT NULL AFTER release_indexer_id,
            ADD COLUMN resolution_tags VARCHAR(255) NULL AFTER release_guid,
            ADD COLUMN quality_tag VARCHAR(32) NULL AFTER resolution_tags,
            ADD COLUMN dynamic_range_tags VARCHAR(255) NULL AFTER quality_tag
            """)
    void addReleaseMetadataColumns();

    @Select("""
            SELECT COUNT(*)
            FROM information_schema.COLUMNS
            WHERE TABLE_SCHEMA = DATABASE()
              AND TABLE_NAME = 'anime_magnet_ingest_tasks'
              AND COLUMN_NAME = 'release_guid'
              AND DATA_TYPE IN ('char', 'varchar', 'tinytext')
            """)
    Integer countNarrowReleaseGuidColumn();

    @Update("""
            ALTER TABLE anime_magnet_ingest_tasks
            MODIFY COLUMN release_guid TEXT NULL
            """)
    void widenReleaseGuidColumn();

    @Select("""
            SELECT COUNT(*)
            FROM information_schema.COLUMNS
            WHERE TABLE_SCHEMA = DATABASE()
              AND TABLE_NAME = 'anime_magnet_ingest_tasks'
              AND COLUMN_NAME = 'created_by_user_id'
            """)
    Integer countCreatedByUserIdColumn();

    @Update("""
            ALTER TABLE anime_magnet_ingest_tasks
            ADD COLUMN created_by_user_id BIGINT NULL AFTER openlist_task_id
            """)
    void addCreatedByUserIdColumn();

    @Select("""
            SELECT COUNT(*)
            FROM information_schema.STATISTICS
            WHERE TABLE_SCHEMA = DATABASE()
              AND TABLE_NAME = 'anime_magnet_ingest_tasks'
              AND INDEX_NAME = 'idx_anime_magnet_tasks_owner_created_at'
            """)
    Integer countOwnerCreatedAtIndex();

    @Update("""
            CREATE INDEX idx_anime_magnet_tasks_owner_created_at
            ON anime_magnet_ingest_tasks (created_by_user_id, created_at)
            """)
    void addOwnerCreatedAtIndex();
}
