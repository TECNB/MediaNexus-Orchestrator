package com.medianexus.orchestrator.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface MediaLibraryPresenceTaskMapper {
    @Select("""
            SELECT id AS taskId
            FROM movie_magnet_ingest_tasks
            WHERE tmdb_id=#{tmdbId}
              AND status IN ('PENDING','SUBMITTED','DOWNLOADING','ORGANIZING')
              AND finished_at IS NULL
            ORDER BY created_at DESC, id DESC
            LIMIT 1
            """)
    String findActiveMovieTask(@Param("tmdbId") Integer tmdbId);

    @Select("""
            SELECT taskId FROM (
                SELECT id AS taskId, created_at AS createdAt
                FROM series_magnet_ingest_tasks
                WHERE tmdb_id=#{tmdbId} AND season_number=#{season}
                  AND status IN ('PENDING','SUBMITTED','DOWNLOADING','ORGANIZING')
                  AND finished_at IS NULL
                UNION ALL
                SELECT id AS taskId, created_at AS createdAt
                FROM anime_magnet_ingest_tasks
                WHERE tmdb_id=#{tmdbId} AND season_number=#{season}
                  AND status IN ('PENDING','SUBMITTED','DOWNLOADING','ORGANIZING')
                  AND finished_at IS NULL
            ) active_tasks
            ORDER BY createdAt DESC, taskId DESC
            LIMIT 1
            """)
    String findActiveSeriesTask(@Param("tmdbId") Integer tmdbId, @Param("season") Integer season);
}
