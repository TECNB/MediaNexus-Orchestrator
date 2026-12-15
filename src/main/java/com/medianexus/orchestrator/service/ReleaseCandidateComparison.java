package com.medianexus.orchestrator.service;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.medianexus.orchestrator.dto.resources.request.*;
import com.medianexus.orchestrator.dto.resources.response.*;
import com.medianexus.orchestrator.integration.guangya.*;
import com.medianexus.orchestrator.integration.pansou.*;
import com.medianexus.orchestrator.service.ProwlarrReleaseIngestService.NoMatchingReleaseException;
import com.medianexus.orchestrator.service.ProwlarrReleaseIngestService.ReleaseSearchProgress;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/** 发现、补证和全队列比较的同一快照；标题启发式只用于调度，不是文件表准入或整包硬门槛。 */
@Service
public class ReleaseCandidateComparison implements AutoCloseable {
    private static final Consumer<ReleaseSearchProgress> NO_PROGRESS = progress -> {};
    private static final Pattern SUBTITLES = Pattern.compile("(?i)简繁|簡繁|简体|簡體|繁体|繁體|中文字幕|中字|(?<![a-z])(?:chs|cht|sc|tc)(?![a-z])");
    private static final Pattern PACK = Pattern.compile("(?i)全集|合集|完结|完結|complete|batch|01\\s*[-~]\\s*\\d+");
    private final ReleaseCandidateDiscovery discovery;
    private final ReleaseTitleTagParser tags;
    private final ReleaseFileTables fileTables;
    private final ReleaseFileAssessment assessment;
    private final AuthService auth;
    @org.springframework.beans.factory.annotation.Autowired
    private MovieReleaseAliases movieAliases;
    @org.springframework.beans.factory.annotation.Autowired
    private SeriesReleaseAliases seriesAliases;
    private ReleaseSubmissionSafety submissionSafety;

    @org.springframework.beans.factory.annotation.Autowired
    public void shareSubmissionEvidence(ReleaseSubmissionSafety submissionSafety) { this.submissionSafety = submissionSafety; }
    // 运行中快照不可被历史结果挤出。容量沿用现有快照预算，避免慢源造成无界积压。
    private static final int SNAPSHOT_CAPACITY = 200;
    private final Map<String, Comparison> running = new ConcurrentHashMap<>();
    private final Cache<String, Comparison> comparisons = CacheBuilder.newBuilder().maximumSize(SNAPSHOT_CAPACITY).expireAfterAccess(1, TimeUnit.HOURS).build();
    private final ReleaseResolutionPool resolutions = new ReleaseResolutionPool();
    private final ExecutorService sources = Executors.newFixedThreadPool(8);
    public ReleaseCandidateComparison(ReleaseCandidateDiscovery discovery, ReleaseTitleTagParser tags,
            ReleaseFileTables fileTables, ReleaseFileAssessment assessment, AuthService auth) {
        this.discovery = discovery; this.tags = tags; this.fileTables = fileTables; this.assessment = assessment; this.auth = auth;
    }

    public ProwlarrReleaseSearchResponse searchMovie(MovieReleaseSearchRequest request) { return start(movie(request), false, request.bangumiTitle(), false).view(); }
    public ProwlarrReleaseSearchResponse refreshMovie(MovieReleaseSearchRequest request) { return start(movie(request), true, request.bangumiTitle(), false).view(); }
    public ProwlarrReleaseSearchResponse searchSeries(SeriesReleaseSearchRequest request) { return startSeries(request, false); }
    public ProwlarrReleaseSearchResponse refreshSeries(SeriesReleaseSearchRequest request) { return startSeries(request, true); }

    private ProwlarrReleaseSearchResponse startSeries(SeriesReleaseSearchRequest request, boolean refresh) {
        var target = series(request);
        boolean regular = seriesAliases != null && seriesAliases.regularSeries(request.tmdbId());
        return start(target, refresh, request.bangumiTitle(), regular).view();
    }

    public ProwlarrReleaseRecommendationResponse recommendMovie(MovieReleaseRecommendationRequest request) { return recommendMovie(request, NO_PROGRESS); }
    public ProwlarrReleaseRecommendationResponse recommendMovie(MovieReleaseRecommendationRequest request, Consumer<ReleaseSearchProgress> progress) {
        return recommend(movieTarget(request.tmdbId(), ReleaseTarget.of(request.title(), request.originalTitle(), null, request.year(), null, request.quality())), false, progress);
    }
    ProwlarrReleaseRecommendationResponse recommendMovie(MovieReleaseRecommendationRequest request, String alias, Consumer<ReleaseSearchProgress> progress) {
        return recommend(movieTarget(request.tmdbId(), ReleaseTarget.of(request.title(), request.originalTitle(), alias, request.year(), null, request.quality())), false, progress);
    }
    public ProwlarrReleaseRecommendationResponse refreshRecommendMovie(MovieReleaseRecommendationRequest request) {
        return previewFresh(movieTarget(request.tmdbId(), ReleaseTarget.of(request.title(), request.originalTitle(), null, request.year(), null, request.quality())));
    }
    public ProwlarrReleaseRecommendationResponse recommendSeries(SeriesReleaseRecommendationRequest request) { return recommendSeries(request, NO_PROGRESS); }
    public ProwlarrReleaseRecommendationResponse recommendSeries(SeriesReleaseRecommendationRequest request, Consumer<ReleaseSearchProgress> progress) {
        return recommend(seriesTarget(request.tmdbId(), ReleaseTarget.of(request.title(), request.originalTitle(), null, null, request.seasonNumber(), request.quality())), false, progress);
    }
    ProwlarrReleaseRecommendationResponse recommendSeries(SeriesReleaseRecommendationRequest request, String alias, Consumer<ReleaseSearchProgress> progress) {
        return recommend(seriesTarget(request.tmdbId(), ReleaseTarget.of(request.title(), request.originalTitle(), alias, null, request.seasonNumber(), request.quality())), false, progress);
    }
    public ProwlarrReleaseRecommendationResponse refreshRecommendSeries(SeriesReleaseRecommendationRequest request) {
        return previewFresh(seriesTarget(request.tmdbId(), ReleaseTarget.of(request.title(), request.originalTitle(), null, null, request.seasonNumber(), request.quality())));
    }
    public ProwlarrReleaseRecommendationResponse previewMovie(MovieReleaseRecommendationRequest request) {
        return preview(movieTarget(request.tmdbId(), ReleaseTarget.of(request.title(), request.originalTitle(), null, request.year(), null, request.quality())));
    }
    public ProwlarrReleaseRecommendationResponse previewSeries(SeriesReleaseRecommendationRequest request) {
        return preview(seriesTarget(request.tmdbId(), ReleaseTarget.of(request.title(), request.originalTitle(), null, null, request.seasonNumber(), request.quality())));
    }
    private ProwlarrReleaseRecommendationResponse preview(ReleaseTarget target) {
        return previewRound(new Comparison(target, false, auth.requireCurrentUser().getId()));
    }
    private ProwlarrReleaseRecommendationResponse previewFresh(ReleaseTarget target) {
        return previewRound(new Comparison(target, true, auth.requireCurrentUser().getId()));
    }
    private ProwlarrReleaseRecommendationResponse previewRound(Comparison comparison) {
        ReleaseTarget target = comparison.target;
        comparisons.put(comparison.id, comparison);
        runRound(comparison);
        var view = comparison.view();
        var selected = view.items().stream().filter(this::recommendable).findFirst().orElse(null);
        return new ProwlarrReleaseRecommendationResponse(view.query(), target.quality(), selected == null ? null
                : selected.resolutionTags().stream().filter(target.qualities()::contains).findFirst().orElse(null), selected,
                view.items(), view.comparison());
    }
    ProwlarrReleaseRecommendationResponse recommendPreferredMovie(MovieReleaseRecommendationRequest request, Consumer<ReleaseSearchProgress> progress) {
        return automaticMovie(request, null, true, progress);
    }

