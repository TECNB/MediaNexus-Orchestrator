package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import com.medianexus.orchestrator.config.TmdbProperties;
import com.medianexus.orchestrator.integration.autobangumi.AutoBangumiClient;
import com.medianexus.orchestrator.integration.tmdb.TmdbClient;
import com.medianexus.orchestrator.mapper.AnimeFollowReadMapper;
import com.medianexus.orchestrator.mapper.AnimeFollowReadMapper.EpisodeRow;
import io.swagger.v3.oas.annotations.media.Schema;
import java.net.URI;
import java.time.*;
import jakarta.annotation.PreDestroy;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/** Reads native rule state and durable episode receipts without claiming bindings or scheduling work. */
@Service
public class AnimeFollowDashboardService {
    private final AutoBangumiClient ab;
    private final AuthService auth;
    private final AnimeFollowReadMapper reads;
    private final TmdbClient tmdb;
    private final TmdbProperties tmdbProperties;
    private final ObjectMapper json;
    private final Clock clock;
    private final AnimeSeasonInventory inventory;
    private final ExecutorService queries = new ThreadPoolExecutor(6, 6, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(512), task -> {
                Thread thread = new Thread(task, "anime-follow-read");
                thread.setDaemon(true);
                return thread;
            });

    @PreDestroy
    void close() { queries.shutdownNow(); }

    @Autowired
    public AnimeFollowDashboardService(AutoBangumiClient ab, AuthService auth, AnimeFollowReadMapper reads,
                                       TmdbClient tmdb, TmdbProperties tmdbProperties, ObjectMapper json, AnimeSeasonInventory inventory) {
        this(ab, auth, reads, tmdb, tmdbProperties, json, inventory, Clock.systemDefaultZone());
    }

    AnimeFollowDashboardService(AutoBangumiClient ab, AuthService auth, AnimeFollowReadMapper reads,
                                TmdbClient tmdb, TmdbProperties tmdbProperties, ObjectMapper json, AnimeSeasonInventory inventory, Clock clock) {
        this.ab = ab;
        this.auth = auth;
        this.reads = reads;
        this.tmdb = tmdb;
        this.tmdbProperties = tmdbProperties;
        this.json = json;
        this.clock = clock;
        this.inventory = inventory;
    }

    public Overview overview() {
        return overview(Set.of());
    }

