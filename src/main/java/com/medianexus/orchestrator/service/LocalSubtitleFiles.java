package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import com.medianexus.orchestrator.dto.subtitle.LocalSubtitles.*;
import com.medianexus.orchestrator.integration.emby.EmbyClient;
import com.medianexus.orchestrator.integration.emby.SubtitleContent;
import com.medianexus.orchestrator.service.SubtitleLibrary.VideoSource;
import com.medianexus.orchestrator.integration.smartstrm.SubtitleLinkService;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

@Service
public class LocalSubtitleFiles {
    private static final Set<String> FORMATS = Set.of("srt", "ass", "ssa", "vtt", "sup");
    private final EmbyClient emby;
    private final Map<String, List<Event>> events = recent();
    private final Map<String, List<Event>> history = recent();

    public LocalSubtitleFiles(EmbyClient emby) { this.emby = emby; }

    private static Map<String, List<Event>> recent() {
        return Collections.synchronizedMap(new LinkedHashMap<>() {
            @Override protected boolean removeEldestEntry(Map.Entry<String, List<Event>> eldest) { return size() > 2000; }
        });
    }

    record FileRef(Path path, Path track, String version, String language, String format, long size) {
        String id() {
            return path.equals(track) ? version : trackId(version, track);
        }
    }
    record Target(VideoSource video, String id, List<FileRef> files, List<String> internal, List<String> other) {
        FileRef require(String fileId) {
            return files.stream().filter(f -> f.id().equals(fileId)).findFirst()
                    .orElseThrow(() -> conflict("原文件已变化，请刷新后重试"));
        }
    }

    static BusinessException conflict(String message) {
        return new BusinessException(ErrorCode.CONFLICT, message, HttpStatus.CONFLICT);
    }

    static String stem(Path path) {
        String name = path.getFileName().toString();
        return name.substring(0, name.lastIndexOf('.'));
    }

    static String language(String text) {
        String code = text.toLowerCase(Locale.ROOT).replace('_','-');
        if (code.matches(".*(简中|簡中|简体|简英|簡英|簡體).*") || token(code,"chs|zh-cn|zh-hans|gb|gbk|sc|simplified")) return "zh-CN";
        if (code.matches(".*(繁中|繁体|繁英|繁體).*") || token(code,"cht|zh-tw|zh-hk|zh-hant|big5|tc|traditional")) return "zh-TW";
        if (token(code,"zh|zho|chi|chinese") || code.contains("中文")) return "zh";
        if (token(code,"en|eng|english") || code.contains("英文")) return "en";
        if (token(code,"ja|jpn|japanese")) return "ja";
        if (token(code,"ko|kor|korean")) return "ko";
        return "und";
    }

    private static boolean token(String text, String terms) {
        return Pattern.compile("(?<![a-z0-9])(?:" + terms + ")(?![a-z0-9])").matcher(text).find();
    }

    private static String identity(Path file, BasicFileAttributes a) {
        String fingerprint = file + "|" + a.fileKey() + "|" + a.lastModifiedTime() + "|" + a.size();
        return UUID.nameUUIDFromBytes(fingerprint.getBytes(StandardCharsets.UTF_8)).toString();
    }

