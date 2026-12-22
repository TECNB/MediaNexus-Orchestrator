package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import com.medianexus.orchestrator.config.AutoBangumiProperties;
import com.medianexus.orchestrator.integration.autobangumi.AutoBangumiClient;
import com.medianexus.orchestrator.integration.tmdb.TmdbClient;
import jakarta.annotation.PreDestroy;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import com.medianexus.orchestrator.integration.guangya.TorrentFileTable;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.concurrent.*;
import java.util.regex.Pattern;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import java.time.Instant;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;

/** Owns expiring server-selected candidates and native AB rule submission semantics. */
@Service
public class AnimeFollowService {
    private final AutoBangumiClient ab;
    private final AutoBangumiProperties config;
    private final AuthService auth;
    private final AnimeFollowSubmissionStore submissions;
    private final AutoBangumiBindingRegistry bindings;
    private final TmdbClient tmdb;
    private final HttpClient feedHttp = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final ExecutorService feedReads = Executors.newFixedThreadPool(4, runnable -> {
        Thread thread = new Thread(runnable, "anime-follow-analysis");
        thread.setDaemon(true);
        return thread;
    });
    private final ConcurrentMap<String, CompletableFuture<Feed>> feedPending = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, CachedFeed> feedCache = new ConcurrentHashMap<>();
    private static final ReleaseTitleTagParser TAGS = new ReleaseTitleTagParser();

    @Autowired
    public AnimeFollowService(AutoBangumiClient ab, AutoBangumiProperties config, AuthService auth,
                              AnimeFollowSubmissionStore submissions, AutoBangumiBindingRegistry bindings,
                              TmdbClient tmdb) {
        this.ab = ab; this.config = config; this.auth = auth; this.submissions = submissions; this.bindings = bindings;
        this.tmdb = tmdb;
    }

    /** Compatibility constructor used by focused unit tests that do not exercise analysis. */
    public AnimeFollowService(AutoBangumiClient ab, AutoBangumiProperties config, AuthService auth,
                              AnimeFollowSubmissionStore submissions, AutoBangumiBindingRegistry bindings) {
        this(ab, config, auth, submissions, bindings, null);
    }

    @PreDestroy
    void closeAnalysisReads() { feedReads.shutdownNow(); }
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
            selections.put(ref, new Selection(ref, owner.getId(), site, (ObjectNode) raw.deepCopy(), Instant.now().plusSeconds(1800)));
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
        ObjectNode rule = resolvedRule(selection);
        if (!rule.path("rss_link").equals(selection.rule.path("rss_link")) && findRule(rules, rule) != null)
            return new Subscription("exists", null, "该发布源已有订阅，未重复创建");
        var intent = bindings.verify(rule, user.getId());
        if (selection.numbering != null && selection.numbering.offset() != 0 && (selection.numbering.tmdbId() != intent.tmdbId()
                || selection.numbering.offset() != intent.episodeOffset()))
            throw bad("作品信息已变化，请重新搜索后订阅");
        Integer occupied = enabledConflict(rules, intent, 0);
        if (occupied != null) return new Subscription("exists", occupied, "该季已有启用的订阅，可查看原订阅或替换 RSS");
        String submissionKey = seasonKey(intent);
        try { submissions.reserve(submissionKey, user); }
        catch (org.springframework.dao.DuplicateKeyException duplicate) {
            throw new BusinessException(ErrorCode.CONFLICT, "此作品已有提交记录，未重复投递；请在 AutoBangumi 核对规则", HttpStatus.CONFLICT);
        }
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

