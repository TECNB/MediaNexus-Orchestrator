package com.medianexus.orchestrator.mapper;

import com.medianexus.orchestrator.dto.books.BooksTask.Source;
import com.medianexus.orchestrator.dto.books.BooksTask.Stage;
import com.medianexus.orchestrator.dto.books.BooksTask.State;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

@Mapper
public interface BooksTaskMapper {
    @Update("""
            CREATE TABLE IF NOT EXISTS books_task_items (
              task_id CHAR(36) NOT NULL, ordinal INT NOT NULL, owner_id BIGINT NOT NULL,
              request_key CHAR(36) NOT NULL, source VARCHAR(16) NOT NULL, item_id VARCHAR(96) NOT NULL,
              replace_existing BOOLEAN NOT NULL, created_at BIGINT NOT NULL, stage VARCHAR(16) NOT NULL,
              state VARCHAR(16) NOT NULL, artifact_id VARCHAR(240), size_bytes BIGINT,
              download_ms BIGINT NOT NULL DEFAULT 0, inspect_ms BIGINT NOT NULL DEFAULT 0,
              publish_ms BIGINT NOT NULL DEFAULT 0, refresh_ms BIGINT NOT NULL DEFAULT 0,
              version BIGINT NOT NULL DEFAULT 0, due BIGINT NOT NULL, started BIGINT NOT NULL DEFAULT 0,
              selection_key CHAR(64) NOT NULL, refresh_attempts INT NOT NULL DEFAULT 0,
              PRIMARY KEY(task_id, ordinal), UNIQUE KEY books_request(owner_id, request_key, ordinal),
              UNIQUE KEY books_selection(source, selection_key), INDEX books_due(state,due), INDEX books_recent(created_at)
            ) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin
            """)
    void initialize();

    @Update("""
            CREATE TABLE IF NOT EXISTS books_manual_kxo (
              task_id CHAR(36) PRIMARY KEY, owner_id BIGINT NOT NULL
            ) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin
            """)
    void initializeManualKxo();

    @Insert("INSERT INTO books_manual_kxo(task_id,owner_id) VALUES(#{taskId},#{owner})")
    void authorizeManualKxo(String taskId, long owner);

    String MANUAL_KXO = """
            FROM books_task_items items JOIN books_manual_kxo grants_kxo
              ON grants_kxo.task_id=items.task_id AND grants_kxo.owner_id=items.owner_id
            WHERE items.source='KXO' AND items.replace_existing=0
            """;

    @Select("SELECT items.* " + MANUAL_KXO + """
            AND items.state IN ('QUEUED','RUNNING','VERIFY') AND items.due<=#{now}
            ORDER BY items.due, items.task_id, items.ordinal LIMIT 1
            """)
    Row nextManualKxo(long now);

    @Select("SELECT COUNT(*) " + MANUAL_KXO + " AND items.task_id=#{taskId} AND items.ordinal=#{ordinal}")
    int manualKxoCount(String taskId, int ordinal);

    record Row(String taskId, int ordinal, long ownerId, String requestKey, Source source, String itemId,
               boolean replaceExisting, long createdAt, Stage stage, State state, String artifactId, Long sizeBytes,
               long downloadMs, long inspectMs, long publishMs, long refreshMs, long version, long due, long started,
               String selectionKey, int refreshAttempts) {}

    @Insert("""
            INSERT INTO books_task_items(task_id, ordinal, owner_id, request_key, source, item_id, replace_existing,
              created_at, stage, state, due, selection_key) VALUES(#{taskId},#{ordinal},#{ownerId},#{key},#{source},#{itemId},
              #{replace},#{now},'DOWNLOAD','QUEUED',#{now},#{selectionKey})
            """)
    void insert(String taskId, int ordinal, long ownerId, String key, Source source, String itemId, boolean replace,
                long now, String selectionKey);

    @Select("SELECT * FROM books_task_items WHERE owner_id=#{owner} AND request_key=#{key} ORDER BY ordinal")
    List<Row> byRequest(long owner, String key);

    @Select("SELECT * FROM books_task_items WHERE task_id=#{taskId} ORDER BY ordinal")
    List<Row> find(String taskId);

    @Select("""
            SELECT items.* FROM books_task_items items JOIN
              (SELECT task_id FROM books_task_items WHERE ordinal=1 ORDER BY created_at DESC, task_id DESC LIMIT 50) recent
            ON items.task_id=recent.task_id ORDER BY items.created_at DESC, items.task_id DESC, items.ordinal
            """)
    List<Row> recent();

    @Select("""
            SELECT * FROM books_task_items WHERE state IN ('QUEUED','RUNNING','VERIFY') AND due<=#{now}
            ORDER BY due, task_id, ordinal LIMIT 1
            """)
    Row next(long now);

    @Select("SELECT COUNT(*) FROM users WHERE id=#{owner} AND user_role='ADMIN'")
    int adminCount(long owner);

    @Update("""
            UPDATE books_task_items SET started=CASE WHEN state='RUNNING' AND started>0 THEN started ELSE #{now} END,
              refresh_attempts=refresh_attempts+IF(stage='REFRESH',1,0),
              state='RUNNING', version=version+1, due=#{until}
            WHERE task_id=#{row.taskId} AND ordinal=#{row.ordinal} AND version=#{row.version}
            """)
    int claim(Row row, long now, long until);

    @Update("""
            UPDATE books_task_items SET
              download_ms=download_ms+IF(stage='DOWNLOAD',#{elapsed},0), inspect_ms=inspect_ms+IF(stage='INSPECT',#{elapsed},0),
              publish_ms=publish_ms+IF(stage='PUBLISH',#{elapsed},0), refresh_ms=refresh_ms+IF(stage='REFRESH',#{elapsed},0),
              stage=#{stage}, state=#{state}, artifact_id=#{artifact}, size_bytes=#{bytes}, due=#{due}, started=0, version=version+1
            WHERE task_id=#{row.taskId} AND ordinal=#{row.ordinal} AND version=#{row.version}+1 AND state='RUNNING'
            """)
    int finish(Row row, Stage stage, State state, String artifact, Long bytes, long due, long elapsed);

    @Update("""
            UPDATE books_task_items SET stage=IF(stage='PUBLISH' AND state='REVIEW','INSPECT',stage), refresh_attempts=0,
              state=IF(state='VERIFY','VERIFY','QUEUED'), version=version+1, due=#{now}
            WHERE task_id=#{taskId} AND ordinal=#{ordinal} AND state IN ('VERIFY','FAILED','REVIEW','BLOCKED')
              AND EXISTS(SELECT 1 FROM users WHERE users.id=books_task_items.owner_id AND user_role='ADMIN')
            """)
    int resume(String taskId, int ordinal, long now);
}