    ProwlarrReleaseRecommendationResponse automaticMovie(MovieReleaseRecommendationRequest request, String alias,
            boolean stopOnIdeal, Consumer<ReleaseSearchProgress> progress) {
        var target = movieTarget(request.tmdbId(), ReleaseTarget.of(request.title(), request.originalTitle(),
                alias, request.year(), null, request.quality()));
        return automaticSearch(target, false, alias, stopOnIdeal, progress);
    }

    ProwlarrReleaseRecommendationResponse recommendPreferredSeries(SeriesReleaseRecommendationRequest request,
            boolean regularSeries, Consumer<ReleaseSearchProgress> progress) {
        return automaticSearch(recommendationTarget(request, null), regularSeries, progress);
    }

    ProwlarrReleaseRecommendationResponse automaticSeries(SeriesReleaseRecommendationRequest request, String alias,
            Consumer<ReleaseSearchProgress> progress) {
        var target = recommendationTarget(request, alias);
        boolean regular = seriesAliases != null && seriesAliases.regularSeries(request.tmdbId());
        return automaticSearch(target, regular, alias, false, progress);
    }

    private ReleaseTarget recommendationTarget(SeriesReleaseRecommendationRequest request, String alias) {
        return seriesTarget(request.tmdbId(), ReleaseTarget.of(request.title(), request.originalTitle(),
                alias, null, request.seasonNumber(), request.quality()));
    }

    /** 复用网页的并行发现、去重与渐进核验。只有操作线程写操作记录，回调线程不访问会话。 */
    ProwlarrReleaseRecommendationResponse automaticSearch(ReleaseTarget target, boolean regularSeries,
            Consumer<ReleaseSearchProgress> progress) {
        return automaticSearch(target, regularSeries, null, true, progress);
    }

