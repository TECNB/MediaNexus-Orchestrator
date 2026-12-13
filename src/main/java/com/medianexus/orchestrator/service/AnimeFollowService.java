package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import com.medianexus.orchestrator.config.AutoBangumiProperties;
import com.medianexus.orchestrator.integration.autobangumi.AutoBangumiClient;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/** Owns expiring server-selected candidates and native AB rule submission semantics. */
@Service
public class AnimeFollowService {
    private final AutoBangumiClient ab;
    private final AutoBangumiProperties config;
    private final AuthService auth;
    private final AnimeFollowSubmissionStore submissions;
    private final AutoBangumiBindingRegistry bindings;
    public AnimeFollowService(AutoBangumiClient ab, AutoBangumiProperties config, AuthService auth,
                              AnimeFollowSubmissionStore submissions, AutoBangumiBindingRegistry bindings) {
        this.ab = ab; this.config = config; this.auth = auth; this.submissions = submissions; this.bindings = bindings;
    }
    private final LinkedHashMap<String, Selection> selections = new LinkedHashMap<>();

    public List<String> providers() { auth.requireAdminUser(); return ab.providers(); }

    public synchronized Search search(String term, String site) {
        var owner = auth.requireAdminUser();
        if (term == null || term.isBlank() || term.length() > 200 || site == null || !ab.providers().contains(site))
            throw bad("请输入有效关键词并选择可用搜索源");
        selections.entrySet().removeIf(entry -> entry.getValue().expiresAt.isBefore(Instant.now()));
        JsonNode rules = ab.rules();
        var items = new ArrayList<Candidate>();
        Set<String> seen = new HashSet<>();
        for (JsonNode raw : ab.search(term.trim(), site)) {
            String title = text(raw, "official_title"), original = text(raw, "title_raw"), rss = text(raw, "rss_link");
            if (title == null || original == null || rss == null || !raw.path("season").isIntegralNumber()
                    || raw.path("season").asInt() <= 0 || !"episode".equals(raw.path("episode_type").asText("episode"))) continue;
            URI url;
            try { url = URI.create(rss); } catch (IllegalArgumentException invalid) { continue; }
            if (!Set.of("http", "https").contains(url.getScheme()) || url.getHost() == null || url.getUserInfo() != null
                    || url.getFragment() != null || rss.length() > 4096 || !seen.add(rss)) continue;
            String ref = UUID.randomUUID().toString();
            selections.put(ref, new Selection(owner.getId(), site, (ObjectNode) raw.deepCopy(), Instant.now().plusSeconds(1800)));
            while (selections.size() > 1000) selections.remove(selections.keySet().iterator().next());
            JsonNode existing = findRule(rules, raw);
            items.add(new Candidate(ref, ref, title, original, text(raw, "poster_link"), raw.path("season").asInt(),
                    text(raw, "group_name"), text(raw, "dpi"), text(raw, "subtitle"), text(raw, "source"), url.getHost(),
                    existing != null, existing == null ? null : ruleId(existing)));
        }
        return new Search(List.copyOf(items), items.size());
    }

