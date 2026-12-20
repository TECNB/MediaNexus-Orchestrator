package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import com.medianexus.orchestrator.config.SubtitleUploadProperties;
import com.medianexus.orchestrator.dto.subtitle.LocalSubtitles.Preview;
import io.swagger.v3.oas.annotations.media.Schema;
import java.io.*;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.*;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import static com.medianexus.orchestrator.service.LocalSubtitleFiles.conflict;

@Service
public class SubhdSubtitles {
    @Schema(description = "定向补充来源，id 仅用于当前账号和所选视频的临时预览")
    public record Source(String id, String title, String summary) {}
    private record Scope(Long owner, String type, String work, String video) {}
    record Query(String title, String original, String year, int season, String version, boolean anime,
                 List<String> aliases, String keyword) {
        Query(String title, String original, String year, int season, String version, boolean anime) {
            this(title, original, year, season, version, anime, List.of(), "");
        }

        @com.fasterxml.jackson.annotation.JsonProperty("terms")
        List<String> terms() {
            if (!keyword.isEmpty()) return List.of(keyword);
            var terms = new LinkedHashSet<String>();
            terms.add(title);
            aliases.stream().filter(Query::chinese).findFirst().ifPresent(terms::add);
            if (!original.isBlank()) terms.add(original);
            aliases.stream().filter(n -> n.matches("[A-Za-z].*")).findFirst().ifPresent(terms::add);
            terms.addAll(aliases);
            return terms.stream().limit(6).toList();
        }

        private static boolean chinese(String name) {
            return name.codePoints().anyMatch(c -> Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN);
        }

        List<String> titles() {
            var names = new LinkedHashSet<String>();
            names.add(title);
            for (String name : aliases) if (chinese(name))
                names.add(name);
            names.add(original);
            names.addAll(aliases);
            names.add(keyword);
            names.removeIf(String::isBlank);
            return List.copyOf(names);
        }
    }
    record Card(String id, String name, String title, String summary, String revision, String filename, long size, int episodeCount) {
        String fallbackLanguage() {
            if (summary.matches(".*(英|日语|韩语|双语|雙語|多语).*")) return "und";
            if (summary.contains("简体") && !summary.contains("繁体")) return "zh-CN";
            if (summary.contains("繁体") && !summary.contains("简体")) return "zh-TW";
            return "und";
        }

        Card(String id, String name, String title, String summary, String revision) {
            this(id, name, title, summary, revision, "", 0, 0);
        }
    }
    private record Ticket(Scope scope, Query query, Card card, Instant expires, boolean assrt) {}
    private record Search(Long owner, Query query) {}
    private record PackageKey(Long owner, boolean assrt, String id, String revision) {}
    private final SubtitleCache<Search, List<Card>> searches = new SubtitleCache<>(Duration.ofMinutes(5), 128, cards -> cards.isEmpty() ? 0 : 1);
    private final SubtitleCache<PackageKey, Download> packages = new SubtitleCache<>(Duration.ofHours(1), 64L << 20, Download::getSize);
    private final AssrtSubtitles assrt;

    private final Map<String, Ticket> tickets = new LinkedHashMap<>();
    private final ReentrantLock browser = new ReentrantLock();
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();
    private final URI endpoint;
    private final ObjectMapper json;
    private final AuthService auth;
    private final SubtitleLibrary library;
    private final LocalSubtitleImport subtitles;
    private final SubtitleUploadProperties limits;

    public SubhdSubtitles(@Value("${medianexus.subhd-browser}") URI endpoint, ObjectMapper json, AuthService auth,
            SubtitleLibrary library, LocalSubtitleImport subtitles, SubtitleUploadProperties limits, AssrtSubtitles assrt) {
        this.assrt = assrt;
        this.endpoint = endpoint;
        this.json = json;
        this.auth = auth;
        this.library = library;
        this.subtitles = subtitles;
        this.limits = limits;
    }

    public List<Source> search(String type, String work, String video, boolean primary) throws IOException {
        return search(type, work, video, primary, "");
    }

    public List<Source> search(String type, String work, String video, boolean primary, String keyword) throws IOException {
        Scope scope = new Scope(auth.requireCurrentUser().getId(), type, work, video);
        var selected = subtitles.list(type, work).stream().filter(v -> v.id().equals(video)).findFirst()
                .orElseThrow(() -> conflict("视频已变化，请刷新后重试"));
        var item = library.work(type, work);
        int season = "movies".equals(type) ? -1 : selected.season();
        Query query = new Query(item.title(), item.original(), item.year(), season, selected.name(), "anime".equals(type),
                library.aliases(item, season), keyword.strip());
        List<Card> cards;
        if (primary) {
            cards = primaryCards(scope.owner(), query);
        } else {
            var reply = request("/search", query, 256 * 1024);
            try {
                cards = Arrays.asList(json.readValue(reply.body(), Card[].class));
            } catch (IOException malformed) {
                throw unavailable("SubHD 搜索结果无法读取，请稍后重试");
            }
        }
        List<Source> sources = new ArrayList<>();
        synchronized (tickets) {
            Instant now = Instant.now();
            tickets.values().removeIf(t -> !t.expires().isAfter(now));
            for (Card card : cards) {
                if (tickets.size() >= 2048) tickets.remove(tickets.keySet().iterator().next());
                String id = UUID.randomUUID().toString();
                tickets.put(id, new Ticket(scope, query, card, now.plusSeconds(1800), primary));
                sources.add(new Source(id, card.title(), card.summary()));
            }
        }
        return sources;
    }

