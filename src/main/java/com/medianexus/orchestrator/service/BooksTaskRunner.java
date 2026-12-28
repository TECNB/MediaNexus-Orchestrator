package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.medianexus.orchestrator.config.BooksProperties;
import com.medianexus.orchestrator.dto.books.BooksTask.Stage;
import com.medianexus.orchestrator.dto.books.BooksTask.State;
import com.medianexus.orchestrator.integration.books.BooksWorkerClient;
import com.medianexus.orchestrator.mapper.BooksTaskMapper;
import com.medianexus.orchestrator.mapper.BooksTaskMapper.Row;
import jakarta.annotation.PreDestroy;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

@Component
public class BooksTaskRunner {
    private final BooksTaskMapper tasks;
    private final BooksWorkerClient worker;
    private final BooksProperties settings;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(
            runnable -> new Thread(runnable, "books-queue"));

    public BooksTaskRunner(BooksTaskMapper tasks, BooksWorkerClient worker, BooksProperties settings) {
        this.tasks = tasks;
        this.worker = worker;
        this.settings = settings;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        tasks.initialize();
        if (settings.manualMangaEnabled()) tasks.initializeManualKxo();
        if (settings.configured() && (!settings.readOnly() || settings.manualMangaEnabled())) scheduler.scheduleWithFixedDelay(() -> {
            try {
                tick();
            } catch (RuntimeException failure) {
                LoggerFactory.getLogger(BooksTaskRunner.class).warn("书库队列读写失败，保留断点等待核实");
            }
        }, 0, settings.pollMs(), TimeUnit.MILLISECONDS);
    }

    @PreDestroy public void stop() { scheduler.shutdownNow(); }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Receipt(String status, String artifactId, Long sizeBytes) {}
    record Checkpoint(Stage stage, State state, String artifact, Long bytes, long due) {}

    void tick() {
        long now = System.currentTimeMillis();
        if (settings.readOnly() && !settings.manualMangaEnabled()) return;
        Row row = settings.manualMangaEnabled() ? tasks.nextManualKxo(now) : tasks.next(now);
        if (row == null || tasks.claim(row, now, now + (settings.stageSeconds() + settings.querySeconds() + 10) * 1000L) != 1) return;
        Checkpoint next;
        try {
            next = execute(row);
        } catch (RuntimeException failure) {
            next = uncertain(row);
        }
        long started = row.state() == State.RUNNING ? row.started() : now;
        tasks.finish(row, next.stage(), next.state(), next.artifact(), next.bytes(), next.due(),
                Math.max(0, System.currentTimeMillis() - started));
    }

    private Checkpoint execute(Row row) {
        boolean verify = row.state() == State.RUNNING || row.state() == State.VERIFY;
        if (tasks.adminCount(row.ownerId()) != 1) {
            if (verify && (row.stage() == Stage.DOWNLOAD || row.stage() == Stage.PUBLISH)) return paused(row, State.VERIFY);
            return paused(row, State.BLOCKED);
        }
        if (row.stage() == Stage.DOWNLOAD) {
            var result = worker.call(row.source().module, verify ? "receipt" : "download",
                    Map.of("taskId", row.taskId(), "itemId", row.itemId(), "source", row.source().name(),
                            "replaceExisting", row.replaceExisting()), Receipt.class);
            if ("NOT_STARTED".equals(result.status()) && verify) return paused(row, State.FAILED);
            if (valid(result.artifactId()) && result.sizeBytes() != null && result.sizeBytes() > 0) {
                return new Checkpoint(Stage.INSPECT, State.QUEUED, result.artifactId(), result.sizeBytes(), 0);
            }
            return uncertain(row);
        }
        if (!valid(row.artifactId())) return paused(row, State.REVIEW);
        String action = verify && row.stage() == Stage.PUBLISH ? "receipt" : row.stage().name().toLowerCase(Locale.ROOT);
        var result = worker.call("inspection", action, Map.of("taskId", row.taskId(), "itemId", row.itemId(),
                "source", row.source().name(), "artifactId", row.artifactId(), "replaceExisting", row.replaceExisting()), Receipt.class);
        if ("REVIEW".equals(result.status())) return paused(row, State.REVIEW);
        if (!valid(result.artifactId())) return uncertain(row);
        if (row.stage() == Stage.INSPECT && "READY".equals(result.status())) {
            return new Checkpoint(Stage.PUBLISH, State.QUEUED, result.artifactId(), row.sizeBytes(), 0);
        }
        if (!row.artifactId().equals(result.artifactId())) return uncertain(row);
        if (row.stage() == Stage.PUBLISH && verify && "READY".equals(result.status())) {
            return paused(row, State.FAILED);
        }
        if (row.stage() == Stage.PUBLISH && ("PUBLISHED".equals(result.status()) || "DONE".equals(result.status()))) {
            return new Checkpoint(Stage.REFRESH, State.QUEUED, row.artifactId(), row.sizeBytes(), 0);
        }
        if (row.stage() == Stage.REFRESH && "PUBLISHED".equals(result.status()) && row.refreshAttempts() < 4) {
            long delay = (long) settings.pollMs() << row.refreshAttempts();
            return new Checkpoint(Stage.REFRESH, State.QUEUED, row.artifactId(), row.sizeBytes(), System.currentTimeMillis() + delay);
        }
        if (row.stage() == Stage.REFRESH && "DONE".equals(result.status())) return paused(row, State.DONE);
        return uncertain(row);
    }

    private boolean valid(String artifact) {
        return artifact != null && artifact.matches("[A-Za-z0-9_-]{1,180}\\.epub");
    }

    private Checkpoint uncertain(Row row) {
        if (row.stage() != Stage.DOWNLOAD && row.stage() != Stage.PUBLISH) return paused(row, State.FAILED);
        long due = row.state() == State.QUEUED ? System.currentTimeMillis() + settings.pollMs() : Long.MAX_VALUE;
        return new Checkpoint(row.stage(), State.VERIFY, row.artifactId(), row.sizeBytes(), due);
    }

    private Checkpoint paused(Row row, State state) {
        return new Checkpoint(row.stage(), state, row.artifactId(), row.sizeBytes(), Long.MAX_VALUE);
    }
}
