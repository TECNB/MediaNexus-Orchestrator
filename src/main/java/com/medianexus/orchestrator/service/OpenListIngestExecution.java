package com.medianexus.orchestrator.service;

import com.medianexus.orchestrator.config.TmdbProperties;
import com.medianexus.orchestrator.dto.taskcenter.response.OpenListIngestExecutionResponse;
import com.medianexus.orchestrator.dto.taskcenter.response.OpenListIngestExecutionResponse.Batch;
import com.medianexus.orchestrator.dto.taskcenter.response.OpenListIngestExecutionResponse.Check;
import com.medianexus.orchestrator.dto.taskcenter.response.OpenListIngestExecutionResponse.File;
import com.medianexus.orchestrator.dto.taskcenter.response.OpenListIngestTaskCenterLogResponse;
import com.medianexus.orchestrator.integration.tmdb.TmdbClient;
import com.medianexus.orchestrator.model.AdultMagnetIngestTask;
import com.medianexus.orchestrator.model.AnimeMagnetIngestTask;
import com.medianexus.orchestrator.model.MovieMagnetIngestTask;
import com.medianexus.orchestrator.model.SeriesMagnetIngestTask;
import com.medianexus.orchestrator.service.ManualIngestPlanner.Decision;
import com.medianexus.orchestrator.service.OrganizationRecoveryJournal.ManualStatus;
import com.medianexus.orchestrator.service.StrmDeliveryService.Evidence;
import com.medianexus.orchestrator.service.StrmDeliveryService.FileStatus;
import com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/** 只读取当前尝试的证据。底层任务表决定 journal 的类型，共用剧集表的动漫也按 series 读取。 */
@Component
class OpenListIngestExecution {
    private final OrganizationRecoveryJournal journal;
    private final StrmDeliveryService delivery;
    private final AdultPublication publication;
    private final TmdbClient tmdb;
    private final TmdbProperties properties;

    OpenListIngestExecution(OrganizationRecoveryJournal journal, StrmDeliveryService delivery,
            AdultPublication publication, TmdbClient tmdb, TmdbProperties properties) {
        this.journal = journal;
        this.delivery = delivery;
        this.publication = publication;
        this.tmdb = tmdb;
        this.properties = properties;
    }

    record Task(String type, String id, Long owner, String status, String stage, LocalDateTime updatedAt,
                Integer tmdbId, Integer season, String hashes, String target, boolean queueBlocked, String upstreamId) {
        Task(String type, String id, Long owner, String status, String stage, LocalDateTime updatedAt,
             Integer tmdbId, Integer season, String hashes, String target) {
            this(type, id, owner, status, stage, updatedAt, tmdbId, season, hashes, target, false, null);
        }
        Task(MovieMagnetIngestTask t) {
            this("movie", t.getId(), t.getCreatedByUserId(), t.getStatus(), t.getStage(), t.getUpdatedAt(),
                    t.getTmdbId(), null, t.getMagnetHash(), t.getSavePath(), false, t.getOpenlistTaskId());
        }
        Task(SeriesMagnetIngestTask t) {
            this("series", t.getId(), t.getCreatedByUserId(), t.getStatus(), t.getStage(), t.getUpdatedAt(),
                    t.getTmdbId(), t.getSeasonNumber(), t.getMagnetHash(), t.getSavePath(), MagnetIngestService.queueBlocked(t), t.getOpenlistTaskId());
        }
        Task(AnimeMagnetIngestTask t) {
            this("anime", t.getId(), t.getCreatedByUserId(), t.getStatus(), t.getStage(), t.getUpdatedAt(),
                    t.getTmdbId(), t.getSeasonNumber(), t.getMagnetHash(), t.getSavePath(), false, t.getOpenlistTaskId());
        }
        Task(AdultMagnetIngestTask t) {
            this("adult", t.getId(), t.getCreatedByUserId(), t.getStatus(), t.getStage(), t.getUpdatedAt(),
                    null, null, t.getMagnetHashes(), t.getTargetPath());
        }
        boolean adult() { return "adult".equals(type); }
        boolean deliveryFailed() { return "delivery_failed".equals(stage); }
        boolean owner(Long userId) { return owner != null && owner.equals(userId); }
    }

