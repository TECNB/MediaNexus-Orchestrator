package com.medianexus.orchestrator.controller;

import com.medianexus.orchestrator.common.response.ApiResponse;
import com.medianexus.orchestrator.dto.admin.request.AdminAdultStorageDeletionRequest;
import com.medianexus.orchestrator.dto.admin.response.AdminAdultStoragePage;
import com.medianexus.orchestrator.service.AdminAdultStorage;
import com.medianexus.orchestrator.dto.admin.request.AdminMediaIdentifyRequest;
import com.medianexus.orchestrator.dto.admin.request.AdminMediaDeletionRequest;
import com.medianexus.orchestrator.dto.admin.request.AdminMediaPosterSelectRequest;
import com.medianexus.orchestrator.dto.admin.response.AdminMediaDeletionTaskResponse;
import com.medianexus.orchestrator.dto.admin.response.AdminMediaLibraryItemResponse;
import com.medianexus.orchestrator.dto.admin.response.AdminMediaLibraryPageResponse;
import com.medianexus.orchestrator.dto.admin.response.AdminMediaLibrarySyncResponse;
import com.medianexus.orchestrator.dto.admin.response.AdminMediaLibrarySyncTargetResponse;
import com.medianexus.orchestrator.dto.admin.response.AdminMediaMetadataCandidateResponse;
import com.medianexus.orchestrator.dto.admin.response.AdminMediaPosterCandidateResponse;
import com.medianexus.orchestrator.dto.admin.response.AdminMediaSeasonResponse;
import com.medianexus.orchestrator.service.AdminMediaLibraryCatalogService;
import com.medianexus.orchestrator.service.AdminMediaLibraryPoster;
import com.medianexus.orchestrator.service.MediaLibraryDeletionWorkflow;
import com.medianexus.orchestrator.service.MediaLibrarySyncService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.Duration;
import java.util.List;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Validated
@RestController
@RequestMapping("/api/v1/admin/media-library")
@Tag(name = "管理员媒体库", description = "管理员浏览、重新识别及选择 Emby 媒体封面")
public class AdminMediaLibraryController {

    private static final int PAGE_SIZE = 24;

    private final AdminMediaLibraryCatalogService catalogService;
    private final MediaLibraryDeletionWorkflow deletionWorkflow;
    private final MediaLibrarySyncService syncService;
    private final AdminAdultStorage adultStorage;

    public AdminMediaLibraryController(
            AdminMediaLibraryCatalogService catalogService,
            MediaLibraryDeletionWorkflow deletionWorkflow,
            MediaLibrarySyncService syncService,
            AdminAdultStorage adultStorage
    ) {
        this.catalogService = catalogService;
        this.deletionWorkflow = deletionWorkflow;
        this.syncService = syncService;
        this.adultStorage = adultStorage;
    }

    @PostMapping("/sync")
    @Operation(summary = "同步媒体库", description = "检查网盘中已删除的媒体，并同步清理本地失效记录；不会删除网盘内容。")
    public ApiResponse<AdminMediaLibrarySyncResponse> sync(
            @RequestParam @NotBlank String library,
            @RequestParam(defaultValue = "false") boolean deep,
            @RequestParam(name = "target", required = false) List<String> targets,
            @RequestParam(name = "deep_target", required = false) List<String> deepTargets
    ) {
        return ApiResponse.success(syncService.sync(
                library, deep,
                targets == null ? List.of() : targets,
                deepTargets == null ? List.of() : deepTargets
        ));
    }

    @GetMapping("/sync-targets")
    @Operation(summary = "搜索深度检查目标", description = "按名称或路径搜索可进行深度检查的媒体文件夹或文件。")
    public ApiResponse<List<AdminMediaLibrarySyncTargetResponse>> searchSyncTargets(
            @RequestParam @NotBlank String library,
            @RequestParam @NotBlank @Size(max = 200) String query
    ) {
        return ApiResponse.success(syncService.searchTargets(library, query));
    }

