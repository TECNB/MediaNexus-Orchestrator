package com.medianexus.orchestrator.controller;

import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import com.medianexus.orchestrator.integration.books.BooksWorkerClient;
import com.medianexus.orchestrator.service.AuthService;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BooksQuarkControllerTest {
    private final AuthService auth = mock(AuthService.class);
    private final BooksWorkerClient worker = mock(BooksWorkerClient.class);
    private final BooksQuarkController controller = new BooksQuarkController(auth, worker);

    @Test void adminCanBrowseRoot() {
        var listing = new BooksQuarkController.Listing(List.of(), List.of(), false);
        when(worker.call("quark", "browse", Map.of(), BooksQuarkController.Listing.class)).thenReturn(listing);
        assertSame(listing, controller.browse(Map.of()).data());
        verify(auth).requireAdminUser();
    }

    @Test void rejectsNonAdminBeforeCallingWorker() {
        var denied = new BusinessException(ErrorCode.FORBIDDEN);
        when(auth.requireAdminUser()).thenThrow(denied);
        assertSame(denied, assertThrows(BusinessException.class, () -> controller.browse(Map.of())));
        verifyNoInteractions(worker);
    }

    @Test void rejectsPathsAndShareLinks() {
        for (String field : List.of("path", "folderId", "query", "url")) {
            assertThrows(BusinessException.class, () -> controller.browse(Map.of(field, "../private")));
        }
        assertThrows(BusinessException.class, () -> controller.browse(Map.of("query", "pan.quark.cn")));
        verifyNoInteractions(worker);
    }

    @Test void missingResponseIsNotAnEmptyDirectory() {
        assertThrows(BusinessException.class, () -> controller.browse(Map.of()));
    }
}
