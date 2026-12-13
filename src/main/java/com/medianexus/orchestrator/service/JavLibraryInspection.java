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
            var claims = targets.getOrDefault(path, List.of());
            try {
                if (path.isBlank() || counts.get(path) != 1 || claims.size() > 1) {
                    results.add(result(item, "SYSTEM", "路径或发布记录不唯一，等待系统复核", null));
                    continue;
                }
                results.add(repair(item, path, library, claims.isEmpty() ? null : claims.get(0), confirmed));
            } catch (Exception e) {
                results.add(result(item, "WAIT", "资料获取或写后复核失败 · " + e.getClass().getSimpleName(), null));
            }
        }
        return results;
    }

    private MetadataResult repair(JsonNode item, String path, String library, TargetRow target, String confirmed) throws Exception {
        String id = item.path("Id").asText();
        boolean images = item.path("ImageTags").hasNonNull("Primary") && item.path("ImageTags").hasNonNull("Thumb")
                && !item.path("BackdropImageTags").isEmpty();
        String provider = item.path("ProviderIds").path("JavDB").asText("");
        boolean complete = images && !provider.isBlank() && item.hasNonNull("CommunityRating");
        if (complete && (target == null || "COMPLETE".equals(target.state())))
            return result(item, "OK", "三图、来源及评分已存在", null);
        String pointer = pointers.resolveOwnedMediaSourcePath(path);
        if (pointer == null || !Path.of(pointer).isAbsolute() || !Path.of(pointer).normalize().toString().equals(pointer)
                || !registry.ownsMediaSourcePath(pointer, cloud.getMediaSourcePathPrefix()))
            return result(item, "SYSTEM", "无法确认 STRM 指向的正式源文件", null);
        var version = JavdbEdition.parse(Path.of(pointer).getFileName().toString()).orElse(null);
        var output = JavdbEdition.parse(Path.of(path).getFileName().toString()).orElse(null);
        if (version == null || output == null || !JavMetadataCompletion.sameCode(version.code(), output.code()))
            return result(item, "SYSTEM", "源文件与播放入口番号不一致，暂停写入", null);
        String code = version.code();
        if (confirmed != null && !confirmed.equals(code)) return result(item, "WAIT", "番号已变化，请重新核对", null);
        String sourceId = target == null ? queue.cachedSource(code, version.chineseSubtitles(), version.cracked()) : target.sourceId();
        var row = sourceId == null ? null : queue.source(sourceId);
        if (target == null && provider.isBlank() && !code.equals(confirmed)
                && (row == null || queue.hasConflict(code)))
            return result(item, "CONFIRM", "缺少一致的来源记录。源文件为 " + Path.of(pointer).getFileName()
                    + "，请核对番号 " + code, code);
        if (target != null && (row == null || !JavMetadataCompletion.sameCode(code, row.code())
                || !delivery.acceptsMetadata(row.taskId(), path, library)))
            return result(item, "SYSTEM", "发布清单、挂载文件或媒体库不符，等待系统复核", null);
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
        if (!item.hasNonNull("CommunityRating") && snapshot.communityRating() == null)
            return result(item, "MISSING", "详情暂无评分，保留空分", null);
        return result(item, changed ? "FIXED" : "OK", changed ? "已补缺并读回，保留已有资料" : "已有资料未重复写入", null);
    }

    private MetadataResult result(JsonNode item, String status, String detail, String code) {
        return new MetadataResult(item.path("Id").asText(), "JAVDB", item.path("Name").asText(), status, detail, code);
    }
}
