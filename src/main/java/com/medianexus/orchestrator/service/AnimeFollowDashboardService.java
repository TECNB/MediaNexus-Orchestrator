package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import com.medianexus.orchestrator.integration.autobangumi.AutoBangumiClient;
import com.medianexus.orchestrator.integration.tmdb.TmdbClient;
import com.medianexus.orchestrator.mapper.AnimeFollowReadMapper;
import com.medianexus.orchestrator.mapper.AnimeFollowReadMapper.EpisodeRow;
import io.swagger.v3.oas.annotations.media.Schema;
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
    private final ObjectMapper json;
    private final Clock clock;

    @Autowired
    public AnimeFollowDashboardService(AutoBangumiClient ab, AuthService auth, AnimeFollowReadMapper reads,
                                      TmdbClient tmdb, ObjectMapper json) {
        this(ab, auth, reads, tmdb, json, Clock.systemDefaultZone());
    }

    AnimeFollowDashboardService(AutoBangumiClient ab, AuthService auth, AnimeFollowReadMapper reads,
                                TmdbClient tmdb, ObjectMapper json, Clock clock) {
        this.ab = ab; this.auth = auth; this.reads = reads; this.tmdb = tmdb; this.json = json; this.clock = clock;
    }

    public Overview overview() {
        auth.requireAdminUser();
        JsonNode rules = ab.rules(), feeds = ab.read("rss");
        if (!feeds.isArray()) throw new AutoBangumiClient.ApiFailure("INVALID_RSS_LIST");
        Map<Integer, JsonNode> bindings = new HashMap<>();
        Map<String, JsonNode> rssBindings = new HashMap<>();
        for (var row : reads.bindings()) {
            try {
                JsonNode intent = json.readTree(row.intentJson());
                if (!intent.isObject()) throw new IllegalArgumentException();
                if (row.ruleId() != null) bindings.put(row.ruleId(), intent);
                rssBindings.put(intent.path("rssUrl").asText(), intent);
            } catch (Exception corrupt) { throw new IllegalStateException("追更绑定记录不可读"); }
        }
        // All attempts share the immutable receipt timestamp; only the latest attempt drives current status.
        Map<String, EpisodeRow> currentAttempts = new LinkedHashMap<>();
        Comparator<EpisodeRow> attemptOrder = Comparator.comparing(EpisodeRow::taskCreatedAt,
                Comparator.nullsFirst(Comparator.naturalOrder())).thenComparing(EpisodeRow::taskId,
                Comparator.nullsFirst(Comparator.naturalOrder()));
        for (EpisodeRow row : reads.episodes()) currentAttempts.merge(row.receiptTaskId(), row,
                (a, b) -> attemptOrder.compare(a, b) >= 0 ? a : b);
        Map<String, List<EpisodeRow>> byRule = new HashMap<>();
        currentAttempts.values().forEach(row -> byRule.computeIfAbsent(row.ruleId(), ignored -> new ArrayList<>()).add(row));
        Map<String, JsonNode> seasons = new HashMap<>();
        List<Subscription> subscriptions = new ArrayList<>();
        LocalDateTime now = LocalDateTime.now(clock);
        for (JsonNode rule : rules) {
            if (!"episode".equals(rule.path("episode_type").asText("episode"))) continue;
            if (!rule.path("id").isIntegralNumber() || rule.path("id").asInt() <= 0)
                throw new AutoBangumiClient.ApiFailure("INVALID_RULE_ID");
            int id = rule.path("id").asInt();
            JsonNode binding = bindings.get(id);
            if (binding == null) binding = rssBindings.get(rule.path("rss_link").asText(""));
            subscriptions.add(subscription(rule, binding, byRule.getOrDefault(String.valueOf(id), List.of()),
                    feeds, seasons, now));
        }
        return new Overview(List.copyOf(subscriptions), timestamp(now), null);
    }

    private Subscription subscription(JsonNode rule, JsonNode binding, List<EpisodeRow> rows, JsonNode feeds,
                                      Map<String, JsonNode> seasons, LocalDateTime now) {
        int season = binding == null ? rule.path("season").asInt(1) + rule.path("season_offset").asInt(0)
                : binding.path("season").asInt();
        List<String> notes = new ArrayList<>();
        JsonNode metadata = null;
        if (binding != null && binding.path("tmdbId").asInt() > 0) {
            String identity = binding.path("tmdbId").asInt() + ":" + season;
            if (!seasons.containsKey(identity)) {
                try {
                    JsonNode fetched = tmdb.getTvSeasonDetails(binding.path("tmdbId").asInt(), season, "zh-CN");
                    if (fetched == null || fetched.path("season_number").asInt(-1) != season || !fetched.path("episodes").isArray())
                        throw new IllegalStateException();
                    seasons.put(identity, fetched);
                } catch (RuntimeException unavailable) { seasons.put(identity, null); }
            }
            metadata = seasons.get(identity);
            if (metadata == null) notes.add("播出日期与总集数暂不可用");
        } else notes.add("暂无本站作品绑定，历史入库进度未知");
        Map<Integer, String> dates = new HashMap<>();
        if (metadata != null) for (JsonNode episode : metadata.path("episodes")) {
            String date = validDate(episode.path("air_date").asText(""));
            if (date != null) dates.put(episode.path("episode_number").asInt(), date);
        }
        Integer total = metadata != null && !metadata.path("episodes").isEmpty() ? metadata.path("episodes").size() : null;
        Set<Integer> delivered = new HashSet<>();
        rows.stream().filter(row -> "SUCCEEDED".equals(row.status())).forEach(row -> delivered.add(row.episode()));
        boolean complete = total != null && IntStream.rangeClosed(1, total).allMatch(delivered::contains);
        boolean feedEnabled = false;
        Set<String> urls = new HashSet<>(Arrays.asList(rule.path("rss_link").asText("").split(",")));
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
                        timestamp(row.finishedAt()), row.taskId() == null ? "接单记录存在，但对应任务不可读" : row.errorMessage(),
                        row.taskId() == null ? null : "/tasks/anime/" + row.taskId())).toList();
        notes.add("仅有播出日期或放送星期，缺精确播出时刻；不计算分钟延迟");
        if (rule.path("needs_review").asBoolean()) notes.add("原规则保留复核标记，未修改启用状态");
        if (rows.isEmpty()) notes.add("暂无逐集接单历史，不能由此推断云盘没有资源");
        Integer weekday = rule.path("air_weekday").isIntegralNumber() && rule.path("air_weekday").asInt() >= 0
                && rule.path("air_weekday").asInt() <= 6 ? rule.path("air_weekday").asInt() + 1 : null;
        return new Subscription(rule.path("id").asInt(), text(rule, "official_title", rule.path("title_raw").asText("未命名番剧")),
                season, cover(rule), text(rule,"group_name",null), text(rule,"dpi",null), text(rule,"subtitle",null),
                status, enabled, binding == null ? "UNBOUND" : "BOUND", null, total,
                rows.isEmpty() ? null : delivered.size(), rows.isEmpty() ? null : delivered.stream().max(Integer::compareTo).orElse(0),
                rows.stream().map(EpisodeRow::episode).max(Integer::compareTo).orElse(null), timestamp(lastReceived),
                latest == null ? null : dates.get(latest.episode()), null, weekday, null, stale, String.join("；",notes), history);
    }

    private String cover(JsonNode rule) {
        String value = text(rule, "poster_link", null);
        if (value == null) return null;
        try {
            java.net.URI uri = java.net.URI.create(value);
            return ("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))
                    && uri.getHost() != null && uri.getUserInfo() == null ? value : null;
        } catch (IllegalArgumentException invalid) { return null; }
    }
    private String validDate(String value) {
        try { return LocalDate.parse(value).toString(); }
        catch (DateTimeParseException invalid) { return null; }
    }
    private String text(JsonNode node, String name, String fallback) {
        String value = node.path(name).asText("").strip(); return value.isEmpty() ? fallback : value;
    }
    private String timestamp(LocalDateTime time) {
        return time == null ? null : java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(time.atZone(clock.getZone()));
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @Schema(description = "只读追更总览；首次收种来自持久接单，已入库来自成功任务")
    public record Overview(List<Subscription> subscriptions, String generatedAt,
                           @Schema(description = "平均收种延迟；缺精确播出时刻时为 null", nullable = true) Long averageDelayMinutes) {}
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record Subscription(int ruleId, String title, int season, String cover, String group, String resolution, String subtitle,
                               @Schema(description = "订阅状态：PAUSED、COMPLETE、WAITING_FIRST、TRACKING 或 STALE") String status,
                               boolean currentEnabled, String bindingStatus,
                               @Schema(description = "迁移前启用状态，当前接口无法还原时为 null", nullable = true) Boolean originallyEnabled,
                               Integer totalEpisodes, Integer deliveredCount, Integer deliveredEpisode, Integer receivedEpisode,
                               String lastReceivedAt, String lastAirDate, String lastAiredAt, Integer airWeekday,
                               Long delayMinutes, boolean suspectedStale, String diagnostic, List<Episode> history) {}
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record Episode(String taskId, int episode, String firstReceivedAt, String airDate, String airedAt, Long delayMinutes,
                          String status, String stage, String releaseTitle, String finishedAt, String errorMessage, String detailPath) {}
}
