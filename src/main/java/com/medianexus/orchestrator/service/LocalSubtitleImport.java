package com.medianexus.orchestrator.service;

import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import com.medianexus.orchestrator.config.SubtitleUploadProperties;
import com.medianexus.orchestrator.dto.subtitle.LocalSubtitles.*;
import com.medianexus.orchestrator.integration.emby.EmbyClient;
import com.medianexus.orchestrator.service.LocalSubtitleFiles.*;
import com.medianexus.orchestrator.service.SubtitleArchiveExtractor.*;
import jakarta.annotation.PreDestroy;
import com.medianexus.orchestrator.model.User;
import com.medianexus.orchestrator.integration.smartstrm.SubtitleLinkService;
import java.io.IOException;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import static com.medianexus.orchestrator.service.LocalSubtitleFiles.*;

@Service
public class LocalSubtitleImport {
    private final AuthService auth;
    private final SubtitleLibrary library;
    private final LocalSubtitleFiles files;
    private final SubtitleArchiveExtractor archives;
    private final SubtitleUploadProperties properties;
    private final MovieSeriesFileRenameService episodes;
    private final SubtitleFilenamePlanner names;
    private final EmbyClient emby;

    public LocalSubtitleImport(AuthService auth, SubtitleLibrary library, LocalSubtitleFiles files,
            SubtitleArchiveExtractor archives, SubtitleUploadProperties properties,
            MovieSeriesFileRenameService episodes, SubtitleFilenamePlanner names, EmbyClient emby) {
        this.auth = auth;
        this.library = library;
        this.files = files;
        this.archives = archives;
        this.properties = properties;
        this.episodes = episodes;
        this.names = names;
        this.emby = emby;
    }

    private record Plan(Candidate row, String videoId, String language, Path source, Path destination, String reuse) {}
    private record Pending(Long owner, Instant expiry, String type, String work, String oldId,
                           List<Plan> plans, List<Path> dirs, long bytes, List<Event> trace) {}
    private final Map<String, Pending> pending = new HashMap<>();

    @Scheduled(fixedDelay = 60000)
    public synchronized void expire() {
        pending.values().removeIf(p -> {
            if (p.expiry().isAfter(Instant.now())) return false;
            p.dirs().forEach(archives::deleteQuietly);
            return true;
        });
    }

    @PreDestroy
    public synchronized void close() {
        pending.values().forEach(p -> p.dirs().forEach(archives::deleteQuietly));
        pending.clear();
    }

    public List<Video> list(String type, String work) throws IOException {
        return inspect(type, work).stream().map(files::describe).toList();
    }

    private List<Target> inspect(String type, String work) throws IOException {
        return files.inspect(library.videos(type, work));
    }

    public List<Video> check(String type, String work, String video, boolean pendingOnly) throws IOException {
        var targets = inspect(type, work);
        var selected = scope(type, targets, video);
        for (var target : selected) files.verify(target, pendingOnly);
        return targets.stream().map(files::describe).toList();
    }

    private static Target single(List<Target> targets, String id) {
        return targets.stream().filter(t -> t.id().equals(id)).findFirst()
                .orElseThrow(() -> conflict("视频已变化，请刷新后重试"));
    }

    private static List<Target> scope(String type, List<Target> targets, String id) {
        Target selected = single(targets, id);
        if ("movies".equals(type)) return List.of(selected);
        return targets.stream().filter(t -> t.video().season() == selected.video().season()).toList();
    }

    public synchronized Preview preview(String type, String work, String video, String oldId,
                                        String fallback, List<MultipartFile> uploads) throws IOException {
        var user = oldId.isEmpty() ? auth.requireCurrentUser() : auth.requireAdminUser();
        return prepare(user, type, work, video, oldId, fallback, uploads);
    }