    public synchronized Subscription subscribe(String reference) {
        var user = auth.requireAdminUser();
        Selection selection = selections.get(reference);
        if (selection == null || selection.owner != user.getId().longValue() || selection.expiresAt.isBefore(Instant.now()))
            throw bad("搜索候选已失效，请重新搜索后选择");
        JsonNode rules = ab.rules();
        JsonNode existing = findRule(rules, selection.rule);
        if (existing != null) return new Subscription("exists", ruleId(existing), "订阅已存在；保留当前启用、归档和下载器设置");
        if (selection.submitted) throw new BusinessException(ErrorCode.CONFLICT, "上次订阅结果待核实，请先在 AutoBangumi 核对规则", HttpStatus.CONFLICT);
        String downloader = config.getDownloaderId();
        if (downloader == null || downloader.isBlank() || downloader.equals("migration-disabled"))
            throw bad("AutoBangumi 追更下载器尚未配置，未创建订阅");
        JsonNode instances = ab.downloaderInstances().path("instances");
        boolean ready = false;
        if (instances.isArray()) for (JsonNode instance : instances) {
            if (downloader.equals(instance.path("id").asText()) && "medianexus".equals(instance.path("provider").asText())) ready = true;
        }
        if (!ready) throw bad("指定的追更下载器不可用，未创建订阅");
        var intent = bindings.verify(selection.rule, user.getId());
        Integer occupied = enabledConflict(rules, intent, 0);
        if (occupied != null) return new Subscription("exists", occupied, "该季已有启用的订阅，可查看原订阅或替换 RSS");
        String submissionKey = seasonKey(intent);
        try { submissions.reserve(submissionKey, user); }
        catch (org.springframework.dao.DuplicateKeyException duplicate) {
            throw new BusinessException(ErrorCode.CONFLICT, "此作品已有提交记录，未重复投递；请在 AutoBangumi 核对规则", HttpStatus.CONFLICT);
        }
        ObjectNode rule = selection.rule.deepCopy();
        rule.remove(List.of("id", "save_path", "rule_name"));
        rule.put("downloader_id", downloader);
        rule.put("deleted", false); rule.put("archived", false);
        // Keep parsed offsets and review flags. No global RSS/config writes or native rename settings here.
        selection.submitted = true;
        bindings.register(intent); // Durable before native subscribe invokes the machine hook.
        try { ab.subscribe(rule, selection.site); }
        catch (AutoBangumiClient.ApiFailure failure) {
            JsonNode saved;
            try { saved=findRule(ab.rules(),rule); }
            catch (AutoBangumiClient.ApiFailure unavailable) { saved=null; }
            if(saved==null || ruleId(saved)==null) throw new BusinessException(ErrorCode.CONFLICT,
                    "订阅提交结果待核实；可能已保存规则，未自动重试，请在 AutoBangumi 核对", HttpStatus.CONFLICT);
            submissions.accepted(submissionKey,ruleId(saved));
            return new Subscription("added",ruleId(saved),"订阅已保存并启用；首批下载结果待核实，后续轮询继续处理，请查看任务中心");
        }
        JsonNode created;
        try { created = findRule(ab.rules(), rule); }
        catch (AutoBangumiClient.ApiFailure failure) { created = null; }
        if (created == null || ruleId(created) == null) throw new BusinessException(ErrorCode.CONFLICT,
                "订阅响应已收到，但规则尚未核实；请在 AutoBangumi 中核对，未自动重试", HttpStatus.CONFLICT);
        submissions.accepted(submissionKey, ruleId(created));
        return new Subscription("added", ruleId(created),
                "AutoBangumi 已保存订阅并尝试处理当前资源；下载和入库状态请查看任务中心");
    }

    String seasonKey(AutoBangumiBindingRegistry.Intent intent) {
        return submissions.key(intent.origin(), "tmdb:" + intent.tmdbId(), intent.season());
    }

    Integer enabledConflict(JsonNode rules, AutoBangumiBindingRegistry.Intent target, int exceptRule) {
        Set<String> enabled = null;
        for (JsonNode rule : rules) {
            if (rule.path("id").asInt() == exceptRule || rule.path("deleted").asBoolean() || rule.path("archived").asBoolean()
                    || !"episode".equals(rule.path("episode_type").asText("episode"))) continue;
            if (!rule.path("season").isIntegralNumber()) throw bad("现有订阅季度待核实，请先检查规则");
            if (rule.path("season").asLong() + rule.path("season_offset").asLong() != target.season()) continue;
            if (enabled == null) {
                enabled = new HashSet<>();
                JsonNode feeds = ab.read("rss");
                if (!feeds.isArray()) throw bad("RSS 启用状态待核实");
                for (JsonNode feed : feeds) if (feed.path("enabled").asBoolean()) enabled.add(feed.path("url").asText());
            }
            if (Arrays.stream(rule.path("rss_link").asText().split(",")).map(String::trim).noneMatch(enabled::contains)) continue;
            var identity = bindings.intentForRule(rule, target.owner());
            if (identity.tmdbId() == target.tmdbId() && identity.season() == target.season()) {
                if (ruleId(rule) == null || ruleId(rule) <= 0) throw bad("原订阅身份待核实");
                return ruleId(rule);
            }
        }
        return null;
    }

