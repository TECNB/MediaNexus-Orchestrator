package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.integration.clouddrive.CloudDrive2LibraryOrganizer;
import com.medianexus.orchestrator.integration.javdb.AdultWorkIdentity;
import com.medianexus.orchestrator.integration.openlist.OpenListClient;
import com.medianexus.orchestrator.integration.openlist.OpenListFileInfo;
import com.medianexus.orchestrator.mapper.AdultPublicationMapper;
import com.medianexus.orchestrator.model.AdultMagnetIngestTask;
import com.medianexus.orchestrator.service.ManualIngestPlanner.Decision;
import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.ActionState;
import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.Snapshot;
import com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan;
import jakarta.annotation.PostConstruct;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

/** 仅新手动批次有逐项记录。原链接只存于父任务，逐项记录固定账号、暂存路径和整理证据。 */
@Service
public class AdultPublication {
    private static final List<Integer> RECHECK_SECONDS = List.of(2, 5, 10, 10, 10, 10, 10, 10, 10);
    private final AdultPublicationMapper mapper;
    private final ObjectMapper json;
    private final ManualIngestPaths paths;
    private final ManualIngestPlanner planner;
    private final CloudDrive2LibraryOrganizer cd2;
    private final OpenListClient client;

    public AdultPublication(AdultPublicationMapper mapper, ObjectMapper json, ManualIngestPaths paths,
            ManualIngestPlanner planner, @Qualifier("cloudDrive2LibraryOrganizer") CloudDrive2LibraryOrganizer cd2,
            OpenListClient client) {
        this.mapper = mapper;
        this.json = json;
        this.paths = paths;
        this.planner = planner;
        this.cd2 = cd2;
        this.client = client;
    }

    @PostConstruct void initialize() { mapper.createTable(); }

    boolean enabled() { return paths.enabled(); }

    record Evidence(String key, String staging, OpenListClient.OfflineDirectory account, String upstreamId,
                    Decision decision, Snapshot snapshot, Map<String, ActionState> actions, int rechecks) {}

    void create(AdultMagnetIngestTask task, int index, String key) {
        String staging = paths.adult(task.getId(), index, task.getTargetPath());
        var evidence = new Evidence(key, staging, account(staging), null, null, null, Map.of(), 0);
        if (mapper.insert(task.getId(), index, encode(evidence)) != 1)
            throw new IllegalStateException("Adult 暂存路径未保存");
    }

    private OpenListClient.OfflineDirectory account(String staging) {
        var directory = client.offlineDirectoryForPath(staging);
        if (directory.account().isBlank() || directory.account().equals("unknown") || directory.rootId().isBlank())
            throw new IllegalStateException("Adult 暂存账号无法确认");
        return directory;
    }

    List<String> claimedKeys(String taskId) {
        return mapper.items(taskId).stream().filter(row -> !"QUEUED".equals(row.phase()) && !"FAILED".equals(row.phase()))
                .map(row -> decode(row).key()).toList();
    }

    Map<String, String> restartClaims(AdultMagnetIngestTask task) {
        var claims = new LinkedHashMap<String, String>();
        for (var row : mapper.items(task.getId())) {
            if (List.of("QUEUED", "FAILED", "ISOLATED").contains(row.phase())) continue;
            var saved = decode(row);
            String staging = paths.adult(task.getId(), row.itemIndex(), task.getTargetPath());
            if (!staging.equals(saved.staging())) throw new IllegalStateException("Adult 暂存路径变化");
            claims.put(saved.key(), staging);
        }
        return claims;
    }

    public List<Decision> decisions(String taskId) {
        return mapper.items(taskId).stream().map(row -> decode(row).decision()).filter(Objects::nonNull).toList();
    }

