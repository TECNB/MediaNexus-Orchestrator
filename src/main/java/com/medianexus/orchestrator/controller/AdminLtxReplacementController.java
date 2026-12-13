package com.medianexus.orchestrator.controller;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.medianexus.orchestrator.common.response.ApiResponse;
import com.medianexus.orchestrator.service.AuthService;
import com.medianexus.orchestrator.service.ltx.LtxReplacementService;
import com.medianexus.orchestrator.service.ltx.LtxRunReport;
import com.medianexus.orchestrator.service.ltx.LtxReplacementService.View;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;

@Tag(name = "LTX 原位替换", description = "管理员策略、轮次与全量明细")
@RestController
@RequestMapping("/api/v1/admin/ltx-replacement")
public class AdminLtxReplacementController {

    private final AuthService auth;
    private final LtxReplacementService service;

    public AdminLtxReplacementController(AuthService auth, LtxReplacementService service) {
        this.auth = auth;
        this.service = service;
    }

    @GetMapping("/runs")
    @Operation(summary = "分页读取最近替换历史", description = "按结束时间倒序，每页五轮，仅包含已结束轮次")
    public ApiResponse<LtxRunReport.History> history(@RequestParam(defaultValue = "1") int page) {
        auth.requireAdminUser();
        return ApiResponse.success(service.history(page));
    }

    @GetMapping("/runs/{runId}")
    @Operation(summary = "读取替换进度", description = "已结束轮次返回归档时的只读快照")
    public ApiResponse<LtxRunReport> report(@PathVariable String runId) {
        auth.requireAdminUser();
        return ApiResponse.success(service.report(runId));
    }

    @GetMapping("/runs/{runId}/items")
    @Operation(summary = "读取指定 LTX 轮次的结构化明细", description = "支持 outcome、reason_code、关键词和 10/20/50 分页；跳过原因计数独立于筛选。")
    public ApiResponse<LtxReplacementService.ItemsPage> items(@PathVariable String runId,
            @RequestParam(required = false) String outcome,
            @RequestParam(name = "reason_code", required = false) String reasonCode,
            @RequestParam(name = "q", required = false) String query,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(name = "page_size", defaultValue = "20") int pageSize) {
        auth.requireAdminUser();
        return ApiResponse.success(service.items(runId, outcome, reasonCode, query, page, pageSize));
    }

    @GetMapping
    @Operation(summary = "读取 LTX 已保存策略与轮次")
    public ApiResponse<View> get() {
        auth.requireAdminUser();
        return ApiResponse.success(service.view());
    }

    @PutMapping
    @Operation(summary = "保存 LTX 策略")
    public ApiResponse<View> save(@RequestBody SaveRequest request) {
        auth.requireAdminUser();
        return ApiResponse.success(service.save(request.enabled(), request.dailyDays(), request.weeklyDays()));
    }

    @PostMapping("/runs/{runId}/pause")
    @Operation(summary = "完成在途项后暂停领取，须手动继续原轮")
    public ApiResponse<View> pause(@PathVariable String runId) {
        auth.requireAdminUser();
        return ApiResponse.success(service.pause(runId));
    }

    @PostMapping("/runs")
    @Operation(summary = "启动 LTX 轮次", description = "按已保存策略执行；有未完成轮次时沿原身份核实续接。")
    public ApiResponse<View> run(@RequestBody RunRequest request) {
        auth.requireAdminUser();
        return ApiResponse.success(service.start(request.scope()));
    }

    @PostMapping("/tasks/{taskId}/resume")
    @Operation(summary = "核实并续接原 LTX 单项任务", description = "沿用原下载和交付身份，不重新扫描或创建其他作品任务；未知写入只读核实，不重复提交。")
    public ApiResponse<View> resume(@PathVariable String taskId) {
        auth.requireAdminUser();
        return ApiResponse.success(service.resumeTask(taskId));
    }

    public record SaveRequest(boolean enabled, @JsonProperty("daily_days") int dailyDays,
            @JsonProperty("weekly_days") int weeklyDays) {
    }

    public record RunRequest(String scope) {
    }
}
