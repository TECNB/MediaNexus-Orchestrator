package com.medianexus.orchestrator.service;

import com.medianexus.orchestrator.config.AutoBangumiReceiptInitializer;
import com.medianexus.orchestrator.mapper.AutoBangumiReceiptMapper;
import com.medianexus.orchestrator.mapper.AutoBangumiReceiptMapper.Receipt;
import com.medianexus.orchestrator.mapper.AnimeMagnetIngestTaskMapper;
import com.medianexus.orchestrator.mapper.UserMapper;
import com.medianexus.orchestrator.model.AnimeMagnetIngestTask;
import com.medianexus.orchestrator.config.AutoBangumiBridgeConfig.Binding;
import com.medianexus.orchestrator.common.exception.BusinessException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Service
public class AutoBangumiReleaseService {
    private final AutoBangumiBindingRegistry bindings;
    private final AnimeEpisodeRenameService episodes;
    private final AutoBangumiReceiptInitializer schema;
    private final AutoBangumiReceiptMapper receipts;
    private final AnimeMagnetIngestTaskMapper tasks;
    private final UserMapper users;
    private final AnimeMagnetIngestTaskService ingest;
    private final TransactionTemplate transaction;

    public AutoBangumiReleaseService(AutoBangumiBindingRegistry bindings, AutoBangumiReceiptInitializer schema,
            AutoBangumiReceiptMapper receipts, AnimeMagnetIngestTaskMapper tasks, UserMapper users,
            AnimeMagnetIngestTaskService ingest, PlatformTransactionManager transactions, AnimeEpisodeRenameService episodes) {
        this.bindings = bindings; this.schema = schema; this.receipts = receipts; this.tasks = tasks;
        this.users = users; this.ingest = ingest; this.transaction = new TransactionTemplate(transactions); this.episodes = episodes;
    }

    private record Backfill(Binding verified, String group, String operationId) {}

    public Result acceptBackfill(Request request, Binding verified, String group, String operationId) {
        return reserve(request, new Backfill(verified, group, operationId));
    }

    public Result accept(Request request) {
        return reserve(request, null);
    }

    private Result reserve(Request request, Backfill backfill) {
        requireReady();
        if (request == null || request.episode() == null || request.episode() <= 0
                || request.releaseTitle() == null || request.releaseTitle().isBlank() || request.releaseTitle().length() > 1024)
            throw error(HttpStatus.BAD_REQUEST, "Positive episode and releaseTitle required");
        int parsed = episodes.regularEpisode(request.releaseTitle())
                .orElseThrow(() -> error(HttpStatus.BAD_REQUEST, "Exactly one regular integer release episode required"));
        if (parsed != request.episode()) throw error(HttpStatus.BAD_REQUEST, "Release episode does not match payload");
        var binding = bindings.resolve(request.instanceId(), request.ruleId());
        if (backfill != null && !binding.equals(backfill.verified()))
            throw error(HttpStatus.CONFLICT, "订阅绑定已变化，请重新核查库存");
        int expected;
        try { expected = Math.addExact(request.episode(), binding.episodeOffset()); }
        catch (ArithmeticException overflow) { throw error(HttpStatus.BAD_REQUEST, "Episode overflow"); }
        if (expected <= 0) throw error(HttpStatus.BAD_REQUEST, "Mapped episode must be positive");
        String hash = normalizeHash(request.magnet());
        String id = UUID.nameUUIDFromBytes((binding.instanceId() + "|" + binding.ruleId() + "|" + hash)
                .getBytes(StandardCharsets.UTF_8)).toString();
        Receipt existing = receipts.find(id);
        if (existing != null) return duplicate(existing, request.episode());
        var user = users.selectById(binding.userId());
        // This baseline has no enabled column; only the two supported active roles are allowed.
        if (user == null || !("USER".equals(user.getRole()) || "ADMIN".equals(user.getRole())))
            throw error(HttpStatus.BAD_REQUEST, "Binding user is unavailable");
        var receipt = new Receipt(id, binding.instanceId(), binding.ruleId(), hash, request.episode(),
                binding.episodeOffset(), expected, binding.tmdbId(), binding.season());
        AnimeMagnetIngestTask task;
        try {
            task = transaction.execute(status -> {
                receipts.insert(receipt); // Both uniqueness constraints arbitrate concurrent acceptance.
                var created = ingest.persistEpisodeTask(id, user, binding, request.magnet().trim(), hash, request.releaseTitle());
                if (backfill != null && receipts.markBackfill(id, backfill.group(), backfill.operationId()) != 1)
                    throw error(HttpStatus.CONFLICT, "补集来源未保存");
                return created;
            });
        } catch (DuplicateKeyException conflict) {
            existing = receipts.find(id); // Outside rolled-back transaction, see committed winner.
            if (existing != null) return duplicate(existing, request.episode());
            throw error(HttpStatus.CONFLICT, "Episode already reserved; replacement is disabled");
        }
        // Commit has completed. Never delete or re-submit a persisted receipt on any later error.
        ingest.scheduleEpisodeTask(id);
        return result("ACCEPTED", task);
    }