    List<Item> items(AdultMagnetIngestTask task, List<String> keys) {
        var rows = mapper.items(task.getId());
        if (rows.size() != keys.size() || rows.isEmpty()) throw new IllegalStateException("Adult 批次记录不全");
        var items = new java.util.ArrayList<Item>();
        var destinations = new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
        for (var row : rows) {
            var saved = decode(row);
            if (row.itemIndex() != items.size() + 1 || !saved.key().equals(keys.get(items.size()))
                    || !saved.staging().equals(paths.adult(task.getId(), row.itemIndex(), task.getTargetPath()))
                    || !saved.account().equals(account(saved.staging()))
                    || saved.upstreamId() != null && !validReceipt(saved.upstreamId())
                    || saved.upstreamId() == null && !List.of("QUEUED", "SUBMIT_SENT", "FAILED").contains(row.phase()))
                throw new IllegalStateException("Adult 暂存账号、路径或下载记录已变化");
            if (List.of("PLANNED", "FILES", "PUBLISHED").contains(row.phase())) {
                var plan = saved.decision().plan();
                if (!saved.staging().equals(plan.publication().stagingDirectory())
                        || !task.getTargetPath().equals(LibraryOrganizationPlan.parentPath(plan.targetDirectory())))
                    throw new IllegalStateException("Adult 原整理计划不属于当前任务");
                if (!"PLANNED".equals(row.phase()) && (!"PASS".equals(saved.decision().verdict())
                        || !plan.equals(saved.snapshot().plan()) || !destinations.add(plan.targetDirectory())))
                    throw new IllegalStateException("Adult 正式目录与原整理计划不匹配");
            }
            items.add(new Item(task, row, saved, destinations));
        }
        return items;
    }

    private static boolean validReceipt(String id) {
        return id != null && id.startsWith("pat:adult:") && !id.substring("pat:adult:".length()).isBlank();
    }

    final class Item {
        final AdultMagnetIngestTask task;
        final int index;
        final String key;
        final String staging;
        // 同批整理由调度器串行执行，重启后从已冻结的快照重建目录归属。
        private final Set<String> destinations;
        private long revision;
        private String phase;
        private Evidence evidence;

        private Item(AdultMagnetIngestTask task, AdultPublicationMapper.Item row, Evidence evidence,
                     Set<String> destinations) {
            this.destinations = destinations;
            this.task = task;
            this.index = row.itemIndex();
            this.key = evidence.key();
            this.staging = evidence.staging();
            this.phase = row.phase();
            this.revision = row.revision();
            this.evidence = evidence;
        }

        String phase() { return phase; }
        String upstreamId() { return evidence.upstreamId(); }
        boolean published() { return "PUBLISHED".equals(phase); }
        boolean failed() { return "FAILED".equals(phase) || "ISOLATED".equals(phase); }

        boolean organizing() { return List.of("DOWNLOADED", "PLANNED", "FILES").contains(phase); }

        int deferOrIsolate() {
            if (evidence.rechecks() >= RECHECK_SECONDS.size()) {
                transition("ISOLATED");
                return 0;
            }
            save(phase, new Evidence(key, staging, evidence.account(), upstreamId(), evidence.decision(),
                    evidence.snapshot(), evidence.actions(), evidence.rechecks() + 1));
            return RECHECK_SECONDS.get(evidence.rechecks() - 1);
        }

        void prepare() {
            if (!evidence.account().equals(account(staging))) throw new IllegalStateException("Adult 暂存账号已变化");
            cd2.prepareStaging(staging);
        }

        void reconcileCancellation(Consumer<String> log) {
            var snapshot = client.offlineTaskInfo(upstreamId());
            if (!upstreamId().equals(snapshot.id())) throw new IllegalStateException("Adult 取消回执不匹配");
            log.accept("核查取消结果 · " + (snapshot.progress() == null ? "下载进度未知" : "下载进度 " + snapshot.progress() + "%"));
            if (Integer.valueOf(2).equals(snapshot.state()) && Integer.valueOf(100).equals(snapshot.progress())) {
                transition("DOWNLOADED");
                log.accept("确认下载成功，等待整理");
            } else if (Integer.valueOf(7).equals(snapshot.state()) || Integer.valueOf(4).equals(snapshot.state())
                    && !"missing".equals(snapshot.status())) {
                transition("FAILED");
            }
        }

