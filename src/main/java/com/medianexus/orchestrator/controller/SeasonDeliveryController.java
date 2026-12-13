package com.medianexus.orchestrator.controller;

import com.medianexus.orchestrator.common.response.ApiResponse;
import com.medianexus.orchestrator.service.AuthService;
import com.medianexus.orchestrator.service.SeasonDelivery;
import com.medianexus.orchestrator.service.SeasonDelivery.*;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/resources/season-delivery")
public class SeasonDeliveryController {
    private final AuthService auth;
    private final SeasonDelivery delivery;

    SeasonDeliveryController(AuthService auth, SeasonDelivery delivery) {
        this.auth = auth;
        this.delivery = delivery;
    }

    @PostMapping("/check")
    @Operation(summary = "核对季度正片、标准播放入口、精确收录与合并库存")
    public ApiResponse<Stock> check(@Valid @RequestBody Target target) {
        var user = auth.requireCurrentUser();
        Stock stock = delivery.check(target);
        if (!"ADMIN".equalsIgnoreCase(user.getRole()))
            stock = new Stock(stock.checked(), stock.blocked(), null, stock.episodes());
        return ApiResponse.success(stock);
    }

    @PostMapping("/repair/{episode}")
    @Operation(summary = "仅补建缺失入口或通知收录，禁止覆盖既有文件")
    public ApiResponse<Stock> repair(@Valid @RequestBody Target target, @PathVariable int episode) {
        auth.requireAdminUser();
        return ApiResponse.success(delivery.repair(target, episode));
    }
}
