package com.medianexus.orchestrator.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.medianexus.orchestrator.model.TelegramForwardScore;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Update;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Insert;

@Mapper
public interface TelegramForwardScoreMapper extends BaseMapper<TelegramForwardScore> {
    @Update("""
        CREATE TABLE IF NOT EXISTS telegram_manual_ratings (
            identity_hash CHAR(64) PRIMARY KEY, rating DECIMAL(3,1) NOT NULL
        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
        """)
    void createManualRatings();

    record ManualRating(String identityHash, double rating) {}

    @Select("SELECT identity_hash AS identityHash, rating FROM telegram_manual_ratings")
    java.util.List<ManualRating> manualRatings();

    @Insert("INSERT INTO telegram_manual_ratings(identity_hash,rating) VALUES(#{hash},#{rating})")
    void saveManualRating(String hash, double rating);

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

    @Update("""
        CREATE TABLE IF NOT EXISTS telegram_collection_originals (
            score_id VARCHAR(160) NOT NULL, box_id VARCHAR(64) NOT NULL, sha CHAR(64) NOT NULL,
            PRIMARY KEY(score_id, box_id)
        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
        """)
    void createCollectionOriginals();

    @Select("SELECT sha FROM telegram_collection_originals WHERE score_id=#{id} AND box_id=#{box}")
    String collectionOriginal(String id, String box);

    @Insert("INSERT IGNORE INTO telegram_collection_originals VALUES (#{id},#{box},#{sha})")
    void saveCollectionOriginal(String id, String box, String sha);
}