    private ProwlarrReleaseRecommendationResponse automaticSearch(ReleaseTarget target, boolean regularSeries,
            String alias, boolean stopOnIdeal, Consumer<ReleaseSearchProgress> progress) {
        var state = interactive(target, false, null, alias, regularSeries);
        state.stopOnIdeal = stopOnIdeal;
        state.events = new LinkedBlockingQueue<>();
        try {
            enqueue(state);
            while (true) {
                long remaining = Duration.between(Instant.now(), state.deadline).toMillis();
                if (remaining <= 0) break;
                var event = state.events.poll(remaining, TimeUnit.MILLISECONDS);
                if (event == null || event == END) break;
                progress.accept(event);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new NoMatchingReleaseException("SEARCH_INTERRUPTED", "搜索已中断，请重新搜索");
        } finally {
            synchronized (state) {
                if (state.round != null) {
                    state.cancelled = true;
                    state.round.stop();
                    pause(state, "本轮核验超时");
                }
                running.remove(state.id);
                comparisons.invalidate(state.id);
            }
        }
        return recommendation(state);
    }

    public ProwlarrReleaseSearchResponse comparison(String id) { return owned(id).view(); }
    public ProwlarrReleaseSearchResponse continueComparison(String id) {
        Comparison comparison = owned(id);
        synchronized (comparison) {
            if (!comparison.cancelled && !"RUNNING".equals(comparison.status) && !"COMPLETE".equals(comparison.status)) {
                comparison.message = "正在重试失败部分";
                comparison.checkedFailures.removeAll(comparison.retryable);
                comparison.retryable.clear();
                comparison.status = "RUNNING";
                comparison.queries.removeAll(comparison.failedQueries);
                comparison.failedQueries.clear();
                comparison.failureCode = null;
                enqueue(comparison);
            }
        }
        return comparison.view();
    }

    private Comparison owned(String id) {
        Long user = auth.requireCurrentUser().getId();
        Comparison comparison = running.get(id);
        if (comparison == null) comparison = comparisons.getIfPresent(id);
        if (comparison == null || !Objects.equals(user, comparison.owner)) throw new NoMatchingReleaseException("COMPARISON_EXPIRED", "比较快照不存在或已过期，请重新搜索");
        return comparison;
    }

    private Comparison start(ReleaseTarget target, boolean refresh, String alias, boolean regularSeries) {
        var comparison = interactive(target, refresh, auth.requireCurrentUser().getId(), alias, regularSeries);
        enqueue(comparison);
        return comparison;
    }

    private Comparison interactive(ReleaseTarget target, boolean refresh, Long owner, String alias, boolean regularSeries) {
        Comparison comparison = new Comparison(target, refresh, owner);
        comparison.regularSeries = regularSeries;
        if (alias != null && !alias.isBlank() && !alias.strip().equals(target.titles().get(0)))
            comparison.panSouAlias = alias.strip();
        return comparison;
    }

    private void enqueue(Comparison comparison) {
        synchronized (comparison) {
            if (comparison.cancelled) return;
            synchronized (running) {
                if (running.size() >= SNAPSHOT_CAPACITY) {
                    pause(comparison, "资源匹配繁忙，请稍后重试");
                    if (comparison.events != null) comparison.events.add(END);
                    else comparisons.put(comparison.id, comparison);
                    return;
                }
                running.put(comparison.id, comparison);
            }
            comparisons.invalidate(comparison.id);
            comparison.round = new InteractiveSearch(comparison);
            comparison.round.start();
        }
    }

    private ProwlarrReleaseRecommendationResponse recommend(ReleaseTarget target, boolean refresh, Consumer<ReleaseSearchProgress> progress) {
        Comparison comparison = new Comparison(target, refresh, null);
        comparisons.put(comparison.id, comparison);
        comparison.progress = progress;
        runRound(comparison);
        return recommendation(comparison);
    }

    private ProwlarrReleaseRecommendationResponse recommendation(Comparison comparison) {
        var target = comparison.target;
        var view = comparison.view();
        var eligible = view.items().stream().filter(this::automaticallySelectable);
        if (comparison.regularSeries) eligible = eligible.sorted(ReleasePreference.SERIES);
        var usable = eligible.toList();
        if (usable.isEmpty()) {
            String code = comparison.failureCode != null ? comparison.failureCode
                    : !"COMPLETE".equals(view.comparison().status()) ? "EVIDENCE_UNAVAILABLE"
                    : view.items().isEmpty() ? "NO_RELEASE" : "EVIDENCE_UNVERIFIED";
            String message = comparison.failureCode == null && "COMPLETE".equals(view.comparison().status())
                    ? view.items().isEmpty() ? "本轮搜索未发现相关磁力" : "已评估片源未通过自动入库核验，可到资源搜索查看并选择其他片源"
                    : view.comparison().message() + "；本轮未取得可安全自动入库的片源，可到资源搜索处理或稍后重新检查";
            throw new NoMatchingReleaseException(code, message, view.items());
        }
        var selected = usable.get(0);
        return new ProwlarrReleaseRecommendationResponse(view.query(), target.quality(), selected.resolutionTags().stream()
                .filter(target.qualities()::contains).findFirst().orElse(null), selected, usable, view.comparison());
    }

    public void cancel(String id) {
        Comparison comparison = owned(id);
        synchronized (comparison) {
            comparison.cancelled = true;
            if (comparison.round != null) comparison.round.stop();
            running.remove(id);
            comparisons.invalidate(id);
        }
    }

    private List<SearchQuery> interactivePlan(Comparison comparison) {
        ReleaseTarget target = comparison.target;
        List<String> titles = target.season() == null ? movieTitles(target) : target.titles();
        String suffix = target.season() != null ? " S%02d".formatted(target.season())
                : target.year() == null ? "" : " " + target.year();
        String first = titles.get(0);
        String second = titles.size() > 1 ? titles.get(1) : first;
        String alias = comparison.panSouAlias != null ? comparison.panSouAlias : second;
        List<SearchQuery> plan = new ArrayList<>();
        for (String query : List.of(first, alias.equals(first) ? first + suffix : alias))
            plan.add(new SearchQuery("PanSou:" + query, query, () -> discovery.searchPanSou(query, comparison.refresh)));
        for (String query : List.of(second + suffix, first.equals(second) ? first : first + suffix))
            plan.add(new SearchQuery("Prowlarr:" + query, query, () -> discovery.searchProwlarr(query, comparison.refresh)));
        return plan;
    }

    /** 按快照串行合并回调，网络请求只处理副本。等待核验时不占用搜索线程。 */
    private final class InteractiveSearch {
        final Comparison state;
        final ResolveBudget budget = ResolveBudget.continuous(resolutions::report);
        final Map<Discovered, Future<?>> active = new HashMap<>();
        final List<Future<?>> searches = new ArrayList<>();
        final Queue<Discovered> waiting = new ArrayDeque<>();
        int searching;

        InteractiveSearch(Comparison state) { this.state = state; }

        void start() {
            update(() -> {
                for (SearchQuery query : interactivePlan(state)) {
                    if (!state.queries.add(query.key())) continue;
                    searching++;
                    searches.add(sources.submit(() -> search(query)));
                }
                state.searching = searching > 0;
                prioritize();
            });
        }

        void update(Runnable event) {
            synchronized (state) {
                if (state.cancelled || state.round != this) return;
                try {
                    event.run();
                    if (state.stopOnIdeal && state.candidates.values().stream().anyMatch(c -> ideal(c.item))) {
                        state.cancelled = true;
                        stop();
                        state.searching = false;
                        state.status = "COMPLETE";
                        state.message = "已核验首选资源";
                        state.events.add(END);
                        return;
                    }
                    while (active.size() < 4 && !waiting.isEmpty()) {
                        Discovered candidate = waiting.remove();
                        if (!pending(candidate) || active.containsKey(candidate)) continue;
                        Discovered copy = new Discovered(candidate);
                        active.put(candidate, resolutions.submit(() -> state.cancelled, () -> resolve(candidate, copy)));
                    }
                    if (searching > 0 || !active.isEmpty()) return;
                    state.discovered.clear();
                    boolean failed = !state.failedQueries.isEmpty() || !state.retryable.isEmpty();
                    state.status = failed ? "BLOCKED" : "COMPLETE";
                    state.message = failed ? "已保留结果，可重试失败部分" : "核验完成";
                    state.round = null;
                } catch (RuntimeException failure) {
                    stop();
                    pause(state, "部分核验中断，已保留结果");
                }
                state.searching = false;
                if (state.events != null) state.events.add(END);
                else comparisons.put(state.id, state);
                running.remove(state.id);
            }
        }

        void stop() {
            state.round = null;
            searches.forEach(task -> task.cancel(true));
            active.values().forEach(task -> task.cancel(false));
            if (sources instanceof ThreadPoolExecutor pool) pool.purge();
            resolutions.purge();
        }

        boolean ideal(ProwlarrReleaseItemResponse item) {
            if (!automaticallySelectable(item) || item.evidence().preview()) return false;
            if (state.regularSeries) return ReleasePreference.ideal(item);
            return item.resolutionTags().contains(state.target.quality()) && SUBTITLES.matcher(item.title()).find()
                    && item.title().matches(".*[\\u3400-\\u9fff].*");
        }

        void report(SearchQuery query, long started, Integer count) {
            if (state.events != null) state.events.add(new ReleaseSearchProgress(query.label(), query.key().split(":", 2)[0],
                    count == null ? "FAILED" : "SUCCEEDED", elapsedMillis(started), count));
        }

        void search(SearchQuery query) {
            long started = System.nanoTime();
            try {
                var entries = query.search().call();
                update(() -> {
                    state.searching = --searching > 0;
                    report(query, started, entries.size());
                    for (var entry : entries) {
                        try { merge(entry, query.key()); }
                        catch (com.medianexus.orchestrator.common.exception.BusinessException invalid) {
                            Discovered candidate = state.candidates.get(entry.identity());
                            if (candidate != null) {
                                if (submissionSafety != null && candidate.magnet != null)
                                    submissionSafety.rememberInvalidFileTable(candidate.magnet);
                                candidate.version++;
                                candidate.item = candidate.item.withEvidence(new ReleaseFileEvidence("UNSUITABLE",
                                        "来源声明无法安全核验", null, null, null, false, false), candidate.item.resolutionTags());
                                state.retryable.remove(candidate);
                            }
                        }
                    }
                    prioritize();
                });
            } catch (Exception failed) {
                update(() -> {
                    state.searching = --searching > 0;
                    report(query, started, null);
                    state.failedQueries.add(query.key());
                });
            }
        }

        void merge(ReleaseCandidateDiscovery.Found entry, String query) {
            String id = entry.identity();
            var entries = state.discovered.computeIfAbsent(id, ignored -> new ArrayList<>());
            entries.add(entry);
            Discovered candidate = state.candidates.get(id);
            if (candidate == null) {
                if (!state.target.matchesSeriesRelease(entry.item().title())
                        && entry.sourceTitles().stream().noneMatch(state.target::matchesSeriesRelease)
                        && !state.target.possiblyRelated(entry.item().title())
                        && entry.sourceTitles().stream().noneMatch(state.target::possiblyRelated)) return;
                candidate = new Discovered(entry, query);
                state.candidates.put(id, candidate);
                for (var previous : entries) {
                    candidate.merge(previous, query);
                    rememberSource(previous);
                }
            } else {
                rememberSource(entry);
                int before = candidate.titles.size();
                var previous = candidate.item;
                var originalRelease = candidate.release;
                candidate.merge(entry, query);
                // 已展示的提交引用保持稳定，避免同一 BTIH 的补源重置人工匹配。
                if (!previous.downloadRef().equals(candidate.item.downloadRef())) {
                    candidate.release = originalRelease;
                    var merged = candidate.item;
                    candidate.item = new ProwlarrReleaseItemResponse(previous.title(), merged.size(), merged.seeders(),
                            merged.leechers(), merged.grabs(), merged.indexer(), previous.publishDate(), previous.indexerId(),
                            previous.downloadRef(), previous.resolutionTags(), previous.dynamicRangeTags(), previous.seasonTags(),
                            merged.matchSource(), merged.matchQuery(), previous.reviewFlags(), previous.evidence());
                }
                if ("UNSUITABLE".equals(previous.evidence().status())) {
                    candidate.item = candidate.item.withEvidence(previous.evidence(), previous.resolutionTags());
                } else if (before != candidate.titles.size() || state.retryable.contains(candidate) && entry.release() != null) {
                    candidate.version++;
                    state.checkedFailures.remove(candidate);
                    state.retryable.remove(candidate);
                    candidate.item = candidate.item.withEvidence(ReleaseFileEvidence.unverified("重新核验来源声明"), candidate.item.resolutionTags());
                } else candidate.item = candidate.item.withEvidence(previous.evidence(), previous.resolutionTags());
            }
            rememberTitles(candidate);
            for (String title : candidate.titles) {
                String conflict = state.target.conflict(title);
                if (conflict == null || state.target.season() != null) continue;
                candidate.version++;
                state.retryable.remove(candidate);
                candidate.item = candidate.item.withEvidence(new ReleaseFileEvidence("UNSUITABLE", conflict,
                        null, null, null, false, false), candidate.item.resolutionTags());
                break;
            }
        }

        void rememberSource(ReleaseCandidateDiscovery.Found entry) {
            if (entry.release() == null) fileTables.rememberSourceTitles(entry.item().downloadRef(), entry.sourceTitles());
            else fileTables.remember(entry.release());
        }

        boolean pending(Discovered candidate) {
            return "UNVERIFIED".equals(candidate.item.evidence().status()) && !state.checkedFailures.contains(candidate);
        }

        void prioritize() {
            waiting.clear();
            state.candidates.values().stream().filter(this::pending).filter(c -> !active.containsKey(c))
                    .sorted(Comparator.comparingInt(this::priority)).forEach(waiting::add);
        }

        int priority(Discovered candidate) {
            var item = candidate.item;
            int quality = item.resolutionTags().stream().filter(state.target.qualities()::contains)
                    .mapToInt(state.target.qualities()::indexOf).min().orElse(3);
            if (state.target.season() == null) return quality;
            return quality + (item.seasonTags().size() > 1 ? 8 : PACK.matcher(item.title()).find() ? 0 : 4);
        }

        void resolve(Discovered candidate, Discovered copy) {
            try {
                Checked checked = evaluate(state, copy, budget);
                resolutions.report(checked.failure);
                update(() -> accept(candidate, checked));
            } catch (RuntimeException failure) {
                var unavailable = new GuangyaException(GuangyaException.Reason.UNAVAILABLE, "暂无法核验");
                update(() -> accept(candidate, new Checked(copy, copy.item.withEvidence(
                        ReleaseFileEvidence.unverified(unavailable.getMessage()), copy.item.resolutionTags()), unavailable)));
            }
        }

        void accept(Discovered candidate, Checked checked) {
            active.remove(candidate);
            state.resolveRequests = budget.resolveRequests();
            if (candidate.version != checked.candidate.version) {
                if (pending(candidate)) waiting.add(candidate);
                return;
            }
            candidate.magnet = checked.candidate.magnet;
            candidate.titles.addAll(checked.candidate.titles);
            candidate.item = candidate.item.withEvidence(checked.item.evidence(), checked.item.resolutionTags());
            state.checkedFailures.add(candidate);
            if (checked.failure != null && checked.failure.reason() != GuangyaException.Reason.INVALID_RESPONSE
                    && checked.failure.reason() != GuangyaException.Reason.RESOURCE_REJECTED) state.retryable.add(candidate);
            if (candidate.magnet != null && candidate.release != null && ReleaseFileTables.magnet(candidate.release).isEmpty()) {
                String hash = PanSouMagnetIdentity.fromUrl(candidate.magnet).orElseThrow().btih();
                Discovered existing = state.candidates.get(hash);
                if (existing == null) {
                    state.candidates.values().remove(candidate);
                    state.candidates.put(hash, candidate);
                } else if (existing != candidate) {
                    existing.titles.addAll(candidate.titles);
                    existing.sources.addAll(candidate.sources);
                    existing.queries.addAll(candidate.queries);
                    existing.version++;
                    state.retryable.remove(candidate);
                    state.checkedFailures.remove(candidate);
                    state.candidates.values().remove(candidate);
                    if (!"UNSUITABLE".equals(existing.item.evidence().status())) {
                        state.checkedFailures.remove(existing);
                        state.retryable.remove(existing);
                        existing.item = existing.item.withEvidence(ReleaseFileEvidence.unverified("合并来源后核验"), existing.item.resolutionTags());
                        if (!active.containsKey(existing)) waiting.add(existing);
                    }
                }
            }
        }
    }

    private void runRound(Comparison comparison) {
        Instant deadline = comparison.deadline;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        List<Future<?>> futures = new ArrayList<>();
        ResolveBudget budget = null;
        try {
            remaining(deadline);
            synchronized (comparison) { comparison.resolveRequests = 0; }
            LinkedHashSet<String> initial = new LinkedHashSet<>(comparison.failedQueries);
            comparison.failedQueries.clear();
            if (comparison.target.season() == null) movieTitles(comparison.target).stream().limit(2)
                    .map(title -> discovery.moviePrimaryQuery(title, comparison.target.year()))
                    .filter(query -> !comparison.queries.contains(query)).forEach(initial::add);
            else comparison.target.titles().stream().limit(2).filter(query -> !comparison.queries.contains(query)).forEach(initial::add);
            searchQueries(comparison, List.copyOf(initial), deadline, pool, futures);
            while (true) {
                if (budget == null && (comparison.queries.stream().anyMatch(query -> query.startsWith("补源："))
                        || comparison.target.season() == null && !comparison.candidates.isEmpty()))
                    budget = new ResolveBudget(deadline, Instant.now().plusSeconds(30));
                if (budget != null) evaluateQueue(comparison, budget, deadline, pool, futures);
                synchronized (comparison) {
                    if (!"RUNNING".equals(comparison.status)) return;
                    if ((comparison.target.season() == null || comparison.queries.stream().anyMatch(query -> query.startsWith("补源：")))
                            && comparison.candidates.values().stream().anyMatch(candidate -> automaticallySelectable(candidate.item))) break;
                }
                if (comparison.target.season() == null) {
                    List<String> supplement = movieTitles(comparison.target).stream().map(title -> title + " " + comparison.target.year())
                            .sorted(Comparator.comparingInt(query -> query.equals(comparison.target.titles().get(0) + " " + comparison.target.year()) ? 1 : 0))
                            .filter(query -> !comparison.queries.contains("补源：" + query)).limit(4 - comparison.queries.size()).toList();
                    if (supplement.isEmpty()) break;
                    searchSupplement(comparison, supplement, deadline, pool, futures);
                } else {
                    List<String> aliases = seriesQueries(comparison.target).stream().filter(query -> !comparison.queries.contains(query))
                            .limit(Math.max(0, 3 - comparison.queries.size())).toList();
                    searchQueries(comparison, aliases, deadline, pool, futures);
                    List<String> supplement = comparison.target.titles().stream()
                            .sorted(Comparator.comparingInt(title -> title.matches("[\\p{IsLatin}\\p{P}\\p{Z}0-9]+") && title.length() > 2 ? 0 : 1))
                            .map(title -> title + " S%02d".formatted(comparison.target.season()))
                            .filter(query -> !comparison.queries.contains("补源：" + query)).limit(4 - comparison.queries.size()).toList();
                    if (supplement.isEmpty()) break;
                    searchSupplement(comparison, supplement, deadline, pool, futures);
                }
            }
            if (comparison.searchFailed) {
                synchronized (comparison) { comparison.status = "BLOCKED"; comparison.failureCode = "SEARCH_UNAVAILABLE"; comparison.message = "部分搜索请求失败，已取得的候选和核验结果保留"; }
                return;
            }
            synchronized (comparison) {
                boolean pending = comparison.candidates.values().stream().anyMatch(candidate ->
                        "UNVERIFIED".equals(candidate.item.evidence().status()) && !comparison.checkedFailures.contains(candidate));
                comparison.status = pending ? "PAUSED" : "COMPLETE";
                if (pending) comparison.message = "已取得可靠候选，其余候选尚未全部核验；可明确继续比较";
                else if (comparison.failureCode == null) comparison.message = "本轮已发现候选全部评估完成；不代表穷举互联网或媒体质量实测";
            }
        } catch (TimeoutException exception) {
            comparison.failureCode = "EVIDENCE_BUDGET_EXHAUSTED";
            pause(comparison, "本轮搜索或文件核验已达到时间上限，已取得的证据保留");
        } catch (GuangyaException exception) {
            comparison.failureCode = evidenceFailureCode(exception.reason());
            if (exception.reason() == GuangyaException.Reason.BUDGET_EXHAUSTED) pause(comparison, exception.getMessage());
            else synchronized (comparison) { comparison.status = "BLOCKED"; comparison.message = exception.getMessage(); }
        } catch (InterruptedException exception) {
            comparison.failureCode = "EVIDENCE_UNAVAILABLE";
            Thread.currentThread().interrupt(); pause(comparison, "比较已中断，已查证据保留");
        } catch (ExecutionException exception) {
            synchronized (comparison) { comparison.status = "BLOCKED"; comparison.failureCode = "EVIDENCE_UNAVAILABLE"; comparison.message = "搜索或解析暂不可用，已查证据保留"; }
        } catch (RuntimeException exception) {
            synchronized (comparison) { comparison.status = "BLOCKED"; comparison.failureCode = "EVIDENCE_UNAVAILABLE"; comparison.message = "比较暂不可用，请检查上游或认证配置；已查证据保留"; }
        } finally {
            futures.forEach(future -> future.cancel(true)); pool.shutdownNow();
            synchronized (comparison) { if (budget != null) comparison.resolveRequests = budget.resolveRequests(); }
        }
    }

    private void searchQueries(Comparison comparison, List<String> queries, Instant deadline, ExecutorService pool, List<Future<?>> futures)
            throws InterruptedException, ExecutionException, TimeoutException {
        List<SearchQuery> plan = queries.stream().map(query -> comparison.searchPlans.getOrDefault(query,
                new SearchQuery(query, query, () -> comparison.refresh ? discovery.refresh(query) : discovery.search(query)))).toList();
        executeSearchQueries(comparison, plan, deadline, pool, futures);
    }

    private void searchSupplement(Comparison comparison, List<String> queries, Instant deadline, ExecutorService pool, List<Future<?>> futures)
            throws InterruptedException, ExecutionException, TimeoutException {
        executeSearchQueries(comparison, queries.stream().map(query -> new SearchQuery("补源：" + query, query,
                () -> comparison.refresh ? discovery.refreshSupplement(query) : discovery.supplement(query))).toList(), deadline, pool, futures);
    }

    private void executeSearchQueries(Comparison comparison, List<SearchQuery> plan, Instant deadline, ExecutorService pool, List<Future<?>> futures)
            throws InterruptedException, ExecutionException, TimeoutException {
        CompletionService<SearchBatch> completion = new ExecutorCompletionService<>(pool);
        int count = 0;
        Map<Future<SearchBatch>, String> queryFutures = new HashMap<>();
        Map<String, Long> started = new HashMap<>();
        var timingContext = IngestStageTiming.context();
        for (SearchQuery query : plan) {
            synchronized (comparison) {
                if (comparison.queries.size() >= 4 || !comparison.queries.add(query.key())) continue;
                comparison.searchPlans.put(query.key(), query);
            }
            comparison.progress.accept(query.progress("RUNNING", 0, null));
            started.put(query.key(), System.nanoTime());
            Future<SearchBatch> submitted = completion.submit(() -> {
                try (var binding = IngestStageTiming.bind(timingContext)) {
                    return new SearchBatch(query.key(), query.search().call());
                }
            });
            futures.add(submitted);
            queryFutures.put(submitted, query.key());
            count++;
        }
        Set<String> finished = new HashSet<>();
        try {
            for (int i = 0; i < count; i++) {
                Future<SearchBatch> future = completion.poll(remaining(deadline), TimeUnit.NANOSECONDS);
                if (future == null) throw new TimeoutException();
                String query = queryFutures.get(future);
                SearchBatch batch;
                try { batch = future.get(); }
                catch (ExecutionException exception) {
                    synchronized (comparison) { comparison.searchFailed = true; comparison.failedQueries.add(query); }
                    finished.add(query);
                    comparison.progress.accept(comparison.searchPlans.get(query).progress("FAILED", elapsedMillis(started.get(query)), null));
                    continue;
                }
                synchronized (comparison) {
                    for (var entry : batch.entries) {
                        String identity = entry.identity();
                        comparison.discovered.computeIfAbsent(identity, ignored -> new ArrayList<>()).add(entry);
                        if (!(comparison.owner != null && comparison.target.matchesSeriesRelease(entry.item().title()))
                                && !comparison.target.possiblyRelated(entry.item().title())
                                && entry.sourceTitles().stream().noneMatch(comparison.target::possiblyRelated)
                                && !comparison.candidates.containsKey(identity)) continue;
                        var candidate = comparison.candidates.get(identity);
                        if (candidate == null) {
                            candidate = new Discovered(entry, batch.query);
                            comparison.candidates.put(identity, candidate);
                            for (var previous : comparison.discovered.get(identity)) candidate.merge(previous, batch.query);
                        } else candidate.merge(entry, batch.query);
                        if (comparison.searchPlans.get(query).key().startsWith("补源：")
                                && !"UNSUITABLE".equals(candidate.item.evidence().status())) {
                            comparison.checkedFailures.remove(candidate);
                            candidate.item = candidate.item.withEvidence(ReleaseFileEvidence.unverified("补充来源已合并，重新核验"), candidate.item.resolutionTags());
                        }
                        rememberTitles(candidate);
                        for (String title : candidate.titles) {
                            String conflict = comparison.target.conflict(title);
                            if (conflict != null && (comparison.owner == null || comparison.target.season() == null)) candidate.item = candidate.item.withEvidence(new ReleaseFileEvidence("UNSUITABLE", conflict, null, null, null, false, false), candidate.item.resolutionTags());
                        }
                    }
                }
                finished.add(query);
                comparison.progress.accept(comparison.searchPlans.get(query).progress("SUCCEEDED", elapsedMillis(started.get(query)), batch.entries.size()));
            }
        } finally {
            for (var entry : queryFutures.entrySet()) {
                if (finished.contains(entry.getValue())) continue;
                entry.getKey().cancel(true);
                synchronized (comparison) { comparison.searchFailed = true; comparison.failedQueries.add(entry.getValue()); }
                comparison.progress.accept(comparison.searchPlans.get(entry.getValue()).progress("FAILED", elapsedMillis(started.get(entry.getValue())), null));
            }
        }
    }

    private void evaluateQueue(Comparison comparison, ResolveBudget budget, Instant deadline, ExecutorService pool, List<Future<?>> futures)
            throws InterruptedException, ExecutionException, TimeoutException {
        List<Discovered> queue;
        synchronized (comparison) {
            queue = schedule(comparison);
            // 剧集先补齐整季来源；电影主源已可安全受理时不等待无收益的慢补源。
            if (comparison.target.season() != null && comparison.queries.stream().noneMatch(query -> query.startsWith("补源：")))
                queue = List.of();
        }
        var timingContext = IngestStageTiming.context();
        for (int i = 0; i < queue.size(); i += 2) {
            budget.remaining();
            List<Future<Checked>> batch = new ArrayList<>();
            for (Discovered candidate : queue.subList(i, Math.min(i + 2, queue.size()))) {
                Future<Checked> future = pool.submit(() -> {
                    try (var binding = IngestStageTiming.bind(timingContext)) {
                        return resolutions.execute(() -> evaluate(comparison, candidate, budget));
                    }
                });
                batch.add(future); futures.add(future);
            }
            for (Future<Checked> future : batch) {
                Checked checked = future.isDone() ? future.get() : future.get(remaining(deadline), TimeUnit.NANOSECONDS);
                synchronized (comparison) {
                    checked.candidate.item = checked.item;
                    comparison.resolveRequests = budget.resolveRequests();
                    if (checked.failure == null) comparison.checkedFailures.add(checked.candidate);
                    if (checked.failure != null) {
                        switch (checked.failure.reason()) {
                            case BUDGET_EXHAUSTED -> { comparison.failureCode = "EVIDENCE_BUDGET_EXHAUSTED"; pause(comparison, checked.failure.getMessage()); }
                            case AUTHENTICATION, ACCOUNT_BLOCKED, NOT_CONFIGURED, PERSISTENCE_FAILED -> {
                                // 一个来源缺配置不阻断其他候选的原始 torrent 补证。
                                comparison.failureCode = evidenceFailureCode(checked.failure.reason());
                                comparison.message = checked.failure.getMessage();
                                comparison.checkedFailures.add(checked.candidate);
                            }
                            case INVALID_RESPONSE -> { comparison.checkedFailures.add(checked.candidate); }
                            default -> comparison.checkedFailures.add(checked.candidate);
                        }
                    }
                }
            }
            synchronized (comparison) {
                for (var candidate : List.copyOf(comparison.candidates.values()))
                    if (candidate.magnet != null && comparison.candidates.containsValue(candidate)) mergeResolvedHash(comparison, candidate);
                if (!"RUNNING".equals(comparison.status)) return;
            }
        }
    }

    private ProwlarrReleaseItemResponse inspect(Comparison comparison, Discovered candidate, ReleaseFileTables.Evidence resolved) {
        if (comparison.owner != null && submissionSafety != null) {
            var evidence = submissionSafety.preview(candidate.magnet, comparison.target, resolved.table());
            var resolutions = resolved.table().files().stream().flatMap(file -> tags.parse(file.path()).resolutionTags().stream())
                    .distinct().toList();
            return candidate.item.withEvidence(evidence, resolutions.isEmpty() ? candidate.item.resolutionTags() : resolutions);
        }
        if (comparison.events != null && comparison.target.season() != null) {
            if (comparison.target.expectedEpisodes() == null)
                return candidate.item.withEvidence(ReleaseFileEvidence.unverified("目录集数不可核实"), candidate.item.resolutionTags());
            // 微信不能替用户确认季号、冲突或重复版本，预检通过后仍须满足整包自动受理约束。
            if (submissionSafety != null) {
                var preview = submissionSafety.preview(candidate.magnet, comparison.target, resolved.table());
                if (!"RECOMMENDABLE".equals(preview.status())) {
                    return candidate.item.withEvidence(new ReleaseFileEvidence(preview.status(), preview.reason(), preview.totalBytes(),
                            preview.targetBytes(), preview.targetFiles(), preview.preview(), preview.camera()), candidate.item.resolutionTags());
                }
            }
        }
        var assessed = assessment.assess(comparison.target, List.copyOf(candidate.titles), resolved.table());
        var evidence = assessed.evidence();
        return candidate.item.withEvidence(new ReleaseFileEvidence(evidence.status(), evidence.reason() + "；证据来源：" + resolved.source(),
                evidence.totalBytes(), evidence.targetBytes(), evidence.targetFiles(), evidence.preview(), evidence.camera(), null, comparison.events == null ? null : resolved.table().files().size()), assessed.resolutions());
    }

    private Checked evaluate(Comparison comparison, Discovered candidate, ResolveBudget budget) {
        try (var timing = IngestStageTiming.start("evidence", candidate.item.indexer(), candidate.item.title());
             var children = timing.children()) {
            try {
            var resolved = candidate.release == null ? fileTables.resolve(candidate.item.downloadRef(), budget)
                    : fileTables.resolve(candidate.release, budget);
            candidate.magnet = "magnet:?xt=urn:btih:" + resolved.table().identity().btih();
            candidate.titles.addAll(fileTables.sourceTitles(candidate.magnet));
            rememberTitles(candidate);
            var item = inspect(comparison, candidate, resolved);
            var evidence = item.evidence();
            timing.finish(evidence.status(), "source=" + resolved.source() + ";targetFiles=" + evidence.targetFiles()
                    + ";targetBytes=" + evidence.targetBytes());
            return new Checked(candidate, item, null);
            } catch (RuntimeException failure) {
                timing.finish("FAILED", failure instanceof GuangyaException g ? g.reason().name() : failure.getClass().getSimpleName());
                throw failure;
            }
        } catch (GuangyaException exception) {
            if (exception.reason() == GuangyaException.Reason.INVALID_RESPONSE && submissionSafety != null && candidate.magnet != null)
                submissionSafety.rememberInvalidFileTable(candidate.magnet);
            ReleaseFileEvidence evidence = exception.reason() == GuangyaException.Reason.INVALID_RESPONSE
                    ? new ReleaseFileEvidence("UNSUITABLE", "文件表安全校验失败，禁止提交；需重新核实上游响应", null, null, null, false, false)
                    : ReleaseFileEvidence.unverified(exception.getMessage());
            return new Checked(candidate, candidate.item.withEvidence(evidence, candidate.item.resolutionTags()), exception);
        }
    }

    private void rememberTitles(Discovered candidate) {
        if (submissionSafety != null && candidate.magnet != null) {
            submissionSafety.rememberSourceTitles(candidate.magnet, List.copyOf(candidate.titles));
            for (String original : fileTables.sourceMagnets(candidate.magnet))
                submissionSafety.rememberSourceTitles(original, List.copyOf(candidate.titles));
        }
    }

    private void mergeResolvedHash(Comparison comparison, Discovered candidate) {
        Discovered previous = comparison.candidates.values().stream()
                .filter(other -> other != candidate && Objects.equals(other.magnet, candidate.magnet)).findFirst().orElse(null);
        if (previous == null) return;
        previous.titles.addAll(candidate.titles);
        previous.sources.addAll(candidate.sources);
        previous.queries.addAll(candidate.queries);
        if (candidate.item.seeders() != null && (previous.item.seeders() == null || candidate.item.seeders() > previous.item.seeders())) {
            previous.item = candidate.item;
            previous.release = candidate.release;
        }
        rememberTitles(previous);
        try {
            var resolved = fileTables.cached(previous.magnet).orElse(null);
            if (resolved == null) return;
            previous.item = inspect(comparison, previous, resolved);
            comparison.checkedFailures.add(previous);
        } catch (GuangyaException failure) {
            previous.item = previous.item.withEvidence(new ReleaseFileEvidence("UNSUITABLE", failure.getMessage(),
                    null, null, null, false, false), previous.item.resolutionTags());
        }
        comparison.candidates.values().removeIf(item -> item == candidate);
    }

    private boolean automaticallySelectable(ProwlarrReleaseItemResponse item) {
        return recommendable(item) && (item.indexerId() == null || item.seeders() != null && item.seeders() > 0);
    }
    /** 三层轮转，标题合格项不能消耗全部解析名额；各层内部保留原发现顺序。 */
    private List<Discovered> schedule(Comparison comparison) {
        List<List<Discovered>> layers = List.of(new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
        for (var candidate : comparison.candidates.values()) {
            if (!"UNVERIFIED".equals(candidate.item.evidence().status()) || comparison.checkedFailures.contains(candidate)) continue;
            int layer = tags.parse(candidate.item.title()).seasonTags().size() > 1 ? 2
                    : PACK.matcher(candidate.item.title()).find() && !candidate.item.resolutionTags().isEmpty() ? 0 : 1;
            layers.get(layer).add(candidate);
        }
        List<Discovered> queue = new ArrayList<>();
        for (int i = 0; layers.stream().anyMatch(layer -> !layer.isEmpty()); i++) {
            var layer = layers.get(i % 3);
            if (!layer.isEmpty()) queue.add(layer.remove(0));
        }
        return queue;
    }

    private long remaining(Instant deadline) throws TimeoutException {
        long nanos = Duration.between(Instant.now(), deadline).toNanos();
        if (nanos <= 0) throw new TimeoutException();
        return nanos;
    }
    private List<String> seriesQueries(ReleaseTarget target) {
        LinkedHashSet<String> queries = new LinkedHashSet<>(target.titles());
        for (String title : target.titles()) queries.add(title.replace('×', 'x')
                .replaceAll("[：:;；/\\[\\]【】()（）・]", " ").replaceAll("\\s+", " ").trim());
        return List.copyOf(queries);
    }

    private void pause(Comparison comparison, String message) { synchronized (comparison) { comparison.status = "PAUSED"; comparison.message = message; } }
    private boolean recommendable(ProwlarrReleaseItemResponse item) { return item.evidence() != null && "RECOMMENDABLE".equals(item.evidence().status()); }
    private static long elapsedMillis(long started) { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started); }
    private static String evidenceFailureCode(GuangyaException.Reason reason) {
        return switch (reason) {
            case NOT_CONFIGURED -> "EVIDENCE_NOT_CONFIGURED";
            case AUTHENTICATION, ACCOUNT_BLOCKED -> "EVIDENCE_AUTHENTICATION";
            case BUDGET_EXHAUSTED -> "EVIDENCE_BUDGET_EXHAUSTED";
            default -> "EVIDENCE_UNAVAILABLE";
        };
    }
    private ReleaseTarget movie(MovieReleaseSearchRequest request) { return movieTarget(request.tmdbId(), ReleaseTarget.of(request.title(), request.originalTitle(), request.bangumiTitle(), request.year(), null, request.quality())); }
    private ReleaseTarget movieTarget(Integer id, ReleaseTarget target) {
        return id == null ? target : movieAliases.enrich(id, target);
    }

    private List<String> movieTitles(ReleaseTarget target) {
        LinkedHashSet<String> result = new LinkedHashSet<>();
        result.add(target.titles().get(0));
        target.titles().stream().filter(title -> title.matches("[\\p{IsLatin}\\p{P}\\p{Z}0-9]+") && title.length() > 2)
                .limit(2).forEach(result::add);
        for (String title : target.titles()) if (result.size() < 3) result.add(title);
        return List.copyOf(result);
    }
    private ReleaseTarget series(SeriesReleaseSearchRequest request) { return seriesTarget(request.tmdbId(), ReleaseTarget.of(request.title(), request.originalTitle(), request.bangumiTitle(), null, request.seasonNumber(), request.quality())); }
    private ReleaseTarget seriesTarget(Integer id, ReleaseTarget target) {
        return id == null ? target : seriesAliases.enrich(id, target);
    }

    @PreDestroy @Override public void close() { sources.shutdownNow(); resolutions.close(); }

    private static final ReleaseSearchProgress END = new ReleaseSearchProgress("", "", "COMPLETE", 0, null);

    private final class Comparison {
        boolean regularSeries;
        boolean stopOnIdeal;
        BlockingQueue<ReleaseSearchProgress> events;
        final String id = UUID.randomUUID().toString();
        final String snapshotAt = Instant.now().toString();
        final ReleaseTarget target;
        final boolean refresh;
        final Long owner;
        final Set<String> queries = new LinkedHashSet<>();
        final Set<String> failedQueries = new LinkedHashSet<>();
        final Map<String, SearchQuery> searchPlans = new LinkedHashMap<>();
        final Map<String, Discovered> candidates = new LinkedHashMap<>();
        Instant deadline;
        final Map<String, List<ReleaseCandidateDiscovery.Found>> discovered = new LinkedHashMap<>();
        boolean searchFailed;
        volatile boolean cancelled;
        boolean searching;
        String panSouAlias;
        final Set<Discovered> retryable = new HashSet<>();
        String failureCode;
        final Set<Discovered> checkedFailures = new HashSet<>();
        String status = "RUNNING";
        String message = "正在发现候选并按文件表渐进比较";
        int resolveRequests;
        InteractiveSearch round;
        Consumer<ReleaseSearchProgress> progress = NO_PROGRESS;
        Comparison(ReleaseTarget target, boolean refresh, Long owner) {
            this.target = target; this.refresh = refresh; this.owner = owner; resetDeadline();
        }
        void resetDeadline() { deadline = Instant.now().plusSeconds(target.season() == null ? 45 : 75); }
        synchronized ProwlarrReleaseSearchResponse view() {
            List<ProwlarrReleaseItemResponse> items = candidates.values().stream().map(candidate -> candidate.item).sorted(
                    Comparator.comparingInt((ProwlarrReleaseItemResponse item) -> switch (item.evidence().status()) {
                        case "RECOMMENDABLE" -> 0; case "NEEDS_PROCESSING" -> 1; case "UNVERIFIED" -> 2; default -> 3;
                    }).thenComparingInt(item -> item.evidence().preview() ? 1 : 0)
                    .thenComparingInt(item -> item.seeders() != null && item.seeders() <= 0 ? 1 : 0)
                    .thenComparingInt(item -> item.resolutionTags().stream().filter(target.qualities()::contains).mapToInt(target.qualities()::indexOf).min().orElse(99))
                    .thenComparingInt(item -> SUBTITLES.matcher(item.title()).find() ? 0 : 1)
                    .thenComparingInt(item -> item.title().matches(".*[\\u3400-\\u9fff].*") ? 0 : 1)
                    .thenComparingInt(item -> item.dynamicRangeTags().contains("dolby_vision") ? 2 : item.dynamicRangeTags().stream().anyMatch(tag -> !tag.equals("sdr")) ? 1 : 0)
                    .thenComparing(item -> item.evidence().targetBytes(), Comparator.nullsLast(Comparator.reverseOrder()))).toList();
            int pending = (int) candidates.values().stream().filter(candidate -> "UNVERIFIED".equals(candidate.item.evidence().status()) && !checkedFailures.contains(candidate)).count();
            var verified = items.stream().filter(ReleaseCandidateComparison.this::recommendable);
            String ref = (regularSeries ? verified.min(ReleasePreference.SERIES) : verified.findFirst())
                    .map(ProwlarrReleaseItemResponse::downloadRef).orElse(null);
            return new ProwlarrReleaseSearchResponse(String.join(" / ", target.titles()), items, new ReleaseComparisonProgress(id, status,
                    snapshotAt, candidates.size() - pending, pending, resolveRequests, queries.size(), message, ref, searching,
                    candidates.values().stream().filter(candidate -> "UNVERIFIED".equals(candidate.item.evidence().status())
                            && !checkedFailures.contains(candidate)).map(candidate -> candidate.item.downloadRef()).toList()));
        }
    }
    private static final class Discovered {
        final Set<String> titles = new LinkedHashSet<>();
        final Set<String> sources = new LinkedHashSet<>();
        final Set<String> queries = new LinkedHashSet<>();
        com.medianexus.orchestrator.integration.prowlarr.ProwlarrRelease release;
        String magnet;
        ProwlarrReleaseItemResponse item;
        boolean sizeConflict;
        int version;
        Discovered(Discovered original) {
            titles.addAll(original.titles);
            release = original.release;
            item = original.item;
            magnet = original.magnet;
            version = original.version;
        }
        Discovered(ReleaseCandidateDiscovery.Found entry, String query) {
            item = entry.item(); release = entry.release();
            magnet = release == null ? item.downloadRef() : ReleaseFileTables.magnet(release).orElse(null);
            titles.add(item.title()); sources.add(item.indexer() == null ? "来源未提供" : item.indexer()); queries.add(query);
            titles.addAll(entry.sourceTitles());
            sizeConflict = entry.sizeConflict();
        }
        void merge(ReleaseCandidateDiscovery.Found entry, String query) {
            var incoming = entry.item();
            titles.add(incoming.title()); sources.add(incoming.indexer() == null ? "来源未提供" : incoming.indexer()); queries.add(query);
            titles.addAll(entry.sourceTitles());
            sizeConflict |= entry.sizeConflict() || item.size() != null && incoming.size() != null && !item.size().equals(incoming.size());
            Long size = sizeConflict ? null : item.size() == null ? incoming.size() : item.size();
            if (incoming.seeders() != null && (item.seeders() == null || incoming.seeders() > item.seeders())) {
                item = incoming;
                release = entry.release();
            }
            item = new ProwlarrReleaseItemResponse(item.title(), size, item.seeders(), item.leechers(), item.grabs(),
                    String.join(" / ", sources), item.publishDate(), item.indexerId(), item.downloadRef(), item.resolutionTags(),
                    item.dynamicRangeTags(), item.seasonTags(), "来源标题：" + String.join(" | ", titles)
                    + (sizeConflict ? "；来源体积冲突" : ""), String.join(" / ", queries), item.reviewFlags(), item.evidence());
        }
    }
    private record SearchQuery(String key, String label, Callable<List<ReleaseCandidateDiscovery.Found>> search) {
        ReleaseSearchProgress progress(String status, long elapsedMs, Integer resultCount) {
            return new ReleaseSearchProgress(label, key.startsWith("补源：") ? "补充来源" : "资源发现", status, elapsedMs, resultCount);
        }
    }
    private record SearchBatch(String query, List<ReleaseCandidateDiscovery.Found> entries) {}
    private record Checked(Discovered candidate, ProwlarrReleaseItemResponse item, GuangyaException failure) {}
}
