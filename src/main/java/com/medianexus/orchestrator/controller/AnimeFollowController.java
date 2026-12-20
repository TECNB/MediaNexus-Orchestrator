package com.medianexus.orchestrator.controller;

import com.medianexus.orchestrator.common.response.ApiResponse;
import com.medianexus.orchestrator.service.AnimeFollowService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/resources/anime/follow")
@Tag(name = "动漫追更", description = "AutoBangumi 搜索候选与订阅；不修改全局轮询或已有规则状态")
public class AnimeFollowController {
    private final AnimeFollowService follow;
    public AnimeFollowController(AnimeFollowService follow) { this.follow = follow; }
    @GetMapping("/providers")
    @Operation(summary = "读取可用搜索源")
    public ApiResponse<List<String>> providers() { return ApiResponse.success(follow.providers()); }
    @GetMapping("/search")
    @Operation(summary = "搜索追更候选", description = "将 AutoBangumi SSE 转成有限候选集，供作品聚合和属性筛选。候选引用30分钟内有效。")
    public ApiResponse<AnimeFollowService.Search> search(@RequestParam String term, @RequestParam(defaultValue = "mikan") String site) {
        return ApiResponse.success(follow.search(term, site));
    }
    @PostMapping("/subscribe")
    @Operation(summary = "订阅选中候选", description = "订阅会尝试处理当前资源。受理不表示下载或入库成功，未知结果不会自动重试。")
    public ApiResponse<AnimeFollowService.Subscription> subscribe(@Valid @RequestBody AnimeFollowService.SubscribeRequest request) {
        return ApiResponse.success(follow.subscribe(request.candidateRef()));
    }
    @PostMapping("/analysis")
    @Operation(summary = "补充追更候选证据", description = "只读核验候选引用对应的公开发布信息；失败候选会被省略，不影响手动选择")
    public ApiResponse<AnimeFollowService.Analysis> analysis(@Valid @RequestBody AnimeFollowService.AnalysisRequest request) {
        return ApiResponse.success(follow.analysis(request.candidateRefs()));
    }
    @PostMapping("/bind-existing")
    @Operation(summary = "绑定已有规则", description = "管理员核实 TMDB 身份并保存追更绑定，不修改 AutoBangumi 规则或启动下载。")
    public ApiResponse<AnimeFollowService.Subscription> bindExisting(@Valid @RequestBody AnimeFollowService.BindExistingRequest request) {
        return ApiResponse.success(follow.bindExisting(request.ruleId()));
    }
    @ExceptionHandler(org.springframework.web.server.ResponseStatusException.class)
    public org.springframework.http.ResponseEntity<ApiResponse<Void>> failure(org.springframework.web.server.ResponseStatusException failure) {
        return org.springframework.http.ResponseEntity.status(failure.getStatusCode()).body(ApiResponse.failed(failure.getStatusCode().value(), failure.getReason()));
    }
}
