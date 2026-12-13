package com.medianexus.orchestrator.mapper;

import java.util.List;
import java.util.Set;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface TaskReminderReadMapper {
    @Update("""
            CREATE TABLE IF NOT EXISTS task_reminder_reads (
                user_id BIGINT NOT NULL,
                reminder_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
                PRIMARY KEY (user_id, reminder_key),
                FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE
            ) ENGINE=InnoDB
            """)
    void createTable();

    @Select("SELECT reminder_key FROM task_reminder_reads WHERE user_id = #{userId}")
    Set<String> keys(long userId);

    @Insert("""
            <script>
            INSERT INTO task_reminder_reads (user_id, reminder_key) VALUES
            <foreach collection="keys" item="key" separator=",">(#{userId}, #{key})</foreach>
            ON DUPLICATE KEY UPDATE reminder_key = reminder_key
            </script>
            """)
    void mark(@Param("userId") long userId, @Param("keys") List<String> keys);
}
