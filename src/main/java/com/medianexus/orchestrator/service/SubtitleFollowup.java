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
                    if (t != null && !"AUTOBANGUMI".equals(t.getSourceType())) enqueue(c, t.getCreatedByUserId(), t.getTitle(), t.getSeasonNumber(), event.work(), t.getTaskProductType());
                }
                case "movie" -> {
                    var t = movies.selectById(c.taskId());
                    if (t != null && !"AUTOBANGUMI".equals(t.getSourceType())) enqueue(c, t.getCreatedByUserId(), t.getTitle(), null, event.work(), null);
                }
                case "anime" -> {
                    var t = anime.selectById(c.taskId());
                    if (t != null && !"AUTOBANGUMI".equals(t.getSourceType())) enqueue(c, t.getCreatedByUserId(), t.getTitle(), t.getSeasonNumber(), event.work(), null);
                }
            }
        } catch (RuntimeException failure) {
            LoggerFactory.getLogger(getClass()).warn("字幕跟进入队失败 type={} task={} error={}", c.type(), c.taskId(), failure.getClass().getSimpleName());
        }
    }

    private void enqueue(StrmDeliveryService.Completion c, Long owner, String title, Integer season,
            StrmDeliveryService.VerifiedWork work, String productType) {
        // 发布标题和内封轨道都不能证明本次交付已有中文外挂，按实收视频逐个核对。
        if (owner == null) return;
        initialize();
        if (work != null) {
            if (work.title() != null && !work.title().isBlank()) title = work.title();
            // 保留原目标季作为后续写入边界，即使 Emby 把整批视频刮削到了其他季。
            if (season == null) season = work.season();
        }
        jobs.enqueue(new Job(c.type(), c.taskId(), owner, title, season, "WAITING", "等待搜寻字幕",
                work == null ? null : work.id(), null, productType));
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
            } catch (RuntimeException failure) {
                LoggerFactory.getLogger(getClass()).warn("字幕队列暂不可用 error={}", failure.getClass().getSimpleName());
            } finally { busy.set(false); }
        });
    }

    void process(Job queued) {
        if (jobs.transition(queued, "RUNNING", "正在核对外挂字幕", queued.workId()) != 1) return;
        var job = jobs.get(queued.kind(), queued.taskId());
        String workId = job.workId();
        String issue = "未能对应本次入库的视频，请手动核对";
        try {
            var owner = users.selectById(job.owner());
            var paths = delivery.completedPaths("manual_" + job.kind(), job.taskId());
            if (paths.isEmpty()) paths = delivery.completedPaths(job.kind(), job.taskId());
            var delivered = Set.copyOf(paths);
            if (owner == null || paths.isEmpty()) throw new IllegalStateException();
            String type = job.libraryType();
            var selection = library.deliveredWork(owner, type, paths, workId);
            var work = selection.work();
            workId = work.id();
            var targets = files.inspect(selection.videos()).stream()
                    .filter(t -> delivered.contains(t.video().embyPath().toString()))
                    .filter(t -> job.season() == null || job.season() == t.video().season()).toList();
            if (targets.size() != paths.size() || targets.stream().map(t -> t.video().season()).distinct().count() != 1
                    || ("movies".equals(type) && targets.size() != 1)) throw new IllegalStateException();
            var missing = targets.stream().filter(SubtitleFollowup::missing).map(Target::id).collect(Collectors.toSet());
            if (missing.isEmpty()) {
                jobs.transition(job, "DONE", "已有中文外挂，无需补充", workId);
                return;
            }
            if (jobs.transition(job, "RUNNING", "正在搜寻 " + missing.size() + " 个视频的中文字幕", workId) != 1) return;
            issue = "字幕来源暂不可用，请手动补充";
            int season = "movies".equals(type) ? -1 : targets.get(0).video().season();
            var query = new Query(work.title(), work.original(), work.year(), season,
                    targets.get(0).video().path().getFileName().toString(), "anime".equals(type),
                    library.aliases(work, season), "");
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
            var result = imports.fillMissing(users.selectById(job.owner()), work, missing, card, file);
            boolean ok = result.completed() == missing.size() && result.warnings().isEmpty();
            String message = result.completed() == 0
                    ? (result.warnings().isEmpty() ? "已找到字幕包，未能自动配对" : "已匹配字幕，未能确认写入")
                    : "已补充 " + result.completed() + "/" + missing.size();
            jobs.transition(job, ok ? "DONE" : "MANUAL", ok ? message : message + "，请手动核对", workId);
        } catch (RuntimeException | IOException failure) {
            jobs.transition(job, "MANUAL", issue, workId);
        }
    }

    static boolean missing(Target target) {
        if (target.files().stream().anyMatch(f -> f.language().startsWith("zh"))) return false;
        for (var track : target.video().source().path("MediaStreams")) {
            if (!"Subtitle".equals(track.path("Type").asText()) || !track.path("IsExternal").asBoolean()) continue;
            String label = track.path("Language").asText() + " " + track.path("DisplayTitle").asText() + " " + track.path("Title").asText();
            if (LocalSubtitleFiles.language(label).startsWith("zh") || CHINESE.matcher(label).find()) return false;
        }
        return true;
    }

    public Job get(String kind, String id) {
        initialize();
        return jobs.get(kind, id);
    }

    public SubtitleLibrary.ManualSelection manualSelection(Job job, String type) {
        List<String> paths = List.of();
        if (job.workId() == null || job.workId().isBlank()) {
            paths = delivery.completedPaths("manual_" + job.kind(), job.taskId());
            if (paths.isEmpty()) paths = delivery.completedPaths(job.kind(), job.taskId());
        }
        return library.manualSelection(type, job.title(), job.workId(), paths);
    }

    List<Job> reminders(long user) {
        initialize();
        return jobs.reminders(user);
    }

    @PreDestroy public void close() { worker.shutdownNow(); }
}
