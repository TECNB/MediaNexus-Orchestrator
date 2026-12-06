package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.integration.emby.EmbyClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/** Direct single-item registration through installed StrmAssistant; no refresh queue or DB writes. */
@Service
public class SubtitleMetadataSync {
    private final EmbyClient emby;
    private final ObjectMapper json;
    private final Path bundleRoot;
    private final Path stateRoot;

    public SubtitleMetadataSync(EmbyClient emby, ObjectMapper json,
            @Value("${MEDIANEXUS_SUBTITLE_MEDIAINFO_ROOT:}") String bundleRoot,
            @Value("${MEDIANEXUS_SUBTITLE_SYNC_STATE:/app/logs/subtitle-metadata-sync}") String stateRoot) {
        this.emby = emby; this.json = json;
        this.bundleRoot = bundleRoot.isBlank() ? null : Path.of(bundleRoot);
        this.stateRoot = Path.of(stateRoot);
    }

    public synchronized void synchronize(String batchId, String videoPath) throws Exception {
        if (bundleRoot == null) throw new IllegalStateException("单片字幕同步未配置媒体信息快照目录");
        Path root = bundleRoot.toRealPath();
        Path video = Path.of(videoPath);
        if (!video.isAbsolute() || !video.normalize().equals(video) || !video.getFileName().toString().endsWith(".strm"))
            throw new IllegalStateException("字幕同步影片路径无效");
        String file = video.getFileName().toString();
        Path bundlePath = root.resolve(videoPath.substring(1)).resolveSibling(file.substring(0, file.length() - 5) + "-mediainfo.json");
        if (!Files.isRegularFile(bundlePath) || !bundlePath.toRealPath().startsWith(root))
            throw new IllegalStateException("尚无本片完整媒体信息快照；保留等待，不替换媒体流");
        if (Files.size(bundlePath) > 16 * 1024 * 1024) throw new IllegalStateException("媒体信息快照超出同步上限");
        JsonNode bundles = json.readTree(Files.readString(bundlePath));
        if (!bundles.isArray() || bundles.size() != 1 || !bundles.get(0).path("MediaSourceInfo").isObject()
                || !bundles.get(0).path("Chapters").isArray())
            throw new IllegalStateException("字幕同步需要完整且唯一的媒体信息快照");
        JsonNode before = emby.subtitleMetadataItem(videoPath);
        JsonNode source = before.path("MediaSources").get(0);
        JsonNode stored = bundles.get(0).path("MediaSourceInfo");
        requireSnapshotMatches(stored, source);
        if (!chapters(before.path("Chapters")).equals(chapters(bundles.get(0).path("Chapters"))))
            throw new IllegalStateException("章节与当前媒体信息不一致，未同步");
        // Preserve every current stream/chapter field, including fields absent from an older persisted snapshot.
        var currentSource = ((com.fasterxml.jackson.databind.node.ObjectNode) source).deepCopy();
        currentSource.remove(java.util.List.of("Id", "Path"));
        ((com.fasterxml.jackson.databind.node.ObjectNode) bundles.get(0)).set("MediaSourceInfo", currentSource);
        ((com.fasterxml.jackson.databind.node.ObjectNode) bundles.get(0)).set("Chapters", before.path("Chapters").deepCopy());
        String id = before.path("Id").asText();
        if (id.isBlank()) throw new IllegalStateException("字幕同步缺少影片身份");
        String key = key(batchId, videoPath);
        Files.createDirectories(stateRoot, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")));
        Path attempt = stateRoot.resolve(key);
        String videoKey = key("video", videoPath);
        Path pending = stateRoot.resolve(videoKey + ".pending");
        if (Files.exists(attempt)) throw new IllegalStateException("本片字幕同步已有发送记录，仅核对结果，不重复同步");
        Files.createDirectory(attempt);
        Files.writeString(attempt.resolve("owner.json"), json.writeValueAsString(java.util.Map.of(
                "pid", ProcessHandle.current().pid(), "start", ProcessHandle.current().info().startInstant().orElseThrow().toString())));
        Files.writeString(attempt.resolve("before-item.json"), json.writeValueAsString(before), StandardOpenOption.CREATE_NEW);
        Files.writeString(attempt.resolve("before-bundle.json"), json.writeValueAsString(bundles), StandardOpenOption.CREATE_NEW);
        try { Files.writeString(pending, key, StandardOpenOption.CREATE_NEW); }
        catch (java.nio.file.FileAlreadyExistsException prior) {
            try (var prepared = Files.list(attempt)) { for (Path filePath : prepared.toList()) Files.delete(filePath); }
            Files.delete(attempt);
            throw new IllegalStateException("本影片存在未决字幕同步，禁止跨批次重复同步");
        }
        Files.writeString(attempt.resolve("intent.json"), json.writeValueAsString(java.util.Map.of(
                "phase", "SYNC_SENT", "batch", batchId, "item", id, "videoPath", videoPath)), StandardOpenOption.CREATE_NEW);
        emby.syncSubtitleMetadata(id, videoPath, bundles);
        JsonNode after = emby.subtitleMetadataItem(videoPath);
        Files.writeString(attempt.resolve("after-item.json"), json.writeValueAsString(after), StandardOpenOption.CREATE_NEW);
        validateAfter(before, after);
        Files.writeString(attempt.resolve("complete"), "SYNC_VERIFIED", StandardOpenOption.CREATE_NEW);
    }

    public synchronized boolean verifyPriorAttempt(String batchId, String videoPath) throws Exception {
        Path attempt = stateRoot.resolve(key(batchId, videoPath));
        if (!Files.exists(attempt)) return false;
        if (!Files.exists(attempt.resolve("intent.json"))) {
            JsonNode owner = json.readTree(Files.readString(attempt.resolve("owner.json")));
            boolean alive = ProcessHandle.of(owner.path("pid").asLong()).filter(ProcessHandle::isAlive)
                    .flatMap(p -> p.info().startInstant()).map(t -> t.toString().equals(owner.path("start").asText())).orElse(false);
            if (alive) throw new IllegalStateException("字幕同步正在准备，保留当前进程认领");
            Path pending = stateRoot.resolve(key("video", videoPath) + ".pending");
            if (Files.exists(pending) && Files.readString(pending).equals(key(batchId, videoPath))) Files.delete(pending);
            try (var files = Files.list(attempt)) { for (Path file : files.toList()) Files.delete(file); }
            Files.delete(attempt);
            return false;
        }
        JsonNode before = json.readTree(Files.readString(attempt.resolve("before-item.json")));
        validateAfter(before, emby.subtitleMetadataItem(videoPath));
        return true;
    }

    public synchronized void confirmReadable(String batchId, String videoPath) throws Exception {
        Path attempt = stateRoot.resolve(key(batchId, videoPath));
        if (!Files.exists(attempt)) return;
        verifyPriorAttempt(batchId, videoPath);
        Files.writeString(attempt.resolve("subtitle-readable"), "CONFIRMED");
        Path pending = stateRoot.resolve(key("video", videoPath) + ".pending");
        if (Files.exists(pending) && Files.readString(pending).equals(key(batchId, videoPath))) Files.delete(pending);
    }

    private static String key(String batchId, String videoPath) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest((batchId + "\n" + videoPath).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    private static void validateAfter(JsonNode before, JsonNode after) {
        JsonNode source = before.path("MediaSources").get(0);
        if (!before.path("Id").equals(after.path("Id")) || !before.path("Path").equals(after.path("Path"))
                || !before.path("ProviderIds").equals(after.path("ProviderIds"))
                || !internalStreams(source.path("MediaStreams")).equals(internalStreams(after.path("MediaSources").get(0).path("MediaStreams")))
                || !before.path("Chapters").equals(after.path("Chapters")))
            throw new IllegalStateException("同步后原媒体信息变化，已保存快照，禁止重试");
        var originalSource = ((com.fasterxml.jackson.databind.node.ObjectNode) source).deepCopy();
        var observedSource = ((com.fasterxml.jackson.databind.node.ObjectNode) after.path("MediaSources").get(0)).deepCopy();
        originalSource.remove("MediaStreams"); observedSource.remove("MediaStreams");
        if (!originalSource.equals(observedSource))
            throw new IllegalStateException("同步后媒体源身份变化，禁止重试");
    }

    static void requireSnapshotMatches(JsonNode stored, JsonNode current) {
        for (String field : List.of("Size", "RunTimeTicks", "Container"))
            if (stored.path(field).isMissingNode() || !stored.path(field).equals(current.path(field)))
                throw new IllegalStateException("媒体信息快照与当前媒体源不符，未同步");
        List<JsonNode> a = internalStreams(stored.path("MediaStreams")), b = internalStreams(current.path("MediaStreams"));
        if (a.isEmpty() || a.size() != b.size()) throw new IllegalStateException("原媒体流不完整，未同步");
        for (int i = 0; i < a.size(); i++) {
            var fields = a.get(i).fields();
            while (fields.hasNext()) {
                var field = fields.next();
                if (!field.getValue().equals(b.get(i).path(field.getKey())))
                    throw new IllegalStateException("原媒体流与快照不一致，未同步");
            }
        }
    }
    private static List<JsonNode> internalStreams(JsonNode streams) {
        var result = new ArrayList<JsonNode>();
        for (JsonNode stream : streams) if (!stream.path("IsExternal").asBoolean() || !"File".equals(stream.path("Protocol").asText())) result.add(stream);
        return result;
    }
    private static List<String> chapters(JsonNode chapters) {
        if (!chapters.isArray()) throw new IllegalStateException("缺少完整章节信息，未同步");
        var result = new ArrayList<String>();
        for (JsonNode chapter : chapters) result.add(chapter.path("StartPositionTicks").asText() + "\n" + chapter.path("Name").asText());
        return result;
    }
}
