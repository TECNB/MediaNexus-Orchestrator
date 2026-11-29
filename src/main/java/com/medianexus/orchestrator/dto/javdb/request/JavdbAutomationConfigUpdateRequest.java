package com.medianexus.orchestrator.dto.javdb.request;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

@Schema(description = "JAVDB 自动化配置更新请求")
public record JavdbAutomationConfigUpdateRequest(
        @Schema(description = "是否启用每日自动同步")
        @NotNull(message = "启用状态不能为空")
        Boolean enabled,
        @Schema(description = "是否读取有码日榜")
        @JsonProperty("daily_enabled")
        @NotNull(message = "日榜开关不能为空")
        Boolean dailyEnabled,
        @Schema(description = "是否读取有码周榜")
        @JsonProperty("weekly_enabled")
        @NotNull(message = "周榜开关不能为空")
        Boolean weeklyEnabled,
        @Schema(description = "是否读取有码月榜")
        @JsonProperty("monthly_enabled")
        @NotNull(message = "月榜开关不能为空")
        Boolean monthlyEnabled,
        @Schema(description = "是否只保留破解版本")
        @JsonProperty("cracked_only")
        @NotNull(message = "破解版本筛选不能为空")
        Boolean crackedOnly,
        @Schema(description = "是否只保留字幕版本")
        @JsonProperty("subtitle_only")
        @NotNull(message = "字幕版本筛选不能为空")
        Boolean subtitleOnly,
        @Schema(description = "需要排除的 JAVDB 标签，多个标签使用逗号分隔")
        @JsonProperty("excluded_tags")
        @NotNull(message = "排除标签不能为空")
        String excludedTags,
        @Schema(description = "命中后改用单独最低评分的 JAVDB 标签，多个标签使用逗号分隔")
        @JsonProperty("included_tags")
        @NotNull(message = "包含标签不能为空")
        String includedTags,
        @Schema(description = "允许入库的最低 JAVDB 评分")
        @JsonProperty("minimum_rating")
        @NotNull(message = "最低评分不能为空")
        @DecimalMin(value = "0.0", message = "最低评分不能小于 0")
        @DecimalMax(value = "5.0", message = "最低评分不能大于 5")
        Double minimumRating,
        @Schema(description = "命中包含标签时使用的最低评分")
        @JsonProperty("included_tag_minimum_rating")
        @NotNull(message = "包含标签最低评分不能为空")
        @DecimalMin(value = "0.0", message = "包含标签最低评分不能小于 0")
        @DecimalMax(value = "5.0", message = "包含标签最低评分不能大于 5")
        Double includedTagMinimumRating,
        @Schema(description = "最低评价人数")
        @JsonProperty("minimum_review_count")
        @NotNull(message = "最低评价人数不能为空")
        @Min(value = 0, message = "最低评价人数不能小于 0")
        Integer minimumReviewCount,
        @Schema(description = "每个榜单读取前 N 条，范围 1-60")
        @JsonProperty("limit_per_ranking")
        @NotNull(message = "榜单数量不能为空")
        @Min(value = 1, message = "每个榜单至少读取 1 条")
        @Max(value = 60, message = "每个榜单最多读取 60 条")
        Integer limitPerRanking,
        @Schema(description = "每日执行时间，格式 HH:mm")
        @JsonProperty("schedule_time")
        @NotNull(message = "执行时间不能为空")
        @Pattern(regexp = "(?:[01]\\d|2[0-3]):[0-5]\\d", message = "执行时间格式必须为 HH:mm")
        String scheduleTime,
        @Schema(description = "手动运行来源：STANDARD 或 TOP_250")
        @JsonProperty("ranking_source")
        String rankingSource,
        @Schema(description = "Top 250 年份")
        @JsonProperty("top_year")
        Integer topYear,
        @Schema(description = "Top 250 读取前 N 条，范围 1-250")
        @JsonProperty("top_limit")
        @Min(value = 1, message = "Top 250 至少读取 1 条")
        @Max(value = 250, message = "Top 250 最多读取 250 条")
        Integer topLimit
) {
}
