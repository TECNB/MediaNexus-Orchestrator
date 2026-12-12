package com.medianexus.orchestrator.mapper;

import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface AdultPublicationMapper {
    String TASK_IDS = "SELECT task_id FROM adult_publication_items";

    @Update("""
        CREATE TABLE IF NOT EXISTS adult_publication_items (
            task_id VARCHAR(36) NOT NULL, item_index INT NOT NULL,
            phase VARCHAR(24) NOT NULL, revision BIGINT NOT NULL DEFAULT 0,
            payload LONGTEXT NOT NULL, PRIMARY KEY(task_id, item_index)
        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
        """)
    void createTable();

    record Item(int itemIndex, String phase, long revision, String payload) {}

    @Insert("""
        INSERT INTO adult_publication_items(task_id,item_index,phase,payload)
        VALUES(#{taskId},#{index},'QUEUED',#{payload})
        """)
    int insert(@Param("taskId") String taskId, @Param("index") int index, @Param("payload") String payload);

    @Select("""
        SELECT item_index AS itemIndex, phase, revision, payload FROM adult_publication_items
        WHERE task_id=#{taskId} ORDER BY item_index
        """)
    List<Item> items(@Param("taskId") String taskId);

    @Update("""
        UPDATE adult_publication_items SET phase=#{phase}, payload=#{payload}, revision=revision+1
        WHERE task_id=#{taskId} AND item_index=#{index} AND revision=#{revision}
        """)
    int checkpoint(@Param("taskId") String taskId, @Param("index") int index, @Param("revision") long revision,
                   @Param("phase") String phase, @Param("payload") String payload);
}
