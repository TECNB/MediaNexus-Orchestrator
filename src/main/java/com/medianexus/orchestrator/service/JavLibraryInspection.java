package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.config.CloudDrive2Properties;
import com.medianexus.orchestrator.config.JavMetadataProperties;
import com.medianexus.orchestrator.integration.emby.EmbyClient;
import com.medianexus.orchestrator.integration.emby.EmbyJavMetadataWriter;
import com.medianexus.orchestrator.integration.javdb.JavdbEdition;
import com.medianexus.orchestrator.integration.javdb.JavdbMetadataSnapshot;
import com.medianexus.orchestrator.integration.javdb.JavdbMetadataSource;
import com.medianexus.orchestrator.mapper.JavMetadataQueueMapper;
import com.medianexus.orchestrator.mapper.JavMetadataQueueMapper.TargetRow;
import com.medianexus.orchestrator.mapper.SystemSettingMapper;
import com.medianexus.orchestrator.service.settings.targets.IngestTargetRegistry;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

@Service
public class JavLibraryInspection {
    private final EmbyClient emby;
    private final JavMetadataQueueMapper queue;
    private final JavdbMetadataSource source;
    private final EmbyJavMetadataWriter writer;
    private final SystemSettingMapper settings;
    private final ObjectMapper json;
    private final StrmDeliveryService delivery;
    private final LocalStrmDeletion pointers;
    private final IngestTargetRegistry registry;
    private final CloudDrive2Properties cloud;
    private final JavMetadataProperties properties;

    public JavLibraryInspection(EmbyClient emby, JavMetadataQueueMapper queue, JavdbMetadataSource source,
            EmbyJavMetadataWriter writer, SystemSettingMapper settings, ObjectMapper json, StrmDeliveryService delivery,
            LocalStrmDeletion pointers, IngestTargetRegistry registry, CloudDrive2Properties cloud, JavMetadataProperties properties) {
        this.emby = emby;
        this.queue = queue;
        this.source = source;
        this.writer = writer;
        this.settings = settings;
        this.json = json;
        this.delivery = delivery;
        this.pointers = pointers;
        this.registry = registry;
        this.cloud = cloud;
        this.properties = properties;
    }

    List<MetadataResult> inspect(Set<String> ids, String confirmed) {
        return inspect(ids, confirmed, (index, total) -> {});
    }

    List<MetadataResult> inspect(Set<String> ids, String confirmed, java.util.function.BiConsumer<Integer,Integer> progress) {
        if (!properties.isEnabled()) throw new IllegalStateException("JAVDB 资料服务未启用");
        var libraries = emby.listLibraries().stream()
                .filter(l -> "Adult-JAV".equalsIgnoreCase(l.name().replace(" ", ""))).toList();
        if (libraries.size() != 1) throw new IllegalStateException("JAVDB 媒体库不唯一");
        String library = libraries.get(0).id();
        var items = emby.metadataInventory(library, ids);
        if (items.isEmpty()) return List.of();
        var counts = items.stream().collect(Collectors.groupingBy(i -> i.path("Path").asText(), Collectors.counting()));
        var targets = queue.allTargets().stream().collect(Collectors.groupingBy(TargetRow::strmPath));
        List<MetadataResult> results = new ArrayList<>();
        for (JsonNode item : items) {
            String id = item.path("Id").asText();
            if (ids != null && !ids.contains(id)) continue;
            String path = item.path("Path").asText("");
            progress.accept(results.size(), items.size());
            var claims = targets.getOrDefault(path, List.of());
            try {
                if (path.isBlank() || counts.get(path) != 1 || claims.size() > 1) {
                    results.add(result(item, "SYSTEM", "同一位置对应多条记录，需核对文件归属", null));
                    continue;
                }
                var outcome = repair(item, path, library, claims.isEmpty() ? null : claims.get(0), confirmed);
                if (outcome.version() == null) {
                    String pointer = pointers.resolveOwnedMediaSourcePath(path);
                    if (pointer != null && registry.ownsMediaSourcePath(pointer, cloud.getMediaSourcePathPrefix()))
                        outcome = outcome.withVersion(pointer);
                }
                results.add(outcome);
            } catch (Exception e) {
                results.add(result(item, "SYSTEM", "未能完成资料读取或写入验证，请重新核验", null).observed(item, readBack(library, item), badge(item), "待核实", null));
            }
        }
        return results;
    }