    /**
     * Reads release metadata for selected candidates only. The candidate reference is the
     * authorization boundary, so callers cannot turn this endpoint into an arbitrary URL reader.
     */
    public Analysis analysis(List<String> candidateRefs) {
        var user = auth.requireAdminUser();
        if (candidateRefs == null || candidateRefs.isEmpty() || candidateRefs.size() > 100
                || candidateRefs.stream().anyMatch(ref -> ref == null || ref.isBlank())) {
            throw bad("候选引用必须为 1 至 100 个非空值");
        }
        List<Selection> selected = new ArrayList<>();
        synchronized (this) {
            Set<String> refs = new HashSet<>();
            for (String ref : candidateRefs) {
                if (!refs.add(ref)) continue;
                Selection selection = selections.get(ref);
                if (selection == null || selection.owner != user.getId().longValue()
                        || selection.expiresAt.isBefore(Instant.now())) continue;
                if (!validAnalysisUrl(selection.rule.path("rss_link").asText())) continue;

                selected.add(selection);
            }
        }
        Map<String, CompletableFuture<Feed>> feeds = new HashMap<>();
        for (Selection selection : selected) {
            if (!SIMPLIFIED.matcher(selection.rule.path("subtitle").asText("")).find()) continue;
            feeds.put(selection.candidateRef, candidateFeed(selection));
        }
        Map<String, Schedule> schedules = new HashMap<>();
        Map<String, CompletableFuture<TorrentFileTable>> downloads = new LinkedHashMap<>();
        List<CompletableFuture<AnimeSeasonPack>> packs = new ArrayList<>();
        List<AnalysisItem> result = new ArrayList<>();
        Map<String, String> related = new HashMap<>();
        Map<Selection, Feed> available = new HashMap<>();
        for (Selection selection : selected) {
            var pending = feeds.get(selection.candidateRef);
            if (pending == null) continue;
            Feed feed;
            try { feed = pending.join(); }
            catch (CompletionException unavailable) { continue; }
            available.put(selection, feed);
            JsonNode rule = selection.rule;
            Schedule schedule = schedule(rule, schedules);
            if (schedule.ended() && schedule.valid() && integer(rule, "season_offset") == 0
                    && !rule.path("group_name").asText("").isBlank()) {
                for (FeedItem row : feed.items()) {
                    if (!AnimeSeasonPack.supported(row.torrent()) || releaseEpisode(row.title()) != null
                            || !matchesWork(row.title(), rule) || !matchesGroup(row.title(), rule)
                            || !matchesVersion(row.title(), rule)) continue;
                    if (downloads.size() >= 12 && !downloads.containsKey(row.torrent())) continue;
                    var table = downloads.computeIfAbsent(row.torrent(), url ->
                            CompletableFuture.supplyAsync(() -> AnimeSeasonPack.fetch(feedHttp, url), feedReads)
                                    .completeOnTimeout(null, 10, TimeUnit.SECONDS));
                    packs.add(table.thenApply(t -> {
                        var pack = AnimeSeasonPack.verify(t, selection.candidateRef, schedule.tmdbId(),
                                rule.path("season").asInt(), schedule.expected().size(), schedule.prior(),
                                integer(rule, "episode_offset"), rule.path("dpi").asText(""));
                        if (pack != null && pack.continuous())
                            verifiedPacks.put(pack.ref() + ":" + pack.btih(), new AnimeSeasonPack.Verified(pack, t, rule.path("official_title").asText()));
                        return pack;
                    }).exceptionally(error -> null));
                }
            }
            if (!excludedRelease(rule.path("title_raw").asText(""))) {
                var item = analyzeSelection(selection, pending, schedules);
                if (item != null) result.add(item);
            }
        }
        Map<String, AnimeSeasonPack> unique = new LinkedHashMap<>();
        for (var future : packs) {
            var pack = future.join();
            if (pack != null) unique.putIfAbsent(pack.tmdb() + ":" + pack.season() + ":" + pack.btih(), pack);
        }
        result.sort(Comparator.comparing(AnalysisItem::recommended).reversed()
                .thenComparing(item -> Boolean.TRUE.equals(item.ended()) ? Long.valueOf(0) : item.medianDelayDays(),
                        Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(AnalysisItem::estimatedMbps, Comparator.nullsLast(Comparator.reverseOrder())));
        // 编码被上游当作片名时，只合并发布证据完全包含于同组同版本的窄查询。
        for (var entry : available.entrySet()) {
            var narrow = entry.getKey();
            if (!codecOnly(narrow.rule.path("title_raw").asText())) continue;
            var rows = matchingEpisodes(narrow.rule, entry.getValue());
            if (rows.isEmpty()) continue;
            for (var other : available.entrySet()) {
                var broad = other.getKey();
                if (codecOnly(broad.rule.path("title_raw").asText()) || !sameVersion(narrow.rule, broad.rule)) continue;
                if (!other.getValue().items().containsAll(rows.values())) continue;
                if (!matchingEpisodes(broad.rule, other.getValue()).entrySet().containsAll(rows.entrySet())) continue;
                related.put(narrow.candidateRef, broad.candidateRef);
                break;
            }
        }
        return new Analysis(result, related, unique.values().stream()
                .sorted(Comparator.comparing(AnimeSeasonPack::rate).reversed()).toList());
    }

    private static boolean codecOnly(String text) {
        return normalize(text).matches("av1|hevc|h26[45]|x26[45]|avc");
    }

    private boolean sameVersion(JsonNode a, JsonNode b) {
        return List.of("official_title", "season", "season_offset", "episode_offset", "group_name",
                "dpi", "subtitle", "source").stream().allMatch(field -> same(a, b, field));
    }

    // 只拆分语言顺序，保留组、片名、季、片源、清晰度和封装；不放宽未知查询。
    static String languageQuery(JsonNode rule) {
        String original = rule.path("rss_link").asText();
        String subtitle = rule.path("subtitle").asText("");
        if (!subtitle.matches("[简繁日]{2,3}(内封|内嵌|外挂)") || !subtitle.contains("简")
                || !validAnalysisUrl(original) || rule.path("group_name").asText("").isBlank()) return original;
        URI uri = URI.create(original);
        if (!"/RSS/Search".equalsIgnoreCase(uri.getPath()) || !uri.getRawQuery().startsWith("searchstr=")
                || uri.getRawQuery().contains("&")) return original;
        String term = URLDecoder.decode(uri.getRawQuery().substring(10), StandardCharsets.UTF_8);
        List<String> words = new ArrayList<>(Arrays.asList(term.split(" +")));
        int index = words.indexOf(subtitle);
        if (index < 0 || words.size() < 4) return original;
        String languages = subtitle.substring(0, subtitle.length() - 2);
        words.set(index, String.join(" ", languages.chars().distinct().sorted().mapToObj(c -> Character.toString(c)).toList()) + " " + subtitle.substring(languages.length()));
        return original.substring(0, original.indexOf('?')) + "?searchstr="
                + URLEncoder.encode(String.join(" ", words), StandardCharsets.UTF_8);
    }

    private CompletableFuture<Feed> candidateFeed(Selection selection) {
        var rule = selection.rule;
        String original = rule.path("rss_link").asText();
        String alternate = languageQuery(rule);
        var initial = readFeed(original);
        if (original.equals(alternate) || excludedRelease(rule.path("title_raw").asText(""))) return initial;
        return initial.thenCombine(readFeed(alternate).exceptionally(error -> null), (base, wider) -> {
            if (wider == null) return base;
            var before = matchingEpisodes(rule, base);
            var after = matchingEpisodes(rule, wider);
            if (before.isEmpty() || after.size() <= before.size() || !after.keySet().containsAll(before.keySet())) return base;
            for (var row : wider.items()) {
                if (excludedRelease(row.title())) continue;
                if (releaseEpisode(row.title()) == null || !matchesWork(row.title(), rule)
                        || !matchesGroup(row.title(), rule) || !matchesVersion(row.title(), rule)) return base;
            }
            selection.expandedFeed = alternate;
            return wider;
        });
    }

    private AnalysisItem analyzeSelection(Selection selection, CompletableFuture<Feed> pending,
                                          Map<String, Schedule> schedules) {
        Feed feed;
        try { feed = pending.join(); }
        catch (CompletionException unavailable) { return null; }
        Schedule schedule = schedule(selection.rule, schedules);
        Map<Integer, FeedItem> rows = matchingEpisodes(selection.rule, feed);
        Numbering numbering = numbering(selection, schedule, rows);
        int offset = numbering == null ? integer(selection.rule, "episode_offset") : numbering.offset();
        Map<Integer, Release> releases = new HashMap<>();
        for (var entry : rows.entrySet()) {
            FeedItem row = entry.getValue();
            long adjusted = (long) entry.getKey() + offset;
            if (adjusted <= 0 || adjusted > 9999) continue;
            int episode = (int) adjusted;
            if (schedule.valid() ? !schedule.expected().contains(episode) : episode > 500) continue;
            Release release = new Release(episode, schedule.airDates().get(episode), row.published(), row.bytes());
            releases.put(episode, release);
        }
        if (releases.isEmpty()) return null;
        List<Integer> episodes = releases.keySet().stream().sorted().toList();
        int coverage = episodes.size();
        Integer aired = schedule.airedEpisodes().stream().max(Integer::compareTo).orElse(null);
        Integer total = schedule.expected().isEmpty() ? null : schedule.expected().size();
        boolean complete = total != null && coverage >= total && releases.keySet().containsAll(schedule.expected());
        List<Release> samples = episodes.stream().map(releases::get)
                .sorted(Comparator.comparingInt(Release::episode).reversed()).limit(3).toList();
        Long medianBytes = medianBytes(samples);
        BigDecimal estimatedMbps = medianBytes == null ? null : BigDecimal.valueOf(medianBytes)
                .multiply(BigDecimal.valueOf(8)).divide(BigDecimal.valueOf(1_440_000_000L), 2, RoundingMode.HALF_UP);
        Long medianDelay = medianDelay(samples);
        boolean enough = schedule.valid() && coverage >= Math.min(3, total == null ? 3 : total)
                && samples.stream().allMatch(item -> item.bytes() != null && item.published() != null);
        boolean recommended = enough && !schedule.airedEpisodes().isEmpty()
                && (schedule.ended() ? complete : noAiredGap(releases, schedule));
        String reason = recommended ? (complete ? "简中已见全季单集，近期样本有大小与发布时间证据" : "简中覆盖与近期发布证据足够")
                : enough ? "证据尚不足以确认推荐" : "证据不足，保留手选";
        List<Sample> sampleRows = samples.stream().map(item -> new Sample(item.episode(), item.airDate(), item.published(),
                item.bytes(), item.airDate() == null || item.published() == null ? null
                        : java.time.temporal.ChronoUnit.DAYS.between(item.airDate(), item.published()))).toList();
        return new AnalysisItem(selection.candidateRef,
                recommended, aired, total, schedule.ended(), episodes.stream().max(Integer::compareTo).orElse(null),
                coverage, medianBytes, estimatedMbps, medianDelay, reason, sampleRows);
    }

    private CompletableFuture<Feed> readFeed(String url) {
        CachedFeed cached = feedCache.get(url);
        if (cached != null && cached.expiresAt().isAfter(Instant.now()))
            return CompletableFuture.completedFuture(cached.feed());
        CompletableFuture<Feed> future = feedPending.computeIfAbsent(url,
                key -> CompletableFuture.supplyAsync(() -> fetchFeed(key), feedReads).thenApply(feed -> {
                    feedCache.put(key, new CachedFeed(feed, Instant.now().plusSeconds(1800)));
                    if (feedCache.size() > 128) feedCache.keySet().stream().findFirst().ifPresent(feedCache::remove);
                    return feed;
                }));
        future.whenComplete((feed, failure) -> feedPending.remove(url, future));
        return future;
    }

    private Feed fetchFeed(String url) {
        if (!validAnalysisUrl(url)) throw new IllegalArgumentException("invalid feed");
        try {
            HttpResponse<byte[]> response = feedHttp.send(HttpRequest.newBuilder(URI.create(URI.create(url).toASCIIString()))
                    .timeout(Duration.ofSeconds(7)).header("Accept", "application/rss+xml, application/xml, text/xml")
                    .header("User-Agent", "MediaNexus-Analysis/1").GET().build(), HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() < 200 || response.statusCode() >= 300 || response.body().length > 2 * 1024 * 1024)
                throw new IllegalArgumentException("feed response rejected");
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setXIncludeAware(false); factory.setExpandEntityReferences(false);
            var document = factory.newDocumentBuilder().parse(new java.io.ByteArrayInputStream(response.body()));
            NodeList rows = document.getElementsByTagName("item");
            List<FeedItem> items = new ArrayList<>();
            for (int i = 0; i < rows.getLength() && i < 2000; i++) {
                Element item = (Element) rows.item(i);
                String title = childText(item, "title");
                if (title == null || title.length() > 1024) continue;
                String dateText = childText(item, "pubDate");
                if (dateText == null) dateText = descendantText(item, "pubDate");
                LocalDate published = parseDate(dateText);
                Long bytes = null;
                NodeList enclosures = item.getElementsByTagName("enclosure");
                if (enclosures.getLength() > 0) {
                    String value = ((Element) enclosures.item(0)).getAttribute("length");
                    try { if (!value.isBlank() && Long.parseLong(value) > 0) bytes = Long.parseLong(value); }
                    catch (NumberFormatException ignored) { }
                }
                if (bytes == null) {
                    String value = descendantText(item, "contentLength");
                    try { if (value != null && Long.parseLong(value) > 0) bytes = Long.parseLong(value); }
                    catch (NumberFormatException ignored) { }
                }
                String torrent = enclosures.getLength() == 0 ? null : ((Element) enclosures.item(0)).getAttribute("url");
                items.add(new FeedItem(title, published, bytes, torrent));
            }
            return new Feed(List.copyOf(items));
        } catch (Exception failure) { throw new IllegalStateException("feed format rejected", failure); }
    }

    private Schedule schedule(JsonNode candidate, Map<String, Schedule> schedules) {
        String title = candidate.path("official_title").asText("").strip();
        int season = Math.addExact(candidate.path("season").asInt(0), integer(candidate, "season_offset"));
        String key = normalize(title) + "\n" + season;
        if (tmdb == null || title.isBlank() || season <= 0) return Schedule.UNKNOWN;
        return schedules.computeIfAbsent(key, ignored -> findSchedule(title, season));
    }

    private Schedule findSchedule(String title, int season) {
        try {
            JsonNode results = tmdb.searchTv(title, "zh-CN");
            if (results == null || !results.isArray()) return Schedule.UNKNOWN;
            List<JsonNode> matches = new ArrayList<>();
            for (JsonNode result : results) if (exactTitle(title, result.path("name").asText(""))
                    || exactTitle(title, result.path("original_name").asText(""))) matches.add(result);
            if (matches.size() != 1 || !matches.get(0).path("id").canConvertToInt()) return Schedule.UNKNOWN;
            int id = matches.get(0).path("id").asInt();
            JsonNode details = tmdb.getTvDetails(id, "zh-CN");
            JsonNode episodes = tmdb.getTvSeasonDetails(id, season, "zh-CN");
            AnimeSeasonSchedule parsed = AnimeSeasonSchedule.from(episodes, details, season,
                    LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")));
            Map<Integer, LocalDate> dates = new HashMap<>();
            parsed.dates().forEach((episode, date) -> dates.put(episode, LocalDate.parse(date)));
            return new Schedule(parsed.expectedEpisodes(), parsed.airedEpisodes(), dates, parsed.ended(), parsed.fullCatalog(), id, priorEpisodes(details, season));
        } catch (RuntimeException unavailable) { return Schedule.UNKNOWN; }
    }

    private static Map<Integer, FeedItem> matchingEpisodes(JsonNode rule, Feed feed) {
        Map<Integer, FeedItem> rows = new HashMap<>();
        for (FeedItem row : feed.items()) {
            Integer raw = releaseEpisode(row.title());
            if (raw == null || !matchesWork(row.title(), rule) || !matchesGroup(row.title(), rule)
                    || !matchesVersion(row.title(), rule)) continue;
            rows.merge(raw, row, (a, b) -> a.published() == null ||
                    b.published() != null && b.published().isBefore(a.published()) ? b : a);
        }
        return rows;
    }

    Map<Integer,LocalDate> episodeEvidence(JsonNode rule) {
        String url = rule.path("rss_link").asText();
        if (!validAnalysisUrl(url)) return Map.of();
        var result = new HashMap<Integer,LocalDate>();
        matchingEpisodes(rule, fetchFeed(url)).forEach((n,item) -> result.put(n,item.published()));
        return result;
    }

    // 前序正片季必须齐全，季 0 为特别篇，不计入连续编号。
    static int priorEpisodes(JsonNode details, int season) {
        if (season <= 1 || details == null || !details.path("seasons").isArray()) return 0;
        Set<Integer> seen = new HashSet<>();
        long count = 0;
        for (JsonNode item : details.path("seasons")) {
            int n = item.path("season_number").asInt(-1);
            if (n <= 0 || n >= season) continue;
            JsonNode size = item.path("episode_count");
            if (!seen.add(n) || !size.isIntegralNumber() || !size.canConvertToInt() || size.asInt() <= 0) return 0;
            count += size.asInt();
        }
        return seen.size() == season - 1 && count <= Integer.MAX_VALUE ? (int) count : 0;
    }

    // 不从 RSS 最小集号猜偏移。要求所有样本都只能按总集号解释，且至少三集可核对播出日期。
    private static Numbering numbering(Selection selection, Schedule schedule, Map<Integer, FeedItem> rows) {
        if (selection.numbering != null) return selection.numbering;
        if (!schedule.valid() || schedule.prior() == 0 || !unshifted(selection.rule)
                || integer(selection.rule, "season_offset") != 0 || selection.rule.path("group_name").asText("").isBlank())
            return null;
        if (!rows.isEmpty() && schedule.expected().containsAll(rows.keySet())) {
            selection.numbering = new Numbering(schedule.tmdbId(), 0);
            return selection.numbering;
        }
        int dated = 0;
        for (var entry : rows.entrySet()) {
            int raw = entry.getKey(), local = raw - schedule.prior();
            if (schedule.expected().contains(raw) || !schedule.expected().contains(local)) return null;
            LocalDate air = schedule.airDates().get(local), published = entry.getValue().published();
            if (air == null || published == null) continue;
            if (published.isBefore(air)) return null;
            dated++;
        }
        if (dated < 3) return null;
        selection.numbering = new Numbering(schedule.tmdbId(), -schedule.prior());
        return selection.numbering;
    }

    private static boolean unshifted(JsonNode rule) {
        JsonNode offset = rule.path("episode_offset");
        return offset.isMissingNode() || offset.isNull() ||
                offset.isIntegralNumber() && offset.canConvertToInt() && offset.asInt() == 0;
    }

    // 手选可能早于分析结束。复用同一候选和 RSS，不改搜索原件或已保存的订阅。
    private ObjectNode resolvedRule(Selection selection) {
        ObjectNode rule = selection.rule.deepCopy();
        String url = rule.path("rss_link").asText();
        if (selection.numbering == null && tmdb != null && validAnalysisUrl(url)
                && (rule.path("season").asInt() > 1 && unshifted(rule) || !url.equals(languageQuery(rule)))
                && !excludedRelease(rule.path("title_raw").asText(""))) {
            analyzeSelection(selection, candidateFeed(selection), new HashMap<>());
        }
        if (selection.expandedFeed != null && !selection.submitted) rule.put("rss_link", selection.expandedFeed);
        Numbering numbering = selection.numbering;
        if (numbering != null && numbering.offset() != 0) rule.put("episode_offset", numbering.offset());
        return rule;
    }

    private static boolean noAiredGap(Map<Integer, Release> releases, Schedule schedule) {
        return schedule.airedEpisodes().stream().allMatch(releases::containsKey);
    }

    private static Long medianBytes(List<Release> rows) {
        List<Long> values = rows.stream().map(Release::bytes).filter(Objects::nonNull).sorted().toList();
        if (values.isEmpty()) return null;
        int middle = values.size() / 2;
        if (values.size() % 2 == 1) return values.get(middle);
        long lower = values.get(middle - 1), upper = values.get(middle);
        return lower / 2 + upper / 2 + (lower % 2 + upper % 2) / 2;
    }
    private static Long medianDelay(List<Release> rows) {
        List<Long> values = rows.stream().filter(row -> row.airDate() != null && row.published() != null)
                .map(row -> java.time.temporal.ChronoUnit.DAYS.between(row.airDate(), row.published())).sorted().toList();
        if (values.isEmpty()) return null;
        int middle = values.size() / 2;
        if (values.size() % 2 == 1) return values.get(middle);
        return (values.get(middle - 1) + values.get(middle)) / 2;
    }

    private static final Pattern SIMPLIFIED = Pattern.compile("(?i)简|簡|CHS|ZH[-_ ]?(CN|HANS)|\\bSC\\b");
    private static final Pattern TRADITIONAL = Pattern.compile("(?i)繁|CHT|ZH[-_ ]?(TW|HANT)|\\bTC\\b");
    private static final Pattern SEASON_BEFORE_EPISODE = Pattern.compile("(?i)(S(?:eason)?\\s*\\d{1,2})\\s+-\\s+(?=\\d)");

    private static boolean matchesVersion(String title, JsonNode candidate) {
        String expected = candidate.path("subtitle").asText("");
        if (!SIMPLIFIED.matcher(title).find() || !SIMPLIFIED.matcher(expected).find()
                || TRADITIONAL.matcher(title).find() != TRADITIONAL.matcher(expected).find()) return false;
        for (String format : List.of("内封", "内嵌", "外挂", "双语"))
            if (expected.contains(format) && !title.contains(format)) return false;
        if (expected.matches("[简繁日]+(内封|内嵌|外挂)")) {
            var languages = Pattern.compile("([简繁日]+)(内封|内嵌|外挂)").matcher(title);
            if (!languages.find() || languages.group(1).contains("日") != expected.contains("日")) return false;
        }
        String source = normalize(candidate.path("source").asText(""));
        if (!source.isEmpty() && !normalize(title).contains(source)) return false;
        var resolution = TAGS.parse(candidate.path("dpi").asText("")).resolutionTags();
        if (resolution.isEmpty() || !resolution.equals(TAGS.parse(title).resolutionTags())) return false;
        var seasons = TAGS.explicitSeasonTags(SEASON_BEFORE_EPISODE.matcher(title).replaceAll("$1 / "));
        int season = candidate.path("season").asInt();
        return seasons.isEmpty() ? season == 1 : seasons.equals(List.of(String.format(Locale.ROOT, "S%02d", season)));
    }

    private static boolean excludedRelease(String title) {
        return title.matches("(?i).*(?:合集|总集|總集|特典|特[别別]篇|(?<![a-z])(?:BATCH|COMPLETE|SP|OVA|NCOP|NCED)(?![a-z])).*")
                || SEASON_BEFORE_EPISODE.matcher(title).replaceAll("$1 / ").matches(".*\\d\\s*[-~～]\\s*\\d.*");
    }

    static String normalizeSeasonSeparator(String title) {
        return SEASON_BEFORE_EPISODE.matcher(title).replaceAll("$1 / ");
    }

    static Integer releaseEpisode(String title) {
        if (excludedRelease(title) || title.matches(".*\\d+\\.\\d+.*")) return null;
        var match = Pattern.compile("(?i)S\\d{1,2}E(\\d{1,3})(?!\\d)").matcher(title);
        if (match.find()) return Integer.valueOf(match.group(1));
        match = Pattern.compile("(?:\\[(\\d{1,3})(?:v\\d+)?\\]|\\s-\\s(\\d{1,3})(?:\\(\\d{1,3}\\))?(?:v\\d+)?(?=\\s|\\[|\\.|$))", Pattern.CASE_INSENSITIVE).matcher(title);
        if (!match.find()) return null;
        return Integer.valueOf(match.group(1) == null ? match.group(2) : match.group(1));
    }
    private static String childText(Element element, String name) {
        for (Node child = element.getFirstChild(); child != null; child = child.getNextSibling())
            if (child.getNodeType() == Node.ELEMENT_NODE && name.equalsIgnoreCase(child.getNodeName())) return child.getTextContent().strip();
        return null;
    }
    private static String descendantText(Element element, String name) {
        NodeList nodes = element.getElementsByTagName("*");
        for (int i = 0; i < nodes.getLength(); i++) {
            Node node = nodes.item(i);
            String local = node.getLocalName();
            String nodeName = local == null ? node.getNodeName() : local;
            if (name.equalsIgnoreCase(nodeName) || nodeName.endsWith(":" + name)) return node.getTextContent().strip();
        }
        return null;
    }
    private static LocalDate parseDate(String value) {
        if (value == null || value.isBlank()) return null;
        try { return ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toLocalDate(); }
        catch (DateTimeParseException ignored) {
            try { return LocalDate.parse(value, DateTimeFormatter.ISO_DATE_TIME); }
            catch (DateTimeParseException invalid) { return null; }
        }
    }
    private static int integer(JsonNode node, String field) {
        JsonNode value = node.path(field); return value.isIntegralNumber() && value.canConvertToInt() ? value.asInt() : 0;
    }
    private static boolean validAnalysisUrl(String value) {
        try { URI uri = URI.create(value); return ("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))
                && uri.getUserInfo() == null && uri.getFragment() == null && uri.getQuery() != null
                && Set.of("mikanani.me", "mikanime.tv").contains(uri.getHost().toLowerCase(Locale.ROOT)); }
        catch (RuntimeException invalid) { return false; }
    }
    private static boolean exactTitle(String expected, String actual) {
        return expected.replaceAll("[\\p{P}\\p{Z}\\s]", "").equalsIgnoreCase(actual.replaceAll("[\\p{P}\\p{Z}\\s]", ""));
    }
    private static boolean matchesWork(String title, JsonNode candidate) {
        String actual = normalize(title);
        for (String expected : List.of(candidate.path("official_title").asText(""), candidate.path("title_raw").asText(""))) {
            String value = normalize(expected);
            if (codecOnly(value)) continue;
            if (value.length() >= 2 && actual.contains(value)) return true;
        }
        return false;
    }
    private static boolean matchesGroup(String title, JsonNode candidate) {
        String expected = normalize(candidate.path("group_name").asText(""));
        if (expected.isBlank()) return true;
        var match = Pattern.compile("\\[([^]]{1,128})\\]").matcher(title);
        while (match.find()) {
            String actual = normalize(match.group(1));
            if (actual.equals(expected)) return true;
        }
        return false;
    }
    private static String normalize(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT).replaceAll("[\\p{P}\\p{Z}\\s]", "");
    }

    public synchronized ObjectNode replacementCandidate(String reference,long owner) {
        Selection selection=selections.get(reference);
        if (selection==null || selection.owner!=owner || selection.expiresAt.isBefore(Instant.now()))
            throw bad("搜索候选已失效，请重新搜索后选择");
        return resolvedRule(selection);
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
    private final com.google.common.cache.Cache<String, AnimeSeasonPack.Verified> verifiedPacks =
            com.google.common.cache.CacheBuilder.newBuilder().maximumSize(128)
                    .expireAfterWrite(30, TimeUnit.MINUTES).build();

    synchronized AnimeSeasonPack.Verified requirePack(String ref, String hash, Integer tmdb, int season) {
        long owner = auth.requireAdminUser().getId();
        var selection = selections.get(ref);
        var verified = verifiedPacks.getIfPresent(ref + ":" + hash);
        if (selection == null || selection.owner != owner || !selection.expiresAt.isAfter(Instant.now())
                || verified == null || tmdb == null || verified.pack().tmdb() != tmdb
                || verified.pack().season() != season)
            throw bad("合集已过期或与目标季度不符，请重新搜索");
        return verified;
    }

    private record Numbering(int tmdbId, int offset) {}
    private static final class Selection {
        volatile Numbering numbering;
        volatile String expandedFeed;
        final String candidateRef; final long owner; final String site; final ObjectNode rule; final Instant expiresAt; boolean submitted;
        Selection(String candidateRef, long owner, String site, ObjectNode rule, Instant expiresAt) { this.candidateRef = candidateRef; this.owner = owner; this.site = site; this.rule = rule; this.expiresAt = expiresAt; }
    }
    public record Search(List<Candidate> items, int total) {}
    public record Candidate(String id, @JsonProperty("candidate_ref") String candidateRef, String title,
            @JsonProperty("original_title") String originalTitle, String cover, int season, String group,
            String resolution, String subtitle, String source, @JsonProperty("rss_url") String rssUrl, boolean subscribed,
            @JsonProperty("rule_id") Integer ruleId) {}
    public record SubscribeRequest(@JsonProperty("candidate_ref") @jakarta.validation.constraints.NotBlank String candidateRef) {}
    public record BindExistingRequest(@JsonProperty("rule_id") @jakarta.validation.constraints.Positive int ruleId) {}
    public record Subscription(String status, @JsonProperty("rule_id") Integer ruleId, String message) {}

    public record Analysis(List<AnalysisItem> items, Map<String, String> related, List<AnimeSeasonPack> packs) {}
    public record AnalysisRequest(@JsonProperty("candidate_refs") List<String> candidateRefs) {}
    public record AnalysisItem(@JsonProperty("candidate_ref") String candidateRef, boolean recommended,
            @JsonProperty("aired_episode") Integer airedEpisode, @JsonProperty("total_episodes") Integer totalEpisodes,
            Boolean ended, @JsonProperty("published_episode") Integer publishedEpisode,
            @JsonProperty("coverage_count") Integer coverageCount, @JsonProperty("median_bytes") Long medianBytes,
            @JsonProperty("estimated_mbps") BigDecimal estimatedMbps,
            @JsonProperty("median_delay_days") Long medianDelayDays, String reason, List<Sample> samples) {}
    public record Sample(int episode, @JsonProperty("air_date") LocalDate airDate,
                         @JsonProperty("published_date") LocalDate publishedDate, Long bytes,
                         @JsonProperty("delay_days") Long delayDays) {}
    private record Feed(List<FeedItem> items) {}
    private record FeedItem(String title, LocalDate published, Long bytes, String torrent) {}
    private record CachedFeed(Feed feed, Instant expiresAt) {}
    private record Release(int episode, LocalDate airDate, LocalDate published, Long bytes) {}
    private record Schedule(List<Integer> expected, List<Integer> airedEpisodes, Map<Integer, LocalDate> airDates,
                            boolean ended, boolean valid, int tmdbId, int prior) {
        static final Schedule UNKNOWN = new Schedule(List.of(), List.of(), Map.of(), false, false, 0, 0);
    }
}
