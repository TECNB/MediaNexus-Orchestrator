package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.integration.clouddrive.CloudDrive2LibraryOrganizer;
import com.medianexus.orchestrator.integration.javdb.JavdbEdition;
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
import java.util.function.Consumer;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

/** 仅新手动批次有逐项记录。原链接只存于父任务，逐项记录固定账号、暂存路径和整理证据。 */
@Service
public class AdultPublication {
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
                    Decision decision, Snapshot snapshot, Map<String, ActionState> actions) {}

    void create(AdultMagnetIngestTask task, int index, String key) {
        String staging = paths.adult(task.getId(), index, task.getTargetPath());
        var evidence = new Evidence(key, staging, account(staging), null, null, null, Map.of());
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

    public List<Decision> decisions(String taskId) {
        return mapper.items(taskId).stream().map(row -> decode(row).decision()).filter(Objects::nonNull).toList();
    }

    List<Item> items(AdultMagnetIngestTask task, List<String> keys) {
        var rows = mapper.items(task.getId());
        if (rows.size() != keys.size() || rows.isEmpty()) throw new IllegalStateException("Adult 批次记录不全");
        var items = new java.util.ArrayList<Item>();
        for (var row : rows) {
            var saved = decode(row);
            if (row.itemIndex() != items.size() + 1 || !saved.key().equals(keys.get(items.size()))
                    || !saved.staging().equals(paths.adult(task.getId(), row.itemIndex(), task.getTargetPath()))
                    || !saved.account().equals(account(saved.staging()))
                    || saved.upstreamId() != null && !validReceipt(saved.upstreamId())
                    || saved.upstreamId() == null && !List.of("QUEUED", "SUBMIT_SENT", "FAILED").contains(row.phase()))
                throw new IllegalStateException("Adult 暂存账号、路径或下载记录已变化");
            items.add(new Item(task, row, saved));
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
        private long revision;
        private String phase;
        private Evidence evidence;

        private Item(AdultMagnetIngestTask task, AdultPublicationMapper.Item row, Evidence evidence) {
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
        boolean failed() { return "FAILED".equals(phase); }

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

        void accepted(String id) {
            if (!"SUBMIT_SENT".equals(phase) || !validReceipt(id)) throw new IllegalStateException("Adult 提交回执与账号不匹配");
            save("ACCEPTED", new Evidence(key, staging, evidence.account(), id, null, null, Map.of()));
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
                save("PLANNED", new Evidence(key, staging, evidence.account(), upstreamId(), decision, null, Map.of()));
                log.accept("CD2 完整清单已保存，共 " + files.size() + " 个文件");
            }
            if ("PLANNED".equals(phase)) {
                var decision = evidence.decision();
                if ("STOP".equals(decision.verdict())) {
                    transition("FAILED");
                    log.accept("清单核验冲突，保留暂存目录并停止本项整理");
                    return;
                }
                if (!"PASS".equals(decision.verdict())) return;
                cd2.prepareParent(decision.plan().targetDirectory());
                var snapshot = cd2.capture(decision.plan());
                save("FILES", new Evidence(key, staging, evidence.account(), upstreamId(), decision, snapshot, Map.of()));
            }
            if (!"FILES".equals(phase)) throw new IllegalStateException("Adult 整理记录不匹配");
            cd2.resume(evidence.snapshot(), evidence.actions(), (action, state) -> {
                var actions = new LinkedHashMap<>(evidence.actions());
                actions.put(action, state);
                save("FILES", new Evidence(key, staging, evidence.account(), upstreamId(), evidence.decision(),
                        evidence.snapshot(), actions));
            });
            cd2.verifyFiles(evidence.snapshot());
            transition("PUBLISHED");
            log.accept("CD2 已核对暂存源与正式目录，等待全批交付");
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
        String declared = JavdbEdition.parse(link).map(JavdbEdition::code).orElse(null);
        String title = numbered ? declared : "OTHER";
        if (title == null) {
            var codes = files.stream().flatMap(file -> java.util.stream.Stream.of(file.name(),
                            file.path().substring(staging.length())))
                    .map(JavdbEdition::parse).flatMap(java.util.Optional::stream).map(JavdbEdition::code)
                    .distinct().toList();
            title = codes.size() == 1 ? codes.get(0) : "未识别番号";
        }
        var input = new ManualIngestPlanner.Input("ADULT", null, title, null, null, null, declared, null);
        var result = planner.plan(staging, LibraryOrganizationPlan.join(task.getTargetPath(), title), files, input);
        if (!"PASS".equals(result.verdict())) return result;
        var entries = result.plan().publication().entries();
        String name = entries.stream().filter(entry -> "VIDEO".equals(entry.kind())).findFirst().orElseThrow().targetName();
        String folder = name.substring(0, name.lastIndexOf('.'));
        if (folder.equals(title)) return result;
        if (folder.isBlank() || folder.equals(".") || folder.equals("..") || folder.contains("/") || folder.contains("\\"))
            throw new IllegalStateException("Adult 正片目录名无效");
        return new Decision(LibraryOrganizationPlan.publish(staging, LibraryOrganizationPlan.join(task.getTargetPath(),
                folder), entries), result.checks(), result.verdict());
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
