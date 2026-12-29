package com.medianexus.orchestrator.controller;

import com.medianexus.orchestrator.common.response.ApiResponse;
import com.medianexus.orchestrator.config.BooksProperties.BrowserSource;
import com.medianexus.orchestrator.dto.books.BooksTask;
import com.medianexus.orchestrator.service.AuthService;
import com.medianexus.orchestrator.service.BooksTaskQueue;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Set;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/books")
@Tag(name = "管理员书库任务与来源")
public class BooksTaskController {
    private final AuthService auth;
    private final BooksTaskQueue queue;

    public BooksTaskController(AuthService auth, BooksTaskQueue queue) {
        this.auth = auth;
        this.queue = queue;
    }

    @GetMapping("/read-only")
    @Operation(summary = "查看书库是否仅开放只读浏览")
    public ApiResponse<Boolean> readOnly() {
        auth.requireAdminUser();
        return ApiResponse.success(queue.readOnly());
    }

    @GetMapping("/manual-manga")
    @Operation(summary = "查看管理员是否可手动下载缺少的漫画卷次")
    public ApiResponse<Boolean> manualManga() {
        auth.requireAdminUser();
        return ApiResponse.success(queue.manualMangaEnabled());
    }

    @GetMapping("/browser-sources")
    @Operation(summary = "查看已交接的专属浏览器来源，不触发登录检查")
    public ApiResponse<Set<BrowserSource>> browserSources() {
        auth.requireAdminUser();
        return ApiResponse.success(queue.browserSources());
    }

    @PostMapping("/tasks")
    @Operation(summary = "提交已选书目，同一请求使用同一 UUID 幂等键")
    public ApiResponse<BooksTask> submit(@RequestHeader(value = "Idempotency-Key", required = false) String key,
                                         @Valid @RequestBody BooksTask.Selection selection) {
        return ApiResponse.success(queue.submit(auth.requireAdminUser().getId(), key, selection));
    }

    @GetMapping("/tasks")
    @Operation(summary = "最近 50 个入库任务")
    public ApiResponse<List<BooksTask>> recent() {
        auth.requireAdminUser();
        return ApiResponse.success(queue.recent());
    }

    @GetMapping("/tasks/{taskId}")
    @Operation(summary = "查看各项进度和耗时")
    public ApiResponse<BooksTask> detail(@PathVariable UUID taskId) {
        return ApiResponse.success(queue.detailForAdmin(auth.requireAdminUser().getId(), taskId.toString()));
    }

    @PostMapping("/tasks/{taskId}/redownload")
    @Operation(summary = "原管理员明确接受重复扣额风险后，仅为暂停的单卷 KXO 任务重新下载一次")
    public ApiResponse<BooksTask> redownload(@PathVariable UUID taskId,
                                             @Valid @RequestBody BooksTask.RedownloadConsent consent) {
        return ApiResponse.success(queue.redownload(auth.requireAdminUser().getId(), taskId.toString(), consent));
    }

    @PostMapping("/tasks/{taskId}/items/{ordinal}/resume")
    @Operation(summary = "从原阶段继续，下载结果不明时只核实回执")
    public ApiResponse<BooksTask> resume(@PathVariable UUID taskId, @PathVariable int ordinal) {
        auth.requireAdminUser();
        return ApiResponse.success(queue.resume(taskId.toString(), ordinal));
    }

    @GetMapping("/sources/{source}")
    @Operation(summary = "实时核验单个来源或书架状态")
    public ApiResponse<BooksTask.Status> status(@PathVariable String source) {
        auth.requireAdminUser();
        return ApiResponse.success(queue.status(source));
    }
}
