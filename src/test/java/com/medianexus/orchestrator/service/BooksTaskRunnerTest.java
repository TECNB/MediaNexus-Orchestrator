package com.medianexus.orchestrator.service;

import com.medianexus.orchestrator.config.BooksProperties;
import com.medianexus.orchestrator.dto.books.BooksTask.Source;
import com.medianexus.orchestrator.dto.books.BooksTask.Stage;
import com.medianexus.orchestrator.dto.books.BooksTask.State;
import com.medianexus.orchestrator.integration.books.BooksWorkerClient;
import com.medianexus.orchestrator.mapper.BooksTaskMapper;
import com.medianexus.orchestrator.mapper.BooksTaskMapper.Row;
import com.medianexus.orchestrator.service.BooksTaskRunner.Receipt;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

class BooksTaskRunnerTest {
    private final BooksWorkerClient worker = mock(BooksWorkerClient.class);
    private final BooksTaskMapper tasks = mock(BooksTaskMapper.class);
    private final BooksProperties settings = new BooksProperties("127.0.0.1", 8786, "x".repeat(32), 10, 120, 1000, true,
            java.util.Set.of(Source.KXO, Source.ZLIBRARY, Source.QUARK));

    @BeforeEach void grant() { when(tasks.adminCount(1L)).thenReturn(1); }

    @Test void disabledSettingsSkipExecution() {
        var disabled = new BooksProperties("127.0.0.1", 8786, "x".repeat(32), 10, 120, 1000, false, java.util.Set.of());
        new BooksTaskRunner(tasks, worker, disabled).tick();
        verifyNoInteractions(tasks, worker);
    }

    @Test void revokedCreatorCannotStartOrReplayWrites() {
        when(tasks.adminCount(1L)).thenReturn(0);
        tick(row(Stage.DOWNLOAD, State.QUEUED, null));
        tick(row(Stage.PUBLISH, State.RUNNING, "book.epub"));
        verify(tasks).finish(any(), eq(Stage.DOWNLOAD), eq(State.BLOCKED), isNull(), isNull(), anyLong(), anyLong());
        verify(tasks).finish(any(), eq(Stage.PUBLISH), eq(State.VERIFY), eq("book.epub"), eq(42L), anyLong(), anyLong());
        verifyNoInteractions(worker);
    }

    static Row row(Stage stage, State state, String artifact) {
        return new Row("task", 1, 1, "key", Source.KXO, "KXO:1:2", false, 100, stage, state, artifact,
                artifact == null ? null : 42L, 0, 0, 0, 0, 1, 0, 100, "a".repeat(64), 0);
    }

    private void tick(Row row) {
        when(tasks.next(anyLong())).thenReturn(row);
        when(tasks.claim(eq(row), anyLong(), anyLong())).thenReturn(1);
        new BooksTaskRunner(tasks, worker, settings).tick();
    }

    private Row refreshing(int attempts, State state) {
        return new Row("task", 1, 1, "key", Source.QUARK, "a".repeat(64), false, 100, Stage.REFRESH, state,
                "fixed.epub", 42L, 1, 2, 3, 0, 1 + 2L * attempts, 0, 100, "a".repeat(64), attempts);
    }

    @Test void delayedIndexExhaustsPollsAndManualResumeOnlyRefreshes() {
        Map<String, Object> payload = Map.of("source", "QUARK", "taskId", "task", "itemId", "a".repeat(64),
                "artifactId", "fixed.epub", "replaceExisting", false);
        Receipt waiting = new Receipt("PUBLISHED", "fixed.epub", null);
        when(worker.call("inspection", "refresh", payload, Receipt.class))
                .thenReturn(waiting, waiting, waiting, waiting, waiting, new Receipt("DONE", "fixed.epub", null));
        for (int attempt = 0; attempt < 4; attempt++) {
            Row current = refreshing(attempt, attempt == 2 ? State.RUNNING : State.QUEUED);
            long earliest = System.currentTimeMillis() + ((long) settings.pollMs() << attempt);
            tick(current);
            verify(tasks).finish(eq(current), eq(Stage.REFRESH), eq(State.QUEUED), eq("fixed.epub"), eq(42L),
                    longThat(due -> due >= earliest && due < Long.MAX_VALUE), anyLong());
        }
        Row last = refreshing(4, State.QUEUED);
        tick(last);
        verify(tasks).finish(eq(last), eq(Stage.REFRESH), eq(State.FAILED), eq("fixed.epub"), eq(42L), eq(Long.MAX_VALUE), anyLong());
        Row resumed = refreshing(0, State.QUEUED);
        when(tasks.resume(eq("task"), eq(1), anyLong())).thenReturn(1);
        when(tasks.find("task")).thenReturn(List.of(resumed));
        var task = new BooksTaskQueue(tasks, worker, null).resume("task", 1);
        assertEquals(Stage.REFRESH, task.items().get(0).stage());
        tick(resumed);
        verify(tasks).finish(eq(resumed), eq(Stage.REFRESH), eq(State.DONE), eq("fixed.epub"), eq(42L), eq(Long.MAX_VALUE), anyLong());
        verify(worker, times(6)).call("inspection", "refresh", payload, Receipt.class);
        verify(worker).requireEnabled();
        verifyNoMoreInteractions(worker);
    }

