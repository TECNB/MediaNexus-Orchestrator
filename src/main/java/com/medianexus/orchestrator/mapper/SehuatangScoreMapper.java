package com.medianexus.orchestrator.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface SehuatangScoreMapper {
    record Score(long tid, String sourcePath, double rating, boolean featured, boolean dailyBest, String originalSha, String badgedSha) {}

    @Update("""
        CREATE TABLE IF NOT EXISTS sehuatang_scores (
          tid BIGINT PRIMARY KEY, source_path VARCHAR(700) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL UNIQUE,
          rating DECIMAL(3,1) NOT NULL CHECK (rating BETWEEN 0 AND 10), featured BOOLEAN NOT NULL,
          original_sha CHAR(64), badged_sha CHAR(64)
        ) ENGINE=InnoDB
        """)
    void createTable();

    @Update("""
        CREATE TABLE IF NOT EXISTS sehuatang_posts (
          tid BIGINT PRIMARY KEY, title TEXT NOT NULL
        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
        """)
    void createPosts();

    @Update("""
        CREATE TABLE IF NOT EXISTS sehuatang_daily_best (
          post_day DATE PRIMARY KEY, tid BIGINT NOT NULL UNIQUE
        ) ENGINE=InnoDB
        """)
    void createDailyBest();

    @Select("SELECT title FROM sehuatang_posts WHERE tid=#{tid}")
    String postTitle(long tid);

    @Select("""
        SELECT s.tid,s.source_path AS sourcePath,s.rating,s.featured,
               (d.tid IS NOT NULL) AS dailyBest,s.original_sha AS originalSha,s.badged_sha AS badgedSha
        FROM sehuatang_scores s LEFT JOIN sehuatang_daily_best d ON d.tid=s.tid
        WHERE s.source_path=#{path}
        """)
    Score find(String path);

    @Update("""
        UPDATE sehuatang_scores SET original_sha=#{original},badged_sha=#{badged}
        WHERE tid=#{tid} AND source_path=#{path} AND badged_sha IS NULL
          AND (featured=1 OR EXISTS (SELECT 1 FROM sehuatang_daily_best WHERE tid=#{tid}))
        """)
    int claim(long tid, String path, String original, String badged);

    // Collection posts use their directory as the score key. Singles retain their exact file key.
    record Member(long tid, String sourcePath, String title) {}

    @Update("""
        CREATE TABLE IF NOT EXISTS sehuatang_members (
          tid BIGINT NOT NULL, source_path VARCHAR(700) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin PRIMARY KEY,
          title TEXT NOT NULL, FOREIGN KEY (tid) REFERENCES sehuatang_scores(tid)
        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
        """)
    void createMembers();

    @Select("SELECT tid,source_path AS sourcePath,title FROM sehuatang_members WHERE tid=#{tid} ORDER BY source_path")
    java.util.List<Member> members(long tid);

    @Update("""
        UPDATE sehuatang_scores SET original_sha=#{previous},badged_sha=#{next}
        WHERE tid=#{tid} AND source_path=#{path} AND badged_sha <=> #{expected}
        """)
    int claimPoster(long tid, String path, String expected, String previous, String next);
}
