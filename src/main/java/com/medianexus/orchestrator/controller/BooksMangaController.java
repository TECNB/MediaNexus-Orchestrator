package com.medianexus.orchestrator.controller;

import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import com.medianexus.orchestrator.common.response.ApiResponse;
import com.medianexus.orchestrator.dto.books.BooksTask.Source;
import com.medianexus.orchestrator.dto.BooksManga.Catalog;
import com.medianexus.orchestrator.dto.BooksManga.Cover;
import com.medianexus.orchestrator.dto.BooksManga.Details;
import com.medianexus.orchestrator.dto.BooksManga.OnlineCover;
import com.medianexus.orchestrator.dto.BooksManga.OnlineInspect;
import com.medianexus.orchestrator.dto.BooksManga.OnlineSearch;
import com.medianexus.orchestrator.dto.BooksManga.OnlineSources;
import com.medianexus.orchestrator.dto.BooksManga.OnlineSubscribeRequest;
import com.medianexus.orchestrator.dto.BooksManga.OnlineSubscribeResult;
import com.medianexus.orchestrator.dto.BooksManga.Preference;
import com.medianexus.orchestrator.dto.BooksManga.ResolvedCatalog;
import com.medianexus.orchestrator.dto.BooksManga.Search;
import com.medianexus.orchestrator.integration.books.BooksWorkerClient;
import com.medianexus.orchestrator.integration.books.MangaCovers;
import com.medianexus.orchestrator.service.AuthService;
import com.medianexus.orchestrator.service.BooksMangaSubscriptions;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@Validated
@Tag(name = "管理员漫画书库")
@RequestMapping("/api/v1/books/manga")
public class BooksMangaController {
    private static final String BOOK_ID = "[1-9][0-9]{0,11}";
    private static final String CANDIDATE_ID = "(?=[A-Za-z0-9]*[A-Za-z])(?=[A-Za-z0-9]*[0-9])[A-Za-z0-9]{2,128}";
    private static final String ONLINE_SOURCE_ID = "[A-Za-z0-9_-]{1,64}";
    private final AuthService auth;
    private final BooksWorkerClient worker;
    private final BooksMangaSubscriptions subscriptions;
    private final MangaCovers covers = new MangaCovers();

    public BooksMangaController(AuthService auth, BooksWorkerClient worker, BooksMangaSubscriptions subscriptions) {
        this.auth = auth;
        this.worker = worker;
        this.subscriptions = subscriptions;
    }

    @GetMapping("/search")
    @Operation(summary = "按名称搜索漫画")
    public ApiResponse<Search> search(@RequestParam @NotBlank @Size(max = 80)
                                      @Pattern(regexp = "[^/\\\\\\p{Cntrl}]+") String query) {
        long adminId = auth.requireAdminUser().getId();
        worker.requireSource(Source.KXO);
        var results = worker.call("manga", "search", Map.of("query", query.strip()), Search.class);
        for (var book : results.books()) {
            covers.remember(adminId, book.bookId() != null ? book.bookId() : book.candidateId(), book.coverUrl());
        }
        return ApiResponse.success(results);
    }

    @GetMapping("/cover")
    @Operation(summary = "读取已查看作品的原封面", description = "仅查询本人近期结果中的 bookId 或 candidateId，不重新打开详情")
    public ApiResponse<Cover> cover(@RequestParam(required = false) String bookId,
                                    @RequestParam(required = false) String candidateId) {
        long adminId = auth.requireAdminUser().getId();
        requireWork(bookId, candidateId);
        worker.requireSource(Source.KXO);
        return ApiResponse.success(covers.read(worker, adminId, bookId != null ? bookId : candidateId));
    }

