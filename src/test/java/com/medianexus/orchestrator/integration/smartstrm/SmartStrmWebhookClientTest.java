package com.medianexus.orchestrator.integration.smartstrm;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.config.QasProperties;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class SmartStrmWebhookClientTest {
    @Test void animeUsesCompletionObservedGenerationWhenWired() {
        var generation = org.mockito.Mockito.mock(SmartStrmGeneration.class);
        org.mockito.Mockito.when(generation.isEnabled()).thenReturn(true);
        var client = new SmartStrmWebhookClient(new QasProperties(), new ObjectMapper(), generation);
        client.trigger("/Anime/测试动漫/Season 01", "ANIME");
        org.mockito.Mockito.verify(generation).submitQuarkAnime("/Anime/测试动漫/Season 01");
    }

    @Test
    void routesAnimeSeparatelyAndPreservesOtherRoutes() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        List<JsonNode> payloads = new ArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/webhook", exchange -> {
            payloads.add(mapper.readTree(exchange.getRequestBody()));
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.start();
        try {
            QasProperties config = new QasProperties();
            config.setTimeout(Duration.ofSeconds(2));
            config.setSmartstrmWebhook("http://127.0.0.1:" + server.getAddress().getPort() + "/webhook");
            SmartStrmWebhookClient client = new SmartStrmWebhookClient(config, mapper);
            client.trigger("/Anime/测试动漫/Season 01", "ANIME");
            client.trigger("/TV/测试剧集/Season 01", "SERIES");
            client.trigger("/Variety/测试综艺/Season 01", "VARIETY");
            client.trigger("/Movie/测试电影", "MOVIE");
            assertThat(payloads).extracting(payload -> payload.path("data").path("strmtask").asText())
                    .containsExactly("Quark-Anime", "Quark-TV", "Quark-Variety", "Quark-TV");
            assertThat(payloads.get(0).path("event").asText()).isEqualTo("qas_strm");
            assertThat(payloads.get(0).path("data").path("savepath").asText())
                    .isEqualTo("/Anime/测试动漫/Season 01");
            assertThat(payloads.get(0).path("data").path("xlist_path_fix").asText()).isEmpty();
        } finally {
            server.stop(0);
        }
    }
}
