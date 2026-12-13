package com.medianexus.orchestrator.controller;

import com.medianexus.orchestrator.common.response.ApiResponse;
import com.medianexus.orchestrator.service.AuthService;
import com.medianexus.orchestrator.service.MetadataCompletionService;
import com.medianexus.orchestrator.service.MetadataCompletionService.*;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/admin/metadata-completion")
public class AdminMetadataCompletionController {
    private final AuthService auth;
    private final MetadataCompletionService service;

    public AdminMetadataCompletionController(AuthService auth, MetadataCompletionService service) {
        this.auth = auth;
        this.service = service;
    }

    @GetMapping
    @Operation(summary="读取元数据补全设置及最近检查结果")
    public ApiResponse<Overview> overview() {
        auth.requireAdminUser();
        return ApiResponse.success(service.overview());
    }

    @PutMapping("/settings")
    @Operation(summary="更新入库与每日检查设置")
    public ApiResponse<Overview> configure(@Valid @RequestBody Settings settings) {
        auth.requireAdminUser();
        return ApiResponse.success(service.configure(settings));
    }

    @PostMapping("/check")
    @Operation(summary="检查全部影片或已登记单项")
    public ApiResponse<Overview> check(@Valid @RequestBody(required=false) Action action) {
        auth.requireAdminUser();
        return ApiResponse.success(service.start(action));
    }

    @PostMapping("/defer")
    @Operation(summary="暂缓或恢复异常提醒")
    public ApiResponse<Overview> defer(@Valid @RequestBody Action action) {
        auth.requireAdminUser();
        return ApiResponse.success(service.defer(action));
    }
}