    private static void requireWork(String bookId, String candidateId) {
        if ((bookId == null) == (candidateId == null) || bookId != null && !bookId.matches(BOOK_ID)
                || candidateId != null && !candidateId.matches(CANDIDATE_ID)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "请选择一个有效的漫画作品");
        }
    }

    @GetMapping("/volumes")
    @Operation(summary = "核对分卷、库存及本人的追更状态", description = "bookId 与 candidateId 必须且只能提供一个")
    public ApiResponse<Details> volumes(@RequestParam(required = false) String bookId,
                                        @RequestParam(required = false) String candidateId) {
        long adminId = auth.requireAdminUser().getId();
        requireWork(bookId, candidateId);
        worker.requireSource(Source.KXO);
        var resolved = candidateId == null ? new ResolvedCatalog(bookId, catalog(bookId))
                : worker.call("manga", "volumes", Map.of("candidateId", candidateId), ResolvedCatalog.class);
        var catalog = resolved.catalog();
        if (resolved.bookId() == null || !resolved.bookId().matches(BOOK_ID) || catalog == null || catalog.volumes() == null
                || catalog.volumes().stream().anyMatch(volume -> volume == null || volume.itemId() == null
                || !volume.itemId().matches("KXO:" + resolved.bookId() + ":" + BOOK_ID))) {
            throw new BusinessException(ErrorCode.BAD_GATEWAY, "无法确认这部漫画的书号或分卷，请返回列表另选", HttpStatus.BAD_GATEWAY);
        }
        var subscription = subscriptions.get(adminId, resolved.bookId());
        covers.remember(adminId, resolved.bookId(), catalog.coverUrl());
        return ApiResponse.success(new Details(catalog, subscription.preference(),
                BooksMangaSubscriptions.evaluate(subscription, catalog).message()));
    }

    @PutMapping("/subscription")
    @Operation(summary = "独立设置追更和高清自动下载，不立即补旧卷")
    public ApiResponse<Preference> subscription(@Valid @RequestBody Preference preference) {
        long adminId = auth.requireAdminUser().getId();
        worker.requireSource(Source.KXO);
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

    @GetMapping("/online/sources")
    @Operation(summary = "查询 Suwayomi 已安装的在线漫画源")
    public ApiResponse<OnlineSources> onlineSources() {
        auth.requireAdminUser();
        worker.requireEnabled();
        return ApiResponse.success(worker.call("manga", "onlineSources", Map.of(), OnlineSources.class));
    }

    @GetMapping("/online/search")
    @Operation(summary = "并发搜索 Suwayomi 在线漫画源")
    public ApiResponse<OnlineSearch> onlineSearch(
            @RequestParam @NotBlank @Size(max = 80) @Pattern(regexp = "[^/\\\\\\p{Cntrl}]+") String query,
            @RequestParam(required = false) List<String> sourceIds) {
        auth.requireAdminUser();
        worker.requireEnabled();
        String cleaned = query == null ? "" : query.strip();
        if (cleaned.isEmpty() || cleaned.length() > 80) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "请输入有效的漫画搜索关键词");
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("query", cleaned);
        if (sourceIds != null) {
            List<String> validIds = sourceIds.stream()
                    .filter(id -> id != null && !id.isBlank())
                    .map(String::strip)
                    .toList();
            if (validIds.size() > 20 || validIds.stream().anyMatch(id -> !id.matches(ONLINE_SOURCE_ID))) {
                throw new BusinessException(ErrorCode.BAD_REQUEST, "在线漫画源参数无效");
            }
            if (!validIds.isEmpty()) {
                payload.put("sourceIds", validIds);
            }
        }
        return ApiResponse.success(worker.call("manga", "onlineSearch", payload, OnlineSearch.class));
    }

    @GetMapping("/online/cover")
    @Operation(summary = "读取 Suwayomi 在线漫画封面")
    public ApiResponse<OnlineCover> onlineCover(@RequestParam long mangaId) {
        auth.requireAdminUser();
        requirePositiveMangaId(mangaId);
        worker.requireEnabled();
        return ApiResponse.success(worker.call("manga", "onlineCover", Map.of("mangaId", mangaId), OnlineCover.class));
    }

    @GetMapping("/online/inspect")
    @Operation(summary = "按需查看在线漫画章节概况与轻量画质抽检")
    public ApiResponse<OnlineInspect> onlineInspect(@RequestParam long mangaId) {
        auth.requireAdminUser();
        requirePositiveMangaId(mangaId);
        worker.requireEnabled();
        return ApiResponse.success(worker.call("manga", "onlineInspect", Map.of("mangaId", mangaId), OnlineInspect.class));
    }

    @PutMapping("/online/subscribe")
    @Operation(summary = "订阅到在线追更或取消订阅")
    public ApiResponse<OnlineSubscribeResult> onlineSubscribe(@Valid @RequestBody OnlineSubscribeRequest request) {
        auth.requireAdminUser();
        if (request == null || request.mangaId() == null || request.mangaId() <= 0 || request.subscribe() == null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "在线漫画订阅参数无效");
        }
        worker.requireEnabled();
        return ApiResponse.success(worker.call("manga", "onlineSubscribe",
                Map.of("mangaId", request.mangaId(), "subscribe", request.subscribe()), OnlineSubscribeResult.class));
    }

    private static void requirePositiveMangaId(long mangaId) {
        if (mangaId <= 0) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "无效的在线漫画编号");
        }
    }

    private Catalog catalog(String bookId) {
        return worker.call("manga", "volumes", Map.of("bookId", bookId), Catalog.class);
    }
}
