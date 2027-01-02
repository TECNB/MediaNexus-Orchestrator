package com.medianexus.orchestrator.service;

import com.medianexus.orchestrator.integration.openlist.Ed2kFileLink;
import com.medianexus.orchestrator.common.response.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.*;

/** 只补采集失败的空日榜。先恢复榜单，再为合格、尚未提交的任务提供主楼来源。 */
@RestController
@RequestMapping("/api/v1/admin/automation/forum95/recovery")
class ForumDailyRecovery {
    static final String WAITING = "等待本机补充主楼来源";
    private final AuthService auth;
    private final ForumStore store;

    ForumDailyRecovery(AuthService auth, ForumStore store) {
        this.auth = auth;
        this.store = store;
    }

    record Daily(String batch, List<ForumRanking.Post> posts) {}
    record Source(String batch, long tid, List<String> links) {}

    static List<ForumRanking.Row> rank(ForumStore.Window window, List<ForumRanking.Post> posts,
                                       ForumStore.Settings settings) {
        if (window.history() || window.quota() != ForumStore.DAILY_BY_SCORE || !"FAILED".equals(window.state())
                || !window.first().equals(window.last()) || !LocalDate.parse(window.first()).isBefore(LocalDate.now(ForumStore.ZONE)))
            throw ForumStore.invalid("只能补采集失败的日榜");
        if (posts == null || posts.isEmpty() || posts.size() > 1000) throw ForumStore.invalid("日榜数量异常");
        var seen = new HashSet<Long>();
        for (var post : posts) {
            if (post == null || !window.first().equals(post.day()) || post.tid() <= 0 || !seen.add(post.tid())
                    || post.title() == null || post.title().isBlank() || post.title().length() > 1024
                    || post.views() < 0 || post.replies() < 0)
                throw ForumStore.invalid("日期、帖子编号或统计字段异常");
        }
        return ForumRanking.rank(posts, false, settings.minimum(), settings.maximum());
    }

    @PostMapping("/daily")
    @Operation(summary = "按原规则补回采集失败的空日榜，候选等待本机来源")
    public ApiResponse<Integer> daily(@RequestBody Daily request) {
        auth.requireAdminUser();
        var window = store.windows().stream().filter(w -> w.id().equals(request.batch())).findFirst()
                .orElseThrow(() -> ForumStore.invalid("未找到日榜"));
        var rows = rank(window, request.posts(), store.settings());
        store.tx.executeWithoutResult(status -> {
            if (store.db.update("""
                    UPDATE forum_windows SET state='SCANNING' WHERE id=? AND state='FAILED'
                    AND NOT EXISTS(SELECT 1 FROM forum_ranks WHERE batch=?)
                    AND NOT EXISTS(SELECT 1 FROM forum_jobs WHERE batch=?)
                    """, window.id(),window.id(),window.id()) != 1) throw ForumStore.invalid("日榜已变更或存在记录");
            store.snapshot(window, rows);
            store.db.update("""
                    UPDATE forum_jobs SET state='MANUAL',stage=?,detail=? WHERE batch=? AND is_manual=0 AND state='QUEUED'
                    """, WAITING, WAITING, window.id());
            store.db.update("UPDATE forum_windows SET state='FINISHED',detail=? WHERE id=?",
                    "已补回日榜，来源状态见各帖", window.id());
        });
        return ApiResponse.success(rows.size());
    }

    @PostMapping("/source")
    @Operation(summary = "为补榜候选提交单个已核对主楼来源")
    public ApiResponse<Boolean> source(@RequestBody Source request) {
        auth.requireAdminUser();
        if (request.links() == null || request.links().size() != 1 || request.links().get(0) == null
                || request.links().get(0).length() > 4096 || Ed2kFileLink.parse(request.links().get(0)).isEmpty())
            throw ForumStore.invalid("需提供唯一有效来源");
        if (store.paused()) throw ForumStore.invalid("采集已暂停");
        String ticket = store.holdSource(request.links().get(0));
        try {
            int queued = store.db.update("""
                    UPDATE forum_jobs j JOIN forum_ranks r ON j.batch=r.batch AND j.tid=r.tid
                    SET j.state='QUEUED',j.stage='排队',j.detail='',j.due=NOW(),j.payload=?
                    WHERE j.batch=? AND j.tid=? AND j.state='MANUAL' AND j.stage=? AND j.payload='{}'
                    AND j.is_manual=0 AND r.position_no>0 AND r.rating>? AND r.reason=''
                    AND NOT EXISTS(SELECT 1 FROM sehuatang_scores s WHERE s.tid=j.tid)
                    """, store.write(Map.of("sourceTicket",ticket)),request.batch(),request.tid(),WAITING,ForumStore.DAILY_THRESHOLD);
            if (queued != 1) throw ForumStore.invalid("当前帖子不符合补榜条件或已处理");
        } catch (RuntimeException failure) {
            store.takeSource(ticket);
            throw failure;
        }
        return ApiResponse.success(true);
    }
}
