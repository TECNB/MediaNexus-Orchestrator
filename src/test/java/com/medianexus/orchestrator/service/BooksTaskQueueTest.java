package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import com.medianexus.orchestrator.config.BooksProperties;
import com.medianexus.orchestrator.controller.BooksTaskController;
import com.medianexus.orchestrator.dto.books.BooksTask.*;
import com.medianexus.orchestrator.integration.books.BooksWorkerClient;
import com.medianexus.orchestrator.mapper.BooksTaskMapper;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.util.List;
import java.util.Map;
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
        assertThrows(BusinessException.class, controller::readOnly);
        assertThrows(BusinessException.class, controller::manualManga);
        assertThrows(BusinessException.class, controller::browserSources);
        assertThrows(BusinessException.class, () -> controller.submit(key, choice));
        assertThrows(BusinessException.class, controller::recent);
        assertThrows(BusinessException.class, () -> controller.detail(id));
        assertThrows(BusinessException.class, () -> controller.resume(id, 1));
        assertThrows(BusinessException.class, () -> controller.status("KXO"));
        assertEquals(403, assertThrows(BusinessException.class, () -> controller.status("ZLIBRARY")).getCode());
        assertEquals(403, assertThrows(BusinessException.class, () -> controller.status("LIGHT_NOVEL")).getCode());
        verifyNoInteractions(tasks, worker);
    }

    @Test void maintenanceBlocksSubmitAndResumeBeforeDatabaseAccess() throws Exception {
        when(worker.manualMangaEnabled()).thenReturn(true);
        var channel = mock(FileChannel.class);
        try (var files = mockStatic(FileChannel.class)) {
            files.when(() -> FileChannel.open(any(), anySet(), any(java.nio.file.attribute.FileAttribute.class)))
                    .thenReturn(channel);
            var guarded = new BooksTaskQueue(tasks, worker, null);
            assertThrows(BusinessException.class, () -> guarded.submit(1, key, choice));
            assertThrows(BusinessException.class, () -> guarded.resume(key, 1));
            verifyNoInteractions(tasks);
            var lease = mock(FileLock.class);
            when(channel.tryLock()).thenReturn(lease);
            assertThrows(BusinessException.class, () -> guarded.resume(key, 1));
            var order = inOrder(tasks, lease);
            order.verify(tasks).resume(eq(key), eq(1), anyLong());
            order.verify(lease).close();
        }
    }

    @Test void manualScopeGrantsOnlyNewNonReplacingKxoTasks() {
        when(worker.manualMangaEnabled()).thenReturn(true);
        doThrow(new BusinessException(ErrorCode.FORBIDDEN)).when(worker).requireWritable();
        var row = BooksTaskRunnerTest.row(Stage.DOWNLOAD, State.QUEUED, null);
        when(tasks.find(anyString())).thenReturn(List.of(row));
        when(worker.call(eq("manga"), eq("validate"), anyMap(), eq(BooksTaskQueue.Validation.class)))
                .thenReturn(new BooksTaskQueue.Validation(true, List.of(row.selectionKey())));
        queue.submit(1, key, choice);
        verify(tasks).authorizeManualKxo(anyString(), eq(1L));
        assertThrows(BusinessException.class, () -> queue.submit(1, key, new Selection(Source.KXO, choice.itemIds(), true)));
        assertThrows(BusinessException.class, () -> queue.submit(1, key, new Selection(Source.QUARK, List.of("a".repeat(64)), false)));
        assertThrows(BusinessException.class, () -> queue.resume("legacy", 1));
        verify(tasks, never()).resume(anyString(), anyInt(), anyLong());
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

    @Test void unavailableOrForgedSelectionNeverEnqueues() {
        when(worker.call(anyString(), eq("validate"), anyMap(), eq(BooksTaskQueue.Validation.class)))
                .thenReturn(new BooksTaskQueue.Validation(false, null));
        assertThrows(BusinessException.class, () -> queue.submit(1, key, choice));
        assertThrows(BusinessException.class, () -> queue.submit(1, key, new Selection(Source.QUARK, List.of("../bad"), false)));
        assertThrows(BusinessException.class, () -> queue.submit(1, key, new Selection(Source.KXO, List.of("KXO:1:2", "KXO:1:2"), false)));
        verify(tasks, only()).byRequest(1, key);
    }

    @Test void readOnlyBlocksSubmissionAndResumeBeforeDatabaseAccess() {
        var settings = new BooksProperties("127.0.0.1", 8786, "", 1, 1, 1000, true, java.util.Set.of());
        var restricted = new BooksTaskQueue(tasks, new BooksWorkerClient(settings, new ObjectMapper()), null);
        assertTrue(restricted.readOnly());
        var light = new Selection(Source.LIGHT_NOVEL, List.of("nov_" + "a".repeat(32)), false);
        assertEquals(403, assertThrows(BusinessException.class, () -> restricted.submit(1, key, light)).getCode());
        assertFalse(Source.LIGHT_NOVEL.accepts("catalog:3897:0"));
        assertEquals(403, assertThrows(BusinessException.class, () -> restricted.submit(1, key, choice)).getCode());
        assertEquals(403, assertThrows(BusinessException.class, () -> restricted.resume("task", 1)).getCode());
        verifyNoInteractions(tasks);
    }

    @Test void readOnlyStatusChecksLightNovelButNotOtherBrowserSources() {
        when(worker.readOnly()).thenReturn(true);
        when(worker.call("novels", "status", Map.of("source", "LIGHT_NOVEL"), BooksTaskQueue.PublicCatalogStatus.class))
                .thenReturn(new BooksTaskQueue.PublicCatalogStatus(true, true),
                        new BooksTaskQueue.PublicCatalogStatus(false, true));
        assertFalse(queue.status("KXO").available());
        assertFalse(queue.status("ZLIBRARY").available());
        var partial = queue.status("LIGHT_NOVEL");
        assertTrue(partial.available());
        assertTrue(partial.message().contains("部分榜单"));
        assertFalse(queue.status("LIGHT_NOVEL").available());
        verify(worker, times(2)).call(anyString(), anyString(), anyMap(), any());
        verifyNoInteractions(tasks);
    }

    @Test void workerClosedWithoutConfigurationAndUnknownActionsRejected() {
        var settings = new BooksProperties("127.0.0.1", 8786, "", 1, 1, 1000, false, java.util.Set.of());
        var client = new BooksWorkerClient(settings, new ObjectMapper());
        assertEquals(400, assertThrows(BusinessException.class,
                () -> client.call("quark", "publish", Map.of(), Object.class)).getCode());
        assertEquals(503, assertThrows(BusinessException.class,
                () -> client.call("quark", "status", Map.of(), Object.class)).getCode());
        assertFalse(new BooksTaskQueue(tasks, client, null).status("KXO").available());
        when(worker.call(eq("novels"), eq("status"), eq(Map.of("source", "ZLIBRARY")), eq(BooksTaskQueue.Availability.class)))
                .thenReturn(new BooksTaskQueue.Availability(true, null));
        assertTrue(queue.status("ZLIBRARY").available());
    }

    @Test void readOnlyOnlyChecksHandedOverBrowser() {
        when(worker.readOnly()).thenReturn(true);
        when(worker.browserSources()).thenReturn(java.util.Set.of(BooksProperties.BrowserSource.ZLIBRARY));
        when(worker.call("novels", "status", Map.of("source", "ZLIBRARY"), BooksTaskQueue.Availability.class))
                .thenReturn(new BooksTaskQueue.Availability(true, null));
        assertFalse(queue.status("KXO").available());
        assertTrue(queue.status("ZLIBRARY").available());
        verify(worker, times(1)).call(anyString(), anyString(), anyMap(), any());
    }

    @Test void libraryFailureIsScopedToCurrentHandoffAndRecoversWithoutReplay() throws Exception {
        var json = new ObjectMapper();
        var failed = json.readValue("""
                {"available":false,"message":"synthetic-private","reason":"HTTP_503"}
                """, BooksTaskQueue.Availability.class);
        var enabled = java.util.Set.of(BooksProperties.BrowserSource.ZLIBRARY);
        when(worker.readOnly()).thenReturn(true);
        when(worker.browserSources()).thenReturn(enabled).thenReturn(java.util.Set.of()).thenReturn(enabled);
        when(worker.call("novels", "status", Map.of("source", "ZLIBRARY"), BooksTaskQueue.Availability.class))
                .thenReturn(failed, json.readValue("{\"available\":true}", BooksTaskQueue.Availability.class));
        when(worker.call("novels", "status", Map.of("source", "LIGHT_NOVEL"), BooksTaskQueue.PublicCatalogStatus.class))
                .thenReturn(new BooksTaskQueue.PublicCatalogStatus(true, false));
        var controller = new BooksTaskController(mock(AuthService.class), queue);
        var current = controller.status("ZLIBRARY").data();
        assertFalse(current.available());
        assertTrue(current.message().contains("HTTP 503"));
        assertFalse(current.message().matches(".*(登录|掉线|没有结果|没有匹配|synthetic-private).*"));
        assertTrue(controller.status("LIGHT_NOVEL").data().available());
        var closed = controller.status("ZLIBRARY").data();
        assertFalse(closed.available());
        assertTrue(closed.message().contains("未接入"));
        assertFalse(closed.message().contains("503"));
        var recovered = controller.status("ZLIBRARY").data();
        assertTrue(recovered.available());
        assertFalse(recovered.message().contains("503"));
        verify(worker, times(2)).call("novels", "status", Map.of("source", "ZLIBRARY"), BooksTaskQueue.Availability.class);
        verify(worker, times(3)).call(anyString(), anyString(), anyMap(), any());
        verifyNoInteractions(tasks);
    }

    @Test void onlyFixedLibraryReasonsCanChangeTheStatusMessage() {
        when(worker.readOnly()).thenReturn(true);
        when(worker.browserSources()).thenReturn(java.util.Set.of(BooksProperties.BrowserSource.ZLIBRARY));
        for (String reason : new String[]{null, "HTTP_503 synthetic-private", "503", "LOGIN_TIMEOUT", "synthetic-private"}) {
            when(worker.call("novels", "status", Map.of("source", "ZLIBRARY"), BooksTaskQueue.Availability.class))
                    .thenReturn(new BooksTaskQueue.Availability(false, reason));
            assertEquals("暂时无法确认 Z-Library 是否可用，请稍后再检查。", queue.status("ZLIBRARY").message());
        }
        Map.of("LOGIN_REQUIRED", "登录页面", "CHALLENGE", "人工验证", "ORIGIN_REJECTED", "允许的站点",
                "NO_RESPONSE", "没有返回响应", "HTTP_REJECTED", "未收到成功响应").forEach((reason, expected) -> {
            when(worker.call("novels", "status", Map.of("source", "ZLIBRARY"), BooksTaskQueue.Availability.class))
                    .thenReturn(new BooksTaskQueue.Availability(false, reason));
            assertTrue(queue.status("ZLIBRARY").message().contains(expected));
        });
        verifyNoInteractions(tasks);
    }
}
