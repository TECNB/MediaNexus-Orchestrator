package com.medianexus.orchestrator.controller;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import com.medianexus.orchestrator.common.exception.GlobalExceptionHandler;
import com.medianexus.orchestrator.integration.smartstrm.SmartStrmTaskMonitor;
import com.medianexus.orchestrator.integration.smartstrm.SmartStrmTaskRun;
import com.medianexus.orchestrator.service.AuthService;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class AdminStrmControllerTest {
    final AuthService auth = mock(AuthService.class);
    final SmartStrmTaskMonitor monitor = mock(SmartStrmTaskMonitor.class);
    final SmartStrmTaskRun runs = mock(SmartStrmTaskRun.class);
    final org.springframework.test.web.servlet.MockMvc mvc = MockMvcBuilders
            .standaloneSetup(new AdminStrmController(auth, monitor, runs))
            .setControllerAdvice(new GlobalExceptionHandler()).build();
    final String body = "{\"taskId\":\"Quark\",\"requestId\":\"b3da792f-c45e-427c-852b-3c18b0cf627a\"}";

    @Test void deniesAllOperationsBeforeAccessingUpstream() throws Exception {
        when(auth.requireAdminUser()).thenThrow(new BusinessException(ErrorCode.FORBIDDEN, "无权限", HttpStatus.FORBIDDEN));
        mvc.perform(get("/api/v1/admin/strm/tasks")).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/admin/strm/tasks/log").param("taskId", "Quark")).andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/admin/strm/tasks/run").contentType("application/json").content(body))
                .andExpect(status().isForbidden());
        verifyNoInteractions(monitor, runs);
    }

    @Test void exposesOnlyCamelCaseReadViews() throws Exception {
        when(monitor.tasks()).thenReturn(new SmartStrmTaskMonitor.TaskList(
                List.of(new SmartStrmTaskMonitor.Task("Quark", "夸克 · 国产剧", "夸克", false, "/TV", null)), Instant.EPOCH));
        when(monitor.log("Quark")).thenReturn(new SmartStrmTaskMonitor.TaskLog("Quark", "日志", false, Instant.EPOCH));
        mvc.perform(get("/api/v1/admin/strm/tasks")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.tasks[0].label").value("夸克 · 国产剧"))
                .andExpect(jsonPath("$.data.tasks[0].sourcePath").value("/TV"))
                .andExpect(jsonPath("$.data.fetchedAt").exists())
                .andExpect(jsonPath("$.data.tasks[0].config").doesNotExist());
        mvc.perform(get("/api/v1/admin/strm/tasks/log").param("taskId", "Quark")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.taskId").value("Quark"));
        verify(auth, times(2)).requireAdminUser();
    }

    @Test void returnsCamelCaseSubmissionIncludingUnknownWithoutFailureEnvelope() throws Exception {
        when(runs.run(any())).thenReturn(new SmartStrmTaskRun.Result("Quark", "UNKNOWN", "结果待核实"));
        mvc.perform(post("/api/v1/admin/strm/tasks/run").contentType("application/json").content(body))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.taskId").value("Quark"))
                .andExpect(jsonPath("$.data.status").value("UNKNOWN"))
                .andExpect(jsonPath("$.data.message").value("结果待核实"));
        verify(auth).requireAdminUser();
    }

    @Test void rejectsMissingInvalidUuidAndControlCharactersWithoutUpstream() throws Exception {
        for (String invalid : List.of("{}", "{\"taskId\":\"Quark\",\"requestId\":\"invalid\"}",
                "{\"taskId\":\"bad\\nname\",\"requestId\":\"b3da792f-c45e-427c-852b-3c18b0cf627a\"}")) {
            mvc.perform(post("/api/v1/admin/strm/tasks/run").contentType("application/json").content(invalid))
                    .andExpect(status().isBadRequest());
        }
        verifyNoInteractions(runs, monitor);
    }

    @Test void mapsRunningConflictAndUnknownTaskTo409And404() throws Exception {
        when(runs.run(any())).thenThrow(new BusinessException(ErrorCode.CONFLICT, "运行中", HttpStatus.CONFLICT));
        mvc.perform(post("/api/v1/admin/strm/tasks/run").contentType("application/json").content(body))
                .andExpect(status().isConflict());
        doThrow(new BusinessException(ErrorCode.NOT_FOUND, "不存在", HttpStatus.NOT_FOUND)).when(runs).run(any());
        mvc.perform(post("/api/v1/admin/strm/tasks/run").contentType("application/json").content(body))
                .andExpect(status().isNotFound());
    }
}
