package com.medianexus.orchestrator.integration.autobangumi;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.config.AutoBangumiProperties;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/** Native AutoBangumi 4 API. Never retries writes or follows credential-bearing redirects. */
@Component
public class AutoBangumiClient {
    private static final int MAX_BYTES = 2 * 1024 * 1024;
    private final AutoBangumiProperties properties;
    private final ObjectMapper json;
    public AutoBangumiClient(AutoBangumiProperties properties, ObjectMapper json) {
        this.properties = properties;
        this.json = json;
    }

    public List<String> providers() {
        JsonNode payload = read("search/provider");
        if (!payload.isArray()) throw new ApiFailure("INVALID_PROVIDERS");
        var result = new ArrayList<String>();
        for (JsonNode item : payload) {
            if (!item.isTextual() || !item.asText().matches("[a-zA-Z0-9_-]{1,64}")) throw new ApiFailure("INVALID_PROVIDER");
            result.add(item.asText());
        }
        return List.copyOf(result);
    }

    public List<JsonNode> search(String term, String site) {
        var response = exchange("GET", "search/bangumi?site=" + encode(site) + "&keywords=" + encode(term), null);
        if (!response.headers().firstValue("Content-Type").orElse("").toLowerCase().startsWith("text/event-stream"))
            throw new ApiFailure("INVALID_SEARCH_CONTENT_TYPE");
        var result = new ArrayList<JsonNode>();
        StringBuilder event = new StringBuilder();
        String body = new String(response.body(), StandardCharsets.UTF_8).replace("\r\n", "\n");
        for (String line : (body + "\n\n").split("\n", -1)) {
            if (line.isEmpty()) {
                if (!event.isEmpty()) {
                    JsonNode candidate = parse(event.toString());
                    if (!candidate.isObject()) throw new ApiFailure("INVALID_SEARCH_EVENT");
                    result.add(candidate);
                    if (result.size() > 100) throw new ApiFailure("SEARCH_LIMIT");
                    event.setLength(0);
                }
            } else if (line.startsWith("data:")) {
                if (!event.isEmpty()) event.append('\n');
                String value = line.substring(5);
                event.append(value.startsWith(" ") ? value.substring(1) : value);
            }
        }
        return List.copyOf(result);
    }

    public JsonNode rules() {
        JsonNode payload = read("bangumi/get/all");
        if (!payload.isArray()) throw new ApiFailure("INVALID_RULES");
        return payload;
    }

    public JsonNode downloaderInstances() { return read("downloader/instances"); }

    /** Native subscribe creates the rule/feed and attempts current releases immediately. */
    public void subscribe(JsonNode rule, String site) {
        var rss = Map.of("url", rule.path("rss_link").asText(), "parser", site, "aggregate", false,
                "downloader_id", rule.path("downloader_id").asText());
        exchange("POST", "rss/subscribe", json.valueToTree(Map.of("data", rule, "rss", rss)));
    }

    public JsonNode read(String route) { return parse(new String(exchange("GET", route, null).body(), StandardCharsets.UTF_8)); }

    public JsonNode applyMappingReview(int id, JsonNode payload) {
        return parse(new String(exchange("POST", "plugins/medianexus-bridge/rules/" + id + "/review", payload).body(),
                StandardCharsets.UTF_8));
    }

    public JsonNode applyRuleState(int ruleId, JsonNode payload) {
        return parse(new String(exchange("POST", "plugins/medianexus-bridge/rules/" + ruleId + "/state", payload).body(),
                StandardCharsets.UTF_8));
    }

    public JsonNode previewResources(int ruleId, JsonNode replacement, java.util.List<Integer> episodes) {
        String query = episodes.stream().map(String::valueOf).collect(java.util.stream.Collectors.joining(","));
        String route = "plugins/medianexus-bridge/rules/" + ruleId + "/resources?episodes=" + query;
        return parse(new String(exchange("POST", route, replacement).body(), StandardCharsets.UTF_8));
    }

