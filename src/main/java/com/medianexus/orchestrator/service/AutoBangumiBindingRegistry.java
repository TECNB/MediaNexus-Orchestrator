package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.config.AutoBangumiBridgeConfig.Binding;
import com.medianexus.orchestrator.config.AutoBangumiProperties;
import com.medianexus.orchestrator.integration.autobangumi.AutoBangumiClient;
import com.medianexus.orchestrator.integration.tmdb.TmdbClient;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.Normalizer;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** A server-verified subscription intent is durable before native subscribe can call the downloader. */
@Component
@Order(Ordered.LOWEST_PRECEDENCE)
public class AutoBangumiBindingRegistry implements ApplicationRunner {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final AutoBangumiClient ab;
    private final AutoBangumiProperties config;
    private final TmdbClient tmdb;
    private volatile boolean ready;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AnimeFollowRssChanges rssChanges;

    public AutoBangumiBindingRegistry(JdbcTemplate jdbc, ObjectMapper json, AutoBangumiClient ab,
                                     AutoBangumiProperties config, TmdbClient tmdb) {
        this.jdbc = jdbc; this.json = json; this.ab = ab; this.config = config; this.tmdb = tmdb;
    }
    @Override public void run(ApplicationArguments args) {
        jdbc.execute("""
            CREATE TABLE IF NOT EXISTS autobangumi_bindings (
              rss_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
              rule_id INT NULL,
              intent_json LONGTEXT NOT NULL,
              created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
              UNIQUE KEY uk_ab_binding_rule(rule_id)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """);
        ready = true;
    }

    /** Resolve TV identity completely; ambiguous, partial and fuzzy matches cannot choose a destination. */
    public Intent verify(JsonNode rule, long owner) {
        requireRegularRule(rule);
        String rss = rule.path("rss_link").asText("").strip();
        try {
            URI url = URI.create(rss);
            if (rss.length() > 4096 || url.getHost() == null || url.getUserInfo() != null || url.getFragment() != null
                    || !("http".equals(url.getScheme()) || "https".equals(url.getScheme()))) throw new IllegalArgumentException();
        } catch (IllegalArgumentException invalid) { throw bad("规则 RSS 地址无效，请重新选择搜索候选"); }
        String title = rule.path("official_title").asText("").strip();
        if (title.isBlank() || rule.path("title_raw").asText("").isBlank()) throw bad("规则缺少作品标题");
        Integer year = null;
        if (rule.hasNonNull("year") && !rule.path("year").asText().isBlank()) {
            try { year = Integer.valueOf(rule.path("year").asText()); }
            catch (NumberFormatException invalid) { throw bad("规则年份无效，请先修正规则"); }
            if (year < 1900 || year > 2200) throw bad("规则年份无效，请先修正规则");
        }
        var matches = new HashMap<Integer, JsonNode>();
        JsonNode candidates = tmdb.searchChartTitles(title, "SERIES");
        if (candidates == null || !candidates.isArray()) throw bad("TMDB 查询不完整，请稍后重试");
        for (JsonNode candidate : candidates) {
            if ((!candidate.has("media_type") || "tv".equals(candidate.path("media_type").asText()))
                    && exactTitle(candidate, title) && matchesYear(candidate, year)
                    && candidate.path("id").isIntegralNumber() && candidate.path("id").asInt() > 0)
                matches.put(candidate.path("id").asInt(), candidate);
        }
        if (matches.size() != 1) throw bad("无法唯一确认 TMDB 电视剧身份；请修正 AutoBangumi 官方标题和年份后重试");
        int id = matches.keySet().iterator().next(), season = targetSeason(rule);
        JsonNode details = tmdb.getTvDetails(id, "zh-CN");
        if (details == null || details.path("id").asInt(-1) != id || !exactTitle(details, title) || !matchesYear(details, year))
            throw bad("TMDB 详情与所选作品不一致，请修正标题或年份");
        String localized = details.path("name").asText("").strip(), original = details.path("original_name").asText("").strip();
        if (localized.isBlank() || original.isBlank() || localized.length() > 255 || original.length() > 255)
            throw bad("TMDB 标题不完整");
        String downloader = config.getDownloaderId();
        if (downloader == null || downloader.isBlank() || "migration-disabled".equals(downloader)) throw bad("追更下载器尚未配置");
        return new Intent(origin(), rss, rule.path("title_raw").asText(), rule.path("group_name").asText(""),
                season, rule.path("season").asInt(), rawSeason(rule), integerOffset(rule, "season_offset"), offset(rule), downloader, localized, original, id, owner);
    }

