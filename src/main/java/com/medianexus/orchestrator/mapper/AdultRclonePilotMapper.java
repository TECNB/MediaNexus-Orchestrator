package com.medianexus.orchestrator.mapper;

import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface AdultRclonePilotMapper {
    @Update("""
        CREATE TABLE IF NOT EXISTS adult_rclone_pilot_items (
            task_id VARCHAR(36) NOT NULL, item_index INT NOT NULL,
            phase VARCHAR(16) NOT NULL, payload LONGTEXT NOT NULL,
            PRIMARY KEY(task_id, item_index)
        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
        """)
    void createTable();

    record Item(int itemIndex, String phase, String payload) {}

    @Insert("""
        INSERT INTO adult_rclone_pilot_items(task_id,item_index,phase,payload)
        VALUES(#{taskId},#{index},#{phase},#{payload})
        """)
    int insert(@Param("taskId") String taskId, @Param("index") int index,
               @Param("phase") String phase, @Param("payload") String payload);

    @Select("""
        SELECT item_index AS itemIndex, phase, payload FROM adult_rclone_pilot_items
        WHERE task_id=#{taskId} ORDER BY item_index
        """)
    List<Item> items(@Param("taskId") String taskId);

    @Update("""
        UPDATE adult_rclone_pilot_items SET phase=#{phase}, payload=#{payload}
        WHERE task_id=#{taskId} AND item_index=#{previous.itemIndex}
          AND phase=#{previous.phase} AND BINARY payload=BINARY #{previous.payload}
        """)
    int checkpoint(@Param("taskId") String taskId, @Param("previous") Item previous,
                   @Param("phase") String phase, @Param("payload") String payload);

    @org.apache.ibatis.annotations.Delete("DELETE FROM adult_rclone_pilot_items WHERE task_id=#{taskId}")
    void deleteUnscheduled(@Param("taskId") String taskId);
}
