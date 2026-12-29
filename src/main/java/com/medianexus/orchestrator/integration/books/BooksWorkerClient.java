package com.medianexus.orchestrator.integration.books;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import com.medianexus.orchestrator.config.BooksProperties;
import com.medianexus.orchestrator.dto.books.BooksTask.Source;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.Set;

@Component
public class BooksWorkerClient {
    private static final Map<String, Set<String>> ACTIONS = Map.of(
            "manga", Set.of("status", "search", "cover", "volumes", "validate", "download", "receipt", "redownloadStatus", "redownload",
                    "onlineSources", "onlineSearch", "onlineCover", "onlineInspect", "onlineSubscribe"),
            "novels", Set.of("status", "search", "cover", "validate", "download", "receipt", "redownload"),
            "quark", Set.of("status", "browse", "validate", "download", "receipt", "redownload"),
            "inspection", Set.of("status", "inspect", "publish", "refresh", "detail", "receipt"));
    private static final Set<String> STAGES = Set.of("download", "redownload", "inspect", "publish", "refresh");
    private final BooksProperties settings;
    private final ObjectMapper json;
    private final HttpClient http;

    public BooksWorkerClient(BooksProperties settings, ObjectMapper json) {
        this.settings = settings;
        this.json = json;
        http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(settings.querySeconds()))
                .version(HttpClient.Version.HTTP_1_1).proxy(ProxySelector.of(null))
                .followRedirects(HttpClient.Redirect.NEVER).build();
    }

    public boolean enabled() { return settings.enabled() && settings.configured(); }

    public Set<Source> enabledSources() { return enabled() ? settings.sources() : Set.of(); }

    public boolean sourceEnabled(Source source) { return settings.sourceEnabled(source); }

    public long stageLeaseMs() { return (settings.stageSeconds() + settings.querySeconds() + 10) * 1000L; }

    public void requireEnabled() {
        if (!enabled()) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "书库功能未启用", HttpStatus.FORBIDDEN);
        }
    }

    public void requireSource(Source source) {
        if (!sourceEnabled(source)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "该书库来源未启用", HttpStatus.FORBIDDEN);
        }
    }

    public <T> T call(String module, String action, Map<String, Object> payload, Class<T> responseType) {
        if (!ACTIONS.getOrDefault(module, Set.of()).contains(action)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "不支持的书库操作");
        }
        if (!settings.configured()) throw unavailable();
        try {
            var endpoint = URI.create("http://" + settings.workerHost() + ":" + settings.workerPort() + "/execute");
            var request = HttpRequest.newBuilder(endpoint)
                    .timeout(Duration.ofSeconds(STAGES.contains(action) ? settings.stageSeconds() : settings.querySeconds()))
                    .header("Authorization", "Bearer " + settings.workerToken())
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(Map.of(
                            "module", module, "action", action, "payload", payload)))).build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200) throw unavailable();
            T value = json.readValue(response.body(), responseType);
            if (value == null) throw unavailable();
            return value;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (IOException | IllegalArgumentException failure) {
            throw unavailable();
        }
    }

    private static BusinessException unavailable() {
        return new BusinessException(ErrorCode.SERVICE_UNAVAILABLE, "书库服务暂不可用，请检查来源状态", HttpStatus.SERVICE_UNAVAILABLE);
    }
}