    public Overview overview(Set<Integer> rulesToRefresh) {
        auth.requireAdminUser();
        JsonNode rules = ab.rules();
        JsonNode feeds = ab.read("rss");
        JsonNode legacy = ab.read("plugins/medianexus-bridge/legacy");
        if (!feeds.isArray() || !legacy.isArray()) throw new AutoBangumiClient.ApiFailure("INVALID_FOLLOW_METADATA");

        Map<Integer, LocalDateTime> boundAt = new HashMap<>();
        Map<Integer, JsonNode> bindings = new HashMap<>();
        Map<String, JsonNode> rssBindings = new HashMap<>();
        for (var row : reads.bindings()) {
            try {
                JsonNode intent = json.readTree(row.intentJson());
                if (!intent.isObject()) throw new IllegalArgumentException();
                if (row.ruleId() != null) {
                    bindings.put(row.ruleId(), intent);
                    boundAt.put(row.ruleId(), row.createdAt());
                }
                else rssBindings.put(intent.path("rssUrl").asText(), intent);
            } catch (Exception corrupt) {
                throw new IllegalStateException("追更绑定记录不可读");
            }
        }
        Map<Integer, JsonNode> migrations = new HashMap<>();
        for (JsonNode item : legacy) if (item.path("rule_id").canConvertToInt()) {
            migrations.put(item.path("rule_id").asInt(), item);
        }

        Map<String, List<EpisodeRow>> byRule = new HashMap<>();
        reads.episodes().forEach(row -> byRule.computeIfAbsent(row.ruleId(), ignored -> new ArrayList<>()).add(row));

        Map<String, List<Rule>> groups = new LinkedHashMap<>();
        for (JsonNode rule : rules) {
            if (!"episode".equals(rule.path("episode_type").asText("episode"))) continue;
            if (!rule.path("id").isIntegralNumber() || rule.path("id").asInt() <= 0)
                throw new AutoBangumiClient.ApiFailure("INVALID_RULE_ID");
            int id = rule.path("id").asInt();
            int season = rule.path("season").asInt(1) + rule.path("season_offset").asInt();
            JsonNode binding = bindings.getOrDefault(id, rssBindings.get(rule.path("rss_link").asText("")));
            boolean ambiguous = binding != null && (binding.path("season").asInt() != season || season <= 0
                    || binding.path("tmdbId").asInt() <= 0
                    || !binding.path("rssUrl").asText().equals(rule.path("rss_link").asText()));
            int tmdbId = binding == null || ambiguous ? 0 : binding.path("tmdbId").asInt();
            String identity = tmdbId == 0 ? "rule:" + id : tmdbId + ":" + season;
            Set<String> urls = new HashSet<>(Arrays.asList(rule.path("rss_link").asText("").split(",")));
            boolean feedEnabled = false;
            for (JsonNode feed : feeds) if (urls.stream().map(String::strip).anyMatch(feed.path("url").asText()::equals)
                    && feed.path("enabled").asBoolean()) feedEnabled = true;
            boolean enabled = !rule.path("deleted").asBoolean() && !rule.path("archived").asBoolean() && feedEnabled;
            groups.computeIfAbsent(identity, ignored -> new ArrayList<>()).add(new Rule(rule, binding,
                    migrations.getOrDefault(id, json.missingNode()), season, tmdbId, ambiguous, boundAt.get(id),
                    new Source(id, text(rule, "group_name", null), text(rule, "dpi", null), text(rule, "subtitle", null), enabled, sourceSite(urls))));
        }

        Map<Integer, CompletableFuture<JsonNode>> seriesById = new HashMap<>();
        var publications = reads.publications().stream().collect(java.util.stream.Collectors.groupingBy(
                row -> row.tmdbId() + ":" + row.season()));
        List<Supplier<Subscription>> pending = new ArrayList<>();
        LocalDateTime now = LocalDateTime.now(clock);
        for (List<Rule> group : groups.values()) {
            Rule primary = group.stream().filter(r -> r.source.currentEnabled()).findFirst().orElse(group.get(0));
            if (!rulesToRefresh.isEmpty() && group.stream().noneMatch(r -> rulesToRefresh.contains(r.source.ruleId))) continue;
            int id = primary.tmdbId;
            var series = seriesById.computeIfAbsent(id, key -> key == 0 ? CompletableFuture.completedFuture(null)
                    : query(() -> tmdb.getTvDetails(key, "zh-CN"), null));
            CompletableFuture<JsonNode> catalog = id == 0 ? CompletableFuture.completedFuture(null)
                    : query(() -> tmdb.getTvSeasonDetails(id, primary.season, "zh-CN"), null);
            var stock = id == 0 ? CompletableFuture.completedFuture(AnimeSeasonInventory.Snapshot.unknown(
                    primary.ambiguous ? "AMBIGUOUS" : "UNBOUND"))
                    : query(() -> inventory.check(id, primary.season), AnimeSeasonInventory.Snapshot.unknown("UNAVAILABLE"));
            List<EpisodeRow> rows = group.stream().flatMap(r -> byRule.getOrDefault(
                    String.valueOf(r.source.ruleId), List.of()).stream()).toList();
            pending.add(() -> subscription(primary, group.stream().map(Rule::source).toList(), rows,
                    catalog.join(), series.join(), stock.join(), now,
                    publications.getOrDefault(id + ":" + primary.season, List.of())));
        }
        return new Overview(pending.stream().map(Supplier::get).toList(), timestamp(now), null);
    }

    private <T> CompletableFuture<T> query(Supplier<T> read, T fallback) {
        try {
            return CompletableFuture.supplyAsync(read, queries).completeOnTimeout(fallback, 20, TimeUnit.SECONDS)
                    .exceptionally(failure -> fallback);
        } catch (RejectedExecutionException saturated) {
            return CompletableFuture.completedFuture(fallback);
        }
    }