    public Subscription bindExisting(int ruleId) {
        var user = auth.requireAdminUser();
        bindings.bindExisting(ruleId, user.getId());
        return new Subscription("bound", ruleId, "已绑定服务器验证的作品身份；未修改规则或启动下载");
    }

    public synchronized ObjectNode replacementCandidate(String reference,long owner) {
        Selection selection=selections.get(reference);
        if (selection==null || selection.owner!=owner || selection.expiresAt.isBefore(Instant.now()))
            throw bad("搜索候选已失效，请重新搜索后选择");
        return selection.rule.deepCopy();
    }

    private JsonNode findRule(JsonNode rules, JsonNode selected) {
        String rss = selected.path("rss_link").asText();
        for (JsonNode rule : rules) {
            boolean sameRss = Arrays.stream(rule.path("rss_link").asText().split(",")).map(String::trim).anyMatch(rss::equals);
            boolean sameType = rule.path("season").asLong() + rule.path("season_offset").asLong()
                    == selected.path("season").asLong() + selected.path("season_offset").asLong()
                    && rule.path("episode_type").asText("episode").equals(selected.path("episode_type").asText("episode"));
            boolean exact = sameType && same(rule, selected, "title_raw") && same(rule, selected, "group_name");
            boolean semantic = sameType && !rule.path("deleted").asBoolean() && same(rule, selected, "official_title")
                    && same(rule, selected, "dpi") && same(rule, selected, "subtitle") && same(rule, selected, "source")
                    && similarGroups(rule.path("group_name").asText(""), selected.path("group_name").asText(""));
            if (sameRss || exact || semantic) return rule;
        }
        return null;
    }
    private boolean same(JsonNode a, JsonNode b, String field) { return java.util.Objects.equals(text(a, field), text(b, field)); }
    private boolean similarGroups(String a, String b) {
        if (a.isBlank() || b.isBlank()) return false;
        if (a.contains(b) || b.contains(a)) return true;
        String x = a.toLowerCase(java.util.Locale.ROOT).replaceAll("[&×_\\-]", "").strip();
        String y = b.toLowerCase(java.util.Locale.ROOT).replaceAll("[&×_\\-]", "").strip();
        return x.contains(y) || y.contains(x);
    }
    private Integer ruleId(JsonNode rule) { return rule.path("id").canConvertToInt() ? rule.path("id").asInt() : null; }
    private String text(JsonNode node, String name) { String v = node.path(name).asText("").trim(); return v.isEmpty() ? null : v; }
    private BusinessException bad(String message) { return new BusinessException(ErrorCode.BAD_REQUEST, message); }
    private static final class Selection {
        final long owner; final String site; final ObjectNode rule; final Instant expiresAt; boolean submitted;
        Selection(long owner, String site, ObjectNode rule, Instant expiresAt) { this.owner = owner; this.site = site; this.rule = rule; this.expiresAt = expiresAt; }
    }
    public record Search(List<Candidate> items, int total) {}
    public record Candidate(String id, @JsonProperty("candidate_ref") String candidateRef, String title,
            @JsonProperty("original_title") String originalTitle, String cover, int season, String group,
            String resolution, String subtitle, String source, @JsonProperty("rss_url") String rssUrl, boolean subscribed,
            @JsonProperty("rule_id") Integer ruleId) {}
    public record SubscribeRequest(@JsonProperty("candidate_ref") @jakarta.validation.constraints.NotBlank String candidateRef) {}
    public record BindExistingRequest(@JsonProperty("rule_id") @jakarta.validation.constraints.Positive int ruleId) {}
    public record Subscription(String status, @JsonProperty("rule_id") Integer ruleId, String message) {}
}
