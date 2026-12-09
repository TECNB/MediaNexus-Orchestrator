package com.medianexus.orchestrator.integration.pikpak;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.config.OpenListProperties;
import com.medianexus.orchestrator.config.PikPakPatProperties;
import com.medianexus.orchestrator.mapper.SystemSettingMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class PikPakFolderConcurrencyTest {
    private final SystemSettingMapper settings = mock(SystemSettingMapper.class);
    private final Map<String, String> persisted = new ConcurrentHashMap<>();
    private final AtomicInteger creates = new AtomicInteger();
    private final AtomicInteger lists = new AtomicInteger();
    private final AtomicInteger idReads = new AtomicInteger();
    private final CountDownLatch createEntered = new CountDownLatch(1);
    private final CountDownLatch releaseCreate = new CountDownLatch(1);
    private final ExecutorService workers = Executors.newFixedThreadPool(2);
    private HttpServer server;
    private PikPakPatClient pat;
    private volatile String knownName = "12.4";
    private volatile String knownParent = "";
    private volatile String knownKind = "drive#folder";
    private final String intent = "pat_folder_" + UUID.nameUUIDFromBytes("/adult\n\n12.4".getBytes(StandardCharsets.UTF_8));

    @BeforeEach void start() throws Exception {
        when(settings.selectSettingValue(anyString())).thenAnswer(c -> persisted.get(c.getArgument(0)));
        when(settings.claimPatFolderCreate(anyString())).thenAnswer(c -> persisted.putIfAbsent(c.getArgument(0), "SENT") == null ? 1 : 0);
        doAnswer(c -> { persisted.put(c.getArgument(0), c.getArgument(1)); return null; }).when(settings).upsertSetting(anyString(), anyString());
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String response;
            if (exchange.getRequestMethod().equals("POST")) {
                creates.incrementAndGet();
                createEntered.countDown();
                try {
                    if (!releaseCreate.await(3, TimeUnit.SECONDS)) throw new IllegalStateException("create not released");
                } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
                response = "{\"id\":\"day-id\",\"kind\":\"drive#folder\"}";
            } else if (exchange.getRequestURI().getPath().endsWith("/day-id")) {
                idReads.incrementAndGet();
                response = new ObjectMapper().writeValueAsString(Map.of("id", "day-id", "name", knownName,
                        "parent_id", knownParent, "kind", knownKind, "phase", "PHASE_TYPE_COMPLETE", "size", "0"));
            } else {
                lists.incrementAndGet();
                response = "{\"files\":[],\"next_page_token\":\"\"}";
            }
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        var properties = new PikPakPatProperties();
        properties.setAdultPrefix("/adult"); properties.setAdultToken("fixture-token");
        properties.setApiBase("http://127.0.0.1:" + server.getAddress().getPort());
        var openList = new OpenListProperties(); openList.setTimeout(Duration.ofSeconds(5));
        pat = new PikPakPatClient(properties, openList, new ObjectMapper());
        ReflectionTestUtils.setField(pat, "settings", settings);
    }

    @AfterEach void stop() {
        releaseCreate.countDown(); workers.shutdownNow(); server.stop(0);
    }

    @Test void concurrentDayPreparationReusesPersistedWinnerId() throws Exception {
        Future<?> first = workers.submit(() -> pat.ensureDirectoryReady("/adult/12.4", "/adult"));
        assertThat(createEntered.await(2, TimeUnit.SECONDS)).isTrue();
        CountDownLatch secondStarted = new CountDownLatch(1);
        Future<?> second = workers.submit(() -> { secondStarted.countDown(); pat.ensureDirectoryReady("/adult/12.4", "/adult"); });
        assertThat(secondStarted.await(2, TimeUnit.SECONDS)).isTrue();
        // Leave the winner in SENT while the second call attempts the same directory.
        Thread.sleep(100);
        releaseCreate.countDown();
        first.get(3, TimeUnit.SECONDS); second.get(3, TimeUnit.SECONDS);
        assertThat(persisted).containsEntry(intent, "day-id");
        assertThat(creates).hasValue(1);
        assertThat(idReads).hasValue(1);
        verify(settings, times(1)).claimPatFolderCreate(intent);
    }

    @Test void historicalSentNeverListsGuessesClearsOrResends() {
        persisted.put(intent, "SENT");
        assertThatThrownBy(() -> pat.ensureDirectoryReady("/adult/12.4", "/adult")).hasMessageContaining("结果未知");
        assertThat(persisted).containsEntry(intent, "SENT");
        assertThat(lists).hasValue(0); assertThat(creates).hasValue(0); assertThat(idReads).hasValue(0);
        verify(settings, never()).upsertSetting(anyString(), anyString());
        verify(settings, never()).claimPatFolderCreate(anyString());
    }

    @Test void knownIdRequiresMatchingNameParentAndDirectory() {
        persisted.put(intent, "day-id");
        knownName = "other";
        assertThatThrownBy(() -> pat.ensureDirectoryReady("/adult/12.4", "/adult")).hasMessageContaining("身份发生变化");
        knownName = "12.4"; knownParent = "other";
        assertThatThrownBy(() -> pat.ensureDirectoryReady("/adult/12.4", "/adult")).hasMessageContaining("身份发生变化");
        knownParent = ""; knownKind = "drive#file";
        assertThatThrownBy(() -> pat.ensureDirectoryReady("/adult/12.4", "/adult")).hasMessageContaining("身份发生变化");
        assertThat(creates).hasValue(0); assertThat(lists).hasValue(0);
        verify(settings, never()).upsertSetting(anyString(), anyString());
    }
}