    private record Rule(JsonNode rule, JsonNode binding, JsonNode migration, int season,
                        int tmdbId, boolean ambiguous, LocalDateTime boundAt, Source source) {}

    private Subscription subscription(Rule primary, List<Source> sources, List<EpisodeRow> rows, JsonNode metadata,
                                      JsonNode series, AnimeSeasonInventory.Snapshot stock, LocalDateTime now,
                                      List<AnimeFollowReadMapper.Publication> publications) {
        JsonNode rule = primary.rule, binding = primary.binding, migration = primary.migration;
        int season = primary.season;
        if (metadata != null && metadata.path("season_number").asInt(-1) != season) metadata = null;
        if (series != null && series.path("id").asInt(-1) != primary.tmdbId) series = null;
        String coverFallback = tmdbCover(metadata);
        if (coverFallback == null) coverFallback = tmdbCover(series);
        LocalDate today = now.atZone(clock.getZone()).withZoneSameInstant(ZoneId.of("Asia/Shanghai")).toLocalDate();
        Integer migrationTotal = migration.path("season").asInt(-1) == season
                ? validCount(migration.path("total_episodes")) : null;
        var schedule = AnimeSeasonSchedule.from(metadata, series, season, today);
        int episodeOffset = rule.path("episode_offset").asInt(0);
        if (schedule.expectedEpisodes().isEmpty() && series != null && episodeOffset < 0
                && AnimeRuleReview.combinedCatalog(series, season)) {
            JsonNode seasonOne = query(() -> tmdb.getTvSeasonDetails(primary.tmdbId, 1, "zh-CN"), null).join();
            var combined = AnimeSeasonSchedule.from(seasonOne, series, 1, today);
            var projected = AnimeRuleReview.projectFromCombined(combined, -episodeOffset, migrationTotal, today);
            if (projected != null) schedule = projected;
        }
        Map<Integer, String> dates = schedule.dates();
        Integer airedEpisode = schedule.airedEpisodes().stream().max(Integer::compareTo).orElse(null);
        Integer total = schedule.fullCatalog() ? Integer.valueOf(schedule.expectedEpisodes().size()) : migrationTotal;
        String totalBasis = schedule.fullCatalog() ? (schedule.ended() ? "CONFIRMED" : "CATALOG")
                : migrationTotal != null ? "MIGRATION" : "UNKNOWN";
        Comparator<EpisodeRow> attemptOrder = Comparator.comparing(EpisodeRow::taskCreatedAt,
                Comparator.nullsFirst(Comparator.naturalOrder())).thenComparing(row -> !row.superseded()).thenComparing(EpisodeRow::taskId,
                Comparator.nullsFirst(Comparator.naturalOrder()));
        Map<String, EpisodeRow> currentAttempts = new HashMap<>();
        for (EpisodeRow row : rows) currentAttempts.merge(row.receiptTaskId(), row,
                (a, b) -> attemptOrder.compare(a, b) >= 0 ? a : b);
        Set<Integer> delivered = new HashSet<>();
        currentAttempts.values().stream().filter(row -> "SUCCEEDED".equals(row.status())).forEach(row -> delivered.add(row.episode()));
        boolean enabled = primary.source.currentEnabled;
        String category = schedule.category(enabled, stock.episodes());
        EpisodeRow latest = rows.stream().max(Comparator.comparing(EpisodeRow::firstReceivedAt)).orElse(null);
        LocalDateTime lastReceived = latest == null ? null : latest.firstReceivedAt();
        int highest = rows.stream().mapToInt(EpisodeRow::episode).max().orElse(0);
        LocalDateTime progress = rows.stream().filter(r -> r.episode() == highest).map(EpisodeRow::firstReceivedAt)
                .min(LocalDateTime::compareTo).orElse(null);
        boolean ahead = stock.episodes() != null && stock.episodes().stream().anyMatch(n -> n > highest);
        boolean stale = "TRACKING".equals(category) && !schedule.onBreak() && !ahead && progress != null
                && (schedule.nextAirDate() == null || !schedule.nextAirDate().isAfter(today))
                && !progress.plusDays(7).isAfter(now);
        String status = !enabled ? "PAUSED" : schedule.ended() ? "COMPLETE" : latest == null ? "WAITING_FIRST" : stale ? "STALE" : "TRACKING";
        List<Episode> history = rows.stream().sorted(attemptOrder.reversed())
                .map(row -> new Episode(row.taskId(), row.episode(), timestamp(row.firstReceivedAt()), dates.get(row.episode()),
                        null, null, row.status() == null ? "UNKNOWN" : row.status(), row.stage(), safeText(row.releaseTitle()),
                        isFinal(row.status()) ? timestamp(row.finishedAt()) : null,
                        isFinal(row.status()) ? safeText(row.errorMessage()) : null,
                        row.taskId() == null ? null : "/tasks/anime/" + row.taskId(),
                        row.ruleId(), timestamp(row.taskCreatedAt()), row.equals(currentAttempts.get(row.receiptTaskId())),
                        row.source(), sourceGroup(row), row.batchId(), timestamp(row.submitted()), timestamp(row.organizing()),
                        timestamp(row.delivery()), timestamp(row.resumed()))).toList();
        Integer weekday = rule.path("air_weekday").isIntegralNumber() && rule.path("air_weekday").asInt() >= 0
                && rule.path("air_weekday").asInt() <= 6 ? rule.path("air_weekday").asInt() + 1 : null;
        String weekdayBasis = weekday != null ? "RULE" : schedule.nextAirDate() == null ? "UNKNOWN" : "SCHEDULE";
        if (weekday == null && schedule.nextAirDate() != null) weekday = schedule.nextAirDate().getDayOfWeek().getValue();
        List<String> missingReasons = new ArrayList<>();
        if (stock.episodes() == null) missingReasons.add("INVENTORY");
        if (weekday == null) missingReasons.add("WEEKDAY");
        if (total == null) missingReasons.add("TOTAL");
        if (primary.tmdbId == 0) missingReasons.add("BINDING");
        Integer sourceEpisode = migration.path("download_new").asBoolean(false)
                ? validCount(migration.path("current_episode")) : null;
        Integer sourceCollectedCount = !migration.isMissingNode() && !migration.path("download_new").asBoolean(true)
                ? validCount(migration.path("current_episode")) : null;
        return new Subscription(
                rule.path("id").asInt(), text(rule, "official_title", rule.path("title_raw").asText("未命名番剧")),
                season, cover(rule), migrationCover(migration), coverFallback,
                text(rule, "group_name", null), text(rule, "dpi", null), text(rule, "subtitle", null),
                status, enabled, primary.tmdbId == 0 ? "UNBOUND" : "BOUND",
                migration.path("originally_enabled").isBoolean() ? migration.path("originally_enabled").asBoolean() : null,
                total, sourceEpisode, sourceCollectedCount, airedEpisode,
                rows.isEmpty() ? null : delivered.size(),
                rows.isEmpty() ? null : delivered.stream().max(Integer::compareTo).orElse(0),
                latest == null ? null : latest.episode(),
                timestamp(lastReceived), latest == null ? null : dates.get(latest.episode()),
                null, weekday, null, stale, diagnostic(rule, binding, migration, metadata, rows), history,
                primary.tmdbId > 0 ? primary.tmdbId : null, stock, category, totalBasis, weekdayBasis, missingReasons,
                schedule.expectedEpisodes(), schedule.airedEpisodes(), schedule.missingEpisodes(stock.episodes()),
                schedule.possibleMissingEpisodes(stock.episodes()), schedule.upcomingEpisodes(),
                Objects.toString(schedule.nextAirDate(), null), timestamp(progress), sources,
                "WAITING_FIRST".equals(status) && primary.tmdbId > 0 ? timestamp(primary.boundAt) : null,
                librarySources(publications, stock, schedule));
    }

