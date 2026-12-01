package com.medianexus.orchestrator.controller;

import com.medianexus.orchestrator.common.response.ApiResponse;
import com.medianexus.orchestrator.service.StrmDeliveryRecovery;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/admin/strm-delivery")
public class StrmDeliveryRecoveryController {
    private final StrmDeliveryRecovery recovery;
    public StrmDeliveryRecoveryController(StrmDeliveryRecovery recovery) { this.recovery = recovery; }

    @PostMapping("/adult/{taskId}/recover")
    public ApiResponse<String> recoverAdult(@PathVariable String taskId) {
        recovery.recoverAdult(taskId);
        return ApiResponse.success("已继续正式交付验收，未重新下载");
    }
}
