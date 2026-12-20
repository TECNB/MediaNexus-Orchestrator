package com.medianexus.orchestrator.controller;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.medianexus.orchestrator.common.response.ApiResponse;
import com.medianexus.orchestrator.service.AnimeFollowBackfill;
import com.medianexus.orchestrator.service.AnimeRuleReview;
import com.medianexus.orchestrator.service.AnimeFollowBackfill.Batch;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.util.UUID;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

@RestController
@Validated
@RequestMapping("/api/v1/resources/anime/follow/rules/{ruleId}/backfill")
@Tag(name = "动漫追更一键补集")
public class AnimeFollowBackfillController {
    private final AnimeFollowBackfill backfill;

    private final AnimeRuleReview review;

    public AnimeFollowBackfillController(AnimeFollowBackfill backfill, AnimeRuleReview review) {
        this.review = review;
        this.backfill = backfill;
    }

    @Schema(description = "管理员补集操作，同一编号只接收一次")
    public record Request(@NotNull @JsonProperty("operation_id") UUID operationId,
            @Schema(description = "同时补异常集，缺省开启", nullable = true, requiredMode = Schema.RequiredMode.NOT_REQUIRED)
            @JsonProperty("include_exceptions") Boolean includeExceptions,
            @Schema(description = "本次看板选择的集号上限，缺省核对全部已播集", nullable = true, requiredMode = Schema.RequiredMode.NOT_REQUIRED)
            java.util.Set<@NotNull @Positive Integer> episodes) {}

    @PostMapping("/review")
    @Operation(summary = "管理员复核单条订阅的历史编号与季度，连续性通过时可补下一集，保留原启停状态")
    public ApiResponse<String> review(@PathVariable @Positive int ruleId) {
        return ApiResponse.success(review.reviewOnce(ruleId));
    }

    @PostMapping
    @Operation(summary = "核实本季缺集后匹配 RSS 并批量提交，不变更订阅")
    public ApiResponse<Batch> submit(@PathVariable @Positive int ruleId, @Valid @RequestBody Request request) {
        return ApiResponse.success(backfill.submitSelected(ruleId, request.operationId(), !Boolean.FALSE.equals(request.includeExceptions()), request.episodes()));
    }

    @GetMapping("/cloud/{taskId}")
    @Operation(summary = "只读核实原下载是否已终止，不触发续排或补集")
    public ApiResponse<Boolean> verifyCloud(@PathVariable @Positive int ruleId, @PathVariable UUID taskId) {
        return ApiResponse.success(backfill.verifyCloud(ruleId, taskId));
    }

    @GetMapping("/{operationId}")
    @Operation(summary = "查询原补集批次，不发起下载或重试")
    public ApiResponse<Batch> read(@PathVariable @Positive int ruleId, @PathVariable UUID operationId) {
        return ApiResponse.success(backfill.read(ruleId, operationId));
    }
}
