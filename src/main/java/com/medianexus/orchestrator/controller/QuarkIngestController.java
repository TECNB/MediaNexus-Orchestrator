package com.medianexus.orchestrator.controller;

import com.medianexus.orchestrator.common.response.ApiResponse;
import com.medianexus.orchestrator.dto.quark.request.MovieQuarkIngestRequest;
import com.medianexus.orchestrator.dto.quark.request.SeriesQuarkIngestRequest;
import com.medianexus.orchestrator.dto.quark.request.QuarkMultiSourceRequest;
import com.medianexus.orchestrator.dto.quark.response.QuarkIngestTaskResponse;
import com.medianexus.orchestrator.dto.quark.response.QuarkIngestTaskListResponse;
import com.medianexus.orchestrator.dto.quark.response.QuarkIngestTaskLogListResponse;
import com.medianexus.orchestrator.dto.quark.response.QuarkIngestPreviewResponse;
import com.medianexus.orchestrator.service.QuarkIngestService;
import com.medianexus.orchestrator.service.QuarkMultiSourceIngestService;
import com.medianexus.orchestrator.dto.quark.response.QuarkMultiSourcePreviewResponse;
import com.medianexus.orchestrator.dto.quark.response.QuarkMultiSourceTaskResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/quark-ingest")
@Tag(name = "Quark 分享链接入库", description = "通过 QAS 创建电影、电视剧、综艺和动漫的夸克转存任务")
public class QuarkIngestController {

    private final QuarkIngestService quarkIngestService;
    private final QuarkMultiSourceIngestService quarkMultiSourceIngestService;

    public QuarkIngestController(
            QuarkIngestService quarkIngestService,
            QuarkMultiSourceIngestService quarkMultiSourceIngestService
    ) {
        this.quarkIngestService = quarkIngestService;
        this.quarkMultiSourceIngestService = quarkMultiSourceIngestService;
    }

    @PostMapping("/movies/tasks")
    @Operation(summary = "创建电影 QAS 任务", description = "持久化 QAS 任务并立即触发一次；不会等待转存完成。")
    public ApiResponse<QuarkIngestTaskResponse> createMovieTask(
            @Valid @RequestBody MovieQuarkIngestRequest request
    ) {
        return ApiResponse.success(quarkIngestService.ingestMovie(request));
    }

    @PostMapping("/movies/preview")
    @Operation(summary = "预览电影 Quark 分享结构和保存计划")
    public ApiResponse<QuarkIngestPreviewResponse> previewMovie(
            @Valid @RequestBody MovieQuarkIngestRequest request
    ) {
        return ApiResponse.success(quarkIngestService.previewMovie(request));
    }

    @PostMapping("/series/tasks")
    @Operation(summary = "创建电视剧 QAS 任务", description = "按电视剧标题和季数生成 /TV 保存路径，持久化后立即触发。")
    public ApiResponse<QuarkIngestTaskResponse> createSeriesTask(
            @Valid @RequestBody SeriesQuarkIngestRequest request
    ) {
        return ApiResponse.success(quarkIngestService.ingestSeries(request));
    }

    @PostMapping("/series/preview")
    @Operation(summary = "预览电视剧 Quark 分享结构和保存计划")
    public ApiResponse<QuarkIngestPreviewResponse> previewSeries(
            @Valid @RequestBody SeriesQuarkIngestRequest request
    ) {
        return ApiResponse.success(quarkIngestService.previewSeries(request));
    }

    @PostMapping("/anime/tasks")
    @Operation(summary = "创建动漫 QAS 任务", description = "按动漫标题和季数生成 /Anime 保存路径，持久化后立即触发。")
    public ApiResponse<QuarkIngestTaskResponse> createAnimeTask(
            @Valid @RequestBody SeriesQuarkIngestRequest request
    ) {
        return ApiResponse.success(quarkIngestService.ingestAnime(request));
    }

    @PostMapping("/anime/preview")
    @Operation(summary = "预览动漫 Quark 分享结构和保存计划")
    public ApiResponse<QuarkIngestPreviewResponse> previewAnime(
            @Valid @RequestBody SeriesQuarkIngestRequest request
    ) {
        return ApiResponse.success(quarkIngestService.previewAnime(request));
    }

    @PostMapping("/anime/tree-preview")
    @Operation(summary = "检查动漫 Quark 分享目录树")
    public ApiResponse<QuarkMultiSourcePreviewResponse> previewAnimeTree(
            @Valid @RequestBody QuarkMultiSourceRequest request
    ) {
        return ApiResponse.success(quarkMultiSourceIngestService.previewStructure(request, "ANIME"));
    }