    synchronized Outcome fillMissing(User user, Work work, Set<String> missing, SubhdSubtitles.Card card, MultipartFile file) throws IOException {
        var preview = prepare(user, work.library(), work.id(), missing.iterator().next(), "", card.fallbackLanguage(), List.of(file));
        try {
            List<Integer> selected = new ArrayList<>();
            for (String video : missing) {
                for (String language : List.of("zh-CN", "zh", "zh-TW")) {
                    var matches = preview.files().stream().filter(c -> video.equals(c.video())
                            && language.equals(c.language())).toList();
                    if (matches.isEmpty()) continue;
                    if (matches.size() == 1 && matches.get(0).reason().isEmpty()
                            && !ambiguousLanguage(matches.get(0).original())) selected.add(matches.get(0).index());
                    break;
                }
            }
            if (selected.isEmpty()) return new Outcome(0, List.of());
            return apply(user, new Selection(preview.id(), selected), missing);
        } finally {
            var plan = pending.remove(preview.id());
            if (plan != null) plan.dirs().forEach(archives::deleteQuietly);
        }
    }

    private Preview prepare(User user, String type, String work, String video, String oldId,
                            String fallback, List<MultipartFile> uploads) throws IOException {
        if (!Set.of("zh-CN","zh-TW","zh","en","ja","ko","und").contains(fallback))
            throw new BusinessException(ErrorCode.BAD_REQUEST, "未知字幕语言");
        expire();
        var limits = properties.snapshot();
        if (uploads.isEmpty() || uploads.size() > limits.getMaxEntryCount()
                || uploads.stream().mapToLong(MultipartFile::getSize).sum() > limits.getMaxUploadSize().toBytes())
            throw new BusinessException(ErrorCode.BAD_REQUEST, "请检查上传文件数量和总大小");
        var targets = files.inspect(library.videos(user, type, work));
        var selected = single(targets, video);
        var old = oldId.isEmpty() ? null : selected.require(oldId);
        var scope = old == null ? scope(type, targets, video) : List.of(selected);
        List<Path> dirs = new ArrayList<>();
        List<Plan> plans = new ArrayList<>();
        Map<Path, Integer> originals = new HashMap<>();
        List<String> skipped = new ArrayList<>();
        var received = now("已接收字幕");
        try {
            long size = 0;
            long expanded = 0;
            int entries = 0;
            for (var upload : uploads) {
                var extracted = archives.extract(upload);
                dirs.add(extracted.workDir());
                skipped.addAll(extracted.ignoredEntries());
                expanded += extracted.entries().stream().mapToLong(ExtractedSubtitleEntry::size).sum();
                entries += extracted.entries().size();
                if (expanded > limits.getMaxTotalExtractedSize().toBytes()
                        || entries > limits.getMaxEntryCount())
                    throw new BusinessException(ErrorCode.BAD_REQUEST, "字幕总数或解压大小超过限制");
                try (var paths = Files.walk(extracted.workDir())) {
                    for (Path p : paths.filter(Files::isRegularFile).toList()) size += Files.size(p);
                }
                if (pending.size() >= 32 || size + pending.values().stream().mapToLong(Pending::bytes).sum() > 1L << 30)
                    throw conflict("字幕预览暂存空间不足，请稍后重试");
                var numbered = NumberedSubtitlePack.episodes(extracted.entries().stream()
                        .map(ExtractedSubtitleEntry::originalName).toList());
                if (!numbered.isEmpty() && !new HashSet<>(numbered.values()).equals(scope.stream()
                        .map(t -> t.video().episode()).collect(java.util.stream.Collectors.toSet()))) numbered = Map.of();
                for (var entry : extracted.entries()) {
                    List<Target> hits = scope;
                    if (old == null && !"movies".equals(type)) {
                        int episode = numbered.isEmpty() ? episode(entry.originalName(), selected.video().season())
                                : numbered.get(entry.originalName());
                        hits = scope.stream().filter(t -> t.video().episode() == episode).toList();
                    }
                    if (hits.isEmpty()) {
                        plans.add(new Plan(new Candidate(plans.size(), entry.originalPath(), "", "",
                                "未匹配本季视频", "und", List.of(), false, -1), "", "", null, null, null));
                        continue;
                    }
                    String evidence = old == null ? detected(entry) : old.language();
                    String lang = evidence.equals("und") && old == null ? fallback : evidence;
                    for (Target t : hits) {
                        Path path = t.video().path();
                        String stem = stem(path);
                        if (!"movies".equals(type) && t.files().stream().noneMatch(f ->
                                f.language().equals(lang) && f.track().equals(f.path())))
                            stem = SubtitleLinkService.sharedStem(path);
                        String base = old == null ? stem + "." + lang : stem(old.path());
                        Path dest = path.resolveSibling(base + "." + entry.extension());
                        String reuse = old == null && !stem.equals(stem(path))
                                ? reusable(t, lang, dest, entry.localPath()) : null;
                        String blocked = reuse == null ? blocked(t, lang, dest, old) : "";
                        var options = old == null && !blocked.isEmpty()
                                ? t.files().stream().filter(f -> f.language().equals(lang)).toList() : List.<FileRef>of();
                        var ids = options.stream().filter(f -> blocked(t, lang, dest, f).isEmpty()).map(FileRef::id).toList();
                        boolean automatic = options.size() == 1 && ids.size() == 1 && !lang.equals("zh") && !lang.equals("und")
                                && evidence.equals(lang) && !ambiguousLanguage(entry.originalPath())
                                && !ambiguousLanguage(options.get(0).path().getFileName().toString());
                        var row = new Candidate(plans.size(), entry.originalPath(), t.id(), dest.getFileName().toString(),
                                blocked, lang, ids, automatic, originals.computeIfAbsent(dest, key -> originals.size()));
                        plans.add(new Plan(row, t.id(), lang, entry.localPath(), dest, reuse));
                    }
                }
            }
            String id = UUID.randomUUID().toString();
            pending.put(id, new Pending(user.getId(), Instant.now().plusSeconds(1800), type, work, oldId,
                    plans, dirs, size, List.of(received, now("已匹配视频"))));
            return new Preview(id, plans.stream().map(Plan::row).toList(), skipped);
        } catch (RuntimeException | IOException failure) {
            dirs.forEach(archives::deleteQuietly);
            throw failure;
        }
    }

