package com.medianexus.orchestrator.integration.autobangumi;

import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.config.AutoBangumiProperties;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class AutoBangumiClientTest {
    @Test void nativeBearerSseAndWriteEnvelopeUseSameApiOrigin() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var posts = new AtomicInteger(); var json = new ObjectMapper();
        server.createContext("/api/v1/", exchange -> {
            try {
                assertThat(exchange.getRequestHeaders().getFirst("Authorization")).isEqualTo("Bearer synthetic");
                String path = exchange.getRequestURI().getPath();
                String body;
                if (path.endsWith("search/provider")) body = "[\"mikan\"]";
                else if (path.endsWith("search/bangumi")) {
                    assertThat(exchange.getRequestURI().getQuery()).contains("keywords=暗部");
                    exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                    body = ": keepalive\r\n\r\ndata: {\"official_title\":\"暗部\",\"season\":1}\r\n\r\n";
                } else if (path.endsWith("plugins/medianexus-bridge/rules/12/state")) {
                    assertThat(exchange.getRequestMethod()).isEqualTo("POST");
                    assertThat(json.readTree(exchange.getRequestBody()).get("enabled").booleanValue()).isFalse();
                    body = "{\"status\":\"APPLIED\"}";
                } else if (path.endsWith("rss/subscribe")) {
                    posts.incrementAndGet();
                    var request = json.readTree(exchange.getRequestBody());
                    assertThat(request.path("data").path("rss_link").asText()).isEqualTo("https://example.org/rss");
                    assertThat(request.path("rss").path("parser").asText()).isEqualTo("mikan");
                    body = "{\"msg_en\":\"Subscribed\",\"msg_zh\":\"已订阅\"}";
                } else { exchange.sendResponseHeaders(302, -1); return; }
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, bytes.length); exchange.getResponseBody().write(bytes);
            } finally { exchange.close(); }
        });
        server.start();
        try {
            var p = new AutoBangumiProperties(); p.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
            p.setApiToken("synthetic"); p.setTimeout(Duration.ofSeconds(3));
            var client = new AutoBangumiClient(p, json);
            assertThat(client.providers()).containsExactly("mikan");
            assertThat(client.search("暗部", "mikan")).hasSize(1);
            client.subscribe(json.readTree("{\"rss_link\":\"https://example.org/rss\",\"downloader_id\":\"media\"}"), "mikan");
            assertThat(posts.get()).isEqualTo(1);
            assertThat(client.applyRuleState(12,json.createObjectNode().put("enabled",false)).path("status").asText())
                    .isEqualTo("APPLIED");
            assertThatThrownBy(() -> client.read("redirect")).hasMessageContaining("HTTP_302");
        } finally { server.stop(0); }
    }
}
