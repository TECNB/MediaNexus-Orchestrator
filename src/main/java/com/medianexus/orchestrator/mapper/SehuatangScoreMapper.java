package com.medianexus.orchestrator.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface SehuatangScoreMapper {
    record Score(long tid, String sourcePath, double rating, boolean featured, String originalSha, String badgedSha) {}

    @Update("""
        CREATE TABLE IF NOT EXISTS sehuatang_scores (
          tid BIGINT PRIMARY KEY, source_path VARCHAR(700) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL UNIQUE,
          rating DECIMAL(3,1) NOT NULL CHECK (rating BETWEEN 0 AND 10), featured BOOLEAN NOT NULL,
          original_sha CHAR(64), badged_sha CHAR(64)
        ) ENGINE=InnoDB
        """)
    void createTable();

    @Select("""
        SELECT tid,source_path AS sourcePath,rating,featured,original_sha AS originalSha,badged_sha AS badgedSha
        FROM sehuatang_scores WHERE source_path=#{path}
        """)
    Score find(String path);

    @Update("""
        UPDATE sehuatang_scores SET original_sha=#{original},badged_sha=#{badged}
        WHERE tid=#{tid} AND source_path=#{path} AND featured=1 AND badged_sha IS NULL
        """)
    int claim(long tid, String path, String original, String badged);
}