    static String currentId(Path path) throws IOException {
        var a = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS);
        if (!a.isRegularFile() || !path.toRealPath().equals(path)) throw conflict("路径已变化，请刷新后重试");
        return identity(path, a);
    }

    List<Target> inspect(List<VideoSource> sources) throws IOException {
        Map<Path,List<Path>> directories = new HashMap<>();
        Map<Path, Path> linked = new HashMap<>();
        List<Target> results = new ArrayList<>();
        for (var video : sources) {
            Path dir = video.path().getParent();
            if (!directories.containsKey(dir)) {
                try (var stream = Files.list(dir)) {
                    var paths = stream.sorted().toList();
                    directories.put(dir, paths);
                    if (paths.stream().anyMatch(p -> p.getFileName().toString().contains(".rmn") && Files.isSymbolicLink(p)))
                        linked.putAll(SubtitleLinkService.linkedOriginals(dir));
                }
            }
            List<Path> siblings = directories.get(dir);
            String prefix = stem(video.path());
            List<FileRef> files = new ArrayList<>();
            for (Path path : siblings) {
                String name = path.getFileName().toString();
                if (!name.startsWith(prefix + ".")) continue;
                String format = name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
                if (!FORMATS.contains(format)) continue;
                // 同目录可能同时存在 Movie.strm 与 Movie.4K.strm，字幕归最长视频名。
                if (belongsToLongerVideo(path, prefix)) continue;
                Path original = linked.getOrDefault(path, path);
                var attr = Files.readAttributes(original, BasicFileAttributes.class, NOFOLLOW_LINKS);
                if (!attr.isRegularFile()) continue;
                files.add(new FileRef(original, path, identity(original, attr), language(stem(path).substring(prefix.length())),
                        format, attr.size()));
            }
            List<String> internal = new ArrayList<>(), other = new ArrayList<>();
            for (var track : video.source().path("MediaStreams")) {
                if (!"Subtitle".equals(track.path("Type").asText())) continue;
                String label = track.path("DisplayTitle").asText(track.path("Language").asText("未知语言"))
                        + " · " + track.path("Codec").asText("未知格式").toUpperCase(Locale.ROOT);
                if (!track.path("IsExternal").asBoolean()) internal.add(label);
                else if (files.stream().noneMatch(f -> refersTo(track, f, video))) other.add(label);
            }
            results.add(new Target(video, currentId(video.path()), files, internal, other));
        }
        return results;
    }

    static boolean belongsToLongerVideo(Path path, String prefix) {
        String file = stem(path);
        while (file.length() > prefix.length()) {
            if (Files.exists(path.resolveSibling(file + ".strm"), NOFOLLOW_LINKS)) return true;
            file = file.substring(0, file.lastIndexOf('.'));
        }
        return false;
    }

    private static boolean refersTo(JsonNode track, FileRef file, VideoSource video) {
        String ref = track.path("Path").asText("");
        if (file.track().toString().equals(ref) || video.indexedPath(file.track()).equals(ref)) return true;
        String source = video.source().path("Path").asText("");
        return source.startsWith("/") && Path.of(source).resolveSibling(file.track().getFileName()).toString().equals(ref);
    }

    Video describe(Target target) {
        VideoSource video = target.video();
        List<Sidecar> files = target.files().stream().map(f -> {
            var log = events.getOrDefault(f.id(), List.of());
            boolean readable = readable(log);
            return new Sidecar(f.id(), f.language(), f.format(), f.size(), f.path().toString(), readable, log);
        }).toList();
        return new Video(target.id(), video.path().getFileName().toString(), video.season(), video.episode(),
                files, target.internal(), target.other(), history.getOrDefault(target.id(), List.of()));
    }

    private static boolean readable(List<Event> log) {
        return !log.isEmpty() && log.get(log.size() - 1).text().equals("Emby 可读");
    }

    void verify(Target target, boolean pendingOnly) throws IOException {
        var video = target.video();
        for (var file : target.files()) {
            if (pendingOnly && readable(events.getOrDefault(file.id(), List.of()))) continue;
            String status = "等待 Emby 识别";
            for (var track : video.source().path("MediaStreams")) {
                if (!"Subtitle".equals(track.path("Type").asText()) || !track.path("IsExternal").asBoolean()
                        || !refersTo(track, file, video) || track.path("Index").asInt(-1) < 0) continue;
                try {
                    var expected = SubtitleContent.fromBytes(file.path().toString(), SubtitleContent.read(file.path()));
                    boolean same = emby.matchesTrack(video.id(), video.source().path("Id").asText(),
                            track.path("Index").asInt(), file.format(), expected);
                    status = same ? "Emby 可读" : "Emby 内容与本地不一致";
                } catch (RuntimeException | IOException unavailable) {
                    status = "Emby 读回未确认";
                }
                break;
            }
            if (!currentId(file.path()).equals(file.version())) throw conflict("核验期间字幕已变化，请刷新");
            var log = new ArrayList<>(events.getOrDefault(file.id(), List.of()));
            if (log.isEmpty()) log.add(now("发现本地文件"));
            if (!log.get(log.size()-1).text().equals(status)) log.add(now(status));
            events.put(file.id(), List.copyOf(log));
        }
    }

    static Event now(String text) { return new Event(Instant.now().toString(), text); }

    private void record(Target target, String text) {
        history.compute(target.id(), (key, old) -> {
            var rows = new ArrayList<Event>();
            rows.add(now(text));
            if (old != null) rows.addAll(old.subList(0, Math.min(99, old.size())));
            return List.copyOf(rows);
        });
    }

    private static String trackId(String version, Path track) {
        return UUID.nameUUIDFromBytes((version + "|" + track).getBytes(StandardCharsets.UTF_8)).toString();
    }

    void linked(Target target, Path original, Path track) throws IOException {
        String version = currentId(original);
        events.put(trackId(version, track), events.getOrDefault(version, List.of()));
        record(target, "已关联 " + original.getFileName());
    }

    void remove(Target target, FileRef file) throws IOException {
        if (!currentId(target.video().path()).equals(target.id()) || !currentId(file.path()).equals(file.version()))
            throw conflict("删除目标已变化，请刷新");
        Files.delete(file.path());
        record(target, "已删除 " + file.path().getFileName());
    }

    void write(Target target, Path source, Path destination, FileRef old, List<Event> trace) throws IOException {
        Path video = target.video().path();
        if (!video.getParent().equals(destination.getParent()) || !currentId(video).equals(target.id()))
            throw conflict("视频路径已变化");
        Path temp = Files.createTempFile(destination.getParent(), ".subtitle-", ".tmp");
        try {
            Files.copy(source, temp, StandardCopyOption.REPLACE_EXISTING);
            Files.setPosixFilePermissions(temp, java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"));
            if (belongsToLongerVideo(destination, stem(video))) throw conflict("同目录存在更匹配的视频");
            if (old != null && !currentId(old.path()).equals(old.version())) throw conflict("原字幕已变化");
            if (old != null && old.path().equals(destination)) {
                Files.move(temp, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } else {
                // 同目录硬链接原子地拒绝已存在的目标，避免 move 的覆盖语义。
                Files.createLink(destination, temp);
                if (old != null) {
                    try {
                        if (!currentId(old.path()).equals(old.version())) throw conflict("原字幕已变化");
                        Files.delete(old.path());
                    } catch (IOException | RuntimeException failure) {
                        if (Files.isSameFile(destination, temp)) Files.delete(destination);
                        throw failure;
                    }
                }
            }
            var log = new ArrayList<>(trace);
            log.add(now("已写入文件"));
            log.add(now("等待 Emby 识别"));
            events.put(currentId(destination), List.copyOf(log));
            record(target, (old == null ? "已补充 " : "已替换 ") + destination.getFileName());
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
