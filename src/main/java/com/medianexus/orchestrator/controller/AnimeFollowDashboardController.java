package com.medianexus.orchestrator.controller;

import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import com.medianexus.orchestrator.common.response.ApiResponse;
import com.medianexus.orchestrator.integration.autobangumi.AutoBangumiClient;
import com.medianexus.orchestrator.service.AnimeFollowDashboardService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/resources/anime/follow")
@Tag(name = "动漫追更看板", description = "只读订阅与逐集任务状态，不改变启用状态或提交下载")
public class AnimeFollowDashboardController {
    private final AnimeFollowDashboardService dashboard;
    public AnimeFollowDashboardController(AnimeFollowDashboardService dashboard) { this.dashboard = dashboard; }

    @GetMapping("/progress")
    @Operation(summary = "只刷新指定追更作品的任务和真实库存")
    public ApiResponse<AnimeFollowDashboardService.Overview> progress(
            @org.springframework.web.bind.annotation.RequestParam("rules") java.util.Set<Integer> rules) {
        return ApiResponse.success(dashboard.overview(rules));
    }

    @GetMapping("/overview")
    @Operation(summary = "读取动漫追更总览", description = "管理员查看规则、首次收种、已入库集数和更新记录；无精确播出时刻时不计算延迟。")
    public ApiResponse<AnimeFollowDashboardService.Overview> overview() {
        try { return ApiResponse.success(dashboard.overview()); }
        catch (AutoBangumiClient.ApiFailure unavailable) {
            throw new BusinessException(ErrorCode.BAD_GATEWAY, "追更服务暂不可读取，请稍后刷新；未修改订阅或提交下载",
                    org.springframework.http.HttpStatus.BAD_GATEWAY);
        }
    }
}
