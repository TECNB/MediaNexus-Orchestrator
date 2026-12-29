package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import com.medianexus.orchestrator.dto.books.BooksTask.Source;
import com.medianexus.orchestrator.controller.BooksMangaController;
import com.medianexus.orchestrator.dto.BooksManga.Catalog;
import com.medianexus.orchestrator.dto.BooksManga.Cover;
import com.medianexus.orchestrator.dto.BooksManga.Group;
import com.medianexus.orchestrator.dto.BooksManga.OnlineCover;
import com.medianexus.orchestrator.dto.BooksManga.OnlineInspect;
import com.medianexus.orchestrator.dto.BooksManga.OnlineMangaItem;
import com.medianexus.orchestrator.dto.BooksManga.OnlineSearch;
import com.medianexus.orchestrator.dto.BooksManga.OnlineSource;
import com.medianexus.orchestrator.dto.BooksManga.OnlineSources;
import com.medianexus.orchestrator.dto.BooksManga.OnlineSubscribeRequest;
import com.medianexus.orchestrator.dto.BooksManga.OnlineSubscribeResult;
import com.medianexus.orchestrator.dto.BooksManga.Preference;
import com.medianexus.orchestrator.dto.BooksManga.ResolvedCatalog;
import com.medianexus.orchestrator.dto.BooksManga.Search;
import com.medianexus.orchestrator.dto.BooksManga.Stock;
import com.medianexus.orchestrator.dto.BooksManga.Volume;
import com.medianexus.orchestrator.integration.books.BooksWorkerClient;
import com.medianexus.orchestrator.model.User;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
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
        assertThrows(BusinessException.class, () -> controller.cover("42", null));
        assertThrows(BusinessException.class, () -> controller.cover(null, "A1"));
        assertThrows(BusinessException.class, () -> controller.volumes("42", null));
        assertThrows(BusinessException.class, () -> controller.volumes(null, "a12B9"));
        assertThrows(BusinessException.class, () -> controller.subscription(auto));
        assertThrows(BusinessException.class, controller::subscriptions);
        assertThrows(BusinessException.class, controller::onlineSources);
        assertThrows(BusinessException.class, () -> controller.onlineSearch("异人之下", null));
        assertThrows(BusinessException.class, () -> controller.onlineCover(12L));
        assertThrows(BusinessException.class, () -> controller.onlineInspect(12L));
        assertThrows(BusinessException.class, () -> controller.onlineSubscribe(new OnlineSubscribeRequest(12L, true)));
        verifyNoInteractions(worker, subscriptions);
    }

    @Test
    void onlineEndpointsRequireEnabledBooksWithoutKxoAndDelegateToWorker() {
        when(auth.requireAdminUser()).thenReturn(mockAdmin());
        var sources = new OnlineSources(List.of(new OnlineSource("101", "Komiic", "zh", "Komiic (ZH)")));
        when(worker.call("manga", "onlineSources", Map.of(), OnlineSources.class)).thenReturn(sources);
        assertEquals(sources, controller.onlineSources().data());
        verify(worker).requireEnabled();

        var search = new OnlineSearch(List.of(new OnlineMangaItem(501L, "101", "Komiic (ZH)", "异人之下", true, false, List.of())), List.of());
        when(worker.call("manga", "onlineSearch", Map.of("query", "异人之下", "sourceIds", List.of("101")), OnlineSearch.class))
                .thenReturn(search);
        assertEquals(search, controller.onlineSearch(" 异人之下 ", List.of("101")).data());

        var cover = new OnlineCover("abc", "image/jpeg");
        when(worker.call("manga", "onlineCover", Map.of("mangaId", 501L), OnlineCover.class)).thenReturn(cover);
        assertEquals(cover, controller.onlineCover(501L).data());

        var inspect = new OnlineInspect(501L, "异人之下", "米二", "ONGOING", 700, "第700话", false, List.of(),
                true, 1080, 1536, 147456L, "JPEG", null);
        when(worker.call("manga", "onlineInspect", Map.of("mangaId", 501L), OnlineInspect.class)).thenReturn(inspect);
        assertEquals(inspect, controller.onlineInspect(501L).data());

        var subscribed = new OnlineSubscribeResult(501L, true, List.of("在线追更"));
        when(worker.call("manga", "onlineSubscribe", Map.of("mangaId", 501L, "subscribe", true), OnlineSubscribeResult.class))
                .thenReturn(subscribed);
        assertEquals(subscribed, controller.onlineSubscribe(new OnlineSubscribeRequest(501L, true)).data());

        verifyNoInteractions(subscriptions);
    }

    @Test
    void onlineEndpointsValidateParametersBeforeCallingWorker() {
        when(auth.requireAdminUser()).thenReturn(mockAdmin());
        assertThrows(BusinessException.class, () -> controller.onlineCover(0L));
        assertThrows(BusinessException.class, () -> controller.onlineCover(-5L));
        assertThrows(BusinessException.class, () -> controller.onlineInspect(0L));
        assertThrows(BusinessException.class, () -> controller.onlineSubscribe(new OnlineSubscribeRequest(0L, true)));
        assertThrows(BusinessException.class, () -> controller.onlineSubscribe(new OnlineSubscribeRequest(10L, null)));
        assertThrows(BusinessException.class, () -> controller.onlineSearch("   ", null));
        assertThrows(BusinessException.class, () -> controller.onlineSearch("异人之下", List.of("bad/source")));
        verifyNoMoreInteractions(subscriptions);
    }

    @Test
    void coversAreBoundToVisibleWorksAndAdminWithoutExposingLocations() throws Exception {
        var json = new ObjectMapper();
        var first = "https://kmimg.moex.ink/cover/sigl/123/456/" + "a".repeat(32) + ".jpg!cover_l";
        var second = first.replace("aaaa", "bbbb");
        var results = json.readValue("""
                {"books":[{"candidateId":"A1","title":"同名","coverUrl":"%s"},
                          {"candidateId":"A2","title":"同名","coverUrl":"%s"},
                          {"candidateId":"A3","title":"无图"}]}
                """.formatted(first, second), Search.class);
        var admin = mockAdmin();
        when(auth.requireAdminUser()).thenReturn(admin);
        when(worker.call("manga", "search", Map.of("query", "合成"), Search.class)).thenReturn(results);
        var output = json.writeValueAsString(controller.search("合成"));
        assertFalse(output.contains("coverUrl") || output.contains("kmimg"));
        assertTrue(output.contains("\"hasCover\":true") && output.contains("\"hasCover\":false"));
        when(worker.call("manga", "cover", Map.of("coverUrl", first), Cover.class)).thenReturn(new Cover("one"));
        when(worker.call("manga", "cover", Map.of("coverUrl", second), Cover.class)).thenReturn(new Cover("two"));
        assertEquals("one", controller.cover(null, "A1").data().base64());
        assertEquals("two", controller.cover(null, "A2").data().base64());
        assertThrows(BusinessException.class, () -> controller.cover(null, "A3"));
        assertThrows(BusinessException.class, () -> controller.cover(null, first));
        assertThrows(BusinessException.class, () -> controller.cover("42", "A1"));
        admin.setId(8L);
        assertThrows(BusinessException.class, () -> controller.cover(null, "A1"));
        verifyNoInteractions(subscriptions);
    }

    @Test
    void coverFailureDoesNotBlockCatalogOrReopenDetail() throws Exception {
        var json = new ObjectMapper();
        var link = "https://kmimg.moex.ink/cover/sigl/123/456/" + "c".repeat(32) + ".jpg!cover_l";
        var catalog = json.readValue("""
                {"volumes":[],"automaticEligible":false,"remainingBytes":0,"coverUrl":"%s"}
                """.formatted(link), Catalog.class);
        when(auth.requireAdminUser()).thenReturn(mockAdmin());
        when(worker.call("manga", "volumes", Map.of("bookId", "42"), Catalog.class)).thenReturn(catalog);
        when(subscriptions.get(7, "42")).thenReturn(new BooksMangaSubscriptions.Subscription(7, auto, List.of(), ""));
        var details = controller.volumes("42", null);
        var output = json.writeValueAsString(details);
        assertFalse(output.contains("coverUrl") || output.contains("kmimg"));
        assertTrue(output.contains("\"hasCover\":true"));
        when(worker.call("manga", "cover", Map.of("coverUrl", link), Cover.class))
                .thenThrow(new BusinessException(ErrorCode.SERVICE_UNAVAILABLE));
        assertThrows(BusinessException.class, () -> controller.cover("42", null));
        assertEquals("42", details.data().preference().bookId());
        verify(worker).call("manga", "volumes", Map.of("bookId", "42"), Catalog.class);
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
        when(auth.requireAdminUser()).thenReturn(mockAdmin());
        var catalog = new Catalog(List.of(fresh), true, 12L);
        when(worker.call("manga", "volumes", Map.of("bookId", "42"), Catalog.class)).thenReturn(catalog);
        when(subscriptions.get(7, "42")).thenReturn(new BooksMangaSubscriptions.Subscription(7, auto, List.of(), ""));
        assertEquals(catalog, controller.volumes("42", null).data().catalog());
    }

    @Test
    void candidateIsResolvedOnceBeforeLookingUpNumericSubscription() throws Exception {
        when(auth.requireAdminUser()).thenReturn(mockAdmin());
        var json = new ObjectMapper();
        var search = json.readValue("""
                {"books":[{"candidateId":"a12B9","title":"阿衰on line"},{"bookId":"42","title":"另一版"}]}
                """, Search.class);
        assertNull(search.books().get(0).bookId());
        assertNull(search.books().get(1).candidateId());
        var payload = Map.<String, Object>of("candidateId", "a12B9");
        var resolved = json.readValue("""
                {"bookId":"42","catalog":{"volumes":[{"itemId":"KXO:42:1002","label":"卷02","group":"VOLUME",
                "stock":"MISSING","sizeBytes":12}],"automaticEligible":true,"remainingBytes":12}}
                """, ResolvedCatalog.class);
        when(worker.call("manga", "volumes", payload, ResolvedCatalog.class)).thenReturn(resolved);
        when(subscriptions.get(7, "42")).thenReturn(new BooksMangaSubscriptions.Subscription(7, auto, List.of(), ""));
        var details = controller.volumes(null, search.books().get(0).candidateId()).data();
        assertEquals(auto, details.preference());
        assertEquals(List.of(fresh), details.catalog().volumes());
        verify(worker).requireSource(Source.KXO);
        verify(worker).call("manga", "volumes", payload, ResolvedCatalog.class);
        verify(subscriptions).get(7, "42");
        verifyNoMoreInteractions(worker, subscriptions);
    }

    @Test
    void rejectsUntrustedOrConflictingIdentifiersBeforeLookup() {
        when(auth.requireAdminUser()).thenReturn(mockAdmin());
        for (var invalid : List.of("", "42", "abc", "a1/2", "a1?", "https://invalid.example/a1", "a".repeat(128) + "1")) {
            assertThrows(BusinessException.class, () -> controller.volumes(null, invalid));
        }
        assertThrows(BusinessException.class, () -> controller.volumes(null, null));
        assertThrows(BusinessException.class, () -> controller.volumes("42", "a12B9"));
        assertThrows(BusinessException.class, () -> controller.volumes("a12B9", null));
        verifyNoInteractions(worker, subscriptions);
        var catalog = new Catalog(List.of(fresh), true, 12L);
        when(worker.call("manga", "volumes", Map.of("candidateId", "a12B9"), ResolvedCatalog.class))
                .thenReturn(new ResolvedCatalog("43", catalog), new ResolvedCatalog(null, null));
        assertThrows(BusinessException.class, () -> controller.volumes(null, "a12B9"));
        assertThrows(BusinessException.class, () -> controller.volumes(null, "a12B9"));
        verifyNoInteractions(subscriptions);
    }

    private User mockAdmin() {
        User admin = new User();
        admin.setId(7L);
        return admin;
    }

    private BooksMangaSubscriptions.Update evaluate(Preference preference, Catalog catalog) {
        return BooksMangaSubscriptions.evaluate(new BooksMangaSubscriptions.Subscription(
                7, preference, List.of("KXO:42:1001"), ""), catalog);
    }
}
