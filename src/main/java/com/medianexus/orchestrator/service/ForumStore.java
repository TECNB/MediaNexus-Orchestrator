package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import com.medianexus.orchestrator.mapper.SehuatangScoreMapper;
import jakarta.annotation.PostConstruct;
import jakarta.validation.constraints.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.*;
import java.util.*;

@Component
class ForumStore {
    // 0 保留给仅排名的旧窗口，正数是历史回溯指定的数量。
    static final int DAILY_BY_SCORE = -1;
    static final int DAILY_THRESHOLD = 7;

    @JsonIgnoreProperties("quota")
    record Settings(boolean enabled, @NotNull @Pattern(regexp="(?:[01][0-9]|2[0-3]):[0-5]\\d") String time,
                    @Min(1) int minimum, @Max(1000000) int maximum) {}
    record Window(String id, String first, String last, boolean history, int quota, String state, String detail) {}
    record View(Settings settings, boolean paused, List<Window> windows, String selected,
                List<Map<String,Object>> rows,List<Map<String,Object>> jobs) {}
    static final ZoneId ZONE=ZoneId.of("Asia/Shanghai");
    final JdbcTemplate db;
    final ObjectMapper json;
    final TransactionTemplate tx;
    private final SehuatangScoreMapper scores;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ForumTaskLedger taskLedger;
    ForumStore(JdbcTemplate db,ObjectMapper json,TransactionTemplate tx,SehuatangScoreMapper scores) {
        this.db=db; this.json=json; this.tx=tx; this.scores=scores;
    }
    @PostConstruct void init() {
        scores.createTable();scores.createPosts();scores.createDailyBest();scores.createMembers();
        db.execute("""
          CREATE TABLE IF NOT EXISTS forum_settings(id INT PRIMARY KEY,config TEXT NOT NULL,paused BOOLEAN NOT NULL DEFAULT false)
          ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
        db.update("INSERT IGNORE INTO forum_settings(id,config) VALUES(1,?)",write(new Settings(true,"03:00",100,10000)));
        db.execute("""
          CREATE TABLE IF NOT EXISTS forum_windows(id VARCHAR(40) PRIMARY KEY,day_from DATE NOT NULL,day_to DATE NOT NULL,
          history BOOLEAN NOT NULL,quota INT NOT NULL,state VARCHAR(20) NOT NULL,detail VARCHAR(255) NOT NULL DEFAULT '',
          created DATETIME(3) DEFAULT CURRENT_TIMESTAMP(3)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
        db.execute("""
          CREATE TABLE IF NOT EXISTS forum_ranks(batch VARCHAR(40),tid BIGINT,position_no INT NOT NULL,post_day DATE NOT NULL,
          title TEXT NOT NULL,views BIGINT,replies BIGINT,heat DOUBLE,rating DOUBLE,badge VARCHAR(20),reason VARCHAR(120),
          PRIMARY KEY(batch,tid),INDEX(batch,position_no)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
        db.execute("""
          CREATE TABLE IF NOT EXISTS forum_jobs(tid BIGINT PRIMARY KEY,batch VARCHAR(40) NOT NULL,is_manual BOOLEAN NOT NULL,
          state VARCHAR(24) NOT NULL,stage VARCHAR(64) NOT NULL,detail VARCHAR(255) NOT NULL DEFAULT '',
          payload LONGTEXT NOT NULL,due DATETIME DEFAULT CURRENT_TIMESTAMP,updated DATETIME(3) DEFAULT CURRENT_TIMESTAMP(3)
          ON UPDATE CURRENT_TIMESTAMP(3),INDEX(state,due)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
        db.execute("""
          CREATE TABLE IF NOT EXISTS forum_files(identity_key VARCHAR(160) PRIMARY KEY,tid BIGINT NOT NULL)
          ENGINE=InnoDB DEFAULT CHARSET=utf8mb4""");
    }

    // 原始来源只在内存短暂保留，任务表仅保存一次性引用。
    private record PendingSource(String link, Instant expires) {}
    private final Map<String, PendingSource> pendingSources = new HashMap<>();

    synchronized String holdSource(String link) {
        Instant now = Instant.now();
        pendingSources.values().removeIf(s -> !s.expires().isAfter(now));
        if (pendingSources.size() >= 200) throw invalid("等待处理的补榜来源过多");
        String ticket = UUID.randomUUID().toString();
        pendingSources.put(ticket, new PendingSource(link, now.plusSeconds(7200)));
        return ticket;
    }

    synchronized String takeSource(String ticket) {
        var source = pendingSources.remove(ticket);
        return source != null && source.expires().isAfter(Instant.now()) ? source.link() : null;
    }

    String write(Object value) {
        try {return json.writeValueAsString(value);} catch(Exception e){throw new IllegalStateException();}
    }
    <T> T decode(String value,Class<T> type) {
        try {return json.readValue(value,type);} catch(Exception e){throw new IllegalStateException();}
    }
    Settings settings(){return decode(db.queryForObject("SELECT config FROM forum_settings WHERE id=1",String.class),Settings.class);}
    boolean paused(){return Boolean.TRUE.equals(db.queryForObject("SELECT paused FROM forum_settings WHERE id=1",Boolean.class));}
    static BusinessException invalid(String detail){return new BusinessException(ErrorCode.BAD_REQUEST,detail);}
    void configure(Settings s) {
        if (s.minimum()>s.maximum()) throw invalid("最小容量不能大于最大容量");
        db.update("UPDATE forum_settings SET config=? WHERE id=1",write(s));
    }
    void createDaily(LocalDate day) {
        create(day, day, DAILY_BY_SCORE, false);
    }

    String createHistory(LocalDate first, LocalDate last, int quota) {
        if (quota < 0 || quota > 100) throw invalid("数量为 0 到 100");
        return create(first, last, quota, true);
    }

    private synchronized String create(LocalDate first, LocalDate last, int quota, boolean history) {
        if (first==null || last==null || first.isAfter(last) || !last.isBefore(LocalDate.now(ZONE))
                || first.plusDays(30).compareTo(last)<=0)
            throw invalid("请选择截至昨天、最多 30 天的区间");
        String id=(history?"H":"D")+first+"_"+last;
        db.update("INSERT IGNORE INTO forum_windows(id,day_from,day_to,history,quota,state) VALUES(?,?,?,?,?,'QUEUED')",
                id,first,last,history,quota);
        return id;
    }
    List<Window> windows(){
        return db.query("SELECT id,day_from,day_to,history,quota,state,detail FROM forum_windows ORDER BY created DESC",
                (r,i)->new Window(r.getString(1),r.getString(2),r.getString(3),r.getBoolean(4),r.getInt(5),r.getString(6),r.getString(7)));
    }
    View view(String id) {
        var all=windows();
        String selected=id==null || id.isBlank()?all.isEmpty()?"":all.get(0).id():id;
        var rows=db.queryForList("""
          SELECT r.tid,r.position_no AS pos,r.title,r.views,r.replies,r.heat,r.rating,r.badge,r.reason,
          CAST(r.post_day AS CHAR) AS day,COALESCE(j.state,IF(s.tid IS NULL,'','DONE')) AS state,
          j.stage,j.detail,j.batch AS origin,j.tid AS job_tid FROM forum_ranks r LEFT JOIN forum_jobs j ON j.tid=r.tid
          LEFT JOIN sehuatang_scores s ON s.tid=r.tid WHERE r.batch=? ORDER BY r.position_no=0,r.position_no,r.tid""",selected);
        rows.forEach(row -> {
            Object jobTid = row.remove("job_tid");
            if (jobTid instanceof Number n) row.put("task_id", ForumTaskLedger.taskId(n.longValue()));
        });
        var jobs=db.queryForList("""
          SELECT j.tid,j.batch,j.state,j.stage,j.detail,j.is_manual AS `manual`,r.title,CAST(j.updated AS CHAR) AS updated
          FROM forum_jobs j JOIN forum_ranks r ON r.batch=j.batch AND r.tid=j.tid ORDER BY j.updated DESC LIMIT 300""");
        jobs.forEach(row -> {
            Object tidVal = row.get("tid");
            if (tidVal instanceof Number n) row.put("task_id", ForumTaskLedger.taskId(n.longValue()));
        });
        return new View(settings(),paused(),all,selected,rows,jobs);
    }
    void snapshot(Window window,List<ForumRanking.Row> rows){
        tx.executeWithoutResult(status->{
            db.batchUpdate("INSERT INTO forum_ranks VALUES(?,?,?,?,?,?,?,?,?,?,?)",
              rows,200,(s,r)->{
                s.setString(1,window.id());s.setLong(2,r.post().tid());s.setInt(3,r.position());s.setString(4,r.post().day());
                s.setString(5,r.post().title());s.setLong(6,r.post().views());s.setLong(7,r.post().replies());
                s.setDouble(8,r.heat());s.setDouble(9,r.rating());s.setString(10,r.badge());s.setString(11,eligibilityReason(window,r));
              });
            if (window.quota()==DAILY_BY_SCORE) {
                // 与榜单快照一同提交。后续失败不改变候选集，也不再向低分递补。
                db.update(ENQUEUE_ELIGIBLE + " ORDER BY r.position_no",window.id());
            }
            db.update("UPDATE forum_windows SET state='READY',detail=? WHERE id=?",rows.size()+" 条",window.id());
        });
    }
    static String eligibilityReason(Window window, ForumRanking.Row row) {
        if (window.quota()==DAILY_BY_SCORE && row.reason().isEmpty() && row.rating()<=DAILY_THRESHOLD)
            return "榜单评分未超过 " + DAILY_THRESHOLD + " 分";
        return row.reason();
    }

    private static final String ENQUEUE_ELIGIBLE = """
          INSERT IGNORE INTO forum_jobs(tid,batch,is_manual,state,stage,payload)
          SELECT r.tid,r.batch,0,'QUEUED','排队','{}' FROM forum_ranks r
          LEFT JOIN forum_jobs j ON j.tid=r.tid LEFT JOIN sehuatang_scores s ON s.tid=r.tid
          WHERE r.batch=? AND j.tid IS NULL AND s.tid IS NULL AND r.reason='' AND r.position_no>0
          """;

    void fill(Window w) {
        if (w.quota()==0) return;
        if (w.quota()==DAILY_BY_SCORE) {
            finishWhenSettled(w, "高分候选已处理");
            return;
        }
        Integer count=db.queryForObject("""
          SELECT COUNT(*) FROM forum_jobs WHERE batch=? AND is_manual=0
          AND state IN ('QUEUED','WORK','ART','DONE','ART_FAILED','UNCERTAIN')""",Integer.class,w.id());
        if (count>=w.quota()) {
            finishWhenSettled(w, "自动目标已达成");
            return;
        }
        int inserted=db.update(ENQUEUE_ELIGIBLE + " ORDER BY r.position_no LIMIT ?",w.id(),w.quota()-count);
        if (inserted==0) db.update("UPDATE forum_windows SET state='FINISHED',detail='候选已用完' WHERE id=?",w.id());
    }

    private void finishWhenSettled(Window w, String detail) {
        db.update("""
          UPDATE forum_windows SET state='FINISHED',detail=? WHERE id=?
          AND NOT EXISTS(SELECT 1 FROM forum_jobs WHERE batch=? AND is_manual=0 AND state IN ('QUEUED','WORK'))""",
          detail,w.id(),w.id());
    }

    void retry(long tid) {
        tx.executeWithoutResult(status->{
            var payloads=db.queryForList("SELECT payload FROM forum_jobs WHERE tid=? AND state IN ('FAILED','ART_FAILED') FOR UPDATE",String.class,tid);
            if(payloads.isEmpty())throw invalid("没有可重试的失败任务");
            var plan=decode(payloads.get(0),ForumDelivery.Plan.class);
            plan.polls=0;
            plan.cd2Errors=0;
            db.update("""
              UPDATE forum_jobs SET state=IF(state='ART_FAILED','ART','QUEUED'),due=NOW(),payload=?,detail=''
              WHERE tid=?""",write(plan),tid);
        });
        syncTaskCenter(tid);
    }
    void manual(String batch,long tid) {
        int n=db.update("""
          INSERT IGNORE INTO forum_jobs(tid,batch,is_manual,state,stage,payload)
          SELECT r.tid,r.batch,1,'QUEUED','手动排队','{}' FROM forum_ranks r
          WHERE r.tid=? AND r.batch=? AND position_no>0 AND NOT EXISTS(SELECT 1 FROM sehuatang_scores s WHERE s.tid=r.tid)""",tid,batch);
        if(n==0)n=db.update("""
          UPDATE forum_jobs SET is_manual=1,state='QUEUED',stage='手动排队',due=NOW()
          WHERE tid=? AND state='MANUAL' AND EXISTS(SELECT 1 FROM forum_ranks r WHERE r.tid=forum_jobs.tid AND r.batch=? AND r.position_no>0)""",tid,batch);
        if(n==0)throw invalid("已处理、正在入库或不属于本次榜单");
        syncTaskCenter(tid);
    }
    private void syncTaskCenter(long tid) {
        if (taskLedger == null) return;
        try {
            var rows = db.query("""
              SELECT j.tid,j.batch,j.is_manual,CAST(r.post_day AS CHAR),r.title,j.state,j.stage,j.detail,j.payload
              FROM forum_jobs j JOIN forum_ranks r ON j.batch=r.batch AND j.tid=r.tid WHERE j.tid=? LIMIT 1""",
              (r, i) -> {
                  taskLedger.sync(r.getLong(1), r.getString(2), r.getBoolean(3), r.getString(4), r.getString(5),
                          r.getString(6), r.getString(7), r.getString(8), decode(r.getString(9), ForumDelivery.Plan.class));
                  return Boolean.TRUE;
              }, tid);
            rows.isEmpty();
        } catch (RuntimeException failure) {
            org.slf4j.LoggerFactory.getLogger(getClass()).warn("色花堂任务入队同步任务中心失败 tid={}", tid, failure);
        }
    }
}
