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
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.stream.IntStream;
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

    @Autowired
    public AnimeFollowDashboardService(AutoBangumiClient ab, AuthService auth, AnimeFollowReadMapper reads,
                                       TmdbClient tmdb, TmdbProperties tmdbProperties, ObjectMapper json) {
        this(ab, auth, reads, tmdb, tmdbProperties, json, Clock.systemDefaultZone());
    }

    AnimeFollowDashboardService(AutoBangumiClient ab, AuthService auth, AnimeFollowReadMapper reads,
                                TmdbClient tmdb, TmdbProperties tmdbProperties, ObjectMapper json, Clock clock) {
        this.ab = ab;
        this.auth = auth;
        this.reads = reads;
        this.tmdb = tmdb;
        this.tmdbProperties = tmdbProperties;
        this.json = json;
        this.clock = clock;
    }

    public Overview overview() {
        auth.requireAdminUser();
        JsonNode rules = ab.rules();
        JsonNode feeds = ab.read("rss");
        JsonNode legacy = ab.read("plugins/medianexus-bridge/legacy");
        if (!feeds.isArray() || !legacy.isArray()) throw new AutoBangumiClient.ApiFailure("INVALID_FOLLOW_METADATA");

        Map<Integer, JsonNode> bindings = new HashMap<>();
        Map<String, JsonNode> rssBindings = new HashMap<>();
        for (var row : reads.bindings()) {
            try {
                JsonNode intent = json.readTree(row.intentJson());
                if (!intent.isObject()) throw new IllegalArgumentException();
                if (row.ruleId() != null) bindings.put(row.ruleId(), intent);
                rssBindings.put(intent.path("rssUrl").asText(), intent);
            } catch (Exception corrupt) {
                throw new IllegalStateException("追更绑定记录不可读");
            }
        }
        Map<Integer, JsonNode> migrations = new HashMap<>();
        for (JsonNode item : legacy) if (item.path("rule_id").canConvertToInt()) {
            migrations.put(item.path("rule_id").asInt(), item);
        }

        Map<String, EpisodeRow> currentAttempts = new LinkedHashMap<>();
        Comparator<EpisodeRow> attemptOrder = Comparator.comparing(EpisodeRow::taskCreatedAt,
                Comparator.nullsFirst(Comparator.naturalOrder())).thenComparing(EpisodeRow::taskId,
                Comparator.nullsFirst(Comparator.naturalOrder()));
        for (EpisodeRow row : reads.episodes()) currentAttempts.merge(row.receiptTaskId(), row,
                (a, b) -> attemptOrder.compare(a, b) >= 0 ? a : b);
        Map<String, List<EpisodeRow>> byRule = new HashMap<>();
        currentAttempts.values().forEach(row -> byRule.computeIfAbsent(row.ruleId(), ignored -> new ArrayList<>()).add(row));

        Map<String, JsonNode> metadataByIdentity = new HashMap<>();
        Map<String, JsonNode> seriesByIdentity = new HashMap<>();
        List<Subscription> subscriptions = new ArrayList<>();
        LocalDateTime now = LocalDateTime.now(clock);
        for (JsonNode rule : rules) {
            if (!"episode".equals(rule.path("episode_type").asText("episode"))) continue;
            if (!rule.path("id").isIntegralNumber() || rule.path("id").asInt() <= 0)
                throw new AutoBangumiClient.ApiFailure("INVALID_RULE_ID");
            int id = rule.path("id").asInt();
            JsonNode binding = bindings.get(id);
            if (binding == null) binding = rssBindings.get(rule.path("rss_link").asText(""));
            subscriptions.add(subscription(rule, binding, migrations.getOrDefault(id, json.missingNode()),
                    byRule.getOrDefault(String.valueOf(id), List.of()), feeds, metadataByIdentity, seriesByIdentity, now));
        }
        return new Overview(List.copyOf(subscriptions), timestamp(now), null);
    }

    private Subscription subscription(JsonNode rule, JsonNode binding, JsonNode migration, List<EpisodeRow> rows,
                                      JsonNode feeds, Map<String, JsonNode> metadataByIdentity,
                                      Map<String, JsonNode> seriesByIdentity, LocalDateTime now) {
        int season = binding == null ? rule.path("season").asInt(1) + rule.path("season_offset").asInt(0)
                : binding.path("season").asInt();
        int tmdbId = binding == null ? 0 : binding.path("tmdbId").asInt();
        JsonNode metadata = null;
        String coverFallback = null;
        if (tmdbId > 0) {
            String identity = tmdbId + ":" + season;
            if (!metadataByIdentity.containsKey(identity)) {
                try {
                    JsonNode details = tmdb.getTvSeasonDetails(tmdbId, season, "zh-CN");
                    if (details == null || details.path("season_number").asInt(-1) != season
                            || !details.path("episodes").isArray()) throw new IllegalStateException();
                    metadataByIdentity.put(identity, details);
                } catch (RuntimeException unavailable) {
                    try {
                        JsonNode details = tmdb.getTvDetails(tmdbId, "zh-CN");
                        JsonNode valid = details != null && details.path("id").asInt(-1) == tmdbId ? details : null;
                        metadataByIdentity.put(identity, valid);
                        seriesByIdentity.put(tmdbId + ":series", valid);
                    } catch (RuntimeException ignored) {
                        metadataByIdentity.put(identity, null);
                        seriesByIdentity.put(tmdbId + ":series", null);
                    }
                }
            }
            metadata = metadataByIdentity.get(identity);
            coverFallback = tmdbCover(metadata);
            if (coverFallback == null) {
                String seriesIdentity = tmdbId + ":series";
                if (!seriesByIdentity.containsKey(seriesIdentity)) {
                    try {
                        JsonNode details = tmdb.getTvDetails(tmdbId, "zh-CN");
                        seriesByIdentity.put(seriesIdentity, details != null && details.path("id").asInt(-1) == tmdbId ? details : null);
                    } catch (RuntimeException unavailable) { seriesByIdentity.put(seriesIdentity, null); }
                }
                coverFallback = tmdbCover(seriesByIdentity.get(seriesIdentity));
            }
        }

        Map<Integer, String> dates = new HashMap<>();
        int airedEpisode = 0;
        JsonNode episodes = metadata == null ? null : metadata.path("episodes");
        if (episodes != null && episodes.isArray()) for (JsonNode episode : episodes) {
            int number = episode.path("episode_number").asInt(-1);
            String date = validDate(episode.path("air_date").asText(""));
            if (number > 0 && date != null) {
                dates.put(number, date);
                if (LocalDate.parse(date).isBefore(now.toLocalDate())) airedEpisode = Math.max(airedEpisode, number);
            }
        }

        Integer migrationTotal = migration.path("season").asInt(-1) == season
                ? validCount(migration.path("total_episodes")) : null;
        Integer total = episodes != null && episodes.isArray() && !episodes.isEmpty()
                ? Integer.valueOf(episodes.size()) : migrationTotal;
        Set<Integer> delivered = new HashSet<>();
        rows.stream().filter(row -> "SUCCEEDED".equals(row.status())).forEach(row -> delivered.add(row.episode()));
        boolean complete = total != null && IntStream.rangeClosed(1, total).allMatch(delivered::contains);
        Set<String> urls = new HashSet<>(Arrays.asList(rule.path("rss_link").asText("").split(",")));
        boolean feedEnabled = false;
        for (JsonNode feed : feeds) if (urls.stream().map(String::strip).anyMatch(feed.path("url").asText()::equals)
                && feed.path("enabled").asBoolean()) feedEnabled = true;
        boolean enabled = !rule.path("deleted").asBoolean() && !rule.path("archived").asBoolean() && feedEnabled;
        EpisodeRow latest = rows.stream().max(Comparator.comparing(EpisodeRow::firstReceivedAt)).orElse(null);
        LocalDateTime lastReceived = latest == null ? null : latest.firstReceivedAt();
        boolean stale = enabled && !complete && lastReceived != null && !lastReceived.plusDays(7).isAfter(now);
        String status = complete ? "COMPLETE" : !enabled ? "PAUSED" : latest == null ? "WAITING_FIRST" : stale ? "STALE" : "TRACKING";
        List<Episode> history = rows.stream().sorted(Comparator.comparing(EpisodeRow::firstReceivedAt).reversed())
                .map(row -> new Episode(row.taskId(), row.episode(), timestamp(row.firstReceivedAt()), dates.get(row.episode()),
                        null, null, row.status() == null ? "UNKNOWN" : row.status(), row.stage(), row.releaseTitle(),
                        isFinal(row.status()) ? timestamp(row.finishedAt()) : null,
                        isFinal(row.status()) ? row.errorMessage() : null,
                        row.taskId() == null ? null : "/tasks/anime/" + row.taskId())).toList();
        Integer weekday = rule.path("air_weekday").isIntegralNumber() && rule.path("air_weekday").asInt() >= 0
                && rule.path("air_weekday").asInt() <= 6 ? rule.path("air_weekday").asInt() + 1 : null;
        Integer sourceEpisode = migration.path("download_new").asBoolean(false)
                ? validCount(migration.path("current_episode")) : null;
        Integer sourceCollectedCount = !migration.isMissingNode() && !migration.path("download_new").asBoolean(true)
                ? validCount(migration.path("current_episode")) : null;
        return new Subscription(
                rule.path("id").asInt(), text(rule, "official_title", rule.path("title_raw").asText("未命名番剧")),
                season, cover(rule), migrationCover(migration), coverFallback,
                text(rule, "group_name", null), text(rule, "dpi", null), text(rule, "subtitle", null),
                status, enabled, binding == null ? "UNBOUND" : "BOUND",
                migration.path("originally_enabled").isBoolean() ? migration.path("originally_enabled").asBoolean() : null,
                total, sourceEpisode, sourceCollectedCount, airedEpisode == 0 ? null : airedEpisode,
                rows.isEmpty() ? null : delivered.size(),
                rows.isEmpty() ? null : delivered.stream().max(Integer::compareTo).orElse(0),
                rows.stream().map(EpisodeRow::episode).max(Integer::compareTo).orElse(null),
                timestamp(lastReceived), latest == null ? null : dates.get(latest.episode()),
                null, weekday, null, stale, diagnostic(rule, binding, migration, metadata, rows), history);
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

    private String validDate(String value) {
        try { return LocalDate.parse(value).toString(); }
        catch (DateTimeParseException invalid) { return null; }
    }

    private String text(JsonNode node, String name, String fallback) {
        String value = node.path(name).asText("").strip();
        return value.isEmpty() ? fallback : value;
    }

    private String timestamp(LocalDateTime time) {
        return time == null ? null : java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(time.atZone(clock.getZone()));
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @Schema(description = "只读追更总览；首次收种来自持久接单，已入库来自成功任务")
    public record Overview(List<Subscription> subscriptions, String generatedAt,
                           @Schema(description = "平均收种延迟；缺精确播出时刻时为 null", nullable = true) Long averageDelayMinutes) {}

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record Subscription(int ruleId, String title, int season, String cover, String migrationCover, String coverFallback,
                               String group, String resolution, String subtitle, String status, boolean currentEnabled,
                               String bindingStatus, Boolean originallyEnabled, Integer totalEpisodes, Integer sourceEpisode,
                               Integer sourceCollectedCount, Integer catalogAiredEpisode, Integer deliveredCount,
                               Integer deliveredEpisode, Integer receivedEpisode, String lastReceivedAt, String lastAirDate,
                               String lastAiredAt, Integer airWeekday, Long delayMinutes, boolean suspectedStale,
                               String diagnostic, List<Episode> history) {}

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record Episode(String taskId, int episode, String firstReceivedAt, String airDate, String airedAt,
                          Long delayMinutes, String status, String stage, String releaseTitle, String finishedAt,
                          String errorMessage, String detailPath) {}
}
