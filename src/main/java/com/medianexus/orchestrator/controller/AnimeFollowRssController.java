package com.medianexus.orchestrator.controller;

import com.medianexus.orchestrator.common.response.ApiResponse;
import com.medianexus.orchestrator.service.AnimeFollowRssService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Pattern;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

@RestController
@Validated
@RequestMapping("/api/v1/resources/anime/follow")
@Tag(name="追更 RSS 换源",description="保留原作品季度和历史，只替换来源，不创建新订阅")
public class AnimeFollowRssController {
    private final AnimeFollowRssService rss;
    public AnimeFollowRssController(AnimeFollowRssService rss) {this.rss=rss;}
    @PostMapping("/rules/{ruleId}/rss/preview")
    @Operation(summary="预览替换 RSS",description="保存服务端预览，不修改 AB 规则或触发下载")
    public ApiResponse<AnimeFollowRssService.Preview> preview(@PathVariable @Positive int ruleId,
            @Valid @RequestBody AnimeFollowRssService.Selection request) {return ApiResponse.success(rss.preview(ruleId,request));}
    @PostMapping("/rss-changes/{operationId}/confirm")
    @Operation(summary="确认或续接 RSS 换源",description="同一操作编号查询并确认，不创建新规则；当前启用状态保持")
    public ApiResponse<AnimeFollowRssService.Preview> confirm(@PathVariable
            @Pattern(regexp="[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}") String operationId) {
        return ApiResponse.success(rss.confirm(operationId));
    }
}
