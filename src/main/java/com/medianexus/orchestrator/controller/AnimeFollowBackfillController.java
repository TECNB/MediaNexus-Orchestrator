package com.medianexus.orchestrator.controller;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.medianexus.orchestrator.common.response.ApiResponse;
import com.medianexus.orchestrator.service.AnimeFollowBackfill;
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

    public AnimeFollowBackfillController(AnimeFollowBackfill backfill) {
        this.backfill = backfill;
    }

    @Schema(description = "管理员补集操作，同一编号只接收一次")
    public record Request(@NotNull @JsonProperty("operation_id") UUID operationId) {}

    @PostMapping
    @Operation(summary = "核实本季缺集后匹配 RSS 并批量提交，不变更订阅")
    public ApiResponse<Batch> submit(@PathVariable @Positive int ruleId, @Valid @RequestBody Request request) {
        return ApiResponse.success(backfill.submit(ruleId, request.operationId()));
    }

    @GetMapping("/{operationId}")
    @Operation(summary = "查询原补集批次，不发起下载或重试")
    public ApiResponse<Batch> read(@PathVariable @Positive int ruleId, @PathVariable UUID operationId) {
        return ApiResponse.success(backfill.read(ruleId, operationId));
    }
}
