package com.medianexus.orchestrator.controller;

import com.medianexus.orchestrator.common.response.ApiResponse;
import com.medianexus.orchestrator.dto.resources.response.MediaLibraryPresenceResponse;
import com.medianexus.orchestrator.service.MediaLibraryPresenceService;
import com.medianexus.orchestrator.service.ManualIngestPaths;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/media-library")
@Tag(name = "媒体库检查", description = "创建入库任务前的 Emby 存在性检查")
public class MediaLibraryController {

    private final MediaLibraryPresenceService presenceService;

    private final ManualIngestPaths paths;

    public MediaLibraryController(MediaLibraryPresenceService presenceService, ManualIngestPaths paths) {
        this.presenceService = presenceService;
        this.paths = paths;
    }

    @GetMapping("/presence")
    @Operation(summary = "检查媒体是否已存在", description = "电影按 TMDB，剧集与动漫按 TMDB 和季度检查；手动替换启用时可下载新资源，整理前还需核验并确认。")
    public ApiResponse<MediaLibraryPresenceResponse> checkPresence(
            @Parameter(description = "movie 或 series")
            @RequestParam(name = "media_type") String mediaType,
            @Parameter(description = "TMDB id；手动动漫可改传 bgm_id")
            @RequestParam(name = "tmdb_id", required = false) Integer tmdbId,
            @Parameter(description = "Bangumi id，仅用于手动动漫转换 TMDB")
            @RequestParam(name = "bgm_id", required = false) String bgmId,
            @Parameter(description = "剧集或动漫目标季度")
            @RequestParam(name = "season_number", required = false) Integer seasonNumber,
            @Parameter(description = "手动下载目标 MOVIE、TV 或 ANIME，缺省沿用普通在库检查")
            @RequestParam(name = "manual_category", required = false) String category
    ) {
        if (paths.enabled() && category != null)
            return ApiResponse.success(presenceService.checkManual(mediaType, tmdbId, bgmId, seasonNumber, category));
        var check = presenceService.check(mediaType, tmdbId, bgmId, seasonNumber);
        return ApiResponse.success(new MediaLibraryPresenceResponse(check.checkAvailable(), check.exists(),
                check.tmdbId(), check.matchedTitle(), check.seasonNumber(), paths.enabled() && check.tmdbId() != null,
                null, null, java.util.List.of(), check.activeTaskId(), check.embyUrl()));
    }
}
