package com.medianexus.orchestrator.controller;

import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import com.medianexus.orchestrator.dto.BooksInspectionDetail;
import com.medianexus.orchestrator.integration.books.BooksWorkerClient;
import com.medianexus.orchestrator.service.AuthService;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class BooksInspectionControllerTest {
    private final AuthService auth = mock(AuthService.class);
    private final BooksWorkerClient worker = mock(BooksWorkerClient.class);
    private final BooksInspectionController controller = new BooksInspectionController(auth, worker);

    @Test
    void readsOnlyTheRequestedTask() {
        var result = new BooksInspectionDetail(List.of());
        when(worker.call("inspection", "detail", Map.of("taskId", "task-1"), BooksInspectionDetail.class)).thenReturn(result);
        assertSame(result, controller.detail("task-1").data());
        verify(auth).requireAdminUser();
    }

    @Test
    void deniesNonAdminBeforeReading() {
        doThrow(new BusinessException(ErrorCode.FORBIDDEN)).when(auth).requireAdminUser();
        assertThrows(BusinessException.class, () -> controller.detail("task-1"));
        verifyNoInteractions(worker);
    }

    @Test
    void refusesPathsAndPropagatesUnavailable() {
        assertThrows(BusinessException.class, () -> controller.detail("../task"));
        verifyNoInteractions(worker);
        var failure = new BusinessException(ErrorCode.SERVICE_UNAVAILABLE);
        when(worker.call("inspection", "detail", Map.of("taskId", "task"), BooksInspectionDetail.class)).thenThrow(failure);
        assertSame(failure, assertThrows(BusinessException.class, () -> controller.detail("task")));
    }
}
