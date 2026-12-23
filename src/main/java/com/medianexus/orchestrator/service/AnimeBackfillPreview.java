package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.medianexus.orchestrator.integration.autobangumi.AutoBangumiClient;
import com.medianexus.orchestrator.integration.tmdb.TmdbClient;
import com.medianexus.orchestrator.integration.tmdb.TmdbClientException;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import org.springframework.stereotype.Component;

@Component
public class AnimeBackfillPreview {
    private final AutoBangumiClient ab;
    private final TmdbClient tmdb;
    private final AnimeSeasonInventory inventory;
    private final AnimeBackfillBatches batches;
    private final AutoBangumiReleaseService releases;

    public AnimeBackfillPreview(AutoBangumiClient ab, TmdbClient tmdb, AnimeSeasonInventory inventory,
                                AnimeBackfillBatches batches, AutoBangumiReleaseService releases) {
        this.ab = ab;
        this.tmdb = tmdb;
        this.inventory = inventory;
        this.batches = batches;
        this.releases = releases;
    }

    @Schema(description = "实际 RSS 资源及兜底单集，source 为 CURRENT、HISTORY 或 OTHER")
    public record Resource(String title, @Schema(nullable=true, description="无法识别时为空") Integer episode,
                           String group, String resolution, String subtitle, String source,
                           boolean exception, boolean selected, String reason) {}

    @Schema(description = "换源补集预览，库存未核实或暂停时只允许保存来源")
    public record Plan(int count, int collected, List<Resource> resources, String notice) {}

    Plan inspect(int ruleId, AutoBangumiBindingRegistry.Intent intent, ObjectNode payload) {
        int id = intent.tmdbId(), season = intent.season();
        var stock = inventory.check(id, season);
        boolean verified = "VERIFIED".equals(stock.status());
        List<Integer> owned = verified ? stock.episodes() : List.of();
        JsonNode details;
        try {
            details = tmdb.getTvSeasonDetails(id, season, "zh-CN");
        } catch (TmdbClientException unavailable) {
            if (unavailable.getReason() != TmdbClientException.Reason.UPSTREAM || Thread.currentThread().isInterrupted())
                throw unavailable;
            // 作品和季度已由换源绑定校验。缺排期时仍核对 RSS，但不授权任何补集。
            details = null;
        }
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Shanghai"));
        var schedule = AnimeSeasonSchedule.from(details, null, season, today);
        if (schedule.expectedEpisodes().isEmpty() && intent.episodeOffset() < 0) {
            try {
                JsonNode series = tmdb.getTvDetails(id, "zh-CN");
                if (AnimeRuleReview.combinedCatalog(series, season) && series.path("id").asInt() == id) {
                    var full = AnimeSeasonSchedule.from(tmdb.getTvSeasonDetails(id, 1, "zh-CN"), series, 1, today);
                    var projected = AnimeRuleReview.projectFromCombined(full, -intent.episodeOffset(), null, today);
                    if (projected != null) schedule = projected;
                }
            } catch (TmdbClientException unavailable) {
                if (unavailable.getReason() != TmdbClientException.Reason.UPSTREAM || Thread.currentThread().isInterrupted())
                    throw unavailable;
            }
        }
        var expected = payload.path("expected");
        boolean enabled = expected.path("rss").path("enabled").asBoolean()
                && !expected.path("rule").path("archived").asBoolean() && !expected.path("rule").path("deleted").asBoolean();
        String notice = !verified ? "库存待核实，仅可保存 RSS" : !enabled ? "订阅暂停中，仅可保存 RSS"
                : schedule.expectedEpisodes().isEmpty() ? "季度排期待核实，仅可保存 RSS" : "";
        var wanted = schedule.airedEpisodes().stream().filter(n -> !owned.contains(n)).toList();
        var skipped = new HashMap<Integer,String>();
        var parents = new HashMap<Integer,String>();
        if (notice.isEmpty()) {
            batches.otherTasks(id, season, wanted).forEach((n, item) -> skipped.put(n, item.reason()));
            for (int n : wanted) {
                if (skipped.containsKey(n)) continue;
                try {
                    var previous = releases.existingEpisode(id, season, n);
                    if (previous == null) continue;
                    if ("RETRY".equals(previous.disposition())) parents.put(n, previous.taskId());
                    else skipped.put(n, previous.errorMessage());
                } catch (RuntimeException unavailable) {
                    skipped.put(n, "原任务待核实");
                }
            }
        }
        var candidates = wanted.stream().filter(n -> notice.isEmpty() && !skipped.containsKey(n)).toList();
        JsonNode response = ab.previewResources(ruleId, payload.path("replacement"), candidates);
        if (response.path("rule_id").asInt() != ruleId || response.path("season").asInt() != season
                || !response.path("episode_offset").isIntegralNumber() || response.path("episode_offset").asInt() != intent.episodeOffset()
                || !response.path("resources").isArray() || !response.path("choices").isArray())
            throw new IllegalStateException("资源预览与原季度不符");
        var approved = payload.putObject("approved");
        var chosen = new TreeMap<Integer,JsonNode>();
        for (var choice : response.path("choices")) {
            int n = choice.path("episode").asInt();
            if (!candidates.contains(n)) continue;
            if ("FOUND".equals(choice.path("status").asText())) {
                if (!releases.matchesEpisode(choice.path("title").asText(), n, intent.episodeOffset())) {
                    skipped.put(n, "未能核实资源集号");
                    continue;
                }
                chosen.put(n, choice);
                approved.putObject(String.valueOf(n)).put("hash", choice.path("btih").asText())
                        .put("parent", parents.getOrDefault(n, "")).put("group", choice.path("group").asText())
                        .put("source", choice.path("source").asText());
            } else skipped.put(n, switch (choice.path("status").asText()) {
                case "PROTECTED" -> "已有文件或命中排除规则";
                case "FAILED" -> "未能读取完整的 RSS 资源";
                default -> "当前没有匹配的中文单集";
            });
        }
        var rows = new ArrayList<Resource>();
        for (var row : response.path("resources")) {
            int n = row.path("episode").asInt();
            var match = chosen.get(n);
            boolean selected = match != null && "CURRENT".equals(match.path("source").asText())
                    && match.path("title").equals(row.path("title")) && row.path("eligible").asBoolean();
            String reason = selected ? "将补集" : owned.contains(n) ? "已收录" : !notice.isEmpty() ? notice
                    : n <= 0 ? "集号无法识别" : !schedule.airedEpisodes().contains(n) ? "尚未确认播出"
                    : !row.path("eligible").asBoolean() ? "不符合本季中文单集要求"
                    : skipped.getOrDefault(n, "已选其他版本");
            rows.add(resource(selected ? chosen.remove(n) : row, n, parents.containsKey(n), selected, reason));
        }
        chosen.forEach((n, row) -> rows.add(resource(row, n, parents.containsKey(n), true, "将补集")));
        for (int n : candidates) if (!approved.has(String.valueOf(n)) && rows.stream().noneMatch(r -> Objects.equals(r.episode(), n)))
            rows.add(resource(response, n, parents.containsKey(n), false, skipped.getOrDefault(n, "未匹配到可用资源")));
        return new Plan(response.path("resources").size(), owned.size(), rows, notice);
    }

    private Resource resource(JsonNode row, int n, boolean exception, boolean selected, String reason) {
        return new Resource(row.path("title").asText("无匹配资源"), n > 0 ? n : null, row.path("group").asText(""),
                row.path("resolution").asText(""), row.path("subtitle").asText(""),
                row.path("source").asText("CURRENT"), exception, selected, reason);
    }
}
