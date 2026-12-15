package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.*;
import java.time.Duration;
import java.util.regex.Pattern;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import static com.medianexus.orchestrator.service.SubhdSubtitles.unavailable;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 仅解析公开页面的静态入口，不运行 JS，不将 API 凭据带到网页和文件站。 */
final class AssrtWeb {
    private static final URI ROOT = URI.create("https://assrt.net/");
    private static final Pattern LINK = Pattern.compile("/download/([0-9]{4,10})/([^/?#]+)");
    private static final Pattern CLICK = Pattern.compile("\\s*(?:javascript:)?location\\.href='([^']+)';\\s*return false;?\\s*");
    private final HttpClient client;

    AssrtWeb(HttpClient client) { this.client = client; }

    ArrayNode search(String encoded) {
        var response = request(ROOT.resolve("/sub/?searchword=" + encoded));
        if (response.status == 302) {
            var path = response.location.getPath();
            if (!path.matches("/xml/sub/[0-9]+/[0-9]+\\.xml")) throw unavailable("伪射手网页需要手动确认");
            response = request(response.location);
        }
        if (response.status != 200) throw unavailable("伪射手网页搜索失败");
        return parse(response.html);
    }

    static ArrayNode parse(String html) {
        var doc = Jsoup.parse(html);
        var rows = JsonNodeFactory.instance.arrayNode();
        for (var item : doc.select(".subitem")) {
            var title = item.selectFirst("a.introtitle");
            var button = item.selectFirst("a#downsubbtn");
            if (title == null || button == null) continue;
            String language = (item.selectFirst("#sublangchs") != null ? "简" : "")
                    + (item.selectFirst("#sublangcht") != null ? "繁" : "");
            add(rows, button, title.text(), item.select("#meta_top b").text(), language);
        }
        var button = doc.selectFirst("a#btn_download");
        if (button != null && rows.isEmpty()) {
            String lang = doc.select(".subdes_th:contains(字幕语种) + .subdes_td").text();
            add(rows, button, doc.select("h1").text(), "", lang);
        }
        return rows;
    }

    private static void add(ArrayNode rows, Element button, String title, String version, String language) {
        String href = button.attr("href");
        var click = CLICK.matcher(button.attr("onclick"));
        if (href.equals("#") && click.matches()) href = click.group(1);
        var match = LINK.matcher(href);
        if (!match.matches()) return;
        String filename;
        try { filename = URLDecoder.decode(match.group(2), UTF_8); }
        catch (IllegalArgumentException invalid) { return; }
        if (unsafe(filename) || !href.matches("[a-zA-Z0-9%/._~!$&'()*+,;=:@-]+")) return;
        var row = rows.addObject().put("id", match.group(1)).put("filename", filename)
                .put("native_name", title).put("videoname", version).put("webPath", href)
                .put("revision", "web:" + filename);
        row.putObject("lang").put("desc", language);
    }

    private static boolean unsafe(String name) {
        return name.contains("\\") || name.contains("%") || name.chars().anyMatch(Character::isISOControl)
                || java.util.Arrays.stream(name.split("/", -1)).anyMatch(p -> p.isBlank() || p.equals("..") || p.equals("."));
    }

    String detailPath(String id, String expected) {
        var page = request(ROOT.resolve("/xml/sub/" + id.substring(0, id.length()-3) + "/" + id + ".xml"));
        if (page.status != 200) throw unavailable("伪射手详情不可用");
        var rows = parse(page.html);
        if (rows.size() != 1 || !id.equals(rows.get(0).path("id").asText())
                || !expected.equals(rows.get(0).path("filename").asText()))
            throw unavailable("伪射手条目已变化，请重新搜索");
        return rows.get(0).path("webPath").asText();
    }

    URI file(String id, String href) {
        var match = LINK.matcher(href);
        if (!match.matches() || !match.group(1).equals(id) || unsafe(URLDecoder.decode(match.group(2), UTF_8)))
            throw unavailable("伪射手下载入口无效");
        var response = request(ROOT.resolve(href));
        if (response.status != 302) throw unavailable("伪射手未返回下载入口");
        return response.location;
    }

    private record Page(int status, URI location, String html) {}

    private Page request(URI uri) {
        try {
            var req = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(12))
                    .header("User-Agent", "MediaNexus/1.0 (personal subtitle library)").build();
            var res = client.send(req, HttpResponse.BodyHandlers.ofInputStream());
            try (var body = res.body()) {
                if (res.statusCode() == 302) {
                    var to = ROOT.resolve(res.headers().firstValue("Location").orElseThrow());
                    if (!uri.getPath().startsWith("/download/") && (!"https".equals(to.getScheme())
                            || !"assrt.net".equals(to.getRawAuthority()) || to.getRawQuery() != null))
                        throw unavailable("伪射手页面跳转无效");
                    return new Page(302, to, "");
                }
                if (res.statusCode() != 200) throw unavailable("伪射手网页暂不可用");
                byte[] data = body.readNBytes(2097153);
                if (data.length > 2097152) throw unavailable("伪射手网页过大");
                return new Page(200, null, new String(data, UTF_8));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable("伪射手网页请求已中断");
        } catch (IOException | IllegalArgumentException | java.util.NoSuchElementException e) {
            throw unavailable("伪射手网页暂不可用");
        }
    }
}