    private MetadataResult repair(JsonNode item, String path, String library, TargetRow target, String confirmed) throws Exception {
        String id = item.path("Id").asText();
        boolean images = item.path("ImageTags").hasNonNull("Primary") && item.path("ImageTags").hasNonNull("Thumb")
                && !item.path("BackdropImageTags").isEmpty();
        String provider = item.path("ProviderIds").path("JavDB").asText("");
        boolean placeholderName = EmbyJavMetadataWriter.isPlaceholderTitle(item.path("Name").asText(""), path, null);
        boolean complete = images && !provider.isBlank() && item.hasNonNull("CommunityRating") && !placeholderName;
        if (complete && (target == null || "COMPLETE".equals(target.state()))) {
            var outcome = result(item, "OK", "三图、来源及评分已存在", null);
            if (target == null) return outcome;
            String mark = verifiedBadge(item, queue.source(target.sourceId()));
            return outcome.observed(item, item, mark, mark, null);
        }
        String pointer = pointers.resolveOwnedMediaSourcePath(path);
        if (pointer == null || !Path.of(pointer).isAbsolute() || !Path.of(pointer).normalize().toString().equals(pointer)
                || !registry.ownsMediaSourcePath(pointer, cloud.getMediaSourcePathPrefix()))
            return result(item, "SYSTEM", "播放入口无法对应到已登记的源文件，需修复文件关联", null);
        var version = JavdbEdition.parse(Path.of(pointer).getFileName().toString()).orElse(null);
        var output = JavdbEdition.parse(Path.of(path).getFileName().toString()).orElse(null);
        if (version == null || output == null)
            return result(item, "SYSTEM", "文件名中没有可唯一识别的番号，需核对文件名", null);
        if (!JavMetadataCompletion.sameCode(version.code(), output.code()))
            return result(item, "SYSTEM", "源文件与播放入口番号不一致，暂停写入", null);
        String code = version.code();
        if (confirmed != null && !confirmed.equals(code)) return result(item, "SYSTEM", "番号已变化，请重新核对", null);
        String sourceId = target == null ? queue.cachedSource(code, version.chineseSubtitles(), version.cracked()) : target.sourceId();
        var row = sourceId == null ? null : queue.source(sourceId);
        if (target == null && provider.isBlank() && !code.equals(confirmed)
                && (row == null || row.snapshotJson() == null || queue.hasConflict(code)))
            return result(item, "CONFIRM", "缺少一致的来源记录。源文件为 " + Path.of(pointer).getFileName()
                    + "，请核对番号 " + code, code);
        if (target != null) {
            if (row == null || !JavMetadataCompletion.sameCode(code, row.code())
                    || target.embyItemId() != null && !id.equals(target.embyItemId()))
                return result(item, "SYSTEM", "历史登记与当前影片不符，需核对影片来源", null);
            try {
                if (!delivery.acceptsMetadata(row.taskId(), path, library)) {
                    String evidence = delivery.legacyJavEvidence(row.taskId(), path, library, id, pointer);
                    if (!"VERIFIED".equals(evidence))
                        return result(item, "SYSTEM", evidence == null ? "交付记录未能核实" : evidence, null);
                }
            } catch (IllegalStateException unavailable) {
                if ("MEDIA_METADATA_NOT_READY".equals(unavailable.getMessage()))
                    return result(item, "WAIT", "源文件尚未就绪或大小与登记不符，已保留原资料，下次检查会重试", null);
                return result(item, "SYSTEM", "未能核实历史交付记录，请检查入库目录和源文件关联", null);
            }
        }
        boolean subs = row == null ? version.chineseSubtitles() : row.chineseSubtitles();
        boolean cracked = row == null ? version.cracked() : row.cracked();
        if (version.cracked() && !cracked || version.chineseSubtitles() && !subs)
            return result(item, "SYSTEM", "版本信息不一致，暂停盖标", null);
        JavdbMetadataSnapshot snapshot = row != null && row.snapshotJson() != null
                ? json.readValue(row.snapshotJson(), JavdbMetadataSnapshot.class)
                : source.fetch(code, row == null ? null : row.detailUrl(),
                    settings.selectSettingValue(code.startsWith("FC2-") ? "javdb_top_cookie" : "javdb_automation_cookie"));
        if (!JavMetadataCompletion.sameCode(code, snapshot.code()) || !provider.isBlank() && !provider.equals(snapshot.sourceId()))
            return result(item, "SYSTEM", "已有来源与详情不一致，保留原资料", null);
        if (!pointer.equals(pointers.resolveOwnedMediaSourcePath(path)))
            return result(item, "SYSTEM", "播放文件已变化，请重新核验", null);
        boolean changed = writer.fillMissing(id, path, snapshot, subs, cracked, null);
        if (!images) {
            var artwork = new EmbyJavMetadataWriter.Artwork(
                    row != null && row.primaryImage() != null ? row.primaryImage()
                            : item.path("ImageTags").hasNonNull("Primary") ? null : writer.preparePrimary(snapshot, subs, cracked),
                    row != null && row.thumbImage() != null ? row.thumbImage()
                            : item.path("ImageTags").hasNonNull("Thumb") ? null : writer.prepareThumb(snapshot),
                    row != null && row.backdropImage() != null ? row.backdropImage()
                            : !item.path("BackdropImageTags").isEmpty() ? null : writer.prepareBackdrop(snapshot));
            changed |= writer.fillMissing(id, path, snapshot, subs, cracked, artwork);
        }
        if (target != null) {
            LocalDateTime now = LocalDateTime.now();
            queue.targetState(target.id(), "COMPLETE", target.attempts(), id, null, now, now);
        }
        boolean missing = !item.hasNonNull("CommunityRating") && snapshot.communityRating() == null;
        var outcome = result(item, missing ? "WAIT" : changed ? "FIXED" : "OK",
                missing ? "来源暂无评分，下次检查会再次核对" : changed ? "已补齐缺少的资料" : "已有资料已保留", null);
        JsonNode current = changed ? readBack(library, item) : item;
        String previous = verifiedBadge(item, row);
        String mark = previous;
        if (!item.path("ImageTags").hasNonNull("Primary") && current != null && current.path("ImageTags").hasNonNull("Primary"))
            mark = subs && cracked ? "破解中字" : subs ? "中字" : cracked ? "破解" : "不适用";
        var observed = outcome.observed(item, current, previous, mark, null).withVersion(pointer);
        return target != null && (!"COMPLETE".equals(target.state()) || !id.equals(target.embyItemId()))
                ? observed.registered(target.state()) : observed;
    }

