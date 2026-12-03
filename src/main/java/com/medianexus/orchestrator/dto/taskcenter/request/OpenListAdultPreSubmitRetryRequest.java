package com.medianexus.orchestrator.dto.taskcenter.request;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import java.util.List;

@Schema(description = "JAVDB 提交前拒绝任务的原始磁力子集重试；不接受替换链接")
public record OpenListAdultPreSubmitRetryRequest(
        @JsonProperty("magnet_hashes")
        @NotEmpty(message = "magnet hash 列表不能为空")
        @Size(max = 50, message = "单批最多选择 50 条 magnet hash")
        List<@NotBlank(message = "magnet hash 不能为空") String> magnetHashes
) {
}