    /** 只用于管理员主动补集。只有无占位时才允许调用方继续选源。 */
    public Result existingEpisode(int tmdbId, int season, int episode) {
        requireReady();
        String id = receipts.episodeTask(tmdbId, season, episode);
        if (id == null) return null;
        var attempts = receipts.attempts(id);
        if (attempts.isEmpty()) return new Result("VERIFY", id, null, null, "已有占位，原任务缺失");
        var task = attempts.get(0);
        String status = task.getStatus();
        String stage = task.getStage();
        if (attempts.size() != 1 || !id.equals(task.getId()))
            return new Result("VERIFY", task.getId(), status, stage, "已有其他尝试，请核查任务链");
        return switch (status) {
            case "PENDING", "SUBMITTED", "DOWNLOADING", "ORGANIZING" ->
                new Result("SKIPPED", id, status, stage, "原任务处理中");
            case "SUCCEEDED" -> new Result("VERIFY", id, status, stage, "原任务已成功，请核查交付与媒体库同步");
            case "INTERRUPTED", "FAILED" -> resumeOriginal(task);
            default -> new Result("VERIFY", id, status, stage, "原任务结果不明");
        };
    }

    private Result resumeOriginal(AnimeMagnetIngestTask task) {
        String id = task.getId();
        try {
            if (task.getOpenlistTaskId() == null) {
                ingest.resumeQueuedEpisode(id);
                return new Result("RESUMED", id, "PENDING", "created", "已续排原任务");
            }
            var recovery = ingest.recoverEpisodeOrganization(id);
            if ("QUEUED".equals(recovery.status()))
                return new Result("RESUMED", id, "ORGANIZING", recovery.phase(), "已续接原任务整理");
        } catch (BusinessException insufficientEvidence) {
            // 恢复入口核对下载提交记录、凭据和文件证据，拒绝时保留原占位。
        }
        return new Result("VERIFY", id, task.getStatus(), task.getStage(), "请核查原任务的下载和整理记录");
    }

    public Result get(String taskId) {
        requireReady();
        var receipt = receipts.find(taskId);
        if (receipt == null) throw error(HttpStatus.NOT_FOUND, "Unknown bridge receipt");
        var task = requireTask(taskId);
        return result("FAILED".equals(task.getStatus()) || "INTERRUPTED".equals(task.getStatus()) ? "FAILED" : "ACCEPTED", task);
    }

    public void requireBound(String instanceId, String ruleId) {
        requireReady();
        bindings.resolve(instanceId, ruleId);
    }

    private Result duplicate(Receipt receipt, int rawEpisode) {
        if (receipt.rawEpisode() != rawEpisode) throw error(HttpStatus.CONFLICT, "Hash already bound to another episode");
        return result("DUPLICATE", requireTask(receipt.taskId()));
    }
    private AnimeMagnetIngestTask requireTask(String id) {
        var task = tasks.selectById(id);
        if (task == null) throw error(HttpStatus.CONFLICT, "Receipt exists but task is missing; manual reconciliation required");
        return task;
    }
    private Result result(String disposition, AnimeMagnetIngestTask task) {
        return new Result(disposition, task.getId(), task.getStatus(), task.getStage(), task.getErrorMessage());
    }
    private void requireReady() {
        if (!schema.isAccepting()) throw error(HttpStatus.SERVICE_UNAVAILABLE, "Bridge starting");
    }
    private static ResponseStatusException error(HttpStatus status, String reason) { return new ResponseStatusException(status, reason); }

    static String normalizeHash(String magnet) {
        try {
            if (magnet == null || magnet.length() > 16384) throw new IllegalArgumentException();
            URI uri = URI.create(magnet.trim());
            if (!"magnet".equalsIgnoreCase(uri.getScheme()) || uri.getRawFragment() != null
                    || !uri.getRawSchemeSpecificPart().startsWith("?")) throw new IllegalArgumentException();
            String hash = null;
            for (String part : uri.getRawSchemeSpecificPart().substring(1).split("&")) {
                String[] pair = part.split("=", 2);
                if (pair.length != 2 || !URLDecoder.decode(pair[0], StandardCharsets.UTF_8).equalsIgnoreCase("xt")) continue;
                String value = URLDecoder.decode(pair[1], StandardCharsets.UTF_8);
                if (!value.toLowerCase(Locale.ROOT).startsWith("urn:btih:")) continue;
                if (hash != null) throw new IllegalArgumentException();
                value = value.substring(9).toUpperCase(Locale.ROOT);
                if (value.matches("[0-9A-F]{40}")) hash = value.toLowerCase(Locale.ROOT);
                else if (value.matches("[A-Z2-7]{32}")) {
                    byte[] bytes = new byte[20]; int accumulator = 0, bits = 0, index = 0;
                    for (char c : value.toCharArray()) {
                        accumulator = (accumulator << 5) | "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567".indexOf(c); bits += 5;
                        if (bits >= 8) { bits -= 8; bytes[index++] = (byte)(accumulator >> bits); }
                    }
                    hash = HexFormat.of().formatHex(bytes);
                } else throw new IllegalArgumentException();
            }
            if (hash == null) throw new IllegalArgumentException();
            return hash;
        } catch (IllegalArgumentException invalid) { throw error(HttpStatus.BAD_REQUEST, "Valid 40-hex or base32 btih magnet required"); }
    }

    public record Request(String instanceId, String ruleId, String magnet, String releaseTitle, Integer episode) {}
    public record Result(String disposition, String taskId, String status, String stage, String errorMessage) {}
}