        void transition(String next) { save(next, evidence); }

        String submit(String link) {
            return client.submitAdultDownload(staging, link, parent -> save("SUBMIT_SENT",
                    new Evidence(key, staging, evidence.account(), null, null, null,
                            Map.of(CloudDrive2LibraryOrganizer.adultStagingProof(parent), ActionState.DONE), 0)));
        }

        void accepted(String id) {
            if (!"SUBMIT_SENT".equals(phase) || !validReceipt(id)) throw new IllegalStateException("Adult 提交回执与账号不匹配");
            save("ACCEPTED", new Evidence(key, staging, evidence.account(), id, null, null, evidence.actions(), 0));
        }

        void recoverAccepted(String id) {
            var row = mapper.items(task.getId()).get(index - 1);
            var stored = decode(row);
            if ("ACCEPTED".equals(row.phase()) && id.equals(stored.upstreamId()) && key.equals(stored.key())
                    && staging.equals(stored.staging()) && evidence.account().equals(stored.account())) {
                phase = row.phase();
                revision = row.revision();
                evidence = stored;
            } else accepted(id);
        }

        void publish(String link, Consumer<String> log) {
            if ("DOWNLOADED".equals(phase)) {
                var files = cd2.readStaging(staging);
                var decision = plan(task, staging, link, files);
                save("PLANNED", new Evidence(key, staging, evidence.account(), upstreamId(), decision, null, evidence.actions(), evidence.rechecks()));
                log.accept("CD2 完整清单已保存，共 " + files.size() + " 个文件");
            }
            if ("PLANNED".equals(phase)) {
                var decision = evidence.decision();
                if ("PASS".equals(decision.verdict())
                        && destinations.contains(decision.plan().targetDirectory())) {
                    decision = conflict(decision, "同批其他条目已认领该正式目录，保留本项暂存文件");
                    save("FAILED", new Evidence(key, staging, evidence.account(), upstreamId(), decision, null, evidence.actions(), evidence.rechecks()));
                    log.accept("同批正式目录重复，停止本项整理");
                    return;
                }
                if ("STOP".equals(decision.verdict())) {
                    transition("FAILED");
                    log.accept("清单核验冲突，保留暂存目录并停止本项整理");
                    return;
                }
                if (!"PASS".equals(decision.verdict())) return;
                cd2.prepareParent(decision.plan().targetDirectory(), staging);
                var snapshot = cd2.capture(decision.plan());
                save("FILES", new Evidence(key, staging, evidence.account(), upstreamId(), decision, snapshot, evidence.actions(), evidence.rechecks()));
                destinations.add(decision.plan().targetDirectory());
            }
            if (!"FILES".equals(phase)) throw new IllegalStateException("Adult 整理记录不匹配");
            cd2.resume(evidence.snapshot(), evidence.actions(), (action, state) -> {
                var actions = new LinkedHashMap<>(evidence.actions());
                actions.put(action, state);
                save("FILES", new Evidence(key, staging, evidence.account(), upstreamId(), evidence.decision(),
                        evidence.snapshot(), actions, evidence.rechecks()));
            });
            cd2.verifyFiles(evidence.snapshot());
            transition("PUBLISHED");
            log.accept("CD2 已核对暂存源与正式目录，等待全批交付");
        }

        void verifyPublished() {
            cd2.verifyFiles(evidence.snapshot());
        }

        List<StrmDeliveryService.Video> videos() {
            if (!published()) return List.of();
            var plan = evidence.decision().plan();
            return plan.publication().entries().stream().filter(entry -> "VIDEO".equals(entry.kind()))
                    .map(entry -> new StrmDeliveryService.Video(LibraryOrganizationPlan.join(plan.targetDirectory(),
                            entry.targetName()), entry.bytes())).toList();
        }

