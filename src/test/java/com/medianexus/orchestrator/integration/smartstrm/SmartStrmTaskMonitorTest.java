package com.medianexus.orchestrator.integration.smartstrm;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.config.SmartStrmProperties;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class SmartStrmTaskMonitorTest {
    HttpServer server;
    SmartStrmTaskMonitor monitor;
    MutableClock clock = new MutableClock();
    String tasks = """
            {"Quark":{"running":false,"config":{"storage":"QuarkTV"}},
             "b-movie":{"running":true,"config":{"legacy_form":{"task_name":"PikPak · 媒体盘 B · 电影","media_dir":"/media/Movie","symlink_dir":"/strm/accounts/b/MOVIE"}}},
             "adult":{"config":{"legacy_form":{"task_name":"PikPak Adult","media_dir":"/media/Adult","symlink_dir":"/strm/Adult"}}}}
            """;
    String log = "11-30 12:00:00 开始任务11-30 12:00:01 Cookie: session=private; other=secret11-30 12:00:02 access_token=private-token https://user:pass@host/file?sign=private-sign11-30 12:00:03 任务完成";
    int status = 200;
    AtomicInteger logReads = new AtomicInteger();
    AtomicInteger writes = new AtomicInteger();

    @BeforeEach void setup() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/login", exchange -> {
            exchange.getResponseHeaders().add("Set-Cookie", "session=test; Path=/");
            respond(exchange, 200, "ok");
        });
        server.createContext("/api/tasks", exchange -> {
            if (!exchange.getRequestMethod().equals("GET")) writes.incrementAndGet();
            if (exchange.getRequestURI().getPath().endsWith("/log")) {
                logReads.incrementAndGet(); respond(exchange, status, log);
            } else respond(exchange, status, tasks);
        });
        server.start();
        var p = new SmartStrmProperties(); p.setEnabled(true);
        p.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        p.setUsername("admin"); p.setPassword("password"); p.setTimeout(Duration.ofSeconds(2));
        monitor = new SmartStrmTaskMonitor(new SmartStrmClient(p, new ObjectMapper()), clock);
    }
    @AfterEach void stop() { server.stop(0); }

    @Test void listsAllTasksInChineseAndPreservesUnknownRunningStateWithoutWrites() {
        var result = monitor.tasks();
        assertThat(result.tasks()).hasSize(3);
        assertThat(result.tasks()).anySatisfy(t -> {
            assertThat(t.id()).isEqualTo("Quark"); assertThat(t.label()).isEqualTo("夸克 · 国产剧");
            assertThat(t.running()).isFalse();
        }).anySatisfy(t -> {
            assertThat(t.id()).isEqualTo("b-movie"); assertThat(t.label()).isEqualTo("媒体盘 B · 电影");
            assertThat(t.running()).isTrue();
        }).anySatisfy(t -> { assertThat(t.id()).isEqualTo("adult"); assertThat(t.running()).isNull(); });
        assertThat(writes).hasValue(0);
    }

    @Test void labelsQuarkAnimeWithoutChangingSharedStorage() {
        tasks = "{\"Quark-Anime\":{\"running\":false,\"config\":{\"storage\":\"QuarkTV\"}}}";
        assertThat(monitor.tasks().tasks()).singleElement().satisfies(task -> {
            assertThat(task.id()).isEqualTo("Quark-Anime");
            assertThat(task.group()).isEqualTo("夸克");
            assertThat(task.label()).isEqualTo("夸克 · 动漫");
        });
        assertThat(writes).hasValue(0);
    }

    @Test void keepsLegacyAccountLabelDistinctWhenItsSourceWasRepointed() {
        tasks = "{\"old-movie\":{\"running\":false,\"config\":{\"legacy_form\":{\"task_name\":\"PikPak Movie\",\"media_dir\":\"/PikPak-Media-B-Play/Media/Movie\",\"symlink_dir\":\"/strm/Movie\"}}}}";
        assertThat(monitor.tasks().tasks()).singleElement().satisfies(task -> {
            assertThat(task.group()).isEqualTo("原账号");
            assertThat(task.label()).isEqualTo("原账号 · 电影");
            assertThat(task.sourcePath()).isEqualTo("/PikPak-Media-B-Play/Media/Movie");
            assertThat(task.outputPath()).isEqualTo("/strm/Movie");
        });
    }

    @Test void exposesOnlyNativeRootPathAndDoesNotExposeStorageSecrets() throws Exception {
        tasks = "{\"Quark-TV\":{\"running\":false,\"config\":{\"storage\":\"QuarkTV\",\"storage_path\":\"/TV\",\"token\":\"private\"}}}";
        var task = monitor.tasks().tasks().get(0);
        assertThat(task.sourcePath()).isEqualTo("/TV");
        assertThat(task.outputPath()).isNull();
        assertThat(new ObjectMapper().writeValueAsString(task)).doesNotContain("private", "storage", "token");
    }

    @Test void formatsAndRedactsLogsAndNeverServesExpiredSuccessAfterFailure() {
        var first = monitor.log("Quark");
        assertThat(first.text()).contains("\n11-30 12:00:01", "任务完成", "[已隐藏]")
                .doesNotContain("private", "secret", "user:pass");
        assertThat(monitor.log("Quark")).isEqualTo(first);
        assertThat(logReads).hasValue(1);
        clock.now = clock.now.plusSeconds(3); status = 500;
        assertThatThrownBy(() -> monitor.log("Quark")).hasMessageContaining("SmartStrm");
        assertThatThrownBy(monitor::tasks).hasMessageContaining("SmartStrm");
    }

    @Test void rejectsUnknownTaskWithoutReadingLogAndBoundsDisplayedContent() {
        assertThatThrownBy(() -> monitor.log("../settings")).hasMessageContaining("任务不存在");
        assertThat(logReads).hasValue(0);
        log = "旧日志".repeat(30000) + "11-30 12:00:03 最新任务完成";
        var result = monitor.log("Quark");
        assertThat(result.truncated()).isTrue();
        assertThat(result.text()).hasSizeLessThanOrEqualTo(65536).endsWith("最新任务完成");
        assertThat(writes).hasValue(0);
    }


    static void respond(HttpExchange exchange, int code, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(code, bytes.length); exchange.getResponseBody().write(bytes); exchange.close();
    }
    static class MutableClock extends Clock {
        Instant now = Instant.parse("2026-11-30T00:00:00Z");
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { return this; }
        public Instant instant() { return now; }
    }
}