    record Operations(ManualStatus manual, Long revision, List<String> actions) {}

    /** 入口已按任务归属或管理员身份授权。只有发起人能作出业务决定，包括拒绝。 */
    Operations operations(Task task, Long userId, Map<String, Long> times) {
        var manual = task.adult() ? null : journal.manualStatus(task.type(), task.id());
        if (manual != null) {
            var allowed = manual.actions().stream().filter(action -> task.owner(userId)
                    || "RECHECK".equals(action) || "RESUME".equals(action)).toList();
            return new Operations(manual, manual.revision(), allowed);
        }
        if (task.owner(userId) && "DOWNLOADING".equals(task.status()) && "downloading".equals(task.stage())
                && task.upstreamId() != null && task.upstreamId().startsWith("pat:") && !times.containsKey("T2")
                && journal.status(task.type(), task.id()) == null) {
            // 心跳会更新 updatedAt，取消版本只绑定当前下载回执，限制在 JS 安全整数内。
            long revision = java.util.UUID.nameUUIDFromBytes(task.upstreamId().getBytes(java.nio.charset.StandardCharsets.UTF_8))
                    .getMostSignificantBits() >>> 12;
            return new Operations(null, revision, List.of("CANCEL_DOWNLOAD"));
        }
        if (task.updatedAt() != null) {
            long revision = epoch(task.updatedAt());
            if (task.queueBlocked() && task.owner(userId) && !times.containsKey("T1") && !times.containsKey("T2")
                    && journal.status("series", task.id()) == null)
                return new Operations(null, revision, List.of("REQUEUE"));
            if (task.adult()) {
                if ("ORGANIZING".equals(task.status()) && "review".equals(task.stage()))
                    return new Operations(null, revision, List.of("RECHECK"));
                if ("FAILED".equals(task.status()) && task.deliveryFailed())
                    return new Operations(null, revision, List.of("RESUME"));
            } else if (!"anime".equals(task.type()) && !task.deliveryFailed() && times.containsKey("T2")
                    && ("FAILED".equals(task.status()) || "INTERRUPTED".equals(task.status()))
                    && journal.status(task.type(), task.id()) == null) {
                return new Operations(null, revision, List.of("RESUME"));
            }
        }
        return new Operations(null, null, List.of());
    }

    OpenListIngestExecutionResponse read(Task task, Long userId, Map<String, Long> times) {
        var ops = operations(task, userId, times);
        var manual = ops.manual();
        var evidence = delivery.evidence(manual == null ? task.type() : "manual_" + task.type(), task.id());
        List<Decision> plans = task.adult() ? publication.decisions(task.id())
                : manual == null || manual.decision() == null ? List.of() : List.of(manual.decision());
        var checks = plans.stream().flatMap(plan -> plan.checks().stream())
                .map(c -> new Check(c.key(), safe(c.label()), c.result(), safe(c.reason()))).toList();
        var milestones = new LinkedHashMap<>(times);
        if (manual != null) milestones.putAll(manual.milestones());
        if (evidence != null) milestones.putAll(evidence.milestones());
        String phase = phase(task, manual, evidence);
        var live = manual == null ? null : manual.verification();
        return new OpenListIngestExecutionResponse(poster(task), task.season(), hint(task.hashes()), safe(task.target()),
                phase, message(task, manual, phase), ops.actions(), ops.revision(),
                manual == null ? List.of() : manual.missingEpisodes(),
                manual == null ? null : manual.previousVideoCount(), checks, files(plans, evidence), milestones,
                manual == null ? List.of() : manual.batches().stream().map(batch -> new Batch(batch.key(),
                        batch.operation(), batch.sources().stream().map(OpenListIngestExecution::safe).toList(),
                        batch.targets().stream().map(OpenListIngestExecution::safe).toList(), batch.registered(),
                        batch.returned(), batch.confirmed(), batch.blocked())).toList(),
                evidence == null ? Map.of() : evidence.observations(),
                evidence != null && evidence.error() != null && evidence.error().matches("DELIVERY_[A-Z_]+")
                        ? evidence.error() : null,
                live == null ? null : new OpenListIngestExecutionResponse.Verification(live.operation(), live.label(),
                        live.location(), live.started(), live.timeoutMs(), live.rounds(), live.forced(), live.error(), live.matched(), live.total()));
    }