        int deleted() {
            if (!published()) return 0;
            return (int) evidence.decision().plan().publication().entries().stream()
                    .filter(entry -> "DISCARD".equals(entry.kind())).count();
        }

        private void save(String next, Evidence updated) {
            if (mapper.checkpoint(task.getId(), index, revision, next, encode(updated)) != 1)
                throw new IllegalStateException("Adult 条目已由其他执行者更新");
            revision++;
            phase = next;
            evidence = updated;
        }
    }

    private Decision plan(AdultMagnetIngestTask task, String staging, String link, List<OpenListFileInfo> files) {
        boolean numbered = "JAV".equals(task.getCategory());
        var result = numbered ? numberedPlan(task, staging, link, files)
                : classify(task, staging, files, "OTHER", null);
        if (!"PASS".equals(result.verdict())) return result;
        var entries = result.plan().publication().entries();
        String name = entries.stream().filter(entry -> "VIDEO".equals(entry.kind())).findFirst().orElseThrow().targetName();
        String folder = name.substring(0, name.lastIndexOf('.'));
        if (folder.equals(LibraryOrganizationPlan.fileName(result.plan().targetDirectory()))) return result;
        if (folder.isBlank() || folder.equals(".") || folder.equals("..") || folder.contains("/") || folder.contains("\\"))
            throw new IllegalStateException("Adult 正片目录名无效");
        return new Decision(LibraryOrganizationPlan.publish(staging, LibraryOrganizationPlan.join(task.getTargetPath(),
                folder), entries), result.checks(), result.verdict());
    }

    private Decision numberedPlan(AdultMagnetIngestTask task, String staging, String link, List<OpenListFileInfo> files) {
        var identity = new AdultWorkIdentity();
        identity.include(link);
        String declared = identity.uniqueCode();
        String title = declared;
        if (title == null) {
            var candidates = new AdultWorkIdentity();
            for (var file : files) {
                if (VideoFileExtensions.isVideo(file.name()))
                    candidates.include(file.path().substring(staging.length()) + "/" + file.name());
            }
            title = Objects.requireNonNullElse(candidates.uniqueCode(), "未识别番号");
        }
        var result = classify(task, staging, files, title, declared);
        var classified = result.plan().publication().entries();
        for (var entry : classified) {
            if ("VIDEO".equals(entry.kind())) identity.include(entry.sourcePath().substring(staging.length()));
        }
        String code = identity.uniqueCode();
        for (var entry : classified) {
            if ("SUBTITLE".equals(entry.kind())) identity.include(entry.sourcePath().substring(staging.length()));
        }
        if (identity.conflicting()) return conflict(result, "链接、正片目录、文件名或字幕中存在冲突番号");
        if (code == null) return conflict(result, "链接与正片路径均未提供唯一番号");
        return code.equals(title) ? result : classify(task, staging, files, code, declared);
    }

    private Decision classify(AdultMagnetIngestTask task, String staging, List<OpenListFileInfo> files,
                              String title, String declared) {
        var input = new ManualIngestPlanner.Input("ADULT", null, title, null, null, null, declared, null);
        return planner.plan(staging, LibraryOrganizationPlan.join(task.getTargetPath(), title), files, input);
    }

    private Decision conflict(Decision decision, String reason) {
        var checks = decision.checks().stream().map(check -> "identity".equals(check.key())
                ? new ManualIngestPlanner.Check("identity", check.label(), "CONFLICT", reason) : check).toList();
        return new Decision(decision.plan(), checks, "STOP");
    }

    private String encode(Evidence value) {
        try { return json.writeValueAsString(value); }
        catch (JsonProcessingException failure) { throw new IllegalStateException("Adult 整理记录无法保存", failure); }
    }

    private Evidence decode(AdultPublicationMapper.Item row) {
        try { return json.readValue(row.payload(), Evidence.class); }
        catch (JsonProcessingException failure) { throw new IllegalStateException("Adult 整理记录无法读取", failure); }
    }
}
