package com.medianexus.orchestrator.mapper;

import com.medianexus.orchestrator.dto.resources.response.MediaLibraryPresenceResponse.ActiveTask;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface MediaLibraryPresenceTaskMapper {
    @Select("""
            SELECT id AS taskId, 'movie' AS taskType
            FROM movie_magnet_ingest_tasks
            WHERE tmdb_id=#{tmdbId}
              AND status IN ('PENDING','SUBMITTED','DOWNLOADING','ORGANIZING')
              AND finished_at IS NULL
              AND (#{owner} IS NULL OR created_by_user_id=#{owner})
            ORDER BY created_at DESC, id DESC
            LIMIT 1
            """)
    ActiveTask findActiveMovieTask(@Param("tmdbId") Integer tmdbId, @Param("owner") Long owner);

    @Select("""
            SELECT taskId, taskType FROM (
                SELECT id AS taskId, 'series' AS taskType, created_at AS createdAt
                FROM series_magnet_ingest_tasks
                WHERE tmdb_id=#{tmdbId} AND season_number=#{season}
                  AND status IN ('PENDING','SUBMITTED','DOWNLOADING','ORGANIZING')
                  AND finished_at IS NULL
                  AND (#{owner} IS NULL OR created_by_user_id=#{owner})
                UNION ALL
                SELECT id AS taskId, 'anime' AS taskType, created_at AS createdAt
                FROM anime_magnet_ingest_tasks
                WHERE tmdb_id=#{tmdbId} AND season_number=#{season}
                  AND status IN ('PENDING','SUBMITTED','DOWNLOADING','ORGANIZING')
                  AND finished_at IS NULL
                  AND (#{owner} IS NULL OR created_by_user_id=#{owner})
            ) active_tasks
            ORDER BY createdAt DESC, taskId DESC
            LIMIT 1
            """)
    ActiveTask findActiveSeriesTask(@Param("tmdbId") Integer tmdbId, @Param("season") Integer season, @Param("owner") Long owner);
}
