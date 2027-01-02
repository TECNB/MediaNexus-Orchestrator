package com.medianexus.orchestrator.mapper;

import java.util.List;
import org.apache.ibatis.annotations.*;

@Mapper
public interface TvFollowMapper {
    @Update("""
        CREATE TABLE IF NOT EXISTS tv_follows (
          tmdb INT NOT NULL, season INT NOT NULL, owner_id BIGINT NOT NULL,
          snapshot TEXT NOT NULL, next_check BIGINT NULL,
          PRIMARY KEY (tmdb,season)
        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
        """)
    void ensureTable();

    record Row(int tmdb, int season, long ownerId, String snapshot, Long nextCheck) {}

    @Select("SELECT tmdb,season,owner_id AS ownerId,snapshot,next_check AS nextCheck FROM tv_follows ORDER BY tmdb,season")
    List<Row> all();

    @Insert("""
        INSERT INTO tv_follows(tmdb,season,owner_id,snapshot,next_check)
        VALUES(#{tmdb},#{season},#{ownerId},#{snapshot},#{nextCheck})
        ON DUPLICATE KEY UPDATE tmdb=tmdb
        """)
    void add(Row row);

    @Update("UPDATE tv_follows SET snapshot=#{snapshot},next_check=#{nextCheck} WHERE tmdb=#{tmdb} AND season=#{season}")
    void save(Row row);

    @Delete("DELETE FROM tv_follows WHERE tmdb=#{tmdb} AND season=#{season}")
    void remove(@Param("tmdb") int tmdb,@Param("season") int season);
}
