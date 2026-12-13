package com.medianexus.orchestrator.controller;

import com.medianexus.orchestrator.common.response.ApiResponse;
import com.medianexus.orchestrator.dto.resources.response.ProwlarrReleaseSearchResponse;
import com.medianexus.orchestrator.service.ReleaseCandidateComparison;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/resources/releases/comparisons")
@Tag(name = "文件表候选比较", description = "当前登录用户的搜索快照")
public class ReleaseComparisonController {
    private final ReleaseCandidateComparison comparisons;
    public ReleaseComparisonController(ReleaseCandidateComparison comparisons) { this.comparisons = comparisons; }

    @GetMapping("/{id}")
    @Operation(summary = "读取当前比较快照", description = "只读进度与已查证据，过期后须重新搜索。")
    public ApiResponse<ProwlarrReleaseSearchResponse> get(@PathVariable String id) {
        return ApiResponse.success(comparisons.comparison(id));
    }

    @DeleteMapping("/{id}")
    @Operation(summary = "停止当前用户的资源核验并释放快照")
    public ApiResponse<Boolean> cancel(@PathVariable String id) {
        comparisons.cancel(id);
        return ApiResponse.success(true);
    }

    @PostMapping("/{id}/continue")
    @Operation(summary = "重试失败部分", description = "复用已查文件表及队列，仅补查失败项；不会下载或自动入库。")
    public ApiResponse<ProwlarrReleaseSearchResponse> resume(@PathVariable String id) {
        return ApiResponse.success(comparisons.continueComparison(id));
    }
}
