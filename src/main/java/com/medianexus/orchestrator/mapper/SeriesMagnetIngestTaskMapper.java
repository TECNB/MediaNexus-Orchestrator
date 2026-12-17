package com.medianexus.orchestrator.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.medianexus.orchestrator.model.SeriesMagnetIngestTask;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface SeriesMagnetIngestTaskMapper extends BaseMapper<SeriesMagnetIngestTask> {

    @Select("SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() "
            + "AND TABLE_NAME = 'series_magnet_ingest_tasks' AND COLUMN_NAME = 'tmdb_seconds'")
    int countTmdbSecondsColumn();

    @Update("ALTER TABLE series_magnet_ingest_tasks ADD COLUMN tmdb_seconds TEXT NULL")
    void addTmdbSecondsColumn();

    @Select("SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() "
            + "AND TABLE_NAME = 'series_magnet_ingest_tasks' AND COLUMN_NAME = 'combination_id'")
    int countCombinationColumn();

    @Update("ALTER TABLE series_magnet_ingest_tasks ADD COLUMN combination_id VARCHAR(36) NULL, "
            + "ADD COLUMN selected_episodes TEXT NULL")
    void addCombinationColumns();

    @Update("""
            CREATE TABLE IF NOT EXISTS series_magnet_ingest_tasks (
                id VARCHAR(36) NOT NULL,
                status VARCHAR(32) NOT NULL,
                stage VARCHAR(64) NOT NULL,
                magnet TEXT NOT NULL,
                magnet_hash VARCHAR(64) NOT NULL,
                title VARCHAR(255) NOT NULL,
                original_title VARCHAR(255) NULL,
                season_number INT NOT NULL,
                tmdb_id INT NULL,
                task_product_type VARCHAR(32) NOT NULL DEFAULT 'SERIES',
                source_type VARCHAR(32) NULL,
                release_title VARCHAR(1024) NULL,
                release_indexer VARCHAR(255) NULL,
                release_size BIGINT NULL,
                release_indexer_id INT NULL,
                release_guid TEXT NULL,
                resolution_tags VARCHAR(255) NULL,
                quality_tag VARCHAR(32) NULL,
                dynamic_range_tags VARCHAR(255) NULL,
                series_name VARCHAR(255) NOT NULL,
                season_folder VARCHAR(255) NOT NULL,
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
                KEY idx_series_magnet_tasks_hash_status (magnet_hash, status),
                KEY idx_series_magnet_tasks_owner_created_at (created_by_user_id, created_at),
                KEY idx_series_magnet_tasks_attempt_group (attempt_group_id, created_at),
                KEY idx_series_magnet_tasks_created_at (created_at)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci
            """)
    void createTableIfNotExists();

    @Select("""
            SELECT COUNT(*)
            FROM information_schema.COLUMNS
            WHERE TABLE_SCHEMA = DATABASE()
              AND TABLE_NAME = 'series_magnet_ingest_tasks'
              AND COLUMN_NAME = 'tmdb_id'
            """)
    Integer countCatalogIdentityColumns();

    @Update("""
            ALTER TABLE series_magnet_ingest_tasks
            ADD COLUMN tmdb_id INT NULL AFTER season_number
            """)
    void addCatalogIdentityColumns();

    @Select("""
            SELECT COUNT(*)
            FROM information_schema.COLUMNS
            WHERE TABLE_SCHEMA = DATABASE()
              AND TABLE_NAME = 'series_magnet_ingest_tasks'
              AND COLUMN_NAME = 'attempt_group_id'
            """)
    Integer countAttemptChainColumns();

    @Update("""
            ALTER TABLE series_magnet_ingest_tasks
            ADD COLUMN attempt_group_id VARCHAR(128) NULL AFTER openlist_task_id,
            ADD COLUMN retry_of_task_type VARCHAR(32) NULL AFTER attempt_group_id,
            ADD COLUMN retry_of_task_id VARCHAR(36) NULL AFTER retry_of_task_type
            """)
    void addAttemptChainColumns();

    @Select("""
            SELECT COUNT(*)
            FROM information_schema.STATISTICS
            WHERE TABLE_SCHEMA = DATABASE()
              AND TABLE_NAME = 'series_magnet_ingest_tasks'
              AND INDEX_NAME = 'idx_series_magnet_tasks_attempt_group'
            """)
    Integer countAttemptGroupIndex();

    @Update("""
            CREATE INDEX idx_series_magnet_tasks_attempt_group
            ON series_magnet_ingest_tasks (attempt_group_id, created_at)
            """)
    void addAttemptGroupIndex();

    @Select("""
            SELECT COUNT(*)
            FROM information_schema.COLUMNS
            WHERE TABLE_SCHEMA = DATABASE()
              AND TABLE_NAME = 'series_magnet_ingest_tasks'
              AND COLUMN_NAME = 'source_type'
            """)
    Integer countSourceTypeColumn();

    @Select("""
            SELECT COUNT(*)
            FROM information_schema.COLUMNS
            WHERE TABLE_SCHEMA = DATABASE()
              AND TABLE_NAME = 'series_magnet_ingest_tasks'
              AND COLUMN_NAME = 'task_product_type'
            """)
    Integer countTaskProductTypeColumn();

    @Update("""
            ALTER TABLE series_magnet_ingest_tasks
            ADD COLUMN task_product_type VARCHAR(32) NOT NULL DEFAULT 'SERIES' AFTER season_number
            """)
    void addTaskProductTypeColumn();

    @Update("""
            ALTER TABLE series_magnet_ingest_tasks
            ADD COLUMN source_type VARCHAR(32) NULL AFTER season_number,
            ADD COLUMN release_title VARCHAR(1024) NULL AFTER source_type,
            ADD COLUMN release_indexer VARCHAR(255) NULL AFTER release_title,
            ADD COLUMN release_size BIGINT NULL AFTER release_indexer,
            ADD COLUMN release_indexer_id INT NULL AFTER release_size,
            ADD COLUMN release_guid TEXT NULL AFTER release_indexer_id,
            ADD COLUMN resolution_tags VARCHAR(255) NULL AFTER release_guid
            """)
    void addReleaseMetadataColumns();

    @Select("""
            SELECT COUNT(*)
            FROM information_schema.COLUMNS
            WHERE TABLE_SCHEMA = DATABASE()
              AND TABLE_NAME = 'series_magnet_ingest_tasks'
              AND COLUMN_NAME = 'release_guid'
              AND DATA_TYPE IN ('char', 'varchar', 'tinytext')
            """)
    Integer countNarrowReleaseGuidColumn();

    @Update("""
            ALTER TABLE series_magnet_ingest_tasks
            MODIFY COLUMN release_guid TEXT NULL
            """)
    void widenReleaseGuidColumn();

    @Select("""
            SELECT COUNT(*)
            FROM information_schema.COLUMNS
            WHERE TABLE_SCHEMA = DATABASE()
              AND TABLE_NAME = 'series_magnet_ingest_tasks'
              AND COLUMN_NAME = 'quality_tag'
            """)
    Integer countQualityTagColumn();

    @Update("""
            ALTER TABLE series_magnet_ingest_tasks
            ADD COLUMN quality_tag VARCHAR(32) NULL AFTER season_number
            """)
    void addQualityTagColumn();

    @Select("""
            SELECT COUNT(*)
            FROM information_schema.COLUMNS
            WHERE TABLE_SCHEMA = DATABASE()
              AND TABLE_NAME = 'series_magnet_ingest_tasks'
              AND COLUMN_NAME = 'dynamic_range_tags'
            """)
    Integer countDynamicRangeTagsColumn();

    @Update("""
            ALTER TABLE series_magnet_ingest_tasks
            ADD COLUMN dynamic_range_tags VARCHAR(255) NULL AFTER quality_tag
            """)
    void addDynamicRangeTagsColumn();
}
