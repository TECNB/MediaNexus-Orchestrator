package com.medianexus.orchestrator.controller;

import com.medianexus.orchestrator.common.response.ApiResponse;
import com.medianexus.orchestrator.config.BooksProperties.BrowserSource;
import com.medianexus.orchestrator.dto.BooksManga.Catalog;
import com.medianexus.orchestrator.dto.BooksManga.Cover;
import com.medianexus.orchestrator.dto.BooksManga.Details;
import com.medianexus.orchestrator.dto.BooksManga.Preference;
import com.medianexus.orchestrator.dto.BooksManga.Search;
import com.medianexus.orchestrator.integration.books.BooksWorkerClient;
import com.medianexus.orchestrator.service.AuthService;
import com.medianexus.orchestrator.service.BooksMangaSubscriptions;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@Validated
@Tag(name = "管理员漫画书库")
@RequestMapping("/api/v1/books/manga")
public class BooksMangaController {
    private final AuthService auth;
    private final BooksWorkerClient worker;
    private final BooksMangaSubscriptions subscriptions;

    public BooksMangaController(AuthService auth, BooksWorkerClient worker, BooksMangaSubscriptions subscriptions) {
        this.auth = auth;
        this.worker = worker;
        this.subscriptions = subscriptions;
    }

    @GetMapping("/search")
    @Operation(summary = "按名称搜索漫画")
    public ApiResponse<Search> search(@RequestParam @NotBlank @Size(max = 80)
                                      @Pattern(regexp = "[^/\\\\\\p{Cntrl}]+") String query) {
        auth.requireAdminUser();
        worker.requireBrowser(BrowserSource.KXO);
        return ApiResponse.success(worker.call("manga", "search", Map.of("query", query.strip()), Search.class));
    }

    @GetMapping("/cover")
    @Operation(summary = "读取作品原封面")
    public ApiResponse<Cover> cover(@RequestParam @Pattern(regexp = "[1-9][0-9]{0,11}") String bookId) {
        auth.requireAdminUser();
        worker.requireWritable();
        return ApiResponse.success(worker.call("manga", "cover", Map.of("bookId", bookId), Cover.class));
    }

    @GetMapping("/volumes")
    @Operation(summary = "核对分卷、库存及本人的追更状态")
    public ApiResponse<Details> volumes(@RequestParam @Pattern(regexp = "[1-9][0-9]{0,11}") String bookId) {
        long adminId = auth.requireAdminUser().getId();
        worker.requireBrowser(BrowserSource.KXO);
        var subscription = subscriptions.get(adminId, bookId);
        var catalog = catalog(bookId);
        return ApiResponse.success(new Details(catalog, subscription.preference(),
                BooksMangaSubscriptions.evaluate(subscription, catalog).message()));
    }

    @PutMapping("/subscription")
    @Operation(summary = "独立设置追更和高清自动下载，不立即补旧卷")
    public ApiResponse<Preference> subscription(@Valid @RequestBody Preference preference) {
        long adminId = auth.requireAdminUser().getId();
        worker.requireWritable();
        var catalog = preference.autoDownload() || preference.follow()
                ? catalog(preference.bookId()) : new Catalog(List.of(), false, null);
        subscriptions.save(adminId, preference, catalog);
        return ApiResponse.success(preference);
    }

    @GetMapping("/subscriptions")
    @Operation(summary = "查看本人的漫画追更提醒和自动下载状态")
    public ApiResponse<List<BooksMangaSubscriptions.Reminder>> subscriptions() {
        return ApiResponse.success(subscriptions.reminders(auth.requireAdminUser().getId()));
    }

    private Catalog catalog(String bookId) {
        return worker.call("manga", "volumes", Map.of("bookId", bookId), Catalog.class);
    }
}