    private static final java.util.regex.Pattern HASH_EPISODE = java.util.regex.Pattern.compile(
            "(?<![\\p{L}\\d])#(\\d{1,3})(?=$|[\\s.\\[\\]()_])(?!(?:\\.|\\s*[-~至]\\s*)\\d)");
    private static final java.util.regex.Pattern SEASON = java.util.regex.Pattern.compile("(?i)\\bS(\\d{1,2})(?:E|\\b)");

    // 字幕组常把发行年份放在集号之后，E01.2026 中的点是分隔符，E01.5 仍按特典排除。
    private static final java.util.regex.Pattern EPISODE_YEAR = java.util.regex.Pattern.compile(
            "(?i)(?<![a-z0-9])((?:s\\d{1,2}e|ep?)\\s*\\d{1,3}(?:\\.\\d+)?)\\.(?=(?:19|20)\\d{2}[._ -])");

    private int episode(String name, int season) {
        name = SubtitleEpisodeName.normalize(name, season);
        if (name.isEmpty()) return -1;
        name = EPISODE_YEAR.matcher(name).replaceFirst("$1 ");
        String base = name.replaceFirst("\\.[^.]+$", "").replaceFirst("(?i)([._ -](chs|cht|zh-cn|zh-tw|en|简体|繁体|简中|繁中))+$", "");
        if (base.matches("\\d{1,3}")) return Integer.parseInt(base);
        var hash = HASH_EPISODE.matcher(base);
        if (hash.find()) {
            int number = Integer.parseInt(hash.group(1));
            if (number == 0 || hash.find()) return -1;
            var markedSeason = SEASON.matcher(base);
            while (markedSeason.find()) if (Integer.parseInt(markedSeason.group(1)) != season) return -1;
            // 只在字幕入口把 #NN 交给原有 E 集号规则，保留花絮和跨季排除。
            return episodes.episodeNumber(HASH_EPISODE.matcher(name).replaceFirst("E$1"), season)
                    .filter(n -> n == number).orElse(-1);
        }
        return episodes.episodeNumber(name, season).orElse(-1);
    }

    private static final java.util.regex.Pattern CHINESE_DIALOGUE = java.util.regex.Pattern.compile(
            "(?im)^Dialogue:[^,\\r\\n]*,[^,\\r\\n]*,[^,\\r\\n]*,([^,\\r\\n]*?)(?:_|\\b)(CH|CHS|CHT|zh-CN|zh-TW),[^\\r\\n]*\\p{IsHan}");