    @PostMapping("/anime/plan-preview")
    @Operation(summary = "预览动漫多来源季度映射和逐文件改名")
    public ApiResponse<QuarkMultiSourcePreviewResponse> previewAnimePlan(
            @Valid @RequestBody QuarkMultiSourceRequest request
    ) {
        return ApiResponse.success(quarkMultiSourceIngestService.previewPlan(request, "ANIME"));
    }

    @PostMapping("/anime/batch-tasks")
    @Operation(summary = "创建动漫多来源 QAS 任务")
    public ApiResponse<QuarkMultiSourceTaskResponse> createAnimeBatchTasks(
            @Valid @RequestBody QuarkMultiSourceRequest request
    ) {
        return ApiResponse.success(quarkMultiSourceIngestService.ingest(request, "ANIME"));
    }

    @PostMapping("/variety/tasks")
    @Operation(summary = "创建综艺 QAS 任务", description = "按综艺标题和季数生成 /Variety 保存路径，持久化后立即触发。")
    public ApiResponse<QuarkIngestTaskResponse> createVarietyTask(
            @Valid @RequestBody SeriesQuarkIngestRequest request
    ) {
        return ApiResponse.success(quarkIngestService.ingestVariety(request));
    }

    @PostMapping("/variety/preview")
    @Operation(summary = "预览综艺 Quark 分享结构和保存计划")
    public ApiResponse<QuarkIngestPreviewResponse> previewVariety(
            @Valid @RequestBody SeriesQuarkIngestRequest request
    ) {
        return ApiResponse.success(quarkIngestService.previewVariety(request));
    }

    @PostMapping("/series/tree-preview")
    @Operation(summary = "检查电视剧 Quark 分享目录树")
    public ApiResponse<QuarkMultiSourcePreviewResponse> previewSeriesTree(
            @Valid @RequestBody QuarkMultiSourceRequest request
    ) {
        return ApiResponse.success(quarkMultiSourceIngestService.previewStructure(request, "SERIES"));
    }

    @PostMapping("/series/plan-preview")
    @Operation(summary = "预览电视剧多来源季度映射和逐文件改名")
    public ApiResponse<QuarkMultiSourcePreviewResponse> previewSeriesPlan(
            @Valid @RequestBody QuarkMultiSourceRequest request
    ) {
        return ApiResponse.success(quarkMultiSourceIngestService.previewPlan(request, "SERIES"));
    }

    @PostMapping("/series/batch-tasks")
    @Operation(summary = "创建电视剧多来源 QAS 任务")
    public ApiResponse<QuarkMultiSourceTaskResponse> createSeriesBatchTasks(
            @Valid @RequestBody QuarkMultiSourceRequest request
    ) {
        return ApiResponse.success(quarkMultiSourceIngestService.ingest(request, "SERIES"));
    }

    @PostMapping("/variety/tree-preview")
    @Operation(summary = "检查综艺 Quark 分享目录树")
    public ApiResponse<QuarkMultiSourcePreviewResponse> previewVarietyTree(
            @Valid @RequestBody QuarkMultiSourceRequest request
    ) {
        return ApiResponse.success(quarkMultiSourceIngestService.previewStructure(request, "VARIETY"));
    }

    @PostMapping("/variety/plan-preview")
    @Operation(summary = "预览综艺多来源季度映射和逐文件改名")
    public ApiResponse<QuarkMultiSourcePreviewResponse> previewVarietyPlan(
            @Valid @RequestBody QuarkMultiSourceRequest request
    ) {
        return ApiResponse.success(quarkMultiSourceIngestService.previewPlan(request, "VARIETY"));
    }

    @PostMapping("/variety/batch-tasks")
    @Operation(summary = "创建综艺多来源 QAS 任务")
    public ApiResponse<QuarkMultiSourceTaskResponse> createVarietyBatchTasks(
            @Valid @RequestBody QuarkMultiSourceRequest request
    ) {
        return ApiResponse.success(quarkMultiSourceIngestService.ingest(request, "VARIETY"));
    }

    @GetMapping("/tasks")
    @Operation(summary = "查看最近的 Quark 入库记录")
    public ApiResponse<QuarkIngestTaskListResponse> listTasks() {
        return ApiResponse.success(quarkIngestService.listTasks());
    }

    @GetMapping("/tasks/{taskId}/logs")
    @Operation(summary = "查看 Quark 入库记录日志")
    public ApiResponse<QuarkIngestTaskLogListResponse> getTaskLogs(@PathVariable String taskId) {
        return ApiResponse.success(quarkIngestService.getTaskLogs(taskId));
    }
}
