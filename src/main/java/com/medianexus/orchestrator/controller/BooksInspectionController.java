package com.medianexus.orchestrator.controller;

import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import com.medianexus.orchestrator.common.response.ApiResponse;
import com.medianexus.orchestrator.dto.BooksInspectionDetail;
import com.medianexus.orchestrator.integration.books.BooksWorkerClient;
import com.medianexus.orchestrator.service.AuthService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@Tag(name = "管理员书库检查")
@RequestMapping("/api/v1/books/inspection")
public class BooksInspectionController {
    private final AuthService auth;
    private final BooksWorkerClient worker;

    public BooksInspectionController(AuthService auth, BooksWorkerClient worker) {
        this.auth = auth;
        this.worker = worker;
    }

    @Operation(summary = "查看任务内各项文件检查与修复依据")
    @GetMapping("/{taskId}")
    public ApiResponse<BooksInspectionDetail> detail(@PathVariable String taskId) {
        auth.requireAdminUser();
        if (!taskId.matches("[A-Za-z0-9_-]{1,128}")) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "任务编号无效");
        }
        return ApiResponse.success(worker.call("inspection", "detail", Map.of("taskId", taskId), BooksInspectionDetail.class));
    }
}
