package com.medianexus.orchestrator.service;

import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.config.TmdbProperties;
import com.medianexus.orchestrator.integration.tmdb.TmdbClient;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class TmdbTimingTest {
    @Test void taskCreationAndDownloadShareOneSeasonLookupAndPersistSeconds() throws Exception {
        var calls = new AtomicInteger();
        var release = new CountDownLatch(1);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/3/", exchange -> {
            String body = "{\"id\":42,\"runtime\":98}";
            if (exchange.getRequestURI().getPath().equals("/3/tv/42/season/1")) {
                calls.incrementAndGet();
                try { release.await(2, TimeUnit.SECONDS); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                body = """
                        {"season_number":1,"episodes":[{"episode_number":2,"runtime":20},
                        {"episode_number":1,"runtime":10},{"episode_number":3,"runtime":0}]}
                        """;
            }
            byte[] bytes = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            var config = new TmdbProperties();
            config.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/3");
            config.setApiToken("fixture");
            config.setTimeout(Duration.ofSeconds(4));
            var client = new TmdbClient(config, new ObjectMapper());
            var safety = new ReleaseSubmissionSafety(null, null);
            ReflectionTestUtils.setField(safety, "movieAliases", new MovieReleaseAliases(client));
            ReflectionTestUtils.setField(safety, "seriesAliases", new SeriesReleaseAliases(client));
            client.getMovieDetails(42, "zh-CN");
            assertEquals(Map.of(0, 5880L), TmdbTiming.decode(safety.cachedTiming(42, null)));
            assertNull(safety.cachedTiming(42, 1));
            var first = new CompletableFuture<String>();
            var second = new CompletableFuture<String>();
            safety.supplementTiming(42, 1, first::complete);
            safety.supplementTiming(42, 1, second::complete);
            assertFalse(first.isDone());
            release.countDown();
            var seconds = first.get(5, TimeUnit.SECONDS);
            assertEquals(seconds, second.get(5, TimeUnit.SECONDS));
            assertEquals(Map.of(1, 600L, 2, 1200L), TmdbTiming.decode(seconds));
            assertEquals(seconds, safety.cachedTiming(42, 1));
            assertNull(safety.cachedTiming(42, 2));
            assertEquals(1, calls.get());
        } finally { server.stop(0); }
    }
}
