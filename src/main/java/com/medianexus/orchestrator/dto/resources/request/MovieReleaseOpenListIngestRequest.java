package com.medianexus.orchestrator.dto.resources.request;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Positive;
import java.util.List;

public record MovieReleaseOpenListIngestRequest(
        String title,
        @JsonProperty("original_title")
        String originalTitle,
        Integer year,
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
        @JsonProperty("replacement_version")
        @jakarta.validation.constraints.Pattern(regexp = "(?:add:[a-f0-9]{64}|replace:[a-f0-9]{64}:[a-f0-9-]{36})") String replacementVersion
) {
    public MovieReleaseOpenListIngestRequest(String title, String originalTitle, Integer year,
            String releaseTitle, String indexer, Long size, Integer indexerId, String downloadRef,
            List<String> resolutionTags, List<String> dynamicRangeTags, Integer tmdbId, boolean risk) {
        this(title, originalTitle, year, releaseTitle, indexer, size, indexerId,
                downloadRef, resolutionTags, dynamicRangeTags, tmdbId, risk, null);
    }


    public MovieReleaseOpenListIngestRequest(String title, String originalTitle, Integer year, String releaseTitle,
            String indexer, Long size, Integer indexerId, String downloadRef, List<String> resolutionTags,
            List<String> dynamicRangeTags, Integer tmdbId) {
        this(title, originalTitle, year, releaseTitle, indexer, size, indexerId, downloadRef,
                resolutionTags, dynamicRangeTags, tmdbId, false);
    }

    public MovieReleaseOpenListIngestRequest(
            String title,
            String originalTitle,
            Integer year,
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
                year,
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
