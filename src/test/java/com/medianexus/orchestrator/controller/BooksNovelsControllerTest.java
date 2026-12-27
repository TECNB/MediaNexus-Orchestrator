package com.medianexus.orchestrator.controller;

import com.medianexus.orchestrator.integration.books.BooksWorkerClient;
import com.medianexus.orchestrator.service.AuthService;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class BooksNovelsControllerTest {
    private final AuthService auth = mock(AuthService.class);
    private final BooksWorkerClient worker = mock(BooksWorkerClient.class);
    private final BooksNovelsController controller = new BooksNovelsController(auth, worker);
    private final BooksNovelsController.Search search = new BooksNovelsController.Search(
            BooksNovelsController.Source.ZLIBRARY, " 星河 ");
    private final String item = "nov_" + "a".repeat(32);

    @Test
    void deniesBothActionsBeforeWorkerAccess() {
        when(auth.requireAdminUser()).thenThrow(new SecurityException());
        assertThrows(SecurityException.class, () -> controller.search(search));
        assertThrows(SecurityException.class, () -> controller.cover(new BooksNovelsController.Selection(item)));
        verifyNoInteractions(worker);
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
