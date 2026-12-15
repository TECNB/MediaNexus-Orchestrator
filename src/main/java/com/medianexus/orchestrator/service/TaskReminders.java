package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import com.medianexus.orchestrator.mapper.TaskReminderReadMapper;
import com.medianexus.orchestrator.dto.taskcenter.response.OpenListIngestTaskCenterItemResponse;
import io.swagger.v3.oas.annotations.media.Schema;
import com.medianexus.orchestrator.mapper.SubtitleFollowupMapper.Job;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.springframework.stereotype.Service;


@Service
public class TaskReminders {
    private static final int PAGE_SIZE = 10;
    private final AuthService auth;
    private final OpenListIngestTaskCenterService magnet;
    private final QuarkTaskCenterService quark;
    private final TaskReminderReadMapper reads;
    private boolean ready;
    private final SubtitleFollowup subtitles;

    public TaskReminders(AuthService auth, OpenListIngestTaskCenterService magnet,
                         QuarkTaskCenterService quark, TaskReminderReadMapper reads, SubtitleFollowup subtitles) {
        this.subtitles = subtitles;
        this.auth = auth;
        this.magnet = magnet;
        this.quark = quark;
        this.reads = reads;
    }

    public enum Source { MAGNET, QUARK }

    @Schema(description = "任务当前版本的阅读状态")
    public record Entry<T>(T task, String key, boolean read) {}

    @Schema(description = "需要处理的任务，未读优先，保留来源内的原始顺序")
    public record Page(List<Entry<?>> items, int total, int unread, int page,
                       @JsonProperty("page_size") int pageSize) {}

    public Page list(Source source, int page) {
        long user = auth.requireCurrentUser().getId();
        ensureTable();
        Set<String> seen = reads.keys(user);
        List<Entry<?>> items = entries(source, seen)
                .sorted(Comparator.comparing(Entry::read)).toList();
        int unread = (int) items.stream().filter(item -> !item.read()).count();
        int current = Math.min(page, Math.max(1, (items.size() + PAGE_SIZE - 1) / PAGE_SIZE));
        int from = (current - 1) * PAGE_SIZE;
        return new Page(items.subList(from, Math.min(items.size(), from + PAGE_SIZE)),
                items.size(), unread, current, PAGE_SIZE);
    }

    public void mark(Source source, String key) {
        long user = auth.requireCurrentUser().getId();
        if (entries(source, Set.of()).noneMatch(entry -> entry.key().equals(key))) {
            throw new BusinessException(ErrorCode.CONFLICT, "提醒已更新，请刷新后重试");
        }
        ensureTable();
        reads.mark(user, List.of(key));
    }

    public void markAll() {
        long user = auth.requireCurrentUser().getId();
        ensureTable();
        Set<String> seen = reads.keys(user);
        List<String> keys = Stream.concat(entries(Source.MAGNET, seen), entries(Source.QUARK, seen))
                .filter(entry -> !entry.read()).map(Entry::key).toList();
        if (!keys.isEmpty()) reads.mark(user, keys);
    }

    public record SubtitleNotice(@JsonProperty("task_type") String taskType, String title, Integer season,
            String message, @JsonProperty("detail_path") String detailPath, @JsonProperty("updated_at") LocalDateTime updatedAt) {}

    public static String subtitlePath(Job job) {
        return "/subtitles?type=" + SubtitleFollowup.libraryType(job.kind())
                + "&q=" + URLEncoder.encode(job.title(), StandardCharsets.UTF_8)
                + (job.workId() == null ? "" : "&work=" + URLEncoder.encode(job.workId(), StandardCharsets.UTF_8))
                + (job.season() == null ? "" : "&season=" + job.season());
    }

    private static boolean actionable(Entry<?> entry) {
        return entry.task() instanceof SubtitleNotice || (entry.task() instanceof OpenListIngestTaskCenterItemResponse item
                && item.display() != null && "WAITING".equals(item.display().state()));
    }

    private static LocalDateTime actionTime(Entry<?> entry) {
        if (entry.task() instanceof SubtitleNotice notice) return notice.updatedAt();
        return actionable(entry) && entry.task() instanceof OpenListIngestTaskCenterItemResponse item ? item.updatedAt() : null;
    }

    private Stream<Entry<?>> entries(Source source, Set<String> seen) {
        if (source == Source.QUARK) {
            return quark.attentionItems().stream().map(task -> entry(task, seen, task.detailPath(),
                    task.stage(), task.status(), task.updatedAt()));
        }
        // 复用 V7 的权限、尝试链折叠和确认优先排序，读取全部后再按已读状态分页。
        Stream<Entry<?>> warnings = subtitles.reminders(auth.requireCurrentUser().getId()).stream().map(job -> {
            var notice = new SubtitleNotice("SUBTITLE", job.title(), job.season(), job.message(), subtitlePath(job), job.updatedAt());
            return entry(notice, seen, notice.detailPath(), job.taskId(), "SUBTITLE", job.updatedAt());
        });
        return Stream.concat(magnet.listOpenListIngestTasks("NEEDS_ATTENTION", "ALL", "ALL", null, 1, Integer.MAX_VALUE)
                .items().stream().map(task -> entry(task, seen, task.detailPath(),
                        task.stage(), task.status(), task.updatedAt())), warnings)
                .sorted(Comparator.comparing(TaskReminders::actionable).reversed()
                        .thenComparing(TaskReminders::actionTime, Comparator.nullsLast(Comparator.reverseOrder())));
    }

    private static <T> Entry<T> entry(T task, Set<String> seen, String path, String stage,
                                      String status, LocalDateTime updated) {
        String version = path + "|" + stage + "|" + status + "|" + updated;
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(version.getBytes(StandardCharsets.UTF_8));
            String key = HexFormat.of().formatHex(hash);
            return new Entry<>(task, key, seen.contains(key));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private synchronized void ensureTable() {
        if (!ready) {
            reads.createTable();
            ready = true;
        }
    }
}
