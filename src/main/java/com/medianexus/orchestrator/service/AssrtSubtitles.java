package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import com.medianexus.orchestrator.service.SubhdSubtitles.Card;
import com.medianexus.orchestrator.service.SubhdSubtitles.Download;
import com.medianexus.orchestrator.service.SubhdSubtitles.Query;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.time.*;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import static com.medianexus.orchestrator.service.SubhdSubtitles.unavailable;
import static java.nio.charset.StandardCharsets.UTF_8;

@Component
final class AssrtSubtitles {
    private static final String API = "https://api.assrt.net/v1/";
    private static final Pattern SEASON = Pattern.compile("(?i)(?<![a-z0-9])S(\\d{1,2})(?=E|[^a-z0-9]|$)|第([一二三四五六七八九十0-9]+)[季期]");
    private static final Pattern EPISODE = Pattern.compile("(?i)(?<![a-z])(?:E[P]?\\d{1,3}(?!\\d)|第\\d{1,3}集)");
    private static final Pattern YEAR = Pattern.compile("(?<!\\d)(?:19|20)\\d{2}(?!\\d)");
    private static final List<String> VERSION_TAGS = List.of("bluray", "web-dl", "2160p", "1080p", "uhdtv", ".nf.");

    // 只有参与排序的片源标签影响搜索结果，集号和完整文件名仍保留在各自的预览票据里。
    static Query searchKey(Query query) {
        String version = query.version().toLowerCase(Locale.ROOT);
        var tags = VERSION_TAGS.stream().filter(version::contains).toList();
        return new Query(query.title(), query.original(), query.year(), query.season(),
                String.join(" ", tags), query.anime(), query.aliases(), query.keyword());
    }

    private final String encrypted;
    private final SettingsCipher cipher;
    private final ObjectMapper json;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final AssrtWeb web = new AssrtWeb(client);
    private final Deque<Instant> calls = new ArrayDeque<>();
    private Instant blockedUntil = Instant.MIN;

    AssrtSubtitles(@Value("${MEDIANEXUS_ASSRT_TOKEN_ENCRYPTED:}") String encrypted,
                   SettingsCipher cipher, ObjectMapper json) {
        this.encrypted = encrypted;
        this.cipher = cipher;
        this.json = json;
    }

    List<Card> search(Query q) {
        if (!q.keyword().isEmpty()) return lookup(q, q.keyword());
        var terms = new LinkedHashSet<String>();
        if (q.season() < 0 || q.title().length() < 3) terms.add((q.title() + " " + q.year()).strip());
        else if (q.season() > 1 && !q.anime()) terms.add(q.title() + " S%02d".formatted(q.season()));
        for (var title : q.terms()) terms.add(title.length() < 3 ? (title + " " + q.year()).strip() : title);
        if (q.season() == 1 && !q.anime()) terms.add(q.title() + " S01");
        var hits = new LinkedHashMap<String, Card>();
        // 给取包详情保留一次 API 额度，优先查原始片名，再扩展目录别名。
        var deadline = Instant.now().plusSeconds(30);
        for (var term : terms.stream().limit(4).toList()) {
            if (Instant.now().isAfter(deadline)) break;
            try {
                for (var card : lookup(q, term)) hits.putIfAbsent(card.id(), card);
            } catch (BusinessException failure) {
                if (hits.isEmpty() || Thread.currentThread().isInterrupted()) throw failure;
                break;
            }
            if (hits.size() >= 3 || !hits.isEmpty() && (q.season() < 0 || hits.values().stream()
                    .anyMatch(c -> c.episodeCount() > 1))) break;
        }
        return hits.values().stream().limit(12).toList();
    }

    private List<Card> lookup(Query q, String text) {
        String encoded = URLEncoder.encode(text, UTF_8);
        try {
            return rank(q, api("sub/search?filelist=1&q=" + encoded));
        } catch (BusinessException failure) {
            if (failure.getHttpStatus() != HttpStatus.TOO_MANY_REQUESTS
                    && !(failure instanceof SearchUnavailable)) throw failure;
            return rank(q, web.search(encoded));
        }
    }

