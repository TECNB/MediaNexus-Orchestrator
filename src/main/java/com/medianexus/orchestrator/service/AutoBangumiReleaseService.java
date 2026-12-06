package com.medianexus.orchestrator.service;

import com.medianexus.orchestrator.config.AutoBangumiReceiptInitializer;
import com.medianexus.orchestrator.mapper.AutoBangumiReceiptMapper;
import com.medianexus.orchestrator.mapper.AutoBangumiReceiptMapper.Receipt;
import com.medianexus.orchestrator.mapper.AnimeMagnetIngestTaskMapper;
import com.medianexus.orchestrator.mapper.UserMapper;
import com.medianexus.orchestrator.model.AnimeMagnetIngestTask;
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

    public Result accept(Request request) {
        requireReady();
        if (request == null || request.episode() == null || request.episode() <= 0
                || request.releaseTitle() == null || request.releaseTitle().isBlank() || request.releaseTitle().length() > 1024)
            throw error(HttpStatus.BAD_REQUEST, "Positive episode and releaseTitle required");
        int parsed = episodes.regularEpisode(request.releaseTitle())
                .orElseThrow(() -> error(HttpStatus.BAD_REQUEST, "Exactly one regular integer release episode required"));
        if (parsed != request.episode()) throw error(HttpStatus.BAD_REQUEST, "Release episode does not match payload");
        var binding = bindings.resolve(request.instanceId(), request.ruleId());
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
                return ingest.persistEpisodeTask(id, user, binding, request.magnet().trim(), hash, request.releaseTitle());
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