    @Test void restartVerifiesDownloadAndCarriesRepairedCopyThroughVisibility() {
        var interrupted = row(Stage.DOWNLOAD, State.RUNNING, null);
        var inspect = row(Stage.INSPECT, State.QUEUED, "book.epub");
        var publish = row(Stage.PUBLISH, State.QUEUED, "fixed.epub");
        var refresh = row(Stage.REFRESH, State.QUEUED, "fixed.epub");
        when(worker.call(eq("manga"), eq("receipt"), anyMap(), eq(Receipt.class))).thenReturn(new Receipt(null, "book.epub", 42L));
        when(worker.call(eq("inspection"), eq("inspect"), anyMap(), eq(Receipt.class))).thenReturn(new Receipt("READY", "fixed.epub", null));
        when(worker.call(eq("inspection"), eq("publish"), anyMap(), eq(Receipt.class))).thenReturn(new Receipt("PUBLISHED", "fixed.epub", null));
        when(worker.call(eq("inspection"), eq("refresh"), anyMap(), eq(Receipt.class))).thenReturn(new Receipt("DONE", "fixed.epub", null));
        tick(interrupted);
        verify(tasks).finish(eq(interrupted), eq(Stage.INSPECT), eq(State.QUEUED), eq("book.epub"), eq(42L), anyLong(), anyLong());
        tick(inspect);
        verify(tasks).finish(eq(inspect), eq(Stage.PUBLISH), eq(State.QUEUED), eq("fixed.epub"), eq(42L), anyLong(), anyLong());
        tick(publish);
        verify(tasks).finish(eq(publish), eq(Stage.REFRESH), eq(State.QUEUED), eq("fixed.epub"), eq(42L), anyLong(), anyLong());
        tick(refresh);
        verify(tasks).finish(eq(refresh), eq(Stage.REFRESH), eq(State.DONE), eq("fixed.epub"), eq(42L), anyLong(), anyLong());
        verify(worker, never()).call(anyString(), eq("download"), anyMap(), any());
    }

    @Test void timeoutOnlyChecksReceiptAndUnsafeFilenameCannotAdvance() {
        when(worker.call(eq("manga"), eq("download"), anyMap(), eq(Receipt.class))).thenThrow(new RuntimeException());
        when(worker.call(eq("manga"), eq("receipt"), anyMap(), eq(Receipt.class))).thenReturn(new Receipt(null, "../bad.epub", 42L));
        tick(row(Stage.DOWNLOAD, State.QUEUED, null));
        tick(row(Stage.DOWNLOAD, State.VERIFY, null));
        verify(tasks, times(2)).finish(any(), eq(Stage.DOWNLOAD), eq(State.VERIFY), isNull(), isNull(), anyLong(), anyLong());
        verify(worker).call(eq("manga"), eq("download"), anyMap(), eq(Receipt.class));
    }

    @Test void failedRefreshDoesNotRepublishAndReviewDoesNotAdvance() {
        when(worker.call(eq("inspection"), eq("refresh"), anyMap(), eq(Receipt.class))).thenThrow(new RuntimeException());
        when(worker.call(eq("inspection"), eq("inspect"), anyMap(), eq(Receipt.class))).thenReturn(new Receipt("REVIEW", "book.epub", null));
        tick(row(Stage.REFRESH, State.RUNNING, "book.epub"));
        tick(row(Stage.INSPECT, State.QUEUED, "book.epub"));
        verify(tasks).finish(any(), eq(Stage.REFRESH), eq(State.FAILED), eq("book.epub"), eq(42L), anyLong(), anyLong());
        verify(tasks).finish(any(), eq(Stage.INSPECT), eq(State.REVIEW), eq("book.epub"), eq(42L), anyLong(), anyLong());
        verify(worker, never()).call(anyString(), eq("publish"), anyMap(), any());
    }

    @Test void concurrentClaimSkipsExecution() {
        when(tasks.next(anyLong())).thenReturn(row(Stage.DOWNLOAD, State.QUEUED, null));
        new BooksTaskRunner(tasks, worker, settings).tick();
        verifyNoInteractions(worker);
    }

    @Test void interruptedPublishReadsReceiptAndDelayedShelfOnlyPollsRefresh() {
        when(worker.call(eq("inspection"), eq("receipt"), anyMap(), eq(Receipt.class)))
                .thenReturn(new Receipt("PUBLISHED", "book.epub", null));
        when(worker.call(eq("inspection"), eq("refresh"), anyMap(), eq(Receipt.class)))
                .thenReturn(new Receipt("PUBLISHED", "book.epub", null));
        tick(row(Stage.PUBLISH, State.RUNNING, "book.epub"));
        tick(row(Stage.REFRESH, State.QUEUED, "book.epub"));
        verify(tasks, times(2)).finish(any(), eq(Stage.REFRESH), eq(State.QUEUED), eq("book.epub"), eq(42L), anyLong(), anyLong());
        verify(worker, never()).call(anyString(), eq("publish"), anyMap(), any());
    }

    @Test void novelReplaceExistingPropagatesToInspectionPublish() {
        var item = "nov_" + "a".repeat(32);
        var novelPublish = new Row("task-n", 1, 1, "key-n", Source.ZLIBRARY, item, true, 100, Stage.PUBLISH, State.QUEUED,
                item + ".epub", 2048L, 10, 10, 0, 0, 2, 0, 100, "a".repeat(64), 0);
        Map<String, Object> expected = Map.of("taskId", "task-n", "itemId", item, "source", "ZLIBRARY",
                "artifactId", item + ".epub", "replaceExisting", true);
        when(worker.call("inspection", "publish", expected, Receipt.class))
                .thenReturn(new Receipt("PUBLISHED", item + ".epub", null));
        tick(novelPublish);
        verify(worker).call("inspection", "publish", expected, Receipt.class);
        verify(tasks).finish(eq(novelPublish), eq(Stage.REFRESH), eq(State.QUEUED), eq(item + ".epub"), eq(2048L), eq(0L), anyLong());
    }
}
