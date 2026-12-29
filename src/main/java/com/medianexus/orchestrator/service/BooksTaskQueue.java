package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import com.medianexus.orchestrator.config.BooksProperties.BrowserSource;
import com.medianexus.orchestrator.dto.books.BooksTask;
import com.medianexus.orchestrator.dto.books.BooksTask.Redownload;
import com.medianexus.orchestrator.dto.books.BooksTask.RedownloadConsent;
import com.medianexus.orchestrator.dto.books.BooksTask.RedownloadState;
import com.medianexus.orchestrator.dto.books.BooksTask.Selection;
import com.medianexus.orchestrator.dto.books.BooksTask.Source;
import com.medianexus.orchestrator.dto.books.BooksTask.Stage;
import com.medianexus.orchestrator.dto.books.BooksTask.State;
import com.medianexus.orchestrator.dto.books.BooksTask.Status;
import com.medianexus.orchestrator.integration.books.BooksWorkerClient;
import com.medianexus.orchestrator.mapper.BooksTaskMapper;
import com.medianexus.orchestrator.mapper.BooksTaskMapper.Row;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Collectors;

@Service
public class BooksTaskQueue {
    private final BooksTaskMapper tasks;
    private final BooksWorkerClient worker;
    private final TransactionTemplate transaction;
    private final FileChannel admission;

    public BooksTaskQueue(BooksTaskMapper tasks, BooksWorkerClient worker, TransactionTemplate transaction) {
        this.tasks = tasks;
        this.worker = worker;
        this.transaction = transaction;
        try {
            admission = worker.manualMangaEnabled() ? FileChannel.open(Path.of("/tmp/books-kxo-admission-v1"),
                    Set.of(StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))) : null;
        } catch (IOException failure) {
            throw new IllegalStateException("KXO admission unavailable", failure);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Validation(boolean available, List<String> selectionKeys) {}
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Availability(boolean available, String reason) {}
    record PublicCatalogStatus(boolean available, boolean partial) {}

    public boolean readOnly() { return worker.readOnly(); }

    public boolean manualMangaEnabled() { return worker.manualMangaEnabled(); }

    public Set<BrowserSource> browserSources() { return worker.browserSources(); }

    public BooksTask submit(long owner, String key, Selection selection) {
        return admitted(() -> submitChecked(owner, key, selection));
    }

    private synchronized BooksTask admitted(Supplier<BooksTask> action) {
        if (admission == null) return action.get();
        try (var lease = admission.tryLock()) {
            if (lease == null) throw conflict("入库维护中，请稍后核对任务状态");
            return action.get();
        } catch (IOException failure) {
            throw conflict("入库状态待核对，请勿重复提交");
        }
    }

    private BooksTask submitChecked(long owner, String key, Selection selection) {
        boolean manual = manualMangaEnabled() && selection.source() == Source.KXO && !selection.replacing();
        if (!manual) worker.requireWritable();
        List<String> ids = selection.itemIds();
        Source source = selection.source();
        if (key == null || !key.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
                || ids.isEmpty() || ids.size() > 200 || ids.stream().distinct().count() != ids.size()
                || !ids.stream().allMatch(source::accepts)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "请选择有效且不重复的书目");
        }
        var existing = tasks.byRequest(owner, key);
        if (!existing.isEmpty()) return replay(existing, selection);
        var validation = worker.call(source.module, "validate", Map.of("source", source.name(), "itemIds", ids,
                "replaceExisting", selection.replacing()), Validation.class);
        var keys = validation.selectionKeys();
        if (!validation.available() || keys == null || keys.size() != ids.size() || keys.stream().distinct().count() != ids.size()
                || !keys.stream().allMatch(value -> value != null && value.matches("[a-f0-9]{64}"))) {
            throw conflict("选择已失效、已有版本或来源不可用，请重新核对");
        }
        String taskId = UUID.randomUUID().toString();
        long now = System.currentTimeMillis();
        try {
            transaction.executeWithoutResult(status -> {
                if (manual) tasks.authorizeManualKxo(taskId, owner);
                for (int index = 0; index < ids.size(); index++) {
                    tasks.insert(taskId, index + 1, owner, key, source, ids.get(index), selection.replacing(), now, keys.get(index));
                }
            });
        } catch (DuplicateKeyException concurrent) {
            return replay(tasks.byRequest(owner, key), selection);
        }
        return detail(taskId);
    }

