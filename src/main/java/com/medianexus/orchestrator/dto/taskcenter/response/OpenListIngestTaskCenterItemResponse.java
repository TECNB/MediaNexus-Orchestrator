package com.medianexus.orchestrator.dto.taskcenter.response;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.LocalDateTime;

@Schema(description = "任务中心 OpenList 入库任务列表项")
public record OpenListIngestTaskCenterItemResponse(
        @Schema(description = "底层任务类型：MOVIE、SERIES、ANIME 或 ADULT")
        @JsonProperty("task_type")
        String taskType,
        @Schema(description = "底层任务 id")
        String id,
        @Schema(description = "任务中心产品类别：MOVIE、SERIES、ANIME 或 ADULT")
        @JsonProperty("product_type")
        String productType,
        @Schema(description = "创建任务的用户 id；历史无归属任务可能为 null", nullable = true)
        @JsonProperty("created_by_user_id")
        Long createdByUserId,
        @Schema(description = "创建任务的用户名；历史无归属任务可能为 null", nullable = true)
        @JsonProperty("created_by_username")
        String createdByUsername,
        @Schema(description = "任务标题")
        String title,
        @Schema(description = "任务状态")
        String status,
        @Schema(description = "任务阶段")
        String stage,
        @Schema(description = "任务来源：MANUAL_MAGNET 或 PROWLARR_RELEASE")
        @JsonProperty("source_type")
        String sourceType,
        @Schema(description = "发布资源标题；手动 magnet 任务为 null", nullable = true)
        @JsonProperty("release_title")
        String releaseTitle,
        @Schema(description = "任务进度摘要")
        @JsonProperty("progress_summary")
        String progressSummary,
        @Schema(description = "当前入库意图包含的可访问任务尝试数量")
        @JsonProperty("attempt_count")
        int attemptCount,
        @Schema(description = "现有日志入口路径")
        @JsonProperty("detail_path")
        String detailPath,
        @Schema(description = "任务创建时间")
        @JsonProperty("created_at")
        LocalDateTime createdAt,
        @Schema(description = "任务更新时间")
        @JsonProperty("updated_at")
        LocalDateTime updatedAt,
        @Schema(description = "目标季度，未记录或非剧集时为 null", nullable = true) Integer season,
        @Schema(description = "已关联可查询海报的作品") @JsonProperty("has_artwork") boolean hasArtwork,
        @Schema(description = "组合入库的独立执行包") java.util.List<PackageProgress> packages
) {
    public record PackageProgress(String id, String title, String episodes, IngestDisplay display,
                                  String error, @JsonProperty("detail_path") String detailPath) {}

    public OpenListIngestTaskCenterItemResponse(String taskType, String id, String productType, Long userId,
            String username, String title, String status, String stage, String sourceType, String releaseTitle,
            String progressSummary, int attemptCount, String detailPath, LocalDateTime createdAt,
            LocalDateTime updatedAt, Integer season, boolean hasArtwork) {
        this(taskType, id, productType, userId, username, title, status, stage, sourceType, releaseTitle,
                progressSummary, attemptCount, detailPath, createdAt, updatedAt, season, hasArtwork, java.util.List.of());
    }

    @JsonProperty("display")
    public IngestDisplay display() {
        return IngestDisplay.of(status, stage);
    }
}