    List<Card> primaryCards(Long owner, Query query) {
        return searches.get(new Search(owner, AssrtSubtitles.searchKey(query)), () -> assrt.search(query));
    }

    Download primaryPackage(Long owner, Card card) {
        long limit = limits.snapshot().getMaxUploadSize().toBytes();
        return packages.get(new PackageKey(owner, true, card.id(), card.revision()), () -> assrt.download(card, limit));
    }

    public Preview preview(String type, String work, String video, String id, boolean primary, boolean automatic) throws IOException {
        var scope = new Scope(auth.requireCurrentUser().getId(), type, work, video);
        Ticket ticket;
        synchronized (tickets) { ticket = tickets.get(id); }
        if (ticket == null || ticket.assrt() != primary || !scope.equals(ticket.scope()) || !ticket.expires().isAfter(Instant.now()))
            throw conflict("字幕来源已失效，请重新搜索");
        var query = ticket.query();
        var item = library.work(type, work);
        if (!query.title().equals(item.title()) || !query.year().equals(item.year()))
            throw conflict("作品已变化，请重新搜索");
        var card = ticket.card();
        var key = new PackageKey(scope.owner(), primary, card.id(), card.revision());
        if (!primary && automatic) throw conflict("SubHD 需手动点击下载并预览");
        var file = primary ? primaryPackage(scope.owner(), card) : packages.get(key, () -> download(query, card, limits.snapshot().getMaxUploadSize().toBytes()));
        try {
            return subtitles.preview(type, work, video, "", card.fallbackLanguage(), List.of(file));
        } catch (SubtitleArchiveExtractor.DisabledFormat unsupported) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, unsupported.getMessage(), HttpStatus.UNSUPPORTED_MEDIA_TYPE);
        }
    }

    private Download download(Query query, Card card, long limit) {
        if (!browser.tryLock()) throw conflict("SubHD 浏览器正在处理另一项请求，请稍后重试");
        try {
            var reply = request("/download", Map.of("id", card.id(), "name", card.name(),
                    "year", query.year(), "season", query.season()), limit);
            String encoded = reply.headers().firstValue("X-Subtitle-Name")
                    .orElseThrow(() -> unavailable("SubHD 未返回字幕文件名"));
            return new Download(URLDecoder.decode(encoded, StandardCharsets.UTF_8), reply.body());
        } finally { browser.unlock(); }
    }

    private HttpResponse<byte[]> request(String path, Object payload, long limit) {
        if (!browser.tryLock()) throw conflict("SubHD 浏览器正在处理另一项请求，请稍后重试");
        try {
            var request = HttpRequest.newBuilder(endpoint.resolve(path)).timeout(Duration.ofSeconds(48))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(payload))).build();
            var response = client.send(request, headers -> {
                long size = headers.headers().firstValueAsLong("Content-Length").orElse(-1);
                if (size < 1 || size > limit) return HttpResponse.BodySubscribers.replacing((byte[]) null);
                return HttpResponse.BodySubscribers.ofByteArray();
            });
            if (response.body() == null) throw unavailable("SubHD 返回的文件为空或超过大小限制");
            if (response.statusCode() != 200) {
                throw unavailable(switch (new String(response.body(), StandardCharsets.UTF_8)) {
                    case "DAILY" -> "SubHD 今日下载次数已达上限，请明天再试";
                    case "VERIFY" -> "SubHD 需要微信验证，请管理员在服务器浏览器完成验证后重试";
                    case "MISMATCH" -> "SubHD 详情与当前作品或年份不符，请换一个来源";
                    case "SIZE" -> "字幕包超过大小限制，请换一个来源";
                    default -> "SubHD 页面或下载暂时不可用，请稍后重试或换一个来源";
                });
            }
            return response;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable("SubHD 请求已中断，请重试");
        } catch (IOException e) {
            throw unavailable("无法连接 SubHD 浏览器或请求超时，请稍后重试");
        } finally {
            browser.unlock();
        }
    }

    static BusinessException unavailable(String message) {
        return new BusinessException(ErrorCode.BAD_GATEWAY, message, HttpStatus.BAD_GATEWAY);
    }

    record Download(String filename, byte[] bytes) implements MultipartFile {
        public String getName() { return "file"; }
        public String getOriginalFilename() { return filename; }
        public String getContentType() { return "application/octet-stream"; }
        public boolean isEmpty() { return bytes.length == 0; }
        public long getSize() { return bytes.length; }
        public byte[] getBytes() { return bytes; }
        public InputStream getInputStream() { return new ByteArrayInputStream(bytes); }
        public void transferTo(File file) throws IOException { Files.write(file.toPath(), bytes); }
    }
}