    private BooksTask replay(List<Row> rows, Selection selection) {
        if (rows.isEmpty()) throw conflict("所选版本已有任务，请到任务页查看或继续");
        if (rows.get(0).source() != selection.source() || rows.get(0).replaceExisting() != selection.replacing()
                || !rows.stream().map(Row::itemId).toList().equals(selection.itemIds())) {
            throw conflict("本次请求与原选择不同，请重新确认");
        }
        return view(rows);
    }

    private BusinessException conflict(String message) {
        return new BusinessException(ErrorCode.CONFLICT, message, HttpStatus.CONFLICT);
    }

    public List<BooksTask> recent() {
        return tasks.recent().stream().collect(Collectors.groupingBy(Row::taskId, LinkedHashMap::new, Collectors.toList()))
                .values().stream().map(this::view).toList();
    }

    public BooksTask detail(String taskId) {
        return view(rowsFor(taskId));
    }

    private List<Row> rowsFor(String taskId) {
        var rows = tasks.find(taskId);
        if (rows.isEmpty()) throw new BusinessException(ErrorCode.NOT_FOUND, "未找到入库任务", HttpStatus.NOT_FOUND);
        return rows;
    }

    private BooksTask view(List<Row> rows) {
        return view(rows, null);
    }

    private BooksTask view(List<Row> rows, Redownload redownload) {
        Row first = rows.get(0);
        return new BooksTask(first.taskId(), first.source(), first.createdAt(), first.replaceExisting(),
                rows.stream().map(row -> new BooksTask.Item(row.ordinal(), row.stage(), row.state(), row.due() != Long.MAX_VALUE,
                        Map.of(Stage.DOWNLOAD, row.downloadMs(), Stage.INSPECT, row.inspectMs(),
                                Stage.PUBLISH, row.publishMs(), Stage.REFRESH, row.refreshMs()), row.sizeBytes())).toList(), redownload);
    }

    record RetryStatus(RedownloadState status) {}

    private boolean pausedManualVolume(long admin, List<Row> rows) {
        Row row = rows.get(0);
        return manualMangaEnabled() && rows.size() == 1 && row.ordinal() == 1 && row.ownerId() == admin
                && row.source() == Source.KXO && Source.KXO.accepts(row.itemId()) && !row.replaceExisting()
                && row.stage() == Stage.DOWNLOAD && row.state() == State.VERIFY && row.due() == Long.MAX_VALUE
                && row.started() == 0 && row.artifactId() == null && row.sizeBytes() == null
                && tasks.manualKxoCount(row.taskId(), 1) == 1 && tasks.adminCount(admin) == 1;
    }

    public BooksTask detailForAdmin(long admin, String taskId) {
        var rows = rowsFor(taskId);
        if (!pausedManualVolume(admin, rows)) return view(rows);
        Row row = rows.get(0);
        try {
            var check = worker.call("manga", "redownloadStatus", Map.of("source", "KXO", "taskId", taskId,
                    "itemId", row.itemId(), "replaceExisting", false), RetryStatus.class);
            return view(rows, new Redownload(row.itemId(), row.version(), check.status()));
        } catch (BusinessException unavailable) {
            return view(rows);
        }
    }

    public BooksTask redownload(long admin, String taskId, RedownloadConsent consent) {
        return admitted(() -> {
            var rows = rowsFor(taskId);
            Row row = rows.get(0);
            if (!pausedManualVolume(admin, rows) || !row.itemId().equals(consent.itemId())
                    || !Long.valueOf(row.version()).equals(consent.version()) || !Boolean.TRUE.equals(consent.acceptDuplicateCharge())) {
                throw conflict("重下授权或任务状态已变化，请重新核实");
            }
            long start = System.currentTimeMillis();
            if (tasks.claim(row, start, start + worker.stageLeaseMs()) != 1) throw conflict("任务状态已变化，请核实结果");
            try {
                worker.call("manga", "redownload", Map.of("source", "KXO", "taskId", taskId, "itemId", row.itemId(),
                        "replaceExisting", false, "ownerId", admin, "version", row.version(), "acceptDuplicateCharge", true),
                        BooksTaskRunner.Receipt.class);
            } finally {
                long now = System.currentTimeMillis();
                tasks.finish(row, Stage.DOWNLOAD, State.VERIFY, null, null, now, Math.max(0, now - start));
            }
            return detail(taskId);
        });
    }