    private static boolean ambiguousLanguage(String name) {
        String text = name.toLowerCase(Locale.ROOT);
        return text.matches(".*(简繁|繁简|簡繁|繁簡).*")
                || text.matches(".*(chs|zh[-_](?:cn|hans)|简体|简中|簡中|簡體).*") && text.matches(".*(cht|zh[-_](?:tw|hant)|繁体|繁中|繁體).*");
    }

    private String detected(ExtractedSubtitleEntry entry) throws IOException {
        if (ambiguousLanguage(entry.originalName())) return "zh";
        String code = names.language(entry, "unknown").language();
        if (code.equals("chs")) return "zh-CN";
        if (code.equals("cht")) return "zh-TW";
        String detected = language(entry.originalName());
        if (!detected.equals("und")) return detected;
        if (entry.extension().equals("ass")) {
            try (var input = Files.newInputStream(entry.localPath())) {
                var text = new String(input.readNBytes(65536), java.nio.charset.StandardCharsets.UTF_8);
                var dialogue = CHINESE_DIALOGUE.matcher(text);
                if (dialogue.find()) {
                    String style = dialogue.group(2).toLowerCase(Locale.ROOT);
                    if (style.equals("chs") || style.equals("zh-cn")) return "zh-CN";
                    if (style.equals("cht") || style.equals("zh-tw")) return "zh-TW";
                    return "zh";
                }
            }
        }
        return "und";
    }

    // 单独给另一版补链接时，只有与预览来源逐字节相同的原件才可直接复用。
    private static String reusable(Target target, String lang, Path dest, Path source) throws IOException {
        if (!Files.isRegularFile(dest, LinkOption.NOFOLLOW_LINKS) || hasLanguage(target, lang)) return null;
        String version = currentId(dest);
        return Files.mismatch(dest, source) == -1 ? version : null;
    }

    private static boolean hasLanguage(Target target, String lang) {
        return target.files().stream().anyMatch(f -> f.language().equals(lang)
                || ("zh".equals(lang) || "zh".equals(f.language()))
                && lang.startsWith("zh") && f.language().startsWith("zh"));
    }

    private static String blocked(Target target, String lang, Path dest, FileRef old) {
        if (belongsToLongerVideo(dest, stem(target.video().path()))) return "同目录有更匹配的视频";
        if ((old == null || !dest.equals(old.path())) && Files.exists(dest, LinkOption.NOFOLLOW_LINKS))
            return "同名文件已存在";
        if (old == null && hasLanguage(target, lang))
            return "同语言已存在，保留原文件";
        return "";
    }

    public synchronized void cancel(String id) {
        var user = auth.requireCurrentUser();
        var p = pending.get(id);
        if (p != null && p.owner().equals(user.getId())) pending.remove(id).dirs().forEach(archives::deleteQuietly);
    }

    public synchronized Outcome commit(Selection selection) throws IOException {
        return apply(auth.requireCurrentUser(), selection, Set.of());
    }

