package com.medianexus.orchestrator.dto.taskcenter.request;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import java.util.List;

@Schema(description = "任务中心发布资源重试请求")
public record OpenListReleaseRetryRequest(
        @Schema(description = "用户选中的发布标题")
        @JsonProperty("release_title")
        @NotBlank(message = "发布标题不能为空")
        String releaseTitle,
        @Schema(description = "发布来源索引器名称；前端候选未返回时为 null", nullable = true)
        String indexer,
        @Schema(description = "发布资源大小；上游未返回时为 null", nullable = true)
        Long size,
        @Schema(description = "Prowlarr 索引器 ID；PanSou 直接磁力为 null", nullable = true)
        @JsonProperty("indexer_id")
        Integer indexerId,
        @Schema(description = "候选自身下载引用；Prowlarr 不透明引用或 PanSou 真实 magnet")
        @JsonProperty("download_ref")
        @NotBlank(message = "发布下载引用不能为空")
        String downloadRef,
        @Schema(description = "发布标题解析出的分辨率标签；没有命中时为空列表或 null", nullable = true)
        @JsonProperty("resolution_tags")
        List<String> resolutionTags,
        @Schema(description = "发布标题解析出的动态范围标签；没有命中时为空列表或 null", nullable = true)
        @JsonProperty("dynamic_range_tags")
        List<String> dynamicRangeTags,
        @Schema(description = "显式接受未核验风险；默认 false，已知冲突及整理不安全不可绕过")
        @JsonProperty("accept_unverified_risk")
        boolean acceptUnverifiedRisk,
        @JsonProperty("episode_matches")
        @Schema(description = "整季重选时指定的文件集号，缺省不指定", nullable = true, requiredMode = Schema.RequiredMode.NOT_REQUIRED)
        java.util.Map<String, Integer> episodeMatches,
        @jakarta.validation.Valid com.medianexus.orchestrator.dto.resources.request.SeriesReleaseOpenListIngestRequest.Selection selection
) {
    public OpenListReleaseRetryRequest(String releaseTitle, String indexer, Long size, Integer indexerId,
            String downloadRef, List<String> resolutionTags, List<String> dynamicRangeTags, boolean risk,
            java.util.Map<String, Integer> matches) {
        this(releaseTitle, indexer, size, indexerId, downloadRef, resolutionTags, dynamicRangeTags, risk, matches, null);
    }

    public OpenListReleaseRetryRequest(String releaseTitle, String indexer, Long size, Integer indexerId,
            String downloadRef, List<String> resolutionTags, List<String> dynamicRangeTags, boolean risk) {
        this(releaseTitle, indexer, size, indexerId, downloadRef, resolutionTags, dynamicRangeTags, risk, null);
    }

    public OpenListReleaseRetryRequest(String releaseTitle, String indexer, Long size, Integer indexerId,
            String downloadRef, List<String> resolutionTags, List<String> dynamicRangeTags) {
        this(releaseTitle, indexer, size, indexerId, downloadRef, resolutionTags, dynamicRangeTags, false);
    }
}