    public BooksTask resume(String taskId, int ordinal) {
        return admitted(() -> resumeChecked(taskId, ordinal));
    }

    private BooksTask resumeChecked(String taskId, int ordinal) {
        if (!manualMangaEnabled() || tasks.manualKxoCount(taskId, ordinal) != 1) worker.requireWritable();
        if (tasks.resume(taskId, ordinal, System.currentTimeMillis()) != 1) throw conflict("任务状态已变化，请刷新后再试");
        return detail(taskId);
    }

    public Status status(String name) {
        String module;
        try {
            module = "INSPECTION".equals(name) ? "inspection" : Source.valueOf(name).module;
        } catch (IllegalArgumentException invalid) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "不支持的来源");
        }
        if (readOnly() && Source.LIGHT_NOVEL.name().equals(name)) {
            return publicCatalogStatus(name);
        }
        if (readOnly() && (module.equals("manga") || module.equals("novels"))
                && !browserSources().contains(BrowserSource.valueOf(name))) {
            return new Status(name, false, "专用浏览器未接入，此来源暂未开放");
        }
        try {
            Map<String, Object> payload = module.equals("novels") ? Map.of("source", name) : Map.of();
            var availability = worker.call(module, "status", payload, Availability.class);
            if (!availability.available() && Source.ZLIBRARY.name().equals(name)) {
                return new Status(name, false, libraryFailure(availability.reason()));
            }
            if (availability.available()) {
                if (manualMangaEnabled() && module.equals("manga")) return new Status(name, true, "已连接，仅开放管理员手动下载缺卷");
                if (manualMangaEnabled() && module.equals("inspection")) return new Status(name, true, "漫画发布已启用，书架页面可读后才算完成");
                if (readOnly()) return new Status(name, true, switch (module) {
                    case "inspection" -> "书架目录可读，未启用发布和刷新";
                    case "quark" -> "可浏览自有目录和搜索 EPUB，未启用下载";
                    default -> "已确认专属浏览器登录，仅开放只读检索";
                });
                return new Status(name, true, module.equals("inspection") ? "检查与书架目录可用，入库后仍需确认可见" : "已连接，获取时会再次核对权限");
            }
        } catch (BusinessException unavailable) {
            return new Status(name, false, "未连接，请检查书库服务或稍后重试");
        }
        return new Status(name, false, module.equals("inspection") ? "请检查暂存区、书架和刷新目录" : "请核对来源授权和登录状态");
    }

    private static String libraryFailure(String reason) {
        return switch (reason == null ? "" : reason) {
            case "HTTP_503" -> "书库本次访问 Z-Library 收到 HTTP 503，暂时无法确认可用性，请稍后再检查。";
            case "LOGIN_REQUIRED" -> "来源显示登录页面，请检查专属浏览器登录。";
            case "CHALLENGE" -> "来源要求人工验证，已停止。";
            case "ORIGIN_REJECTED" -> "页面离开了允许的站点，已停止。";
            case "NO_RESPONSE" -> "本次页面导航没有返回响应，请稍后再检查。";
            case "HTTP_REJECTED" -> "本次访问未收到成功响应，请稍后再检查。";
            default -> "暂时无法确认 Z-Library 是否可用，请稍后再检查。";
        };
    }

    private Status publicCatalogStatus(String name) {
        try {
            var result = worker.call("novels", "status", Map.of("source", name), PublicCatalogStatus.class);
            if (!result.available()) return new Status(name, false, "榜单暂不可用，仍可尝试按书目编号直查");
            return new Status(name, true, result.partial() ? "部分榜单可查，仅供浏览，未开放下载" : "公开榜单可查，仅供浏览，未开放下载");
        } catch (BusinessException unavailable) {
            return new Status(name, false, "未能连接公开书目服务，请稍后重试");
        }
    }
}