    private String phase(Task task, ManualStatus manual, Evidence evidence) {
        if (manual != null && !(task.deliveryFailed() || "MOUNT".equals(manual.phase()))) return manual.phase();
        if (evidence != null && Set.of("MOUNT", "STRM", "EMBY", "COMPLETE").contains(evidence.phase())) {
            // 交付完成后，手动任务还要验身份并清理备份，以原任务结清为准。
            if (manual != null && "COMPLETE".equals(evidence.phase())) return "EMBY";
            return evidence.phase();
        }
        if (manual != null) return manual.phase();
        if ("review".equals(task.stage())) return "REVIEW";
        if ("stopped".equals(task.stage())) return "STOPPED";
        if ("rejected".equals(task.stage())) return "REJECTED";
        if ("organizing".equals(task.stage())) return "ORGANIZING";
        return null;
    }

    private String message(Task task, ManualStatus manual, String phase) {
        if (phase == null) return task.deliveryFailed() ? "交付失败，原记录未注明失败环节" : null;
        if (manual != null && phase.equals(manual.phase()) && !task.deliveryFailed()) return safe(manual.message());
        return switch (phase) {
            case "MOUNT" -> task.deliveryFailed() ? "CD2 挂载文件核验失败" : "正在核验 CD2 挂载";
            case "STRM" -> task.deliveryFailed() ? "STRM 播放指针交付失败" : "正在生成并核验 STRM 播放指针";
            case "EMBY" -> task.deliveryFailed() ? "Emby 收录核验失败" : "正在核验 Emby 收录";
            case "COMPLETE" -> "交付验收完成";
            default -> manual != null ? safe(manual.message()) : switch (phase) {
                case "REVIEW" -> "整理结果待核查，请先核实原任务";
                case "STOPPED" -> "整理已停止";
                case "REJECTED" -> "已拒绝本次整理";
                default -> "正在整理文件";
            };
        };
    }

    private List<File> files(List<Decision> plans, Evidence evidence) {
        var byPath = new LinkedHashMap<String, FileStatus>();
        if (evidence != null) for (var state : evidence.files()) byPath.put(state.path(), state);
        List<File> files = new ArrayList<>();
        for (var decision : plans) {
            var plan = decision.plan();
            if (plan == null || plan.publication() == null) continue;
            for (var entry : plan.publication().entries()) {
                var state = "VIDEO".equals(entry.kind()) && entry.targetName() != null
                        ? byPath.remove(LibraryOrganizationPlan.join(plan.targetDirectory(), entry.targetName())) : null;
                files.add(new File(entry.ordinal(), safe(entry.sourcePath()), safe(entry.targetName()), entry.bytes(),
                        entry.episode(), entry.kind(), safe(entry.reason()), state == null ? "UNKNOWN" : state.mount(),
                        state == null ? "UNKNOWN" : state.strm(), state == null ? "UNKNOWN" : state.emby(), state == null ? null : safe(state.mountIssue()),
                        state == null ? null : safe(state.pointerName())));
            }
        }
        // 历史和试点只有交付清单。不能把目标路径当作下载源，也不能按同名文件猜集号。
        for (var state : byPath.values()) {
            files.add(new File(null, null, safe(LibraryOrganizationPlan.fileName(state.path())), null, null,
                    "VIDEO", null, state.mount(), state.strm(), state.emby(),
                    safe(state.mountIssue()), safe(state.pointerName())));
        }
        return files;
    }