    public void register(Intent intent) {
        requireReady();
        String key = key(intent.origin(), intent.rssUrl());
        try { jdbc.update("INSERT INTO autobangumi_bindings(rss_key,intent_json) VALUES (?,?)", key, json.writeValueAsString(intent)); }
        catch (org.springframework.dao.DuplicateKeyException duplicate) {
            Stored stored = load(key);
            if (stored == null || !stored.intent().equals(intent)) throw bad("RSS 已绑定其他作品或所有者，请管理员核对现有绑定");
        } catch (com.fasterxml.jackson.core.JsonProcessingException impossible) { throw new IllegalStateException(impossible); }
    }

    public JsonNode readRule(int id) {
        if (id <= 0) throw bad("规则 id 无效");
        JsonNode rule = ab.read("bangumi/get/" + id);
        if (rule == null || !rule.path("id").isIntegralNumber() || rule.path("id").asInt() != id) throw bad("AutoBangumi 规则身份不一致");
        requireRegularRule(rule);
        return rule;
    }

    /** Claims a native rule id only after matching its RSS and immutable intent, including downloader. */
    public Binding resolve(String instance, String ruleId) {
        requireReady();
        if (!"oracle-ab".equals(instance) || ruleId == null || !ruleId.matches("[1-9][0-9]{0,8}")) throw bad("Unknown bridge instance or rule");
        int id = Integer.parseInt(ruleId);
        JsonNode rule = readRule(id);
        Stored stored = load(key(origin(), rule.path("rss_link").asText("").strip()));
        Intent intent = stored == null ? null : stored.intent();
        if (!matches(intent,rule) && rssChanges != null) {
            var pending = rssChanges.pending(id);
            if (pending != null && matches(pending.newIntent(),rule)) {
                Intent next=pending.newIntent();
                return new Binding(instance,ruleId,next.title(),next.originalTitle(),next.tmdbId(),next.season(),next.episodeOffset(),next.owner());
            }
        }
        if (intent == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Rule has no server binding");
        if (!matches(intent,rule)) throw bad("Rule differs from registered server intent");
        if (stored == null) return new Binding(instance,ruleId,intent.title(),intent.originalTitle(),intent.tmdbId(),intent.season(),intent.episodeOffset(),intent.owner());
        String key = key(intent.origin(), intent.rssUrl());
        jdbc.update("UPDATE autobangumi_bindings SET rule_id=? WHERE rss_key=? AND (rule_id IS NULL OR rule_id=?)", id, key, id);
        Stored claimed = load(key);
        if (claimed == null || !Objects.equals(claimed.ruleId(), id)) throw bad("RSS already belongs to another rule");
        return new Binding(instance, ruleId, intent.title(), intent.originalTitle(), intent.tmdbId(), intent.season(), intent.episodeOffset(), intent.owner());
    }

    Intent registered(int id,JsonNode rule) {
        var known=load(key(origin(),rule.path("rss_link").asText()));
        if (known==null || !Objects.equals(known.ruleId(),id) || !matches(known.intent(),rule)
                || known.intent().owner()<=0 || !Objects.equals(config.getDownloaderId(),known.intent().downloaderId())
                || config.getDownloaderId()==null || config.getDownloaderId().isBlank()
                || "migration-disabled".equals(config.getDownloaderId())) return null;
        return known.intent();
    }

    /** Only the maintenance path may submit against a paused rule. Never registers a new binding. */
    Binding resolvePaused(int id) {
        var rule = inspectRule(id);
        var i=registered(id,rule);
        if (i==null || !rule.path("deleted").asBoolean() || !rule.path("archived").asBoolean()
                || rule.path("needs_review").asBoolean(true)) throw bad("暂停规则的身份或下载配置待核实");
        return new Binding("oracle-ab",String.valueOf(id),i.title(),i.originalTitle(),i.tmdbId(),i.season(),i.episodeOffset(),i.owner());
    }

    /** Existing rule binding never edits AB, starts downloads or adopts an arbitrary destination. */
    public Binding bindExisting(int id, long owner) {
        JsonNode rule = inspectRule(id);
        Intent intent = intentForRule(rule, owner);
        if (config.getDownloaderId()==null || config.getDownloaderId().isBlank() || "migration-disabled".equals(config.getDownloaderId()))
            throw bad("追更下载器尚未配置");
        if (!Objects.equals(intent.downloaderId(), config.getDownloaderId()))
            intent = new Intent(intent.origin(), intent.rssUrl(), intent.rawTitle(), intent.groupName(), intent.season(),
                    intent.sourceSeason(), intent.rawSeason(), intent.seasonOffset(), intent.episodeOffset(),
                    config.getDownloaderId(), intent.title(), intent.originalTitle(), intent.tmdbId(), intent.owner());
        register(intent);
        String key = key(intent.origin(), intent.rssUrl());
        jdbc.update("UPDATE autobangumi_bindings SET rule_id=? WHERE rss_key=? AND (rule_id IS NULL OR rule_id=?)", id, key, id);
        Stored stored = load(key);
        if (stored == null || !Objects.equals(stored.ruleId(), id)) throw bad("RSS 已绑定其他规则");
        return new Binding("oracle-ab", String.valueOf(id), intent.title(), intent.originalTitle(), intent.tmdbId(), intent.season(), intent.episodeOffset(), owner);
    }
    public void recordRuleIntent(int ruleId,Intent intent) {
        register(intent);
        String rssKey=key(intent.origin(),intent.rssUrl());
        jdbc.update("UPDATE autobangumi_bindings SET rule_id=? WHERE rss_key=? AND (rule_id IS NULL OR rule_id=?)",ruleId,rssKey,ruleId);
        Stored stored=load(rssKey);
        if (stored==null || !Objects.equals(stored.ruleId(),ruleId)) throw bad("RSS 已绑定其他规则");
    }

    /** Inspection preserves paused/archived state; it never enables a rule. */
    public JsonNode inspectRule(int id) {
        if (id <= 0) throw bad("规则 id 无效");
        JsonNode rule=ab.read("bangumi/get/"+id);
        if (rule == null || rule.path("id").asInt(-1)!=id || !"episode".equals(rule.path("episode_type").asText("episode")))
            throw bad("规则身份不一致或不是常规剧集");
        targetSeason(rule); offset(rule); rawSeason(rule);
        return rule;
    }

    public Intent intentForRule(JsonNode rule,long owner) {
        requireReady();
        Stored known=load(key(origin(),rule.path("rss_link").asText("")));
        if (known != null) {
            if (!matches(known.intent(),rule)) throw bad("规则与原绑定不一致，请刷新后重试");
            return known.intent();
        }
        JsonNode legacy=null;
        for (JsonNode entry:ab.read("plugins/medianexus-bridge/legacy"))
            if (entry.path("rule_id").asInt(-1)==rule.path("id").asInt()) legacy=entry;
        if (legacy==null) return verify(rule,owner);
        if (legacy.path("tmdb_id").asInt()<=0) throw bad("原规则缺少作品身份记录");
        int tmdbId=legacy.path("tmdb_id").asInt(),season=targetSeason(rule);
        String title=legacy.path("title").asText("").strip(),original=legacy.path("original_title").asText("").strip();
        if (legacy.path("season").asInt(-1)!=season || title.isBlank() || original.isBlank()
                || title.length()>255 || original.length()>255)
            throw bad("旧订阅缺少完整身份或季度与原记录不一致");
        return new Intent(origin(),rule.path("rss_link").asText(),rule.path("title_raw").asText(),rule.path("group_name").asText(""),
                season,rule.path("season").asInt(),rawSeason(rule),integerOffset(rule,"season_offset"),offset(rule),
                rule.path("downloader_id").asText(""),title,original,tmdbId,owner);
    }

    public void requireRssAvailable(Intent oldIntent, Intent nextIntent, int ruleId) {
        Stored current = load(key(nextIntent.origin(), nextIntent.rssUrl()));
        if (current != null && !oldIntent.rssUrl().equals(nextIntent.rssUrl())
                && !(current.intent().equals(nextIntent) && Objects.equals(current.ruleId(),ruleId)))
            throw bad("新 RSS 已绑定其他规则");
    }

    @org.springframework.transaction.annotation.Transactional
    public void finishRssChange(AnimeFollowRssChanges.Change change) {
        String oldKey=key(change.oldIntent().origin(),change.oldIntent().rssUrl());
        String newKey=key(change.newIntent().origin(),change.newIntent().rssUrl());
        Stored old=load(oldKey),current=load(newKey);
        if (current!=null && current.intent().equals(change.newIntent()) && Objects.equals(current.ruleId(),change.ruleId())) return;
        if (current!=null && !oldKey.equals(newKey)) throw bad("新 RSS 已绑定其他规则");
        try {
            if (old==null || !old.intent().equals(change.oldIntent())) throw bad("原规则绑定已变更");
            int updated=jdbc.update("UPDATE autobangumi_bindings SET rss_key=?,intent_json=?,rule_id=? WHERE rss_key=? AND BINARY intent_json=?",
                    newKey,json.writeValueAsString(change.newIntent()),change.ruleId(),oldKey,json.writeValueAsString(change.oldIntent()));
            if (updated!=1) throw bad("规则绑定已变化，请核实原换源操作");
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) { throw new IllegalStateException(invalid); }
    }

    public boolean matches(Intent intent,JsonNode rule) {
        return intent != null && Objects.equals(origin(),intent.origin()) && Objects.equals(intent.rssUrl(),rule.path("rss_link").asText())
                && Objects.equals(intent.rawTitle(),rule.path("title_raw").asText()) && Objects.equals(intent.groupName(),rule.path("group_name").asText(""))
                && intent.sourceSeason()==rule.path("season").asInt() && Objects.equals(intent.rawSeason(),rawSeason(rule))
                && intent.seasonOffset()==integerOffset(rule,"season_offset") && intent.season()==targetSeason(rule)
                && intent.episodeOffset()==offset(rule) && Objects.equals(intent.downloaderId(),rule.path("downloader_id").asText(""));
    }

    private Stored load(String key) {
        return jdbc.query("SELECT rule_id,intent_json FROM autobangumi_bindings WHERE rss_key=?", (rs, row) -> {
            try { return new Stored(rs.getObject("rule_id", Integer.class), json.readValue(rs.getString("intent_json"), Intent.class)); }
            catch (Exception corrupt) { throw new IllegalStateException("Invalid stored AutoBangumi binding"); }
        }, key).stream().findFirst().orElse(null);
    }
    private String origin() { return config.getBaseUrl().strip().replaceAll("/+$", "").replaceAll("/api/v1$", ""); }
    private static String key(String origin, String rss) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest((origin + "\n" + rss).getBytes(StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    private void requireReady() { if (!ready) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Binding registry starting"); }
    private void requireRegularRule(JsonNode rule) {
        if (rule == null || !rule.isObject() || !"episode".equals(rule.path("episode_type").asText("episode"))
                || !rule.path("season").isIntegralNumber() || rule.path("season").asInt() <= 0
                || rule.path("deleted").asBoolean() || rule.path("archived").asBoolean() || rule.path("needs_review").asBoolean())
            throw bad("只允许未删除、未归档且无需复核的常规剧集规则");
        offset(rule); targetSeason(rule); rawSeason(rule);
    }
    private int offset(JsonNode rule) { return integerOffset(rule, "episode_offset"); }
    private int integerOffset(JsonNode rule, String field) {
        JsonNode value = rule.path(field);
        if (value.isMissingNode() || value.isNull()) return 0;
        if (!value.isIntegralNumber() || !value.canConvertToInt()) throw bad("规则偏移必须为整数: " + field);
        return value.asInt();
    }
    private int targetSeason(JsonNode rule) {
        try {
            int season = Math.addExact(rule.path("season").asInt(), integerOffset(rule, "season_offset"));
            if (season <= 0) throw bad("映射季度必须为正整数");
            return season;
        } catch (ArithmeticException overflow) { throw bad("映射季度溢出"); }
    }
    private String rawSeason(JsonNode rule) {
        JsonNode value = rule.path("season_raw");
        if (value.isMissingNode() || value.isNull()) return "";
        if (!value.isTextual() || value.asText().length() > 255) throw bad("原始季度格式无效");
        return value.asText();
    }
    private static boolean exactTitle(JsonNode item, String title) {
        return normalize(title).equals(normalize(item.path("name").asText("")))
                || normalize(title).equals(normalize(item.path("original_name").asText("")));
    }
    private static String normalize(String title) {
        return Normalizer.normalize(title, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT).replaceAll("[\\p{P}\\p{Z}\\s]", "");
    }
    private static boolean matchesYear(JsonNode item, Integer year) {
        return year == null || item.path("first_air_date").asText("").startsWith(year + "-");
    }
    private static ResponseStatusException bad(String message) { return new ResponseStatusException(HttpStatus.BAD_REQUEST, message); }
    public record Intent(String origin, String rssUrl, String rawTitle, String groupName, int season, int sourceSeason,
                         String rawSeason, int seasonOffset, int episodeOffset, String downloaderId, String title,
                         String originalTitle, int tmdbId, long owner) {}
    private record Stored(Integer ruleId, Intent intent) {}
}
