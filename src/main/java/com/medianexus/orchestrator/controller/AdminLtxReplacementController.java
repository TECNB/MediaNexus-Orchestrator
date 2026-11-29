package com.medianexus.orchestrator.controller;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.medianexus.orchestrator.common.response.ApiResponse;
import com.medianexus.orchestrator.service.AuthService;
import com.medianexus.orchestrator.service.ltx.LtxReplacementService;
import com.medianexus.orchestrator.service.ltx.LtxReplacementService.View;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/admin/ltx-replacement")
public class AdminLtxReplacementController {

    private final AuthService auth;
    private final LtxReplacementService service;

    public AdminLtxReplacementController(AuthService auth, LtxReplacementService service) {
        this.auth = auth;
        this.service = service;
    }

    @GetMapping
    public ApiResponse<View> get() {
        auth.requireAdminUser();
        return ApiResponse.success(service.view());
    }

    @PutMapping
    public ApiResponse<View> save(@RequestBody SaveRequest request) {
        auth.requireAdminUser();
        return ApiResponse.success(service.save(request.enabled(), request.dailyDays(), request.weeklyDays()));
    }

    @PostMapping("/runs")
    public ApiResponse<View> run(@RequestBody RunRequest request) {
        auth.requireAdminUser();
        return ApiResponse.success(service.start(request.scope()));
    }

    public record SaveRequest(boolean enabled, @JsonProperty("daily_days") int dailyDays,
            @JsonProperty("weekly_days") int weeklyDays) {
    }

    public record RunRequest(String scope) {
    }
}
