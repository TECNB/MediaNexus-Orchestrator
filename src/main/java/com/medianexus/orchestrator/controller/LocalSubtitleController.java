package com.medianexus.orchestrator.controller;

import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import com.medianexus.orchestrator.common.response.ApiResponse;
import com.medianexus.orchestrator.dto.subtitle.LocalSubtitles.*;
import com.medianexus.orchestrator.integration.emby.EmbyClientException;
import com.medianexus.orchestrator.service.LocalSubtitleImport;
import com.medianexus.orchestrator.service.SubtitleLibrary;
import com.medianexus.orchestrator.service.SubhdSubtitles;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Min;
import java.io.IOException;
import java.util.List;
import org.springframework.http.*;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@Validated
@Tag(name = "本地字幕管理")
@RequestMapping("/api/v1/subtitles/local")
public class LocalSubtitleController {
    private final SubtitleLibrary library;
    private final LocalSubtitleImport subtitles;

    private final SubhdSubtitles subhd;

    public LocalSubtitleController(SubtitleLibrary library, LocalSubtitleImport subtitles, SubhdSubtitles subhd) {
        this.library = library;
        this.subtitles = subtitles;
        this.subhd = subhd;
    }

    @PostMapping("/{type}/{work}/{video}/{provider:assrt|subhd}/search")
    @Operation(summary = "按来源搜索所选电影版本或整季的中文字幕")
    public ApiResponse<List<SubhdSubtitles.Source>> search(@PathVariable String type, @PathVariable String work,
            @PathVariable String video, @PathVariable String provider,
            @RequestParam(defaultValue = "") @jakarta.validation.constraints.Size(max = 120) String keyword) throws IOException {
        return ApiResponse.success(subhd.search(type, work, video, provider.equals("assrt"), keyword));
    }

    @PostMapping("/{type}/{work}/{video}/{provider:assrt|subhd}/{id}/preview")
    @Operation(summary = "按当前账号复用原包并重新预览，SubHD 仅允许手动下载")
    public ApiResponse<Preview> subhdPreview(@PathVariable String type, @PathVariable String work,
            @PathVariable String video, @PathVariable String provider, @PathVariable String id,
            @RequestParam(defaultValue = "false") boolean automatic) throws IOException {
        return ApiResponse.success(subhd.preview(type, work, video, id, provider.equals("assrt"), automatic));
    }

    @GetMapping
    @Operation(summary = "按当前账号可见媒体库搜索，每页 24 部")
    public ApiResponse<Page> list(@RequestParam(defaultValue = "all") String type,
            @RequestParam(defaultValue = "") String query, @RequestParam(defaultValue = "") String workId, @RequestParam(defaultValue = "1") @Min(1) int page) {
        return ApiResponse.success(library.list(type, query, page, workId));
    }

    @GetMapping("/poster/{id}")
    @Operation(summary = "获取可见作品海报")
    public ResponseEntity<byte[]> poster(@PathVariable String id) {
        var image = library.poster(id);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .contentType(MediaType.parseMediaType(image.contentType())).body(image.bytes());
    }

    @GetMapping("/{type}/{work}/videos")
    @Operation(summary = "列出作品的本地视频、外挂文件和内封轨道")
    public ApiResponse<List<Video>> videos(@PathVariable String type, @PathVariable String work) throws IOException {
        return ApiResponse.success(subtitles.list(type, work));
    }

    @PostMapping("/{type}/{work}/{video}/check")
    @Operation(summary = "按所选版本或季从 Emby 读回核验，pendingOnly 为真时跳过已可读文件")
    public ApiResponse<List<Video>> check(@PathVariable String type, @PathVariable String work,
            @PathVariable String video, @RequestParam(defaultValue = "false") boolean pendingOnly) throws IOException {
        return ApiResponse.success(subtitles.check(type, work, video, pendingOnly));
    }

    @PostMapping(value = "/{type}/{work}/{video}/preview", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @Operation(summary = "预览电影或整季字幕，指定原文件时仅管理员可替换")
    public ApiResponse<Preview> preview(@PathVariable String type, @PathVariable String work,
            @PathVariable String video, @RequestParam("file") List<MultipartFile> files,
            @RequestParam(defaultValue = "") String oldId, @RequestParam(defaultValue = "und") String language)
            throws IOException {
        return ApiResponse.success(subtitles.preview(type, work, video, oldId, language, files));
    }

    @DeleteMapping("/preview/{id}")
    @Operation(summary = "放弃本人预览并清理临时文件")
    public ApiResponse<Void> cancel(@PathVariable String id) {
        subtitles.cancel(id);
        return ApiResponse.success();
    }

    @PostMapping("/commit")
    @Operation(summary = "核对最新文件后写入所选字幕至本地")
    public ApiResponse<Outcome> commit(@RequestBody Selection selection) throws IOException {
        return ApiResponse.success(subtitles.commit(selection));
    }

    @PostMapping("/{type}/{work}/{video}/remove")
    @Operation(summary = "管理员按文件版本批量删除当前电影或本季的外挂字幕")
    public ApiResponse<Outcome> remove(@PathVariable String type, @PathVariable String work,
            @PathVariable String video, @RequestBody Removal removal) throws IOException {
        return ApiResponse.success(subtitles.remove(type, work, video, removal));
    }

    @DeleteMapping("/{type}/{work}/{video}/files/{id}")
    @Operation(summary = "管理员删除选定的单个本地外挂文件")
    public ApiResponse<Outcome> delete(@PathVariable String type, @PathVariable String work,
            @PathVariable String video, @PathVariable String id) throws IOException {
        return ApiResponse.success(subtitles.delete(type, work, video, id));
    }

    @ExceptionHandler({IOException.class, EmbyClientException.class})
    public ResponseEntity<ApiResponse<Void>> unavailable(Exception failure) {
        String reason = failure instanceof IOException ? "本地文件访问失败，请刷新核对文件状态" : "Emby 暂时无法读取，请稍后重试";
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(ApiResponse.failed(ErrorCode.BAD_GATEWAY.getCode(), reason));
    }
}
