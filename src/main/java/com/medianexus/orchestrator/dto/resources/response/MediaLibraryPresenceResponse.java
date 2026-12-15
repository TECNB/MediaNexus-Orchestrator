package com.medianexus.orchestrator.dto.resources.response;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "入库前 Emby 媒体存在性检查结果")
public record MediaLibraryPresenceResponse(
        @JsonProperty("check_available")
        boolean checkAvailable,
        boolean exists,
        @JsonProperty("tmdb_id")
        Integer tmdbId,
        @JsonProperty("matched_title")
        String matchedTitle,
        @JsonProperty("season_number")
        Integer seasonNumber,
        @JsonProperty("manual_replacement_enabled") boolean manualReplacementEnabled,
        @Schema(description = "拒绝手动替换的原因，无冲突时为 null", nullable = true)
        @JsonProperty("replacement_conflict") String replacementConflict,
        @JsonProperty("replacement_version") String replacementVersion
) {
    public MediaLibraryPresenceResponse(boolean available, boolean exists, Integer tmdbId, String title,
                                        Integer season, boolean enabled, String conflict) {
        this(available, exists, tmdbId, title, season, enabled, conflict, null);
    }

    public MediaLibraryPresenceResponse(boolean available, boolean exists, Integer tmdbId, String title, Integer season, boolean enabled) {
        this(available, exists, tmdbId, title, season, enabled, null);
    }

    public MediaLibraryPresenceResponse(boolean available, boolean exists, Integer tmdbId, String title, Integer season) {
        this(available, exists, tmdbId, title, season, false);
    }
}