    private Outcome apply(User user, Selection selection, Set<String> automatic) throws IOException {
        expire();
        Pending p = pending.get(selection.id());
        if (p == null || !p.owner().equals(user.getId())) throw conflict("预览失效，请重新选择字幕");
        if (!p.oldId().isEmpty()) auth.requireAdminUser();
        var picked = selection.indexes();
        if (picked == null || picked.isEmpty() || !p.oldId().isEmpty() && picked.size() != 1)
            throw conflict("请选择需要写入的字幕，替换仅支持一份");
        Map<Integer, String> replacements = new HashMap<>();
        if (selection.replacements() != null && !selection.replacements().isEmpty()) {
            auth.requireAdminUser();
            for (var r : selection.replacements()) {
                if (r == null || r.file() == null || !picked.contains(r.index())
                        || replacements.put(r.index(), r.file()) != null) throw conflict("无效的替换目标");
            }
        }
        var targets = files.inspect(library.videos(user, p.type(), p.work()));
        Set<String> occupied = new HashSet<>();
        Map<Path, List<Write>> ready = new LinkedHashMap<>();
        Set<FileRef> replacing = new HashSet<>();
        Map<Path, Path> revisions = new HashMap<>();
        for (Integer i : picked) {
            if (i == null || i < 0 || i >= p.plans().size()) throw conflict("无效的预览选项");
            Plan plan = p.plans().get(i);
            String id = replacements.get(i);
            if (id != null && !plan.row().replaceIds().contains(id)) throw conflict("替换目标与预览不符");
            if ((id == null && !plan.row().reason().isEmpty()) || !occupied.add(plan.videoId() + ":" + plan.language()))
                throw conflict("每个视频的同一种语言只能选择一份可用字幕");
            Target t = single(targets, plan.videoId());
            if (!automatic.isEmpty() && (!automatic.contains(t.id()) || !SubtitleFollowup.missing(t)))
                throw conflict("字幕状态已变化，请手动检查");
            var old = id != null ? t.require(id) : p.oldId().isEmpty() ? null : t.require(p.oldId());
            if (id != null) {
                var current = t.files().stream().filter(f -> f.language().equals(plan.language())).toList();
                var options = current.stream().filter(f -> blocked(t, plan.language(), plan.destination(), f).isEmpty())
                        .map(FileRef::id).toList();
                if (!options.equals(plan.row().replaceIds()) || (plan.row().autoReplace() && current.size() != 1))
                    throw conflict("同语言字幕已变化，请重新预览");
            }
            if (plan.reuse() != null) {
                if (!plan.reuse().equals(reusable(t, plan.language(), plan.destination(), plan.source())))
                    throw conflict("共享原件已变化，请重新预览");
            } else if (!blocked(t, plan.language(), plan.destination(), old).isEmpty())
                throw conflict("已有文件发生变化，请重新预览");
            if (old != null) {
                replacing.add(old);
                Path previous = revisions.put(old.path(), plan.destination());
                if (previous != null && !previous.equals(plan.destination()))
                    throw conflict("同一份共享字幕只能替换为一种格式");
            }
            var group = ready.computeIfAbsent(plan.destination(), ignored -> new ArrayList<>());
            if (!group.isEmpty()) {
                var first = group.get(0);
                if (!first.plan().source().equals(plan.source()) || !Objects.equals(first.previous(), old == null ? null : old.path()))
                    throw conflict("同一份共享字幕请选择同一个来源和替换目标");
            }
            group.add(new Write(plan, t, old));
        }
        requireAllTracks(replacing);
        pending.remove(selection.id());
        List<String> warnings = new ArrayList<>();
        List<String> added = new ArrayList<>(), removed = new ArrayList<>();
        try {
            var links = new LinkedHashMap<Path, Map<Path, Set<Path>>>();
            var linked = new ArrayList<Write>();
            for (var group : ready.values()) {
                var first = group.get(0);
                var plan = first.plan();
                Path dest = plan.destination();
                try {
                    for (var write : group) {
                        var target = write.target();
                        if (!currentId(target.video().path()).equals(target.id())) throw conflict("视频路径已变化");
                    }
                    if (plan.reuse() == null) files.write(first.target(), plan.source(), dest, first.old(), p.trace());
                    else if (!plan.reuse().equals(currentId(dest))) throw conflict("共享原件已变化");
                    for (var write : group) {
                        var video = write.target().video();
                        if (write.old() != null) {
                            if (!write.old().track().equals(dest)) removed.add(video.indexedPath(write.old().track()));
                            if (!write.old().track().equals(write.previous())) pointers(links, write.previous());
                        }
                        if (dest.getFileName().toString().startsWith(stem(video.path()) + ".")) {
                            added.add(video.indexedPath(dest));
                        } else {
                            pointers(links, dest).add(video.path());
                            linked.add(write);
                        }
                    }
                } catch (IOException | BusinessException failure) {
                    warnings.add(plan.row().target() + " 未能确认写入，请重新检查文件");
                }
            }
            var tracks = sync(links, warnings);
            for (var write : linked) {
                var video = write.target().video();
                var dest = write.plan().destination();
                var entry = tracks.getOrDefault(video.path(), List.of()).stream()
                        .filter(e -> e.original().equals(dest)).findFirst();
                if (entry.isEmpty()) {
                    warnings.add(video.path().getFileName() + " 共享字幕链接未确认");
                    continue;
                }
                Path track = entry.get().track();
                files.linked(write.target(), dest, track);
                added.add(video.indexedPath(track));
            }
            removed.removeAll(added);
            return notifyChanges(added, removed, added.size(), warnings);
        } finally {
            p.dirs().forEach(archives::deleteQuietly);
        }
    }