    private static String normalized(String text) {
        return text.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]", "");
    }

    private static int seasonNumber(String s) {
        if (s.matches("[0-9]+")) return Integer.parseInt(s);
        if (s.length() == 1) return "〇一二三四五六七八九十".indexOf(s);
        int split = s.indexOf('十');
        if (split < 0 || split > 1 || s.length() > split + 2) return -1;
        return (split == 0 ? 1 : seasonNumber(s.substring(0, split))) * 10
                + (s.endsWith("十") ? 0 : seasonNumber(s.substring(split + 1)));
    }

    private static final Pattern LIST_EPISODE = Pattern.compile(
            "(?i)(?:^|S[0-9]{1,2}E|(?<![a-z0-9])(?:EP?|#|第))([0-9]{1,3})(?=集|[._ \\]-]|$)(?![.][0-9]{1,2}\\b|[-~至][0-9])");

    static List<Card> rank(Query q, JsonNode rows) {
        record Match(Card card, int score) {}
        var matches = new ArrayList<Match>();
        for (JsonNode row : rows) {
            String id = row.path("id").asText();
            String lang = row.path("lang").path("desc").asText();
            if (!id.matches("[0-9]{1,10}") || !(lang.contains("简") || lang.contains("繁"))) continue;
            String file = row.path("filename").asText("");
            String nativeName = row.path("native_name").asText("");
            String title = nativeName.isBlank() ? file : nativeName;
            if (title.isBlank()) title = row.path("videoname").asText("");
            String names = title + " " + file + " " + row.path("videoname").asText("");
            StringBuilder all = new StringBuilder(names);
            var files = row.path("filelist");
            for (var f : files) all.append(' ').append(f.path("f").asText());
            String normalized = normalized(all.toString());
            if (q.titles().stream()
                    .map(AssrtSubtitles::normalized).noneMatch(t -> !t.isEmpty() && normalized.contains(t))) continue;
            if (names.matches("(?is).*(幕后花絮|制作纪录片|making[ ._-]+of).*")) continue;
            var seasons = SEASON.matcher(all);
            boolean marked = false, wrong = false;
            while (seasons.find()) {
                marked = true;
                String value = seasons.group(1) == null ? seasons.group(2) : seasons.group(1);
                if (value.length() > 3 || seasonNumber(value) != q.season()) wrong = true;
            }
            if (wrong || (!marked && q.season() >= 0 && q.season() != 1)) continue;
            if (q.season() < 0 && EPISODE.matcher(all).find()) continue;
            var fileNames = new ArrayList<String>();
            for (var f : files) fileNames.add(f.path("f").asText());
            var numbered = NumberedSubtitlePack.episodes(fileNames);
            if (q.season() == 1 && !marked && !q.anime() && !EPISODE.matcher(all).find()
                    && (numbered.isEmpty() || !names.contains("全" + numbered.size() + "集"))) continue;
            if (q.season() <= 1 && !q.year().isBlank() && YEAR.matcher(names).find() && !names.contains(q.year())) continue;
            if (names.matches("(?is).*S\\d{1,2}\\s*[-~至]\\s*S?\\d{1,2}.*")) continue;
            int score = lang.contains("简") ? 5 : 0;
            if (!q.year().isBlank() && names.contains(q.year())) score += 5;
            Set<Integer> episodes = new HashSet<>(numbered.values());
            if (q.season() >= 0) {
                for (var f : files) {
                    String name = f.path("f").asText().replace('\\', '/');
                    name = name.substring(name.lastIndexOf('/') + 1);
                    if (!name.matches("(?i).*[.](ass|srt|vtt|sup)$")) continue;
                    var match = LIST_EPISODE.matcher(name);
                    if (match.find()) {
                        int number = Integer.parseInt(match.group(1));
                        if (number > 0 && !match.find()) episodes.add(number);
                    }
                }
                score += Math.min(30, episodes.size()) + (episodes.size() > 1 ? 35 : 0);
            }
            if (files.isEmpty()) score -= 10;
            if (marked) score += 10;
            String version = q.version().toLowerCase(Locale.ROOT);
            List<String> tags = new ArrayList<>();
            for (String tag : VERSION_TAGS)
                if (all.toString().toLowerCase(Locale.ROOT).contains(tag)) {
                    boolean same = version.contains(tag);
                    if (same) score += 12;
                    tags.add(tag.replace(".", "").toUpperCase(Locale.ROOT) + (same ? " 一致" : ""));
                }
            String summary = lang.replace("简", "简体").replace("繁", "繁体") + " · " + row.path("subtype").asText("")
                    + (files.isEmpty() ? "" : " · 包内 " + files.size() + " 个文件")
                    + (episodes.isEmpty() ? "" : " · 预计 " + episodes.size() + " 集")
                    + (tags.isEmpty() ? "" : " · " + String.join(" / ", tags));
            String revision = row.path("revision").asText("0");
            matches.add(new Match(new Card(id, row.path("webPath").asText(""), title, summary, revision, file, row.path("size").asLong(), episodes.size()), score));
        }
        return matches.stream().sorted(Comparator.comparingInt(Match::score).reversed()).limit(12).map(Match::card).toList();
    }

    // 手动列表允许宽松命中。后台必须有完整片名、正确年份（电影）或明确季度。
    static boolean automaticMatch(Query query, Card card) {
        String names = card.title() + " " + card.filename();
        String text = " " + ReleaseTarget.comparable(names) + " ";
        boolean title = query.titles().stream()
                .map(ReleaseTarget::comparable).filter(t -> t.length() >= 2)
                .anyMatch(t -> text.contains(" " + t + " "));
        if (!title) return false;
        var years = YEAR.matcher(names);
        if (query.season() < 0) {
            if (query.year().isBlank() || !years.find() || !years.group().equals(query.year())) return false;
            while (years.find()) if (!years.group().equals(query.year())) return false;
            return true;
        }
        if (query.season() == 1 && !query.year().isBlank() && years.find() && !names.contains(query.year())) return false;
        var seasons = SEASON.matcher(names);
        if (!seasons.find()) return false;
        do {
            String number = seasons.group(1) == null ? seasons.group(2) : seasons.group(1);
            if (number.length() > 3 || seasonNumber(number) != query.season()) return false;
        } while (seasons.find());
        return true;
    }

    Download download(Card card, long limit) {
        if (!card.name().isEmpty() || (card.id().length() >= 4 && !card.filename().isBlank())) {
            if (card.size() > limit) throw unavailable("伪射手字幕包超过大小限制");
            String path = card.name();
            if (path.isEmpty()) {
                try { path = web.detailPath(card.id(), card.filename()); }
                catch (BusinessException unavailable) {
                    if (Thread.currentThread().isInterrupted()) throw unavailable;
                    // 只允许在尚未触发取包前改查 API，仍由 API 校验原修订号。
                    return apiDownload(card, limit);
                }
            }
            return fetch(card, limit, card.filename().replace('/', '_'), card.size(), web.file(card.id(), path));
        }
        return apiDownload(card, limit);
    }

    private Download apiDownload(Card card, long limit) {
        var row = api("sub/detail?id=" + card.id()).path(0);
        if (!card.id().equals(row.path("id").asText()) || !card.revision().equals(row.path("revision").asText("0")))
            throw unavailable("伪射手条目已变化，请重新搜索");
        String filename = row.path("filename").asText("");
        long size = row.path("size").asLong();
        if (filename.isBlank() || size > limit) throw unavailable("伪射手文件名缺失或字幕包超过大小限制");
        URI url;
        try { url = URI.create(row.path("url").asText()); }
        catch (IllegalArgumentException e) { throw unavailable("伪射手未返回有效文件地址"); }
        return fetch(card, limit, filename, size, url);
    }

    private Download fetch(Card card, long limit, String filename, long size, URI url) {
        if (url.getHost() == null || !url.getHost().matches("file[0-9]+\\.assrt\\.net") || url.getPort() != -1
                || url.getUserInfo() != null || !("https".equals(url.getScheme()) || "http".equals(url.getScheme()))
                || url.getPath().contains("/../") || url.getPath().contains("/./") || !url.getPath().startsWith("/download/" + card.id() + "/"))
            throw unavailable("伪射手未返回受支持的文件地址");
        // 文件服务返回短期签名地址，凭据只发往 HTTPS API，文件请求不携带授权头或跟随跳转。
        byte[] bytes = get(HttpRequest.newBuilder(url), limit, false);
        if (size > 0 && bytes.length != size) throw unavailable("伪射手字幕包大小与详情不符");
        return new Download(filename, bytes);
    }

    synchronized void reserve(Instant now) {
        while (!calls.isEmpty() && !calls.peekFirst().plusSeconds(60).isAfter(now)) calls.removeFirst();
        if (calls.size() >= 5 || blockedUntil.isAfter(now)) throw limited();
        calls.addLast(now);
    }

    private BusinessException limited() {
        return new BusinessException(ErrorCode.BAD_GATEWAY, "伪射手每分钟 5 次请求额度已用完，请稍后重试", HttpStatus.TOO_MANY_REQUESTS);
    }

    private synchronized void throttle() {
        blockedUntil = Instant.now().plusSeconds(60);
        throw limited();
    }

    private static final class SearchUnavailable extends BusinessException {
        SearchUnavailable() { super(ErrorCode.BAD_GATEWAY, "伪射手接口暂时不可用", HttpStatus.BAD_GATEWAY); }
    }

    private JsonNode api(String path) {
        if (encrypted.isBlank()) throw unavailable("伪射手尚未配置");
        String token = cipher.decrypt("subtitles.assrt.token", encrypted);
        reserve(Instant.now());
        var request = HttpRequest.newBuilder(URI.create(API + path)).header("Authorization", "Bearer " + token);
        try {
            JsonNode result = json.readTree(get(request, 2 * 1024 * 1024, true));
            if (result == null) throw unavailable("伪射手返回空响应");
            int code = result.path("status").asInt(-1);
            if (code == 30900) throttle();
            if (code == 20001) throw unavailable("伪射手授权失效，请联系管理员");
            if (code == 30002 || code == 30300 || code == 30000 || code == 30001) throw new SearchUnavailable();
            if (code != 0) throw unavailable("伪射手接口暂时不可用");
            return result.path("sub").path("subs");
        } catch (IOException e) { throw unavailable("伪射手返回的内容无法读取"); }
    }

    private byte[] get(HttpRequest.Builder builder, long limit, boolean api) {
        var request = builder.version(HttpClient.Version.HTTP_1_1).timeout(Duration.ofSeconds(18))
                .header("User-Agent", "MediaNexus/1.0 (personal subtitle library)").build();
        try {
            var reply = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (var body = reply.body()) {
                if (reply.statusCode() == 429) throttle();
                if (reply.statusCode() != 200 && !(api && reply.statusCode() == 400))
                    throw unavailable("伪射手" + (api ? "接口" : "下载") + "暂不可用（HTTP " + reply.statusCode() + "）");
                if (reply.headers().firstValueAsLong("Content-Length").orElse(0) > limit) throw unavailable("伪射手返回内容超过大小限制");
                byte[] bytes = body.readNBytes(Math.toIntExact(limit + 1));
                if (bytes.length == 0 || bytes.length > limit) throw unavailable("伪射手返回内容为空或过大");
                return bytes;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable("伪射手请求已中断");
        } catch (IOException e) { throw unavailable("伪射手连接失败或超时"); }
    }
}