    private MetadataResult result(JsonNode item, String status, String detail, String code) {
        String title = item.path("Name").asText("");
        if (MetadataResult.dateTitle(title)) {
            String filename = Path.of(item.path("Path").asText()).getFileName().toString();
            title = JavdbEdition.parse(filename).map(JavdbEdition::code).orElse(filename);
        }
        return new MetadataResult(item.path("Id").asText(), "JAVDB", title, status, detail, code)
                .observed(item, item, badge(item), badge(item), null);
    }

    private JsonNode readBack(String library, JsonNode item) {
        try {
            return emby.metadataInventory(library, Set.of(item.path("Id").asText())).stream()
                    .filter(i -> i.path("Id").equals(item.path("Id")) && i.path("Path").equals(item.path("Path"))).findFirst().orElse(null);
        } catch (RuntimeException unavailable) { return null; }
    }

    private String verifiedBadge(JsonNode item, JavMetadataQueueMapper.SourceRow row) {
        if (row == null || !item.path("ImageTags").hasNonNull("Primary")) return badge(item);
        if (!row.chineseSubtitles() && !row.cracked()) return "不适用";
        if (row.primaryImage() == null) return "原图未核实";
        try {
            if (!java.util.Arrays.equals(row.primaryImage(), emby.getPrimaryImage(item.path("Id").asText())))
                return "保留自选封面";
            return row.chineseSubtitles() ? row.cracked() ? "破解中字" : "中字" : "破解";
        } catch (RuntimeException unavailable) { return "原图未核实"; }
    }

    private String badge(JsonNode item) {
        if (!item.path("ImageTags").hasNonNull("Primary")) return "暂无";
        var version = JavdbEdition.parse(Path.of(item.path("Path").asText()).getFileName().toString());
        if (version.isEmpty()) return "未核实";
        return version.get().chineseSubtitles() || version.get().cracked() ? "保留原图，未核实" : "不适用";
    }
}
