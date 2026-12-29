package com.medianexus.orchestrator.controller;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.medianexus.orchestrator.common.response.ApiResponse;
import com.medianexus.orchestrator.dto.books.BooksTask;
import com.medianexus.orchestrator.integration.books.BooksWorkerClient;
import com.medianexus.orchestrator.service.AuthService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/books/novels")
@Tag(name = "管理员小说书目")
public class BooksNovelsController {
    private final AuthService auth;
    private final BooksWorkerClient worker;

    public BooksNovelsController(AuthService auth, BooksWorkerClient worker) {
        this.auth = auth;
        this.worker = worker;
    }

    @PostMapping("/search")
    @Operation(summary = "按书名、作者或轻小说编号查找版本")
    public ApiResponse<Catalog> search(@Valid @RequestBody Search request) {
        auth.requireAdminUser();
        worker.requireSource(request.source() == Source.ZLIBRARY ? BooksTask.Source.ZLIBRARY : BooksTask.Source.LIGHT_NOVEL);
        return ApiResponse.success(worker.call("novels", "search",
                Map.of("source", request.source().name(), "query", request.query().strip()), Catalog.class));
    }

    @PostMapping("/cover")
    @Operation(summary = "读取所选版本的原封面")
    public ApiResponse<Cover> cover(@Valid @RequestBody Selection request) {
        auth.requireAdminUser();
        worker.requireSource(BooksTask.Source.ZLIBRARY);
        return ApiResponse.success(worker.call("novels", "cover", Map.of("itemId", request.itemId()), Cover.class));
    }

    public enum Source { ZLIBRARY, LIGHT_NOVEL }

    public record Search(@NotNull Source source, @NotBlank @Size(max = 100)
                         @Pattern(regexp = "[^/\\\\\\p{Cntrl}]+") String query) {
        @JsonAnySetter public void rejectUnknown(String key, Object value) {
            throw new IllegalArgumentException("不支持的书目查询字段");
        }
    }
    public record Selection(@NotNull @Pattern(regexp = "nov_[a-f0-9]{32}") String itemId) { }
    public record Cover(String image) { }
    public record Catalog(boolean available, String message, List<Book> books) { }
    public record Book(String title, String author, List<Edition> editions) { }
    public record Edition(String itemId, String label, String language, String size, boolean hasCover,
                          List<String> claims, boolean recommended) { }
}
