package com.medianexus.orchestrator.controller;

import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import com.medianexus.orchestrator.common.response.ApiResponse;
import com.medianexus.orchestrator.integration.books.BooksWorkerClient;
import com.medianexus.orchestrator.service.AuthService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/books/quark")
@Tag(name = "我的夸克网盘")
public class BooksQuarkController {
    private static final Pattern UNSAFE = Pattern.compile("[/\\\\:\\p{Cntrl}]|pan\\.quark\\.cn|\\.\\.", Pattern.CASE_INSENSITIVE);
    private final AuthService auth;
    private final BooksWorkerClient worker;

    public BooksQuarkController(AuthService auth, BooksWorkerClient worker) {
        this.auth = auth;
        this.worker = worker;
    }

    @Operation(summary = "浏览自有目录或搜索书名、文件名", description = "省略 folderId 从根目录开始，省略 query 仅列当前目录")
    @PostMapping("/browse")
    public ApiResponse<Listing> browse(@RequestBody Map<String, Object> request) {
        auth.requireAdminUser();
        if (!Set.of("folderId", "query").containsAll(request.keySet())
                || request.containsKey("folderId") && (!(request.get("folderId") instanceof String id) || !id.matches("[a-f0-9]{64}"))
                || !(request.getOrDefault("query", "") instanceof String query) || query.length() > 120
                || UNSAFE.matcher(query).find()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "请从我的网盘选择文件夹，只输入书名或文件名");
        }
        worker.requireSource(com.medianexus.orchestrator.dto.books.BooksTask.Source.QUARK);
        Listing listing = worker.call("quark", "browse", Map.copyOf(request), Listing.class);
        if (listing == null || listing.folders() == null || listing.files() == null) {
            throw new BusinessException(ErrorCode.BAD_GATEWAY, "网盘目录读取失败，请重试");
        }
        return ApiResponse.success(listing);
    }

    @Schema(description = "网盘目录；partial 表示尚未搜索全部子目录")
    public record Listing(List<Folder> folders, List<Book> files, boolean partial) {}

    @Schema(description = "自有目录标识与名称")
    public record Folder(String id, String name) {}

    @Schema(description = "按文件名预识别的 EPUB；id 用于提交，groupId 仅用于同目录系列分组")
    public record Book(String id, String name, String title, String part, String groupId,
                       @Schema(description = "网盘未报告大小时为 null", nullable = true) Long sizeBytes,
                       @Schema(description = "书架状态：PRESENT 已有、MISSING 确认缺少、UNKNOWN 未核实") String shelf,
                       @Schema(description = "核对依据或无法确认的原因") String shelfReason) {}
}