    private record Write(Plan plan, Target target, FileRef old) {
        Path previous() { return old == null ? null : old.path(); }
    }

    private static Set<Path> pointers(Map<Path, Map<Path, Set<Path>>> links, Path original) {
        return links.computeIfAbsent(original.getParent(), ignored -> new HashMap<>())
                .computeIfAbsent(original, ignored -> new HashSet<>());
    }

    private static Map<Path, List<SubtitleLinkService.Expected>> sync(
            Map<Path, Map<Path, Set<Path>>> links, List<String> warnings) {
        var tracks = new HashMap<Path, List<SubtitleLinkService.Expected>>();
        for (var dir : links.entrySet()) {
            try {
                tracks.putAll(SubtitleLinkService.syncOriginals(dir.getKey(), dir.getValue()));
            } catch (IOException failure) {
                warnings.add("共享字幕链接更新未确认，请重新核验");
            }
        }
        return tracks;
    }

    private static void requireAllTracks(Set<FileRef> selected) throws IOException {
        Set<Path> originals = new HashSet<>(), tracks = new HashSet<>(), dirs = new HashSet<>();
        for (var file : selected) {
            originals.add(file.path());
            tracks.add(file.track());
            dirs.add(file.path().getParent());
        }
        for (Path dir : dirs) {
            try (var paths = Files.newDirectoryStream(dir)) {
                for (Path path : paths) {
                    if (!Files.isSymbolicLink(path) || tracks.contains(path)) continue;
                    if (originals.contains(dir.resolve(Files.readSymbolicLink(path)).normalize()))
                        throw conflict("共享字幕请在批量操作中选中关联的全部版本");
                }
            }
        }
    }

    public synchronized Outcome remove(String type, String work, String video, Removal removal) throws IOException {
        auth.requireAdminUser();
        var ids = removal.files();
        if (ids == null || ids.isEmpty() || ids.stream().anyMatch(Objects::isNull) || new HashSet<>(ids).size() != ids.size())
            throw conflict("请选择不重复的外挂文件");
        var selected = new HashSet<>(ids);
        Map<FileRef, Target> batch = new LinkedHashMap<>();
        var targets = inspect(type, work);
        for (Target t : scope(type, targets, video)) {
            for (FileRef file : t.files()) {
                if (selected.contains(file.id())) batch.put(file, t);
            }
        }
        if (batch.size() != ids.size()) throw conflict("字幕已变化或不在当前范围，请刷新后重新选择");
        requireAllTracks(batch.keySet());
        return removeOriginals(batch);
    }

    private Outcome removeOriginals(Map<FileRef, Target> batch) {
        List<String> removed = new ArrayList<>(), warnings = new ArrayList<>();
        var links = new LinkedHashMap<Path, Map<Path, Set<Path>>>();
        Set<Path> deleted = new HashSet<>();
        batch.forEach((file, target) -> {
            try {
                if (!deleted.contains(file.path())) {
                    files.remove(target, file);
                    deleted.add(file.path());
                }
                if (!file.track().equals(file.path())) pointers(links, file.path());
                removed.add(target.video().indexedPath(file.track()));
            } catch (IOException | BusinessException failure) {
                warnings.add(file.path().getFileName() + " 删除未确认，请刷新核对");
            }
        });
        sync(links, warnings);
        return notifyChanges(List.of(), removed, deleted.size(), warnings);
    }

    public synchronized Outcome delete(String type, String work, String video, String id) throws IOException {
        auth.requireAdminUser();
        var targets = inspect(type, work);
        var target = single(targets, video);
        var file = target.require(id);
        requireAllTracks(Set.of(file));
        return removeOriginals(Map.of(file, target));
    }

    private Outcome notifyChanges(List<String> added, List<String> removed, int completed, List<String> warnings) {
        try {
            if (!removed.isEmpty()) emby.notifyMediaDeleted(removed);
            if (!added.isEmpty()) emby.notifyMediaCreated(added);
        } catch (RuntimeException unavailable) {
            warnings.add("本地操作已完成，Emby 更新通知未确认，请稍后重新核验");
        }
        return new Outcome(completed, warnings);
    }
}
