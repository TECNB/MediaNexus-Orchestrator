package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import com.medianexus.orchestrator.config.BooksProperties;
import com.medianexus.orchestrator.controller.BooksTaskController;
import com.medianexus.orchestrator.dto.books.BooksTask.*;
import com.medianexus.orchestrator.integration.books.BooksWorkerClient;
import com.medianexus.orchestrator.mapper.BooksTaskMapper;
import com.medianexus.orchestrator.mapper.BooksTaskMapper.Row;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BooksTaskQueueTest {
    private final BooksTaskMapper tasks = mock(BooksTaskMapper.class);
    private final BooksWorkerClient worker = mock(BooksWorkerClient.class);
    private final BooksTaskQueue queue = new BooksTaskQueue(tasks, worker, new TransactionTemplate(mock(PlatformTransactionManager.class)));
    private final Selection choice = new Selection(Source.KXO, List.of("KXO:1:2"), false);
    private final String key = UUID.randomUUID().toString();

    @Test void adminRequiredOnEveryEndpoint() {
        var auth = mock(AuthService.class);
        var controller = new BooksTaskController(auth, queue);
        when(auth.requireAdminUser()).thenThrow(new BusinessException(ErrorCode.FORBIDDEN));
        var id = UUID.randomUUID();
        assertThrows(BusinessException.class, controller::config);
        assertThrows(BusinessException.class, () -> controller.submit(key, choice));
        assertThrows(BusinessException.class, controller::recent);
        assertThrows(BusinessException.class, () -> controller.detail(id));
        assertThrows(BusinessException.class, () -> controller.redownload(id, new RedownloadConsent("KXO:1:2", 4L, true)));
        assertThrows(BusinessException.class, () -> controller.resume(id, 1));
        assertThrows(BusinessException.class, () -> controller.status("KXO"));
        assertEquals(403, assertThrows(BusinessException.class, () -> controller.status("ZLIBRARY")).getCode());
        assertEquals(403, assertThrows(BusinessException.class, () -> controller.status("LIGHT_NOVEL")).getCode());
        verifyNoInteractions(tasks, worker);
    }

    private Row pausedVolume() {
        var row = new Row(key, 1, 1, "request", Source.KXO, "KXO:1:2", false, 100, Stage.DOWNLOAD,
                State.VERIFY, null, null, 13, 0, 0, 0, 4, Long.MAX_VALUE, 0, "a".repeat(64), 0);
        when(tasks.find(key)).thenReturn(List.of(row));
        when(tasks.adminCount(1)).thenReturn(1);
        when(worker.sourceEnabled(Source.KXO)).thenReturn(true);
        when(worker.stageLeaseMs()).thenReturn(120000L);
        return row;
    }

    @Test void redownloadRequiresOwnerSinglePausedItemAndFreshExplicitConsent() {
        var row = pausedVolume();
        var consent = new RedownloadConsent(row.itemId(), row.version(), true);
        assertNull(queue.detailForAdmin(2, key).redownload());
        assertThrows(BusinessException.class, () -> queue.redownload(2, key, consent));
        for (var invalid : List.of(new RedownloadConsent(row.itemId(), 4L, false),
                new RedownloadConsent(row.itemId(), 3L, true), new RedownloadConsent("KXO:1:3", 4L, true))) {
            assertThrows(BusinessException.class, () -> queue.redownload(1, key, invalid));
        }
        assertThrows(com.fasterxml.jackson.databind.JsonMappingException.class, () -> new ObjectMapper().readValue("""
                {"itemId":"KXO:1:2","version":4,"acceptDuplicateCharge":true,"replaceExisting":true}
                """, RedownloadConsent.class));
        when(worker.sourceEnabled(Source.KXO)).thenReturn(false);
        assertThrows(BusinessException.class, () -> queue.redownload(1, key, consent));
        when(worker.sourceEnabled(Source.KXO)).thenReturn(true);
        when(tasks.adminCount(1)).thenReturn(0);
        assertThrows(BusinessException.class, () -> queue.redownload(1, key, consent));
        when(tasks.adminCount(1)).thenReturn(1);
        when(tasks.find(key)).thenReturn(List.of(row, row));
        assertThrows(BusinessException.class, () -> queue.redownload(1, key, consent));
        verify(tasks, never()).claim(any(), anyLong(), anyLong());
        verify(worker, never()).call(any(), any(), any(), any());
    }

    @Test void redownloadOnlyOnExplicitClaimThenReturnsToReceiptEvenAfterTimeout() {
        var row = pausedVolume();
        var consent = new RedownloadConsent(row.itemId(), row.version(), true);
        when(worker.call(eq("manga"), eq("redownloadStatus"), anyMap(), eq(BooksTaskQueue.RetryStatus.class)))
                .thenReturn(new BooksTaskQueue.RetryStatus(RedownloadState.AVAILABLE));
        assertEquals(new Redownload(row.itemId(), row.version(), RedownloadState.AVAILABLE), queue.detailForAdmin(1, key).redownload());
        verify(tasks, never()).claim(any(), anyLong(), anyLong());
        when(tasks.claim(eq(row), anyLong(), anyLong())).thenReturn(1, 0);
        Map<String, Object> request = Map.of("source", "KXO", "itemId", row.itemId(), "taskId", key,
                "replaceExisting", false, "ownerId", 1L, "version", row.version(), "acceptDuplicateCharge", true);
        when(worker.call("manga", "redownload", request, BooksTaskRunner.Receipt.class))
                .thenThrow(new BusinessException(ErrorCode.SERVICE_UNAVAILABLE));
        assertThrows(BusinessException.class, () -> queue.redownload(1, key, consent));
        verify(tasks).finish(eq(row), eq(Stage.DOWNLOAD), eq(State.VERIFY), isNull(), isNull(), anyLong(), anyLong());
        assertThrows(BusinessException.class, () -> queue.redownload(1, key, consent));
        verify(worker, times(1)).call(eq("manga"), eq("redownload"), eq(request), eq(BooksTaskRunner.Receipt.class));
        verify(worker, never()).call(any(), eq("download"), any(), any());
    }

    @Test void submitRevalidatesAndReplayDoesNotCallSourceAgain() {
        var row = BooksTaskRunnerTest.row(Stage.DOWNLOAD, State.QUEUED, null);
        when(tasks.byRequest(1, key)).thenReturn(List.of()).thenReturn(List.of(row));
        when(tasks.find(anyString())).thenReturn(List.of(row));
        when(worker.call(eq("manga"), eq("validate"), anyMap(), eq(BooksTaskQueue.Validation.class)))
                .thenReturn(new BooksTaskQueue.Validation(true, List.of(row.selectionKey())));
        assertEquals(queue.submit(1, key, choice), queue.submit(1, key, choice));
        verify(tasks).insert(anyString(), eq(1), eq(1L), eq(key), eq(Source.KXO), eq("KXO:1:2"), eq(false), anyLong(), eq(row.selectionKey()));
        assertThrows(BusinessException.class, () -> queue.submit(1, key, new Selection(Source.KXO, choice.itemIds(), true)));
        verify(worker).call(eq("manga"), eq("validate"), anyMap(), eq(BooksTaskQueue.Validation.class));
    }

    @Test void zlibraryAllowsSingleReplaceExistingAndBlocksActiveSelection() {
        var item = "nov_" + "a".repeat(32);
        var selKey = "b".repeat(64);
        var valid = new Selection(Source.ZLIBRARY, List.of(item), false);
        var replace = new Selection(Source.ZLIBRARY, List.of(item), true);
        var row = new Row(key, 1, 1, key, Source.ZLIBRARY, item, false, 100, Stage.DOWNLOAD, State.QUEUED,
                null, null, 0, 0, 0, 0, 1, 0, 100, selKey, 0);
        when(tasks.byRequest(1, key)).thenReturn(List.of());
        when(tasks.find(anyString())).thenReturn(List.of(row));
        when(worker.call(eq("novels"), eq("validate"), anyMap(), eq(BooksTaskQueue.Validation.class)))
                .thenReturn(new BooksTaskQueue.Validation(true, List.of(selKey)));
        assertEquals(Source.ZLIBRARY, queue.submit(1, key, valid).source());

        // replaceExisting=true 放行历史非活跃任务，释放旧 selection_key 后插入
        var replaceKey = UUID.randomUUID().toString();
        when(tasks.byRequest(1, replaceKey)).thenReturn(List.of());
        when(tasks.countActiveSelection(Source.ZLIBRARY, selKey)).thenReturn(0);
        assertEquals(Source.ZLIBRARY, queue.submit(1, replaceKey, replace).source());
        verify(tasks).releaseInactiveSelection(Source.ZLIBRARY, selKey);
        verify(tasks).insert(anyString(), eq(1), eq(1L), eq(replaceKey), eq(Source.ZLIBRARY), eq(item), eq(true), anyLong(), eq(selKey));

        // replaceExisting=true 仍拦截在途活跃任务
        var blockedKey = UUID.randomUUID().toString();
        when(tasks.byRequest(1, blockedKey)).thenReturn(List.of());
        when(tasks.countActiveSelection(Source.ZLIBRARY, selKey)).thenReturn(1);
        var activeConflict = assertThrows(BusinessException.class, () -> queue.submit(1, blockedKey, replace));
        assertEquals(409, activeConflict.getCode());
        assertTrue(activeConflict.getMessage().contains("正在进行中"));

        // 仍拒绝多本批量
        assertThrows(BusinessException.class, () -> queue.submit(1, key, new Selection(Source.ZLIBRARY, List.of(item, "nov_" + "b".repeat(32)), false)));
    }

    @Test void zlibraryDefaultDuplicateGivesRetryAndReplaceGuidance() {
        var item = "nov_" + "a".repeat(32);
        var selKey = "b".repeat(64);
        var selection = new Selection(Source.ZLIBRARY, List.of(item), false);
        when(tasks.byRequest(1, key)).thenReturn(List.of());
        when(worker.call(eq("novels"), eq("validate"), anyMap(), eq(BooksTaskQueue.Validation.class)))
                .thenReturn(new BooksTaskQueue.Validation(true, List.of(selKey)));
        doThrow(new org.springframework.dao.DuplicateKeyException("dup"))
                .when(tasks).insert(anyString(), eq(1), eq(1L), eq(key), eq(Source.ZLIBRARY), eq(item), eq(false), anyLong(), eq(selKey));
        var conflict = assertThrows(BusinessException.class, () -> queue.submit(1, key, selection));
        assertEquals(409, conflict.getCode());
        assertTrue(conflict.getMessage().contains("重新下载"));
        assertTrue(conflict.getMessage().contains("替换"));
    }

    @Test void zlibraryAndQuarkRedownloadResetsOrRecoversValidArtifact() {
        var novelItem = "nov_" + "c".repeat(32);
        var pausedNovel = new Row(key, 1, 1, "req", Source.ZLIBRARY, novelItem, false, 100, Stage.DOWNLOAD,
                State.VERIFY, null, null, 10, 0, 0, 0, 2, Long.MAX_VALUE, 0, "c".repeat(64), 0);
        when(tasks.find(key)).thenReturn(List.of(pausedNovel));
        when(tasks.adminCount(1)).thenReturn(1);
        when(worker.sourceEnabled(Source.ZLIBRARY)).thenReturn(true);
        when(worker.stageLeaseMs()).thenReturn(120000L);

        var detail = queue.detailForAdmin(1, key);
        assertEquals(new Redownload(novelItem, 2, RedownloadState.AVAILABLE), detail.items().get(0).redownload());

        when(tasks.claim(eq(pausedNovel), anyLong(), anyLong())).thenReturn(1);
        var req = Map.<String, Object>of("source", "ZLIBRARY", "taskId", key, "itemId", novelItem, "replaceExisting", false);
        when(worker.call("novels", "redownload", req, BooksTaskRunner.Receipt.class))
                .thenReturn(new BooksTaskRunner.Receipt("RESET", null, null));
        queue.redownload(1, key, new RedownloadConsent(novelItem, 2L, true));
        verify(tasks).finish(eq(pausedNovel), eq(Stage.DOWNLOAD), eq(State.QUEUED), isNull(), isNull(),
                longThat(due -> due < Long.MAX_VALUE), anyLong());

        // 若 worker 发现已有完整有效 EPUB，直接恢复进入 INSPECT / QUEUED
        when(worker.call("novels", "redownload", req, BooksTaskRunner.Receipt.class))
                .thenReturn(new BooksTaskRunner.Receipt("RECOVER", novelItem + ".epub", 4096L));
        queue.redownload(1, key, new RedownloadConsent(novelItem, 2L, true));
        verify(tasks).finish(eq(pausedNovel), eq(Stage.INSPECT), eq(State.QUEUED), eq(novelItem + ".epub"), eq(4096L),
                longThat(due -> due < Long.MAX_VALUE), anyLong());

        // QUARK 处于 DOWNLOAD / FAILED 同样支持重下，DONE 状态则不允许
        var quarkKey = UUID.randomUUID().toString();
        var quarkItem = "d".repeat(64);
        var failedQuark = new Row(quarkKey, 1, 1, "req2", Source.QUARK, quarkItem, false, 100, Stage.DOWNLOAD,
                State.FAILED, null, null, 10, 0, 0, 0, 3, Long.MAX_VALUE, 0, "e".repeat(64), 0);
        when(tasks.find(quarkKey)).thenReturn(List.of(failedQuark));
        when(worker.sourceEnabled(Source.QUARK)).thenReturn(true);
        when(tasks.claim(eq(failedQuark), anyLong(), anyLong())).thenReturn(1);
        var quarkReq = Map.<String, Object>of("source", "QUARK", "taskId", quarkKey, "itemId", quarkItem, "replaceExisting", false);
        when(worker.call("quark", "redownload", quarkReq, BooksTaskRunner.Receipt.class))
                .thenReturn(new BooksTaskRunner.Receipt("RESET", null, null));
        queue.redownload(1, quarkKey, new RedownloadConsent(quarkItem, 3L, true));
        verify(tasks).finish(eq(failedQuark), eq(Stage.DOWNLOAD), eq(State.QUEUED), isNull(), isNull(),
                longThat(due -> due < Long.MAX_VALUE), anyLong());

        var doneNovel = new Row(key, 1, 1, "req", Source.ZLIBRARY, novelItem, false, 100, Stage.REFRESH,
                State.DONE, novelItem + ".epub", 4096L, 10, 10, 10, 10, 5, Long.MAX_VALUE, 0, "c".repeat(64), 0);
        when(tasks.find(key)).thenReturn(List.of(doneNovel));
        assertNull(queue.detailForAdmin(1, key).items().get(0).redownload());
        assertThrows(BusinessException.class, () -> queue.redownload(1, key, new RedownloadConsent(novelItem, 5L, true)));
    }

    @Test void disabledBooksBlocksSubmissionAndResumeBeforeDatabaseAccess() {
        var settings = new BooksProperties("127.0.0.1", 8786, "x".repeat(32), 1, 1, 1000, false, Set.of(Source.KXO));
        var restricted = new BooksTaskQueue(tasks, new BooksWorkerClient(settings, new ObjectMapper()), null);
        assertFalse(restricted.enabled());
        assertEquals(403, assertThrows(BusinessException.class, () -> restricted.submit(1, key, choice)).getCode());
        assertEquals(403, assertThrows(BusinessException.class, () -> restricted.resume("task", 1)).getCode());
        verifyNoInteractions(tasks);
    }

    @Test void statusChecksOnlyEnabledSourcesAndReturnsNoSimulatedData() {
        when(worker.enabled()).thenReturn(true);
        when(worker.sourceEnabled(Source.ZLIBRARY)).thenReturn(true);
        when(worker.sourceEnabled(Source.KXO)).thenReturn(false);
        when(worker.call("novels", "status", Map.of("source", "ZLIBRARY"), BooksTaskQueue.Availability.class))
                .thenReturn(new BooksTaskQueue.Availability(false, null, "HTTP_503"));
        assertFalse(queue.status("KXO").available());
        var z = queue.status("ZLIBRARY");
        assertFalse(z.available());
        assertTrue(z.message().contains("HTTP 503"));
        verify(worker, times(1)).call(anyString(), anyString(), anyMap(), any());
    }
}
