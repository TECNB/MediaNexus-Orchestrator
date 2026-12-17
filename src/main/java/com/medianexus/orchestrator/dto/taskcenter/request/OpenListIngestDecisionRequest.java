package com.medianexus.orchestrator.dto.taskcenter.request;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

@Schema(description = "按当前详情版本确认或续接原入库任务")
public record OpenListIngestDecisionRequest(
        @Schema(description = "详情允许的动作，业务确认与拒绝仅限发起人")
        @NotBlank(message = "请选择操作")
        @Pattern(regexp = "CONFIRM_IDENTITY|CONFIRM_REPLACE|CONFIRM_MISSING|REJECT|RECHECK|REVERIFY|RESUME|REQUEUE|CANCEL_DOWNLOAD", message = "无效的入库操作")
        String action,
        @Schema(description = "本次操作对应的 execution.revision")
        @NotNull(message = "缺少任务版本") Long revision
) {}
