package com.medianexus.orchestrator.service;

import com.medianexus.orchestrator.config.AutoBangumiReceiptInitializer;
import com.medianexus.orchestrator.mapper.AutoBangumiReceiptMapper;
import com.medianexus.orchestrator.mapper.AutoBangumiReceiptMapper.Receipt;
import com.medianexus.orchestrator.mapper.AnimeMagnetIngestTaskMapper;
import com.medianexus.orchestrator.mapper.UserMapper;
import com.medianexus.orchestrator.model.AnimeMagnetIngestTask;
import com.medianexus.orchestrator.config.AutoBangumiBridgeConfig.Binding;
import java.util.Set;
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

    private record Backfill(Binding verified, String group, String operationId, String parent, Integer pausedRule) {}

    public Result acceptBackfill(Request request, Binding verified, String group, String operationId) {
        return reserve(request, new Backfill(verified, group, operationId, null, null));
    }

    Result retryBackfill(Request request, Binding verified, String group, String operationId, String parent) {
        return reserve(request, new Backfill(verified, group, operationId, parent, null));
    }

    Result pausedBackfill(Request request, Binding verified, String group, String operationId, String parent) {
        if (!verified.ruleId().equals(request.ruleId()) || !verified.instanceId().equals(request.instanceId()))
            throw error(HttpStatus.CONFLICT, "暂停规则不匹配");
        return reserve(request, new Backfill(verified, group, operationId, parent, Integer.valueOf(request.ruleId())));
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
        var binding = backfill != null && backfill.pausedRule() != null
                ? bindings.resolvePaused(backfill.pausedRule()) : bindings.resolve(request.instanceId(), request.ruleId());
        if (backfill != null && !binding.equals(backfill.verified()))
            throw error(HttpStatus.CONFLICT, "订阅绑定已变化，请重新核查库存");
        int expected;
        try { expected = Math.addExact(request.episode(), binding.episodeOffset()); }
        catch (ArithmeticException overflow) { throw error(HttpStatus.BAD_REQUEST, "Episode overflow"); }
        if (expected <= 0) throw error(HttpStatus.BAD_REQUEST, "Mapped episode must be positive");
        String hash = normalizeHash(request.magnet());
        String resourceId = UUID.nameUUIDFromBytes((binding.instanceId() + "|" + binding.ruleId() + "|" + hash)
                .getBytes(StandardCharsets.UTF_8)).toString();
        String parent = backfill == null ? null : backfill.parent();
        String id = parent == null ? resourceId : UUID.randomUUID().toString();
        Receipt existing = receipts.find(resourceId);
        if (parent != null && existing != null && existing.expectedEpisode() != expected)
            throw error(HttpStatus.CONFLICT, "资源已绑定其他集号");
        if (existing != null && parent == null) return duplicate(existing, request.episode());
        var user = users.selectById(binding.userId());
        // This baseline has no enabled column; only the two supported active roles are allowed.
        if (user == null || !("USER".equals(user.getRole()) || "ADMIN".equals(user.getRole())))
            throw error(HttpStatus.BAD_REQUEST, "Binding user is unavailable");
        var receipt = new Receipt(id, binding.instanceId(), binding.ruleId(), hash, request.episode(),
                binding.episodeOffset(), expected, binding.tmdbId(), binding.season());
        AnimeMagnetIngestTask task;
        try {
            task = transaction.execute(status -> {
                String root = null;
                if (parent == null) {
                    receipts.insert(receipt);
                } else {
                    root = receipts.episodeTask(binding.tmdbId(), binding.season(), expected);
                    if (root == null) throw error(HttpStatus.CONFLICT, "原任务占位缺失");
                    var chain = receipts.attempts(root);
                    if (chain.isEmpty() || !parent.equals(chain.get(0).getId())
                            || chain.stream().anyMatch(t -> !TERMINAL.contains(t.getStatus())))
                        throw error(HttpStatus.CONFLICT, "原任务已变化");
                    if (uncertain(chain.get(0))) ingest.confirmStopped(chain.get(0));
                    receipts.insertAttempt(receipt, parent);
                }
                var created = ingest.persistEpisodeTask(id, user, binding, request.magnet().trim(), hash, request.releaseTitle());
                if (parent != null && receipts.linkAttempt(id, root, parent) != 1)
                    throw error(HttpStatus.CONFLICT, "补集尝试未关联");
                if (backfill != null && receipts.markBackfill(id, backfill.group(), backfill.operationId()) != 1)
                    throw error(HttpStatus.CONFLICT, "补集来源未保存");
                return created;
            });
        } catch (DuplicateKeyException conflict) {
            existing = receipts.find(id); // Outside rolled-back transaction, see committed winner.
            if (existing != null && parent == null) return duplicate(existing, request.episode());
            throw error(HttpStatus.CONFLICT, "Episode already reserved; replacement is disabled");
        }
        // Commit has completed. Never delete or re-submit a persisted receipt on any later error.
        ingest.scheduleEpisodeTask(id);
        return result("ACCEPTED", task);
    }

    private static final Set<String> TERMINAL = Set.of("FAILED", "INTERRUPTED", "SUCCEEDED", "PARTIAL_SUCCESS");

    boolean matchesEpisode(String title, int expected, int offset) {
        return episodes.regularEpisode(title).filter(raw -> (long) raw + offset == expected).isPresent();
    }

    boolean verifiedStopped(int tmdb, int season, String taskId) {
        var receipt = receipts.find(taskId);
        if (receipt == null || receipt.tmdbId() != tmdb || receipt.seasonNumber() != season) return false;
        var result = existingEpisode(tmdb, season, receipt.expectedEpisode());
        return result != null && taskId.equals(result.taskId()) && "RETRY".equals(result.disposition());
    }

    private boolean uncertain(AnimeMagnetIngestTask task) {
        return task.getErrorMessage() != null && task.getErrorMessage().contains("OFFLINE_UNRESOLVED")
                || "INTERRUPTED".equals(task.getStatus()) && task.getOpenlistTaskId() != null;
    }

    /** 预览和提交共享只读判断。重新接单在事务内锁定并核对同一尝试。 */
    public Result existingEpisode(int tmdbId, int season, int episode) {
        requireReady();
        String id = receipts.episodeTask(tmdbId, season, episode);
        if (id == null) return null;
        var attempts = receipts.attempts(id);
        if (attempts.isEmpty()) return new Result("VERIFY", id, null, null, "已有占位，原任务缺失");
        for (var task : attempts) {
            if (!TERMINAL.contains(task.getStatus()))
                return new Result("SKIPPED", task.getId(), task.getStatus(), task.getStage(), "此集正在处理，已跳过");
        }
        var task = attempts.get(0);
        if (uncertain(task) && !ingest.cloudStopped(task))
            return new Result("VERIFY", task.getId(), task.getStatus(), task.getStage(), "云端结果待核实，请先查看原任务");
        return result("RETRY", task);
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
