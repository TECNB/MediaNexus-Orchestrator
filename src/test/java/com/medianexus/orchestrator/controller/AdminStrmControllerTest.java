package com.medianexus.orchestrator.controller;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import com.medianexus.orchestrator.common.exception.GlobalExceptionHandler;
import com.medianexus.orchestrator.integration.smartstrm.SmartStrmTaskMonitor;
import com.medianexus.orchestrator.service.AuthService;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class AdminStrmControllerTest {
    final AuthService auth = mock(AuthService.class);
    final SmartStrmTaskMonitor monitor = mock(SmartStrmTaskMonitor.class);
    final org.springframework.test.web.servlet.MockMvc mvc = MockMvcBuilders
            .standaloneSetup(new AdminStrmController(auth, monitor))
            .setControllerAdvice(new GlobalExceptionHandler()).build();

    @Test void deniesBothReadsBeforeAccessingUpstream() throws Exception {
        when(auth.requireAdminUser()).thenThrow(new BusinessException(ErrorCode.FORBIDDEN, "无权限", HttpStatus.FORBIDDEN));
        mvc.perform(get("/api/v1/admin/strm/tasks")).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/admin/strm/tasks/log").param("taskId", "Quark")).andExpect(status().isForbidden());
        verifyNoInteractions(monitor);
    }

    @Test void exposesOnlyCamelCaseReadViews() throws Exception {
        when(monitor.tasks()).thenReturn(new SmartStrmTaskMonitor.TaskList(
                List.of(new SmartStrmTaskMonitor.Task("Quark", "夸克 · 国产剧", "夸克", false)), Instant.EPOCH));
        when(monitor.log("Quark")).thenReturn(new SmartStrmTaskMonitor.TaskLog("Quark", "日志", false, Instant.EPOCH));
        mvc.perform(get("/api/v1/admin/strm/tasks")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.tasks[0].label").value("夸克 · 国产剧"))
                .andExpect(jsonPath("$.data.fetchedAt").exists())
                .andExpect(jsonPath("$.data.tasks[0].config").doesNotExist());
        mvc.perform(get("/api/v1/admin/strm/tasks/log").param("taskId", "Quark")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.taskId").value("Quark"));
        verify(auth, times(2)).requireAdminUser();
    }
}