    private static long epoch(LocalDateTime time) {
        return time.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    static Map<String, Long> downloadTimes(List<OpenListIngestTaskCenterLogResponse> logs) {
        Map<String, Long> times = new LinkedHashMap<>();
        for (var log : logs) {
            if (log.createdAt() == null || log.message() == null || !"INFO".equals(log.level())) continue;
            long time = epoch(log.createdAt());
            if ("created".equals(log.stage()) && log.message().startsWith("已创建")) times.putIfAbsent("T0", time);
            if (("organizing".equals(log.stage()) && "文件整理完成".equals(log.message())) ||
                    Set.of("delivery", "strm_delivery").contains(log.stage())) times.putIfAbsent("T4", time);
            if ("submitted".equals(log.stage())) times.putIfAbsent("T1", time);
            if (("downloading".equals(log.stage()) || "scheduling".equals(log.stage())) && log.message().startsWith("确认下载成功")
                    || "organizing".equals(log.stage()) && "离线下载完成，开始整理文件".equals(log.message()))
                times.putIfAbsent("T2", time);
        }
        return times;
    }

    private static final Pattern PRIVATE_TEXT = Pattern.compile(
            "(?i)(?:magnet:|ed2k:|https?://|urn:btih:)[^\\s，；\"']*"
            + "|(?:authorization|cookie|password|token|api[_-]?key|secret|signature|sign)\"?\\s*[:=]\\s*[^，；\\r\\n]*"
            + "|(?<![a-z0-9])(?:[a-f0-9]{40}|[a-z2-7]{32})(?![a-z0-9])");

    static String safe(String value) {
        return value == null ? null : PRIVATE_TEXT.matcher(value).replaceAll("[已脱敏]");
    }

    private String hint(String hashes) {
        if (hashes == null) return null;
        String hint = hashes.lines().filter(h -> h.matches("(?i)[a-f0-9]{40}|[a-z2-7]{32}|ed2k:[a-f0-9]{32}"))
                .map(h -> (h.startsWith("ed2k:") ? h.substring(0, 11) : "magnet:?xt=urn:btih:" + h.substring(0, 6))
                        + "…" + h.substring(h.length() - 4)).collect(Collectors.joining("、"));
        return hint.isEmpty() ? null : hint;
    }

    private record Poster(String url, long expires) {}
    private final Map<String, Poster> posters = Collections.synchronizedMap(new LinkedHashMap<>() {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Poster> eldest) { return size() > 256; }
    });

    /** 摘要轮询复用同一作品的封面。仅按任务保存的 TMDB ID 取竖版海报，不按同名作品猜测。 */
    String poster(Task task) {
        if (task.tmdbId() == null || task.tmdbId() <= 0) return null;
        boolean movie = "movie".equals(task.type());
        String key = (movie ? "movie:" : "tv:") + task.tmdbId();
        long now = System.currentTimeMillis();
        var cached = posters.get(key);
        if (cached != null && cached.expires() > now) return cached.url();
        String url = null;
        try {
            var config = properties.snapshot();
            var work = movie ? tmdb.getMovieDetails(task.tmdbId(), config.getDefaultLanguage())
                    : tmdb.getTvDetails(task.tmdbId(), config.getDefaultLanguage(), config);
            String path = work.path("poster_path").asText("");
            if (path.matches("/[a-zA-Z0-9._-]+")) url = config.getImageBaseUrl().replaceAll("/+$", "") + path;
        } catch (RuntimeException unavailable) {
            // 封面服务不可用时仍返回任务执行证据。
        }
        posters.put(key, new Poster(url, now + (url == null ? 60_000L : 3_600_000L)));
        return url;
    }
}
