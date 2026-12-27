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
        assertThrows(BusinessException.class, controller::browserSources);
        assertThrows(BusinessException.class, () -> controller.submit(key, choice));
        assertThrows(BusinessException.class, controller::recent);
        assertThrows(BusinessException.class, () -> controller.detail(id));
        assertThrows(BusinessException.class, () -> controller.resume(id, 1));
        assertThrows(BusinessException.class, () -> controller.status("KXO"));
        verifyNoInteractions(tasks, worker);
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
                .thenReturn(new BooksTaskQueue.Availability(true));
        assertTrue(queue.status("ZLIBRARY").available());
    }

    @Test void readOnlyOnlyChecksHandedOverBrowser() {
        when(worker.readOnly()).thenReturn(true);
        when(worker.browserSources()).thenReturn(java.util.Set.of(BooksProperties.BrowserSource.ZLIBRARY));
        when(worker.call("novels", "status", Map.of("source", "ZLIBRARY"), BooksTaskQueue.Availability.class))
                .thenReturn(new BooksTaskQueue.Availability(true));
        assertFalse(queue.status("KXO").available());
        assertTrue(queue.status("ZLIBRARY").available());
        verify(worker, times(1)).call(anyString(), anyString(), anyMap(), any());
    }
}
