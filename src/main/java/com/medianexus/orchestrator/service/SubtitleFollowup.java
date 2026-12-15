package com.medianexus.orchestrator.service;

import com.medianexus.orchestrator.mapper.*;
import com.medianexus.orchestrator.mapper.SubtitleFollowupMapper.Job;
import com.medianexus.orchestrator.service.LocalSubtitleFiles.Target;
import com.medianexus.orchestrator.service.SubhdSubtitles.Query;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/** 只消费新交付任务。队列与主任务状态分离，写入结果未知时交给用户核查。 */
@Service
public class SubtitleFollowup {
    private static final Pattern CHINESE = Pattern.compile(
            "(?iu)中文字幕|中字|简繁|簡繁|简体|簡體|繁体|繁體|简中|繁中|(?<![a-z0-9])(?:chs|cht|sc|tc|zh[-_.]?(?:cn|tw|hans|hant))(?![a-z0-9])");
    private final SubtitleFollowupMapper jobs;
    private final MovieMagnetIngestTaskMapper movies;
    private final SeriesMagnetIngestTaskMapper series;
    private final AnimeMagnetIngestTaskMapper anime;
    private final StrmDeliveryService delivery;
    private final UserMapper users;
    private final SubtitleLibrary library;
    private final LocalSubtitleFiles files;
    private final LocalSubtitleImport imports;
    private final SubhdSubtitles sources;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "subtitle-followup");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicBoolean busy = new AtomicBoolean();
    private boolean ready;
    private final Set<Job> reviewed = new HashSet<>();
    private long nextReview;

    public SubtitleFollowup(SubtitleFollowupMapper jobs, MovieMagnetIngestTaskMapper movies,
            SeriesMagnetIngestTaskMapper series, AnimeMagnetIngestTaskMapper anime, StrmDeliveryService delivery,
            UserMapper users, SubtitleLibrary library, LocalSubtitleFiles files, LocalSubtitleImport imports,
            SubhdSubtitles sources) {
        this.jobs = jobs;
        this.movies = movies;
        this.series = series;
        this.anime = anime;
        this.delivery = delivery;
        this.users = users;
        this.library = library;
        this.files = files;
        this.imports = imports;
        this.sources = sources;
    }

    private synchronized void initialize() {
        if (!ready) {
            jobs.createTable();
            ready = true;
        }
    }

    @EventListener
    public void delivered(StrmDeliveryService.Delivered event) {
        var receipt = event.completion();
        var c = new StrmDeliveryService.Completion(receipt.type().replaceFirst("^manual_", ""),
                receipt.taskId(), receipt.terminalStatus(), receipt.organized(), receipt.skipped());
        if (!"SUCCEEDED".equals(c.terminalStatus())) return;
        try {
            switch (c.type()) {
                case "series" -> {
                    var t = series.selectById(c.taskId());
                    if (t != null && !"AUTOBANGUMI".equals(t.getSourceType())) enqueue(c, t.getCreatedByUserId(), t.getTitle(), t.getSeasonNumber(), t.getReleaseTitle());
                }
                case "movie" -> {
                    var t = movies.selectById(c.taskId());
                    if (t != null && !"AUTOBANGUMI".equals(t.getSourceType())) enqueue(c, t.getCreatedByUserId(), t.getTitle(), null, t.getReleaseTitle());
                }
                case "anime" -> {
                    var t = anime.selectById(c.taskId());
                    if (t != null && !"AUTOBANGUMI".equals(t.getSourceType())) enqueue(c, t.getCreatedByUserId(), t.getTitle(), t.getSeasonNumber(), t.getReleaseTitle());
                }
            }
        } catch (RuntimeException failure) {
            LoggerFactory.getLogger(getClass()).warn("字幕跟进入队失败 type={} task={} error={}", c.type(), c.taskId(), failure.getClass().getSimpleName());
        }
    }

    private void enqueue(StrmDeliveryService.Completion c, Long owner, String title, Integer season, String release) {
        if (owner == null || release == null || release.isBlank() || CHINESE.matcher(release).find()) return;
        initialize();
        jobs.enqueue(new Job(c.type(), c.taskId(), owner, title, season, "WAITING", "等待搜寻字幕", null, null));
    }

    @Scheduled(fixedDelay = 4000)
    public void schedule() {
        if (!busy.compareAndSet(false, true)) return;
        worker.execute(() -> {
            try {
                initialize();
                jobs.interrupted();
                var job = jobs.next();
                if (job != null) process(job);
                else if (System.currentTimeMillis() >= nextReview) {
                    nextReview = System.currentTimeMillis() + 60000;
                    var recent = jobs.recentUnfilled();
                    reviewed.retainAll(recent);
                    recent.stream().filter(reviewed::add).findFirst().ifPresent(this::review);
                }
            } catch (RuntimeException failure) {
                LoggerFactory.getLogger(getClass()).warn("字幕队列暂不可用 error={}", failure.getClass().getSimpleName());
            } finally { busy.set(false); }
        });
    }

    private record Batch(com.medianexus.orchestrator.dto.subtitle.LocalSubtitles.Work work, List<Target> targets) {}

    private Batch inspect(Job job) throws IOException {
        var owner = users.selectById(job.owner());
        var paths = delivery.completedPaths("manual_" + job.kind(), job.taskId());
        if (paths.isEmpty()) paths = delivery.completedPaths(job.kind(), job.taskId());
        var delivered = Set.copyOf(paths);
        if (owner == null || paths.isEmpty()) throw new IllegalStateException();
        String type = libraryType(job.kind());
        var work = library.deliveredWork(owner, type, paths);
        String workId = work.id();
        var targets = files.inspect(library.videos(owner, type, workId)).stream()
                .filter(t -> delivered.contains(t.video().embyPath().toString()))
                .filter(t -> job.season() == null || job.season() == t.video().season()).toList();
        if (targets.size() != paths.size() || targets.stream().map(t -> t.video().season()).distinct().count() != 1
                || ("movies".equals(type) && targets.size() != 1)) throw new IllegalStateException();
        return new Batch(work, targets);
    }

    // 迟到的内封轨道只用于消除误报，不重放取包和写入。
    void review(Job job) {
        try {
            var batch = inspect(job);
            if (batch.work().id().equals(job.workId()) && batch.targets().stream().noneMatch(SubtitleFollowup::missing))
                jobs.transition(job, "DONE", "复核确认已有中文字幕，无需补充", job.workId());
        } catch (RuntimeException | IOException failure) {
            LoggerFactory.getLogger(getClass()).warn("字幕复核未完成 task={} error={}", job.taskId(), failure.getClass().getSimpleName());
        }
    }

    private static boolean probed(Target target) {
        for (var track : target.video().source().path("MediaStreams")) {
            if ("Video".equals(track.path("Type").asText()) || "Audio".equals(track.path("Type").asText())) return true;
        }
        return false;
    }

    void process(Job queued) {
        if (jobs.transition(queued, "RUNNING", "正在核对已有字幕", null) != 1) return;
        var job = jobs.get(queued.kind(), queued.taskId());
        String workId = null;
        String issue = "未能对应本次入库的视频，请手动核对";
        try {
            var batch = inspect(job);
            var work = batch.work();
            var targets = batch.targets();
            String type = libraryType(job.kind());
            workId = work.id();
            var missing = targets.stream().filter(SubtitleFollowup::missing).map(Target::id).collect(Collectors.toSet());
            if (missing.isEmpty()) {
                jobs.transition(job, "DONE", "已有中文字幕，无需补充", workId);
                return;
            }
            if (targets.stream().anyMatch(t -> missing.contains(t.id()) && !probed(t))) {
                String next = switch (queued.state()) {
                    case "WAITING" -> "PROBE1";
                    case "PROBE1" -> "PROBE2";
                    case "PROBE2" -> "PROBE3";
                    default -> null;
                };
                if (next != null) {
                    jobs.transition(job, next, "等待 Emby 识别内封字幕", workId);
                    return;
                }
            }
            if (jobs.transition(job, "RUNNING", "正在搜寻 " + missing.size() + " 个视频的中文字幕", workId) != 1) return;
            issue = "字幕来源暂不可用，请手动补充";
            var query = new Query(work.title(), work.original(), work.year(), "movies".equals(type) ? -1 :
                    targets.get(0).video().season(), targets.get(0).video().path().getFileName().toString(), "anime".equals(type));
            var cards = sources.primaryCards(job.owner(), query);
            if (cards.isEmpty()) {
                jobs.transition(job, "MANUAL", "没有匹配的中文字幕，请手动补充", workId);
                return;
            }
            var card = cards.stream().filter(c -> AssrtSubtitles.automaticMatch(query, c)).findFirst().orElse(null);
            if (card == null) {
                jobs.transition(job, "MANUAL", "片名、年份或季度未能确认，请手动配对", workId);
                return;
            }
            issue = "字幕包无法确认，请手动配对";
            var file = sources.primaryPackage(job.owner(), card);
            issue = "字幕写入未完全确认，请核对已有字幕";
            if (jobs.transition(job, "RUNNING", "正在匹配字幕与视频", workId) != 1) return;
            var result = imports.fillMissing(users.selectById(job.owner()), work, missing, file);
            boolean ok = result.completed() == missing.size() && result.warnings().isEmpty();
            String message = "已补充 " + result.completed() + "/" + missing.size();
            jobs.transition(job, ok ? "DONE" : "MANUAL", ok ? message : message + "，请手动核对", workId);
        } catch (RuntimeException | IOException failure) {
            jobs.transition(job, "MANUAL", issue, workId);
        }
    }

    static boolean missing(Target target) {
        if (target.files().stream().anyMatch(f -> f.language().startsWith("zh"))) return false;
        for (var track : target.video().source().path("MediaStreams")) {
            if (!"Subtitle".equals(track.path("Type").asText())) continue;
            String label = track.path("Language").asText() + " " + track.path("DisplayTitle").asText() + " " + track.path("Title").asText();
            if (LocalSubtitleFiles.language(label).startsWith("zh") || CHINESE.matcher(label).find()) return false;
        }
        return true;
    }

    static String libraryType(String kind) {
        return switch (kind) { case "movie" -> "movies"; case "series" -> "tv"; default -> "anime"; };
    }

    public Job get(String kind, String id) {
        initialize();
        return jobs.get(kind, id);
    }

    List<Job> reminders(long user) {
        initialize();
        return jobs.reminders(user);
    }

    @PreDestroy public void close() { worker.shutdownNow(); }
}