    @GetMapping("/items")
    @Operation(summary = "分页浏览媒体库", description = "默认按 Emby 入库时间倒序；可按 Emby 逻辑容量从大到小排序，不完整或未知的排最后。")
    public ApiResponse<AdminMediaLibraryPageResponse> listItems(
            @Parameter(description = "媒体库：movies、tv、variety、anime、adult-other、adult-sehuatang 或 adult-jav")
            @RequestParam @NotBlank String library,
            @Parameter(description = "页码，从 1 开始")
            @RequestParam(defaultValue = "1")
            @Min(value = 1, message = "页码必须大于 0")
            @Max(value = 1_000_000, message = "页码不能大于 1000000") int page,
            @Parameter(description = "固定为 24")
            @RequestParam(name = "page_size", defaultValue = "24")
            @Min(value = PAGE_SIZE, message = "每页条数必须为 24")
            @Max(value = PAGE_SIZE, message = "每页条数必须为 24") int pageSize,
            @Parameter(description = "可选的标题关键词")
            @RequestParam(required = false) @Size(max = 200, message = "搜索关键词不能超过 200 个字符") String search,
            @Parameter(description = "是否只返回没有 Primary 封面的作品")
            @RequestParam(name = "missing_poster", defaultValue = "false") boolean missingPoster,
            @Parameter(description = "是否先按逻辑容量从大到小排序，再分页")
            @RequestParam(name = "by_capacity", defaultValue = "false") boolean byCapacity
    ) {
        return ApiResponse.success(catalogService.listItems(library, page, pageSize, search, missingPoster, byCapacity));
    }

    @GetMapping("/adult-storage")
    @Operation(summary = "浏览 Adult 网盘目录", description = "从 CD2 列出当前层文件及文件夹，包含未入库内容，已知容量从大到小排列。")
    public ApiResponse<AdminAdultStoragePage> browseAdultStorage(
            @RequestParam @NotBlank String library,
            @RequestParam(required = false) @Size(max = 4096) String directory
    ) {
        return ApiResponse.success(adultStorage.browse(library, directory));
    }

    @PostMapping("/adult-storage/deletions")
    @Operation(summary = "删除 Adult 网盘文件或文件夹", description = "每次选择一个目标；目录包含全部子文件。拒绝删除库根、已变化或重叠的目标。")
    public ApiResponse<AdminMediaDeletionTaskResponse> deleteAdultStorage(
            @Valid @RequestBody AdminAdultStorageDeletionRequest request
    ) {
        return ApiResponse.success(deletionWorkflow.startAdultStorage(request));
    }

    @GetMapping("/items/{itemId}/poster")
    @Operation(summary = "获取媒体封面", description = "管理员按列表返回的条目 id 代理 Emby Primary 图片。")
    public ResponseEntity<byte[]> getPoster(
            @Parameter(description = "Emby 条目 id")
            @PathVariable @NotBlank String itemId
    ) {
        AdminMediaLibraryPoster poster = catalogService.getPoster(itemId);
        return ResponseEntity.ok()
                .contentType(safeImageContentType(poster.contentType()))
                .cacheControl(CacheControl.maxAge(Duration.ofDays(1)).cachePrivate())
                .header("X-Content-Type-Options", "nosniff")
                .body(poster.bytes());
    }

    @GetMapping("/items/{itemId}/metadata-candidates")
    @Operation(summary = "搜索重新识别候选", description = "电影及 Adult 使用 Movie 搜索，电视剧及动漫使用 Series 搜索。")
    public ApiResponse<List<AdminMediaMetadataCandidateResponse>> searchMetadataCandidates(
            @PathVariable @NotBlank String itemId,
            @RequestParam @NotBlank String library,
            @RequestParam @NotBlank @Size(max = 200) String query,
            @RequestParam(required = false) @Min(1800) @Max(3000) Integer year
    ) {
        return ApiResponse.success(catalogService.searchMetadataCandidates(itemId, library, query, year));
    }

    @GetMapping("/items/{itemId}/metadata-candidates/{candidateId}/image")
    public ResponseEntity<byte[]> getMetadataCandidateImage(
            @PathVariable @NotBlank String itemId,
            @PathVariable @NotBlank String candidateId,
            @RequestParam @NotBlank String library,
            @RequestParam @NotBlank @Size(max = 200) String query,
            @RequestParam(required = false) @Min(1800) @Max(3000) Integer year
    ) {
        return preview(catalogService.getMetadataCandidateImage(itemId, library, query, year, candidateId));
    }

    @PostMapping("/items/{itemId}/identify")
    @Operation(summary = "应用重新识别候选", description = "重查候选后更新作品身份和元数据；可显式替换所有图片。")
    public ApiResponse<AdminMediaLibraryItemResponse> identify(
            @PathVariable @NotBlank String itemId,
            @Valid @RequestBody AdminMediaIdentifyRequest request
    ) {
        return ApiResponse.success(catalogService.applyMetadataCandidate(
                itemId, request.library(), request.query(), request.year(), request.candidateId(),
                request.replaceAllImages()
        ));
    }