    private String sourceSite(Set<String> urls) {
        if (urls.size() != 1) return null;
        String url = urls.iterator().next().strip();
        return isHttpUrl(url) ? URI.create(url).getHost() : null;
    }

    private static final java.util.regex.Pattern EXPLICIT_GROUP = java.util.regex.Pattern.compile(
            "^\\s*[\\[【]([\\p{L}\\d _+&.-]{1,80}(?:字幕组|字幕組|汉化组|漢化組|字幕社|字幕团|字幕團))[\\]】]");

    private String sourceGroup(EpisodeRow row) {
        if (row.sourceGroup() != null) return safeText(row.sourceGroup());
        if (!"AUTO".equals(row.source()) || row.releaseTitle() == null) return null;
        var group = EXPLICIT_GROUP.matcher(row.releaseTitle());
        return group.find() ? group.group(1) : null;
    }

    private String safeText(String value) {
        if (value == null) return null;
        return value.replaceAll("(?i)(?:https?://|magnet:)[^\\s]+", "[链接已隐藏]")
                .replaceAll("(?i)(?:authorization|cookie|token|passkey|api[_-]?key|password|secret)\\s*[:=].*", "[敏感信息已隐藏]");
    }

    private List<AnimeLibrarySource> librarySources(List<AnimeFollowReadMapper.Publication> publications,
                                                   AnimeSeasonInventory.Snapshot stock, AnimeSeasonSchedule schedule) {
        if (stock.episodes() == null || publications.isEmpty()) return List.of();
        Map<Integer, AnimeLibrarySource> sources = new TreeMap<>();
        for (var row : publications) {
            Set<Integer> videos = row.videoNumbers(json);
            boolean fullSeason = schedule.ended() && schedule.fullCatalog() && videos.size() > 1
                    && videos.size() == schedule.expectedEpisodes().size() && videos.containsAll(schedule.expectedEpisodes());
            for (int episode : videos) if (stock.episodes().contains(episode))
                sources.putIfAbsent(episode, new AnimeLibrarySource(episode, fullSeason ? "SEASON" : "MANUAL", row.taskId()));
        }
        return List.copyOf(sources.values());
    }

