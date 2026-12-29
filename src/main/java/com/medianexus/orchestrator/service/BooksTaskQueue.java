package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
public class BooksTaskQueue {
    private final BooksTaskMapper tasks;
    private final BooksWorkerClient worker;
    private final TransactionTemplate transaction;

    public BooksTaskQueue(BooksTaskMapper tasks, BooksWorkerClient worker, TransactionTemplate transaction) {
        this.tasks = tasks;
        this.worker = worker;
        this.transaction = transaction;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Validation(boolean available, List<String> selectionKeys) {}
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Availability(boolean available, String message, String reason) {}
    record PublicCatalogStatus(boolean available, boolean partial) {}

    public boolean enabled() { return worker.enabled(); }

    public Set<Source> enabledSources() { return worker.enabledSources(); }

    public BooksTask submit(long owner, String key, Selection selection) {
        Source source = selection.source();
        worker.requireSource(source);
        if (source == Source.LIGHT_NOVEL) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "轻小说公开榜单仅供浏览，不支持直接下载", HttpStatus.FORBIDDEN);
        }
        List<String> ids = selection.itemIds();
        if (key == null || !key.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
                || ids.isEmpty() || ids.size() > 200 || ids.stream().distinct().count() != ids.size()
                || (source == Source.ZLIBRARY && (ids.size() != 1 || selection.replacing()))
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

    private boolean pausedSingleKxoVolume(long admin, List<Row> rows) {
        Row row = rows.get(0);
        return worker.sourceEnabled(Source.KXO) && rows.size() == 1 && row.ordinal() == 1 && row.ownerId() == admin
                && row.source() == Source.KXO && Source.KXO.accepts(row.itemId()) && !row.replaceExisting()
                && row.stage() == Stage.DOWNLOAD && row.state() == State.VERIFY && row.due() == Long.MAX_VALUE
                && row.started() == 0 && row.artifactId() == null && row.sizeBytes() == null
                && tasks.adminCount(admin) == 1;
    }

    public BooksTask detailForAdmin(long admin, String taskId) {
        var rows = rowsFor(taskId);
        if (!pausedSingleKxoVolume(admin, rows)) return view(rows);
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
        var rows = rowsFor(taskId);
        Row row = rows.get(0);
        if (!pausedSingleKxoVolume(admin, rows) || !row.itemId().equals(consent.itemId())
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
    }

    public BooksTask resume(String taskId, int ordinal) {
        worker.requireEnabled();
        if (tasks.resume(taskId, ordinal, System.currentTimeMillis()) != 1) throw conflict("任务状态已变化，请刷新后再试");
        return detail(taskId);
    }

    public Status status(String name) {
        String module;
        Source parsedSource = null;
        try {
            if ("INSPECTION".equals(name)) {
                module = "inspection";
            } else {
                parsedSource = Source.valueOf(name);
                module = parsedSource.module;
            }
        } catch (IllegalArgumentException invalid) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "不支持的来源");
        }
        if (!worker.enabled()) {
            return new Status(name, false, "书库功能未启用");
        }
        if (parsedSource != null && !worker.sourceEnabled(parsedSource)) {
            return new Status(name, false, "该来源未启用");
        }
        if (parsedSource == Source.LIGHT_NOVEL) {
            return publicCatalogStatus(name);
        }
        try {
            Map<String, Object> payload = module.equals("novels") ? Map.of("source", name) : Map.of();
            var availability = worker.call(module, "status", payload, Availability.class);
            if (availability.available()) {
                return new Status(name, true, availability.message() != null && !availability.message().isBlank()
                        ? availability.message()
                        : (module.equals("inspection") ? "检查与书架目录可用，入库后仍需确认可见" : "已连接，获取时会再次核对权限"));
            }
            if (availability.message() != null && !availability.message().isBlank()) {
                return new Status(name, false, availability.message());
            }
            if (parsedSource == Source.ZLIBRARY) {
                return new Status(name, false, libraryFailure(availability.reason()));
            }
        } catch (BusinessException unavailable) {
            return new Status(name, false, "未连接，请检查书库服务或稍后重试");
        }
        return new Status(name, false, module.equals("inspection") ? "请检查暂存区、书架和刷新目录" : "请检查常驻浏览器登录状态");
    }

    private static String libraryFailure(String reason) {
        return switch (reason == null ? "" : reason) {
            case "HTTP_503" -> "书库本次访问 Z-Library 收到 HTTP 503，暂时无法确认可用性，请稍后再检查。";
            case "LOGIN_REQUIRED" -> "来源未登录，请通过 SSH 转发 noVNC（127.0.0.1:16087）完成登录后重试。";
            case "CHALLENGE" -> "来源要求人机验证，请通过 SSH 转发 noVNC（127.0.0.1:16087）完成验证后重试。";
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
            return new Status(name, true, result.partial() ? "部分榜单可查，仅供浏览" : "公开榜单可查，仅供浏览");
        } catch (BusinessException unavailable) {
            return new Status(name, false, "未能连接公开书目服务，请稍后重试");
        }
    }
}