    @GetMapping("/items/{itemId}/poster-candidates")
    @Operation(summary = "获取候选封面", description = "最多返回 40 张 Primary 候选图片。")
    public ApiResponse<List<AdminMediaPosterCandidateResponse>> listPosterCandidates(
            @PathVariable @NotBlank String itemId,
            @RequestParam @NotBlank String library
    ) {
        return ApiResponse.success(catalogService.listPosterCandidates(itemId, library));
    }

    @GetMapping("/items/{itemId}/poster-candidates/{candidateId}/image")
    public ResponseEntity<byte[]> getPosterCandidateImage(
            @PathVariable @NotBlank String itemId,
            @PathVariable @NotBlank String candidateId,
            @RequestParam @NotBlank String library
    ) {
        return preview(catalogService.getPosterCandidateImage(itemId, library, candidateId));
    }

    @PostMapping("/items/{itemId}/poster-selection")
    @Operation(summary = "选择封面", description = "仅替换 Primary 封面，不更新作品 ID 或元数据。")
    public ApiResponse<AdminMediaLibraryItemResponse> selectPoster(
            @PathVariable @NotBlank String itemId,
            @Valid @RequestBody AdminMediaPosterSelectRequest request
    ) {
        return ApiResponse.success(catalogService.selectPosterCandidate(
                itemId, request.library(), request.candidateId()
        ));
    }

    @GetMapping("/items/{itemId}/seasons")
    @Operation(summary = "查看剧集季度", description = "返回电视剧或动漫在 Emby 中已经存在的季度。")
    public ApiResponse<List<AdminMediaSeasonResponse>> listSeasons(
            @PathVariable @NotBlank String itemId,
            @RequestParam @NotBlank String library
    ) {
        return ApiResponse.success(deletionWorkflow.listSeasons(itemId, library));
    }

    @PostMapping("/items/{itemId}/deletions")
    @Operation(summary = "创建媒体删除任务", description = "删除 CD2 源内容和本地 STRM，并精确通知 Emby；不会触发 AS。")
    public ApiResponse<AdminMediaDeletionTaskResponse> deleteMedia(
            @PathVariable @NotBlank String itemId,
            @Valid @RequestBody AdminMediaDeletionRequest request
    ) {
        return ApiResponse.success(deletionWorkflow.start(itemId, request.library(), request.seasonId()));
    }

    @PostMapping("/version-deletions")
    @Operation(summary = "删除指定版本", description = "按已核实的库存修订回收一版正片，保留至少一版及共享附件")
    public ApiResponse<AdminMediaDeletionTaskResponse> deleteVersion(
            @RequestParam @NotBlank String library,
            @RequestParam("tmdb_id") @Min(1) int tmdbId,
            @RequestParam(name = "season_number", required = false) @Min(0) Integer season,
            @RequestParam @jakarta.validation.constraints.Pattern(regexp = "[a-f0-9]{64}") String revision,
            @RequestParam("version_id") java.util.UUID versionId) {
        return ApiResponse.success(deletionWorkflow.deleteVersion(library, tmdbId, season, revision, versionId.toString()));
    }

    @GetMapping("/deletions")
    @Operation(summary = "查看媒体删除任务")
    public ApiResponse<List<AdminMediaDeletionTaskResponse>> listDeletions() {
        return ApiResponse.success(deletionWorkflow.listTasks());
    }

    @PostMapping("/deletions/{taskId}/retry")
    @Operation(summary = "重试媒体删除任务")
    public ApiResponse<AdminMediaDeletionTaskResponse> retryDeletion(
            @PathVariable @NotBlank String taskId
    ) {
        return ApiResponse.success(deletionWorkflow.retry(taskId));
    }

    private ResponseEntity<byte[]> preview(AdminMediaLibraryPoster image) {
        return ResponseEntity.ok()
                .contentType(safeImageContentType(image.contentType()))
                .cacheControl(CacheControl.noStore())
                .header("X-Content-Type-Options", "nosniff")
                .body(image.bytes());
    }

    private MediaType safeImageContentType(String contentType) {
        try {
            MediaType parsed = MediaType.parseMediaType(contentType);
            return "image".equalsIgnoreCase(parsed.getType())
                    ? parsed
                    : MediaType.APPLICATION_OCTET_STREAM;
        } catch (IllegalArgumentException exception) {
            return MediaType.APPLICATION_OCTET_STREAM;
        }
    }
}
