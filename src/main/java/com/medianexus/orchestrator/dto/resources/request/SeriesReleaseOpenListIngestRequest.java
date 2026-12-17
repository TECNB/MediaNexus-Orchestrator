package com.medianexus.orchestrator.dto.resources.request;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import java.util.List;

public record SeriesReleaseOpenListIngestRequest(
        String title,
        @JsonProperty("original_title")
        String originalTitle,
        @JsonProperty("season_number")
        Integer seasonNumber,
        @JsonProperty("task_product_type")
        @Pattern(regexp = "SERIES|ANIME", message = "任务产品类别只能是 SERIES 或 ANIME")
        String taskProductType,
        @JsonProperty("release_title")
        String releaseTitle,
        String indexer,
        Long size,
        @JsonProperty("indexer_id")
        Integer indexerId,
        @JsonProperty("download_ref")
        String downloadRef,
        @JsonProperty("resolution_tags")
        List<String> resolutionTags,
        @JsonProperty("dynamic_range_tags")
        List<String> dynamicRangeTags,
        @JsonProperty("tmdb_id")
        @Positive(message = "TMDB id 必须大于 0")
        Integer tmdbId,
        @Schema(description = "显式接受未核验风险；默认 false，已知冲突及整理不安全不可绕过")
        @JsonProperty("accept_unverified_risk")
        boolean acceptUnverifiedRisk,
        @JsonProperty("episode_matches")
        @Schema(description = "预检返回的待确认文件标识到集号，缺省不指定", nullable = true, requiredMode = Schema.RequiredMode.NOT_REQUIRED)
        java.util.Map<String, Integer> episodeMatches,
        @jakarta.validation.Valid @JsonProperty("selection") Selection selection,
        @JsonProperty("replacement_version")
        @jakarta.validation.constraints.Pattern(regexp = "(?:add:[a-f0-9]{64}|replace:[a-f0-9]{64}:[a-f0-9-]{36})") String replacementVersion
) {
    public SeriesReleaseOpenListIngestRequest(String title, String originalTitle, Integer seasonNumber, String taskProductType,
            String releaseTitle, String indexer, Long size, Integer indexerId, String downloadRef,
            List<String> resolutionTags, List<String> dynamicRangeTags, Integer tmdbId, boolean risk,
            java.util.Map<String, Integer> matches, Selection selection) {
        this(title, originalTitle, seasonNumber, taskProductType, releaseTitle, indexer, size, indexerId,
                downloadRef, resolutionTags, dynamicRangeTags, tmdbId, risk, matches, selection, null);
    }

    @Schema(description = "明确选中的文件及目标集号，按本次选择整理")
    public record Selection(@jakarta.validation.constraints.NotEmpty java.util.Map<String, @Positive Integer> files,
                            @JsonProperty("confirm_season") boolean confirmSeason,
                            @JsonProperty("override_identity") boolean overrideIdentity) {}

    public SeriesReleaseOpenListIngestRequest(String title, String originalTitle, Integer seasonNumber,
            String taskProductType, String releaseTitle, String indexer, Long size, Integer indexerId,
            String downloadRef, List<String> resolutionTags, List<String> dynamicRangeTags, Integer tmdbId,
            boolean risk, java.util.Map<String, Integer> matches) {
        this(title, originalTitle, seasonNumber, taskProductType, releaseTitle, indexer, size, indexerId,
                downloadRef, resolutionTags, dynamicRangeTags, tmdbId, risk, matches, null);
    }

    public SeriesReleaseOpenListIngestRequest(String title, String originalTitle, Integer seasonNumber,
            String taskProductType, String releaseTitle, String indexer, Long size, Integer indexerId,
            String downloadRef, List<String> resolutionTags, List<String> dynamicRangeTags, Integer tmdbId, boolean risk) {
        this(title, originalTitle, seasonNumber, taskProductType, releaseTitle, indexer, size, indexerId,
                downloadRef, resolutionTags, dynamicRangeTags, tmdbId, risk, null);
    }


    public SeriesReleaseOpenListIngestRequest(String title, String originalTitle, Integer seasonNumber,
            String taskProductType, String releaseTitle, String indexer, Long size, Integer indexerId,
            String downloadRef, List<String> resolutionTags, List<String> dynamicRangeTags, Integer tmdbId) {
        this(title, originalTitle, seasonNumber, taskProductType, releaseTitle, indexer, size, indexerId,
                downloadRef, resolutionTags, dynamicRangeTags, tmdbId, false);
    }

    public SeriesReleaseOpenListIngestRequest(
            String title,
            String originalTitle,
            Integer seasonNumber,
            String taskProductType,
            String releaseTitle,
            String indexer,
            Long size,
            Integer indexerId,
            String downloadRef,
            List<String> resolutionTags,
            List<String> dynamicRangeTags
    ) {
        this(
                title,
                originalTitle,
                seasonNumber,
                taskProductType,
                releaseTitle,
                indexer,
                size,
                indexerId,
                downloadRef,
                resolutionTags,
                dynamicRangeTags,
                null
        );
    }
}