    private String diagnostic(JsonNode rule, JsonNode binding, JsonNode migration, JsonNode metadata, List<EpisodeRow> rows) {
        List<String> notes = new ArrayList<>();
        if (metadata == null) notes.add("播出日期与总集数暂不可用");
        if (binding == null) notes.add("暂无本站作品绑定，历史入库进度未知");
        notes.add("缺精确播出时刻，不计算分钟延迟");
        if (rule.path("needs_review").asBoolean()) notes.add("原规则保留复核标记");
        if (rows.isEmpty()) notes.add("暂无本站逐集接单历史");
        if (migration.path("download_new").isMissingNode()) notes.add("无迁移前集数资料");
        return String.join("；", notes);
    }

    private boolean isFinal(String status) {
        return "SUCCEEDED".equals(status) || "FAILED".equals(status) || "INTERRUPTED".equals(status);
    }

    private Integer validCount(JsonNode value) {
        return value != null && value.canConvertToInt() && value.asInt() > 0 ? value.asInt() : null;
    }

    private String migrationCover(JsonNode migration) {
        String poster = text(migration, "poster", null);
        if (isHttpUrl(poster)) return poster;
        String path = text(migration, "tmdb_poster_path", null);
        return path != null && path.startsWith("/") ? imageUrl(path) : null;
    }

    private String tmdbCover(JsonNode metadata) {
        String path = text(metadata == null ? json.missingNode() : metadata, "poster_path", null);
        return path != null && path.startsWith("/") ? imageUrl(path) : null;
    }

    private String imageUrl(String path) {
        return tmdbProperties.snapshot().getImageBaseUrl().replaceAll("/+$", "") + path;
    }