    public JsonNode applyRssChange(int ruleId,JsonNode payload) {
        // 预览选择仅用于本站再次核对资源，宿主只接收原子换源契约。
        var request = (com.fasterxml.jackson.databind.node.ObjectNode) payload.deepCopy();
        request.remove("approved");
        return parse(new String(exchange("POST", "plugins/medianexus-bridge/rules/" + ruleId + "/rss", request).body(),
                StandardCharsets.UTF_8));
    }
    public JsonNode rssOperation(String operationId) {
        try { return read("plugins/medianexus-bridge/operations/"+java.util.UUID.fromString(operationId)); }
        catch(ApiFailure failure) { if ("AutoBangumi HTTP_404".equals(failure.getMessage())) return null; throw failure; }
    }

    private HttpResponse<byte[]> exchange(String method, String route, JsonNode payload) {
        if (!StringUtils.hasText(properties.getBaseUrl()) || !StringUtils.hasText(properties.getApiToken()))
            throw new ApiFailure("NOT_CONFIGURED");
        try {
            URI base = URI.create(properties.getBaseUrl().trim().replaceAll("/+$", ""));
            if (!("http".equals(base.getScheme()) || "https".equals(base.getScheme()))
                    || base.getHost() == null || base.getUserInfo() != null || base.getQuery() != null || base.getFragment() != null)
                throw new ApiFailure("INVALID_ORIGIN");
            String root = base.toString();
            if (!root.endsWith("/api/v1")) root += "/api/v1";
            var request = HttpRequest.newBuilder(URI.create(root + "/" + route))
                    .timeout(properties.getTimeout()).header("Authorization", "Bearer " + properties.getApiToken().trim())
                    .header("Accept", "application/json, text/event-stream");
            if (payload == null) request.GET();
            else request.header("Content-Type", "application/json").method(method,
                    HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(payload)));
            var client = HttpClient.newBuilder().connectTimeout(properties.getTimeout())
                    .followRedirects(HttpClient.Redirect.NEVER).build();
            var response = client.send(request.build(), ignored -> new BoundedBody());
            if (response.statusCode() < 200 || response.statusCode() >= 300)
                throw new ApiFailure("HTTP_" + response.statusCode());
            return response;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new ApiFailure("INTERRUPTED");
        } catch (ApiFailure failure) { throw failure; }
        catch (Exception failure) { throw new ApiFailure("TRANSPORT_OR_FORMAT"); }
    }

    private JsonNode parse(String raw) {
        try {
            JsonNode value = json.readTree(raw);
            if (value == null) throw new ApiFailure("EMPTY_RESPONSE");
            return value;
        } catch (ApiFailure failure) { throw failure; }
        catch (Exception failure) { throw new ApiFailure("INVALID_JSON"); }
    }
    private String encode(String value) { return URLEncoder.encode(value, StandardCharsets.UTF_8); }

    /** Fixed diagnostic category only; never includes URLs, credentials or upstream response bodies. */
    public static class ApiFailure extends RuntimeException {
        public ApiFailure(String category) { super("AutoBangumi " + category); }
    }

    private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private Flow.Subscription subscription;
        public CompletionStage<byte[]> getBody() { return result; }
        public void onSubscribe(Flow.Subscription value) { subscription = value; value.request(1); }
        public void onNext(List<ByteBuffer> buffers) {
            for (var buffer : buffers) {
                if (buffer.remaining() > MAX_BYTES - bytes.size()) {
                    subscription.cancel(); result.completeExceptionally(new ApiFailure("RESPONSE_LIMIT")); return;
                }
                byte[] chunk = new byte[buffer.remaining()]; buffer.get(chunk); bytes.writeBytes(chunk);
            }
            subscription.request(1);
        }
        public void onError(Throwable failure) { result.completeExceptionally(failure); }
        public void onComplete() { result.complete(bytes.toByteArray()); }
    }
}
