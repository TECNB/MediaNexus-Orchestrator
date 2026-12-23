package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import com.medianexus.orchestrator.config.AutoBangumiBridgeConfig.Binding;
import com.medianexus.orchestrator.integration.autobangumi.AutoBangumiClient;
import com.medianexus.orchestrator.integration.tmdb.TmdbClient;
import com.medianexus.orchestrator.mapper.AutoBangumiReceiptMapper;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class AnimeFollowBackfill {
    private final AuthService auth;
    private final AutoBangumiBindingRegistry bindings;
    private final AnimeSeasonInventory inventory;
    private final TmdbClient tmdb;
    private final AutoBangumiClient ab;
    private final AutoBangumiReleaseService releases;
    private final AnimeBackfillBatches batches;
    private final AutoBangumiReceiptMapper receipts;
    @org.springframework.beans.factory.annotation.Autowired
    private SeasonDelivery delivery;

    @org.springframework.beans.factory.annotation.Autowired
    public AnimeFollowBackfill(AuthService auth, AutoBangumiBindingRegistry bindings, AnimeSeasonInventory inventory,
                               TmdbClient tmdb, AutoBangumiClient ab, AutoBangumiReleaseService releases,
                               AnimeBackfillBatches batches, AutoBangumiReceiptMapper receipts) {
        this.auth = auth;
        this.bindings = bindings;
        this.inventory = inventory;
        this.tmdb = tmdb;
        this.ab = ab;
        this.releases = releases;
        this.batches = batches;
        this.receipts = receipts;
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @Schema(description = "补集批次，complete 仅表示本次选源与提交结束，入库以媒体库为准")
    public record Batch(UUID operationId, boolean complete, String message, List<Item> results) {}

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @Schema(description = "单集补集处理结果")
    public record Item(int episode,
            @Schema(description = "SUBMITTED、SKIPPED、VERIFY、FAILED 或 NOT_FOUND") String status, String reason,
            @Schema(description = "实际字幕组，未选源时为空", nullable = true) String group,
            @Schema(description = "CURRENT、HISTORY、OTHER，未选源或中断后来源不明时为空", nullable = true) String source,
            @Schema(description = "关联任务，无法关联时为空", nullable = true) String taskId) {}

    public boolean verifyCloud(int ruleId, UUID taskId) {
        long owner = auth.requireAdminUser().getId();
        var rule = bindings.inspectRule(ruleId);
        var intent = bindings.intentForRule(rule, owner);
        return releases.verifiedStopped(intent.tmdbId(), intent.season(), taskId.toString());
    }

    public Batch read(int ruleId, UUID operation) {
        return batches.read(operation, ruleId, auth.requireAdminUser().getId());
    }

    public Batch submit(int ruleId, UUID operation) {
        return submit(ruleId, operation, true, null);
    }

    public Batch submitSelected(int ruleId, UUID operation, boolean includeExceptions, Set<Integer> selected) {
        return runBatch(ruleId, operation, includeExceptions, null, selected);
    }

    Batch submit(int ruleId, UUID operation, boolean includeExceptions, JsonNode approved) {
        return runBatch(ruleId, operation, includeExceptions, approved, null, null);
    }

    record Maintenance(Binding binding, boolean paused, AnimeSeasonSchedule base, AnimeSeasonSchedule verified, boolean combined) {}

    Batch automatic(Maintenance job, Set<Integer> selected) {
        var binding=job.binding();
        var eligible=new ArrayList<>(selected.stream().sorted()
                .filter(n -> receipts.failedAttempts(binding.tmdbId(),binding.season(),n)<3).toList());
        if (eligible.size()>6) Collections.rotate(eligible,(int)(java.time.Instant.now().getEpochSecond()/1800 % eligible.size()));
        var safe=eligible.stream().limit(6).collect(Collectors.toSet());
        if (safe.isEmpty()) return new Batch(UUID.randomUUID(),true,"已达自动重试上限",List.of());
        return runBatch(Integer.parseInt(binding.ruleId()),UUID.randomUUID(),true,null,safe,job);
    }

    private Batch runBatch(int ruleId, UUID operation, boolean includeExceptions, JsonNode approved, Set<Integer> selected) {
        return runBatch(ruleId, operation, includeExceptions, approved, selected, null);
    }

    private Batch runBatch(int ruleId, UUID operation, boolean includeExceptions, JsonNode approved,
                           Set<Integer> selected, Maintenance job) {
        long owner = job == null ? auth.requireAdminUser().getId() : job.binding().userId();
        if (!batches.begin(operation, ruleId, owner)) return batches.read(operation, ruleId, owner);
        var results = new TreeMap<Integer, Item>();
        String message;
        try {
            message = fill(ruleId, operation, results, includeExceptions, approved, selected, job);
        } catch (RuntimeException unavailable) {
            message = "绑定、排期或任务状态待核实，请先刷新追更记录。";
        }
        var response = new Batch(operation, true, message, List.copyOf(results.values()));
        batches.save(response);
        return response;
    }

    private String fill(int ruleId, UUID operation, Map<Integer, Item> results, boolean includeExceptions, JsonNode approved, Set<Integer> selected, Maintenance job) {
        var binding = job!=null && job.paused() ? bindings.resolvePaused(ruleId) : bindings.resolve("oracle-ab", Integer.toString(ruleId));
        if (job!=null && !binding.equals(job.binding())) return "订阅已变化，跳过本轮";
        int id = binding.tmdbId(), season = binding.season();
        var today=LocalDate.now(ZoneId.of("Asia/Shanghai"));
        AnimeSeasonSchedule currentSchedule;
        if (job!=null && job.combined()) {
            var series=tmdb.getTvDetails(id,"zh-CN");
            if (!AnimeRuleReview.combinedCatalog(series,season) || series.path("id").asInt()!=id) return "季度目录已变化";
            var full=AnimeSeasonSchedule.from(tmdb.getTvSeasonDetails(id,1,"zh-CN"),series,1,today);
            currentSchedule=AnimeRuleReview.project(full,-binding.episodeOffset(),job.base().expectedEpisodes().size(),today);
            if (currentSchedule==null) return "连续集号排期已变化";
        } else {
            JsonNode details = null;
            try {
                details = tmdb.getTvSeasonDetails(id, season, "zh-CN");
            } catch (RuntimeException unavailable) {
                if (binding.episodeOffset() >= 0) throw unavailable;
            }
            if (details == null && binding.episodeOffset() < 0) {
                var series = tmdb.getTvDetails(id, "zh-CN");
                if (AnimeRuleReview.combinedCatalog(series, season) && series.path("id").asInt() == id) {
                    var full = AnimeSeasonSchedule.from(tmdb.getTvSeasonDetails(id, 1, "zh-CN"), series, 1, today);
                    var projected = AnimeRuleReview.projectFromCombined(full, -binding.episodeOffset(), null, today);
                    currentSchedule = projected != null ? projected : AnimeSeasonSchedule.from(null, series, season, today);
                } else {
                    currentSchedule = AnimeSeasonSchedule.from(null, series, season, today);
                }
            } else {
                currentSchedule = AnimeSeasonSchedule.from(details, null, season, today);
            }
        }
        if (job!=null && (!currentSchedule.expectedEpisodes().equals(job.base().expectedEpisodes())
                || !currentSchedule.dates().equals(job.base().dates()))) return "排期发生变化，等待重新核实";
        var schedule=job==null ? currentSchedule : job.verified();
        if (schedule.airedEpisodes().isEmpty()) return "未找到可核实的已播正片，未提交。";
        var stock = inventory.check(id, season);
        if (!"VERIFIED".equals(stock.status())) return "暂时无法确认库存，未提交补集。";
        var wanted = schedule.airedEpisodes().stream().filter(n -> !stock.episodes().contains(n))
                .filter(n -> selected == null || selected.contains(n)).toList();
        if (wanted.isEmpty()) return selected == null ? "已播剧集已收齐。" : "所选剧集已收录或尚未确认播出。";

        if (approved != null) wanted = wanted.stream().filter(n -> approved.has(n.toString())).toList();
        var target = new SeasonDelivery.Target(id, season, "ANIME", binding.title(), binding.originalTitle());
        var initial = delivery.check(target);
        var parents = new HashMap<Integer,String>();
        results.putAll(batches.otherTasks(id, season, wanted));
        var candidates = new ArrayList<Integer>();
        for (int episode : wanted) {
            if (results.containsKey(episode)) continue;
            if (initial.reason(episode) != null) {
                results.put(episode, new Item(episode, "VERIFY", initial.reason(episode) + "，不重复下载", null, null, null));
                continue;
            }
            try {
                var previous = releases.existingEpisode(id, season, episode);
                if (previous == null) candidates.add(episode);
                else if ("RETRY".equals(previous.disposition())) {
                    if (includeExceptions) {
                        parents.put(episode, previous.taskId());
                        candidates.add(episode);
                    } else results.put(episode, new Item(episode, "SKIPPED", "本次未选择异常集", null, null, previous.taskId()));
                }
                else results.put(episode, new Item(episode, "RESUMED".equals(previous.disposition()) ? "SUBMITTED" : previous.disposition(),
                        previous.errorMessage(), null, null, previous.taskId()));
            } catch (RuntimeException unknown) {
                results.put(episode, verify(episode));
            }
        }
        if (!candidates.isEmpty()) {
            batches.save(new Batch(operation, false, "正在匹配 RSS", List.copyOf(results.values())));
            var choices = new HashMap<Integer,JsonNode>();
            var groups = candidates.stream().collect(Collectors.partitioningBy(n ->
                    job == null || crossGroupReady(schedule.dates().get(n), LocalDate.now(ZoneId.of("Asia/Shanghai")))));
            groups.forEach((allow, numbers) -> {
                if (!numbers.isEmpty()) choices.putAll(choices(binding,numbers,allow));
            });
            var fresh = inventory.check(id, season);
            var blocked = batches.otherTasks(id, season, candidates);
            var current = delivery.check(target);
            for (int episode : candidates) {
                Item outcome;
                if (!"VERIFIED".equals(fresh.status())) outcome = verify(episode);
                else if (fresh.episodes().contains(episode)) outcome = new Item(episode, "SKIPPED", "媒体库已收录", null, null, null);
                else if (blocked.containsKey(episode)) outcome = blocked.get(episode);
                else if (current.reason(episode) != null)
                    outcome = new Item(episode, "VERIFY", current.reason(episode) + "，未下载", null, null, null);
                else if (approved != null && !matches(approved.path(String.valueOf(episode)), choices.get(episode),
                        parents.getOrDefault(episode, "")))
                    outcome = new Item(episode, "SKIPPED", "资源或任务已变化，请重新核对", null, null, null);
                else outcome = submitChoice(binding, operation, episode, choices.get(episode), parents.get(episode), job);
                results.put(episode, outcome);
                batches.save(new Batch(operation, false, "正在提交补集任务", List.copyOf(results.values())));
            }
        }
        return "本次补集核查完成。";
    }

    // Only dates are known. Count two full days after the end of the broadcast day.
    static boolean crossGroupReady(String date, LocalDate today) {
        return date!=null && LocalDate.parse(date).plusDays(2).isBefore(today);
    }

    private Map<Integer, JsonNode> choices(Binding binding, List<Integer> candidates, boolean allowOtherGroups) {
        String list = candidates.stream().map(String::valueOf).collect(Collectors.joining(","));
        try {
            JsonNode payload = ab.read("plugins/medianexus-bridge/rules/" + binding.ruleId() + "/backfill?episodes=" + list
                    + (allowOtherGroups ? "" : "&allow_other=false"));
            if (!binding.ruleId().equals(payload.path("rule_id").asText()) || !payload.path("choices").isArray()
                    || payload.path("season").asInt() != binding.season() || !payload.path("episode_offset").isIntegralNumber()
                    || payload.path("episode_offset").asInt() != binding.episodeOffset()) return Map.of();
            var choices = new HashMap<Integer, JsonNode>();
            for (JsonNode row : payload.path("choices")) {
                if (!candidates.contains(row.path("episode").asInt()) || !allowOtherGroups && "OTHER".equals(row.path("source").asText())
                        || !row.path("episode").isIntegralNumber() || choices.put(row.path("episode").asInt(), row) != null) return Map.of();
            }
            return choices;
        } catch (AutoBangumiClient.ApiFailure unavailable) {
            return Map.of();
        }
    }

    private boolean matches(JsonNode approval, JsonNode row, String parent) {
        return row != null && parent.equals(approval.path("parent").asText())
                && approval.path("hash").equals(row.path("btih")) && approval.path("group").equals(row.path("group"))
                && approval.path("source").equals(row.path("source"));
    }

    private Item submitChoice(Binding binding, UUID operation, int episode, JsonNode choice, String parent, Maintenance job) {
        String status = choice == null ? "" : choice.path("status").asText();
        if ("PROTECTED".equals(status)) return new Item(episode, "VERIFY", "已有文件或命中排除规则，暂未补集", null, null, null);
        if ("NOT_FOUND".equals(status)) return new Item(episode, status, "当前没有匹配的中文单集", null, null, null);
        if (!"FOUND".equals(status)) return new Item(episode, "FAILED", "未能读取完整的 RSS 资源，请重试", null, null, null);
        String group = choice.path("group").asText(""), source = choice.path("source").asText("");
        String hash = choice.path("btih").asText("");
        if (!Set.of("CURRENT", "OTHER", "HISTORY").contains(source) || group.isBlank() || group.length() > 128
                || !hash.matches("[0-9a-f]{40}")) return verify(episode);
        try {
            var request = new AutoBangumiReleaseService.Request(binding.instanceId(), binding.ruleId(), "magnet:?xt=urn:btih:" + hash,
                    choice.path("title").asText(""), Math.subtractExact(episode, binding.episodeOffset()));
            var result = job!=null && job.paused() ? releases.pausedBackfill(request,binding,group,operation.toString(),parent)
                    : parent == null ? releases.acceptBackfill(request, binding, group, operation.toString())
                    : releases.retryBackfill(request, binding, group, operation.toString(), parent);
            if ("DUPLICATE".equals(result.disposition())) return new Item(episode, "SKIPPED", "此集正在处理，已跳过", null, null, result.taskId());
            return new Item(episode, "SUBMITTED", "已接单，等待调度", group, source, result.taskId());
        } catch (ResponseStatusException rejected) {
            if (rejected.getStatusCode().value() == 400) return new Item(episode, "FAILED", "资源未通过接单校验", group, source, null);
            return verify(episode);
        } catch (RuntimeException unknown) {
            return verify(episode);
        }
    }

    private Item verify(int episode) {
        return new Item(episode, "VERIFY", "库存或原任务结果待核实，请先查看追更记录", null, null, null);
    }
}
