package com.medianexus.orchestrator.mapper;

import org.apache.ibatis.annotations.*;

@Mapper
public interface MetadataReportMapper {
    @Update("""
        CREATE TABLE IF NOT EXISTS metadata_completion_report (
          id INT PRIMARY KEY, report LONGTEXT NOT NULL
        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
        """)
    void createTable();

    @Select("SELECT report FROM metadata_completion_report WHERE id=1")
    String read();

    @Insert("INSERT INTO metadata_completion_report VALUES (1,#{report}) ON DUPLICATE KEY UPDATE report=VALUES(report)")
    void save(String report);
}
