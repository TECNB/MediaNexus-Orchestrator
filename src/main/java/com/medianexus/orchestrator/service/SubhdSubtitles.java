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
    private record Query(String title, String original, String year, int season, String version) {}
    private record Card(String id, String name, String title, String summary) {}
    private record Ticket(Scope scope, Query query, Card card, Instant expires) {}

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
            SubtitleLibrary library, LocalSubtitleImport subtitles, SubtitleUploadProperties limits) {
        this.endpoint = endpoint;
        this.json = json;
        this.auth = auth;
        this.library = library;
        this.subtitles = subtitles;
        this.limits = limits;
    }

    public List<Source> search(String type, String work, String video) throws IOException {
        Scope scope = new Scope(auth.requireCurrentUser().getId(), type, work, video);
        var selected = subtitles.list(type, work).stream().filter(v -> v.id().equals(video)).findFirst()
                .orElseThrow(() -> conflict("视频已变化，请刷新后重试"));
        var item = library.work(type, work);
        Query query = new Query(item.title(), item.original(), item.year(),
                "movies".equals(type) ? -1 : selected.season(), selected.name());
        var reply = request("/search", query, 256 * 1024);
        Card[] cards;
        try {
            cards = json.readValue(reply.body(), Card[].class);
        } catch (IOException malformed) {
            throw unavailable("SubHD 搜索结果无法读取，请稍后重试");
        }
        List<Source> sources = new ArrayList<>();
        synchronized (tickets) {
            Instant now = Instant.now();
            tickets.values().removeIf(t -> !t.expires().isAfter(now));
            for (Card card : cards) {
                if (tickets.size() >= 2048) tickets.remove(tickets.keySet().iterator().next());
                String id = UUID.randomUUID().toString();
                tickets.put(id, new Ticket(scope, query, card, now.plusSeconds(1800)));
                sources.add(new Source(id, card.title(), card.summary()));
            }
        }
        return sources;
    }

    public Preview preview(String type, String work, String video, String id) throws IOException {
        var scope = new Scope(auth.requireCurrentUser().getId(), type, work, video);
        Ticket ticket;
        synchronized (tickets) { ticket = tickets.get(id); }
        if (ticket == null || !scope.equals(ticket.scope()) || !ticket.expires().isAfter(Instant.now()))
            throw conflict("字幕来源已失效，请重新搜索");
        var query = ticket.query();
        var item = library.work(type, work);
        if (!query.title().equals(item.title()) || !query.year().equals(item.year()))
            throw conflict("作品已变化，请重新搜索");
        var card = ticket.card();
        var reply = request("/download", Map.of("id", card.id(), "name", card.name(),
                "year", query.year(), "season", query.season()), limits.snapshot().getMaxUploadSize().toBytes());
        String encoded = reply.headers().firstValue("X-Subtitle-Name")
                .orElseThrow(() -> unavailable("SubHD 未返回字幕文件名"));
        var file = new Download(URLDecoder.decode(encoded, StandardCharsets.UTF_8), reply.body());
        String language = card.summary().contains("简体") && !card.summary().matches(".*(繁体|英语|日语|韩语).*")
                ? "zh-CN" : card.summary().contains("繁体") && !card.summary().matches(".*(简体|英语|日语|韩语).*") ? "zh-TW" : "und";
        try {
            return subtitles.preview(type, work, video, "", language, List.of(file));
        } catch (SubtitleArchiveExtractor.DisabledFormat unsupported) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, unsupported.getMessage(), HttpStatus.UNSUPPORTED_MEDIA_TYPE);
        }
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

    private static BusinessException unavailable(String message) {
        return new BusinessException(ErrorCode.BAD_GATEWAY, message, HttpStatus.BAD_GATEWAY);
    }

    private record Download(String filename, byte[] bytes) implements MultipartFile {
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
