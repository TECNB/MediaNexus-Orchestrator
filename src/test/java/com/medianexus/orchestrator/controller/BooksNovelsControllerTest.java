package com.medianexus.orchestrator.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.config.BooksProperties;
import com.medianexus.orchestrator.integration.books.BooksWorkerClient;
import com.medianexus.orchestrator.service.AuthService;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class BooksNovelsControllerTest {
    private final AuthService auth = mock(AuthService.class);
    private final BooksWorkerClient worker = mock(BooksWorkerClient.class);
    private final BooksNovelsController controller = new BooksNovelsController(auth, worker);
    private final BooksNovelsController.Search search = new BooksNovelsController.Search(
            BooksNovelsController.Source.ZLIBRARY, " 星河 ");
    private final String item = "nov_" + "a".repeat(32);
    private final BooksNovelsController.Search light = new BooksNovelsController.Search(
            BooksNovelsController.Source.LIGHT_NOVEL, " 3897 ");

    @Test
    void deniesBothActionsBeforeWorkerAccess() {
        when(auth.requireAdminUser()).thenThrow(new SecurityException());
        assertThrows(SecurityException.class, () -> controller.search(light));
        assertThrows(SecurityException.class, () -> controller.search(search));
        assertThrows(SecurityException.class, () -> controller.cover(new BooksNovelsController.Selection(item)));
        verifyNoInteractions(worker);
    }

    @Test
    void disabledSourceIsRejectedBeforeWorkerCall() {
        var settings = new BooksProperties("127.0.0.1", 8786, "x".repeat(32), 15, 180, 1000, true,
                java.util.Set.of(com.medianexus.orchestrator.dto.books.BooksTask.Source.LIGHT_NOVEL));
        var client = spy(new BooksWorkerClient(settings, new ObjectMapper()));
        var restricted = new BooksNovelsController(auth, client);
        var catalog = new BooksNovelsController.Catalog(true, "仅供浏览", List.of());
        doReturn(catalog).when(client).call("novels", "search", Map.of("source", "LIGHT_NOVEL", "query", "3897"),
                BooksNovelsController.Catalog.class);
        assertSame(catalog, restricted.search(light).data());
        assertEquals(403, assertThrows(BusinessException.class, () -> restricted.search(search)).getCode());
        assertEquals(403, assertThrows(BusinessException.class,
                () -> restricted.cover(new BooksNovelsController.Selection(item))).getCode());
        verify(auth, times(3)).requireAdminUser();
    }

    @Test
    void returnsUnavailableWithoutInventingResultsAndUsesOnlyServerIdForCover() {
        var catalog = new BooksNovelsController.Catalog(false, "需要登录", List.of());
        var cover = new BooksNovelsController.Cover(null);
        when(worker.call("novels", "search", Map.of("source", "ZLIBRARY", "query", "星河"),
                BooksNovelsController.Catalog.class)).thenReturn(catalog);
        when(worker.call("novels", "cover", Map.of("itemId", item), BooksNovelsController.Cover.class))
                .thenReturn(cover);
        assertSame(catalog, controller.search(search).data());
        assertSame(cover, controller.cover(new BooksNovelsController.Selection(item)).data());
        verify(auth, times(2)).requireAdminUser();
    }
}
