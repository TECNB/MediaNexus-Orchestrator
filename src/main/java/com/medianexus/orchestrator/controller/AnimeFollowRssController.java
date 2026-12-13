package com.medianexus.orchestrator.controller;

import com.medianexus.orchestrator.common.response.ApiResponse;
import com.medianexus.orchestrator.service.AnimeFollowRssService;
import com.medianexus.orchestrator.service.AnimeFollowRuleState;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.NotNull;
import java.util.UUID;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Pattern;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

@RestController
@Validated
@RequestMapping("/api/v1/resources/anime/follow")
@Tag(name="追更订阅管理",description="保留原作品季度和历史，只替换来源，不创建新订阅")
public class AnimeFollowRssController {
    private final AnimeFollowRssService rss;
    private final AnimeFollowRuleState states;

    public AnimeFollowRssController(AnimeFollowRssService rss, AnimeFollowRuleState states) {
        this.rss = rss;
        this.states = states;
    }

    @Schema(description="修改单条订阅启停状态，同一操作编号只能用于同一目标")
    public record StateRequest(@JsonProperty("operation_id") @NotNull UUID operationId, @NotNull Boolean enabled) {}

    @PostMapping("/rules/{ruleId}/state")
    @Operation(summary="暂停或恢复指定订阅",description="恢复前核对同季启用源，操作结果以回读为准")
    public ApiResponse<AnimeFollowRuleState.State> change(@PathVariable @Positive int ruleId,
            @Valid @RequestBody StateRequest request) {
        return ApiResponse.success(states.change(ruleId,request.operationId(),request.enabled()));
    }

    @GetMapping("/rule-operations/{operationId}")
    @Operation(summary="查询原启停操作",description="只回读原操作，不重放启停请求")
    public ApiResponse<AnimeFollowRuleState.State> inspect(@PathVariable UUID operationId) {
        return ApiResponse.success(states.inspect(operationId));
    }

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

    @PostMapping("/rss-changes/{operationId}/save-and-fill")
    @Operation(summary="确认换源后仅补预览中的资源，同一操作编号不重复接单")
    public ApiResponse<AnimeFollowRssService.Preview> saveAndFill(@PathVariable UUID operationId,
            @RequestParam(name="include_exceptions", defaultValue="true") boolean includeExceptions) {
        return ApiResponse.success(rss.saveAndFill(operationId.toString(), includeExceptions));
    }
}
