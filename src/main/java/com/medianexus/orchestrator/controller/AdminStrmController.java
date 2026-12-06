package com.medianexus.orchestrator.controller;

import com.medianexus.orchestrator.common.response.ApiResponse;
import com.medianexus.orchestrator.integration.smartstrm.SmartStrmTaskMonitor;
import com.medianexus.orchestrator.integration.smartstrm.SmartStrmTaskRun;
import jakarta.validation.Valid;
import com.medianexus.orchestrator.service.AuthService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/admin/strm/tasks")
@Tag(name = "STRM 任务", description = "管理员查看 SmartStrm 任务状态、脱敏日志并运行已有单任务")
public class AdminStrmController {
    private final AuthService auth;
    private final SmartStrmTaskMonitor monitor;
    private final SmartStrmTaskRun runs;

    public AdminStrmController(AuthService auth, SmartStrmTaskMonitor monitor, SmartStrmTaskRun runs) {
        this.auth = auth;
        this.monitor = monitor;
        this.runs = runs;
    }

    @GetMapping
    @Operation(summary = "读取全部 STRM 任务及运行状态")
    public ApiResponse<SmartStrmTaskMonitor.TaskList> tasks() {
        auth.requireAdminUser();
        return ApiResponse.success(monitor.tasks());
    }

    @GetMapping("/log")
    @Operation(summary = "读取所选 STRM 任务的最近脱敏日志")
    public ApiResponse<SmartStrmTaskMonitor.TaskLog> log(
            @Parameter(description = "任务列表返回的任务编号") @RequestParam String taskId) {
        auth.requireAdminUser();
        return ApiResponse.success(monitor.log(taskId));

    }

    @PostMapping("/run")
    @Operation(summary = "运行已有单个 STRM 任务", description = "仅接受真实任务编号与 UUID requestId；受理不代表完成，结果未知时不自动重试")
    public ApiResponse<SmartStrmTaskRun.Result> run(@Valid @RequestBody SmartStrmTaskRun.Request request) {
        auth.requireAdminUser();
        return ApiResponse.success(runs.run(request));
    }
}