    private boolean isHttpUrl(String value) {
        try {
            URI uri = URI.create(value);
            return ("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))
                    && uri.getHost() != null && uri.getUserInfo() == null;
        } catch (RuntimeException invalid) { return false; }
    }

    private String cover(JsonNode rule) {
        String value = text(rule, "poster_link", null);
        return isHttpUrl(value) ? value : null;
    }

    private String text(JsonNode node, String name, String fallback) {
        String value = node.path(name).asText("").strip();
        return value.isEmpty() ? fallback : value;
    }

    private String timestamp(LocalDateTime time) {
        return time == null ? null : java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(time.atZone(clock.getZone()));
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @Schema(description = "只读追更总览；首次收种来自持久接单，季度库存来自 Emby")
    public record Overview(List<Subscription> subscriptions, String generatedAt,
                           @Schema(description = "平均收种延迟；缺精确播出时刻时为 null", nullable = true) Long averageDelayMinutes) {}

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record Subscription(int ruleId, String title, int season, String cover, String migrationCover, String coverFallback,
                               String group, String resolution, String subtitle, String status, boolean currentEnabled,
                               String bindingStatus, Boolean originallyEnabled, Integer totalEpisodes, Integer sourceEpisode,
                               Integer sourceCollectedCount, Integer catalogAiredEpisode, Integer deliveredCount,
                               Integer deliveredEpisode, Integer receivedEpisode, String lastReceivedAt, String lastAirDate,
                               String lastAiredAt, Integer airWeekday, Long delayMinutes, boolean suspectedStale,
                               String diagnostic, List<Episode> history,
                               @Schema(description = "作品身份未核实时为 null", nullable = true) Integer tmdbId,
                               AnimeSeasonInventory.Snapshot inventory,
                               @Schema(description = "TRACKING、PAUSED、NEEDS_FILL、COMPLETE 或 UNVERIFIED") String category,
                               @Schema(description = "CONFIRMED、CATALOG、MIGRATION 或 UNKNOWN") String totalBasis,
                               @Schema(description = "RULE、SCHEDULE 或 UNKNOWN") String weekdayBasis,
                               List<String> missingReasons, List<Integer> expectedEpisodes, List<Integer> airedEpisodes,
                               List<Integer> missingEpisodes, List<Integer> possibleMissingEpisodes,
                               List<Integer> upcomingEpisodes,
                               @Schema(description = "本季下一集日期，无可靠排期时为 null", nullable = true) String nextAirDate,
                               @Schema(description = "最近新集推进时间，无收种记录时为 null", nullable = true) String lastProgressAt,
                               List<Source> sources,
                               @Schema(description = "等待首次收种的本站绑定时间，非等待或起点未知为 null", nullable = true)
                               String waitingSince, List<AnimeLibrarySource> librarySources) {}

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @Schema(description = "合并展示的原订阅，不含私有 RSS")
    public record Source(int ruleId,
                         @Schema(description = "订阅未指定字幕组时为 null", nullable = true) String group,
                         @Schema(description = "订阅未指定分辨率时为 null", nullable = true) String resolution,
                         @Schema(description = "订阅未指定字幕时为 null", nullable = true) String subtitle,
                         boolean currentEnabled,
                         @Schema(description = "单一 RSS 站点域名，地址缺失、多源或无法核实时为 null", nullable = true)
                         String site) {}

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record Episode(String taskId, int episode, String firstReceivedAt, String airDate, String airedAt,
                          Long delayMinutes, String status, String stage, String releaseTitle, String finishedAt,
                          String errorMessage, String detailPath, String ruleId,
                          @Schema(description = "任务创建时间，无关联任务时为 null", nullable = true) String taskCreatedAt,
                          boolean currentAttempt,
                          @Schema(description = "AUTO 自动追更或 BACKFILL 补集") String source,
                          @Schema(description = "实际字幕组，无来源证据时为 null", nullable = true) String sourceGroup,
                          @Schema(description = "补集批次，自动追更时为 null", nullable = true) String batchId,
                          String submittedAt, String organizingAt, String deliveryAt, String resumedAt) {}
}
