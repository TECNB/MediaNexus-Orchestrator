package com.medianexus.orchestrator.mapper;

import java.util.List;
import org.apache.ibatis.annotations.*;

@Mapper
public interface StrmDeliveryMapper {
    @Update("""
        CREATE TABLE IF NOT EXISTS strm_delivery (
          task_type VARCHAR(32) NOT NULL, task_id VARCHAR(64) NOT NULL,
          payload LONGTEXT NOT NULL, phase VARCHAR(32) NOT NULL,
          deadline BIGINT NOT NULL, version BIGINT NOT NULL DEFAULT 0,
          next_check BIGINT NOT NULL DEFAULT 0, last_error VARCHAR(64),
          PRIMARY KEY(task_type,task_id), INDEX delivery_due(next_check,phase)
        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
        """)
    void createTable();

    @Select("SELECT target_path FROM adult_magnet_ingest_tasks WHERE id=#{taskId} AND category='JAV'")
    String javDirectory(String taskId);

    record Row(String taskType, String taskId, String payload, String phase, long deadline,
               long version, long nextCheck, String lastError) {}

    @Insert("""
        INSERT INTO strm_delivery(task_type,task_id,payload,phase,deadline)
        VALUES(#{type},#{id},#{payload},'PREPARE',#{deadline})
        """)
    int insert(@Param("type") String type, @Param("id") String id,
               @Param("payload") String payload, @Param("deadline") long deadline);

    @Select("""
        SELECT task_type AS taskType,task_id AS taskId,payload,phase,deadline,version,
               next_check AS nextCheck,last_error AS lastError
        FROM strm_delivery WHERE task_type=#{type} AND task_id=#{id}
        """)
    Row get(@Param("type") String type, @Param("id") String id);

    @Select("""
        SELECT task_type AS taskType,task_id AS taskId,payload,phase,deadline,version,
               next_check AS nextCheck,last_error AS lastError
        FROM strm_delivery WHERE phase NOT IN ('COMPLETE','FAILED') AND next_check<=#{now}
        ORDER BY next_check,task_type,task_id LIMIT 8
        """)
    List<Row> due(@Param("now") long now);

    @Update("""
        UPDATE strm_delivery SET version=version+1,next_check=#{next}
        WHERE task_type=#{row.taskType} AND task_id=#{row.taskId} AND version=#{row.version}
          AND phase=#{row.phase} AND next_check=#{row.nextCheck}
        """)
    int claim(@Param("row") Row row, @Param("next") long next);

    @Update("""
        UPDATE strm_delivery SET payload=#{payload},phase=#{phase},version=version+1,
               next_check=#{next},last_error=#{error}
        WHERE task_type=#{row.taskType} AND task_id=#{row.taskId} AND version=#{row.version} AND phase=#{row.phase}
        """)
    int checkpoint(@Param("row") Row row, @Param("payload") String payload, @Param("phase") String phase,
                   @Param("next") long next, @Param("error") String error);

    @Update("""
        UPDATE strm_delivery SET phase=#{phase},deadline=#{deadline},next_check=0,version=version+1,
          last_error='DELIVERY_ADMIN_RESUMED'
        WHERE task_type=#{row.taskType} AND task_id=#{row.taskId} AND version=#{row.version}
          AND phase IN ('FAILED','COMPLETE')
        """)
    int resume(@Param("row") Row row, @Param("phase") String phase, @Param("deadline") long deadline);

    @Select("SELECT COUNT(*) FROM strm_delivery WHERE phase NOT IN ('COMPLETE','FAILED')")
    long pendingCount();
}
