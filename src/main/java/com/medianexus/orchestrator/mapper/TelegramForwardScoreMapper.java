package com.medianexus.orchestrator.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.medianexus.orchestrator.model.TelegramForwardScore;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface TelegramForwardScoreMapper extends BaseMapper<TelegramForwardScore> {
    @Update("""
            CREATE TABLE IF NOT EXISTS telegram_forward_scores (
                id VARCHAR(160) NOT NULL,
                run_day DATE NOT NULL,
                score DECIMAL(3,1) NOT NULL,
                badge TINYINT NOT NULL,
                file_key VARCHAR(160) NOT NULL,
                main_library_path VARCHAR(1024) NULL,
                folder_name VARCHAR(512) NULL,
                file_count INT NOT NULL,
                movie_id VARCHAR(64) NULL,
                boxset_id VARCHAR(64) NULL,
                original_sha CHAR(64) NULL,
                badged_sha CHAR(64) NULL,
                boxset_badged_sha CHAR(64) NULL,
                poster_frozen TINYINT NOT NULL DEFAULT 0,
                score_written_at DATETIME NULL,
                badge_written_at DATETIME NULL,
                PRIMARY KEY (id),
                KEY idx_telegram_forward_scores_boxset (boxset_id, poster_frozen)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci
            """)
    void createTableIfNotExists();
}
