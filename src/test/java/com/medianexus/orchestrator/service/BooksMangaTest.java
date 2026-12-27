package com.medianexus.orchestrator.service;

import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import com.medianexus.orchestrator.controller.BooksMangaController;
import com.medianexus.orchestrator.dto.BooksManga.Catalog;
import com.medianexus.orchestrator.dto.BooksManga.Group;
import com.medianexus.orchestrator.dto.BooksManga.Preference;
import com.medianexus.orchestrator.dto.BooksManga.Stock;
import com.medianexus.orchestrator.dto.BooksManga.Volume;
import com.medianexus.orchestrator.integration.books.BooksWorkerClient;
import com.medianexus.orchestrator.model.User;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class BooksMangaTest {
    private final AuthService auth = mock(AuthService.class);
    private final BooksWorkerClient worker = mock(BooksWorkerClient.class);
    private final BooksMangaSubscriptions subscriptions = mock(BooksMangaSubscriptions.class);
    private final BooksMangaController controller = new BooksMangaController(auth, worker, subscriptions);
    private final Preference auto = new Preference("42", false, true);
    private final Volume fresh = new Volume("KXO:42:1002", "卷02", Group.VOLUME, Stock.MISSING, 12L);

    @Test
    void allEndpointsRequireAdminBeforeReadingOrWriting() {
        when(auth.requireAdminUser()).thenThrow(new BusinessException(ErrorCode.FORBIDDEN));
        assertThrows(BusinessException.class, () -> controller.search("合成"));
        assertThrows(BusinessException.class, () -> controller.cover("42"));
        assertThrows(BusinessException.class, () -> controller.volumes("42"));
        assertThrows(BusinessException.class, () -> controller.subscription(auto));
        assertThrows(BusinessException.class, controller::subscriptions);
        verifyNoInteractions(worker, subscriptions);
    }

    @Test
    void followOnlyAndDownloadOnlyAreIndependent() {
        var catalog = new Catalog(List.of(fresh,
                new Volume("KXO:42:1001", "卷01", Group.VOLUME, Stock.MISSING, 10L),
                new Volume("KXO:42:2001", "话包", Group.CHAPTER, Stock.MISSING, 20L),
                new Volume("KXO:42:3001", "番外", Group.EXTRA, Stock.MISSING, 30L),
                new Volume("KXO:42:1003", "卷03", Group.VOLUME, Stock.OTHER, 10L)), true, 12L);
        assertEquals(List.of(fresh.itemId()), evaluate(auto, catalog).itemIds());
        var follow = evaluate(new Preference("42", true, false), catalog);
        assertTrue(follow.itemIds().isEmpty());
        assertTrue(follow.message().contains("仅提醒"));
    }

    @Test
    void inventoryOrQuotaUncertaintyStopsAutomaticSelection() {
        assertTrue(evaluate(auto, new Catalog(List.of(fresh), false, 100L)).itemIds().isEmpty());
        assertTrue(evaluate(auto, new Catalog(List.of(fresh), true, 11L)).itemIds().isEmpty());
        assertTrue(evaluate(auto, new Catalog(List.of(fresh), true, null)).itemIds().isEmpty());
        for (Stock state : List.of(Stock.AMBIGUOUS, Stock.UNKNOWN)) {
            var uncertain = new Volume("KXO:42:1003", "卷03", Group.VOLUME, state, 10L);
            assertTrue(evaluate(auto, new Catalog(List.of(fresh, uncertain), true, 100L)).itemIds().isEmpty());
        }
    }

    @Test
    void adminReadsVerifiedCatalog() {
        User admin = new User();
        admin.setId(7L);
        when(auth.requireAdminUser()).thenReturn(admin);
        var catalog = new Catalog(List.of(fresh), true, 12L);
        when(worker.call("manga", "volumes", Map.of("bookId", "42"), Catalog.class)).thenReturn(catalog);
        when(subscriptions.get(7, "42")).thenReturn(new BooksMangaSubscriptions.Subscription(7, auto, List.of(), ""));
        assertEquals(catalog, controller.volumes("42").data().catalog());
    }

    private BooksMangaSubscriptions.Update evaluate(Preference preference, Catalog catalog) {
        return BooksMangaSubscriptions.evaluate(new BooksMangaSubscriptions.Subscription(
                7, preference, List.of("KXO:42:1001"), ""), catalog);
    }
}
