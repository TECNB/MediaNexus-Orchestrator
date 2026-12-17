package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.config.CloudDrive2Properties;
import com.medianexus.orchestrator.integration.emby.EmbyClient;
import com.medianexus.orchestrator.integration.emby.EmbyClient.ReplacementItem;
import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.ActionState;
import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.Checkpoint;
import com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan;
import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.Snapshot;
import com.medianexus.orchestrator.service.settings.targets.IngestTargetRegistry;
import com.medianexus.orchestrator.service.settings.targets.IngestTargetRegistry.CategoryBinding;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.stereotype.Component;

/** 只读确定可确认的旧版范围。等待确认期间不占用旧目录，写前由调用方重查并比对整个 Existing。 */
@Component
public class ManualReplacement {
    public static class Conflict extends IllegalStateException {
        Conflict(String message) { super(message); }
    }

    public record Pointer(String id, String path, String source, Integer episode, Integer end) {}
    public record Existing(String id, String directory, String backupDirectory, String namespaceProof,
                           Map<String, Long> files, List<Pointer> pointers, List<Integer> missingEpisodes) {
        public Existing {
            files = Map.copyOf(files);
            pointers = List.copyOf(pointers);
            missingEpisodes = List.copyOf(missingEpisodes);
        }
    }

    @org.springframework.beans.factory.annotation.Autowired
    private com.medianexus.orchestrator.integration.openlist.OpenListClient storage;

    @org.springframework.beans.factory.annotation.Autowired
    private com.medianexus.orchestrator.integration.tmdb.TmdbClient timing;

    private Map<Integer, Long> cachedSeconds(int tmdb, Integer season) {
        if (season != null) return timing.episodeSeconds(tmdb, season);
        Long seconds = timing.movieSeconds(tmdb);
        return seconds == null ? Map.of() : Map.of(0, seconds);
    }

    VersionInventory inventory(String category, int tmdb, Integer season, String destination) {
        return inventory(category, tmdb, season, destination, cachedSeconds(tmdb, season));
    }

    VersionInventory inventory(String category, int tmdb, Integer season, String destination, Map<Integer, Long> seconds) {
        var old = locateAt(category, tmdb, season, destination == null ? targets.creationRoot(category, null) : destination);
        return old == null ? null : inventory(category, old, season, seconds);
    }

    private VersionInventory inventory(String category, Scope old, Integer season, Map<Integer, Long> seconds) {
        var binding = targets.bindingForPath(category, old.directory().toString()).orElseThrow();
        var sizes = archive.inventory(path(binding.rootPath()), old.directory(), old.names());
        return VersionInventory.read(old.id(), old.directory().toString(), season, old.pointers(),
                storage.listFiles(old.directory().toString(), true), sizes, seconds);
    }

    record Removal(String itemId, String title, String label, List<Pointer> pointers, Map<String, String> identities, VersionRemoval evidence) {}

    Removal removal(String category, int tmdb, Integer season, String revision, String versionId) {
        var old = locateAt(category, tmdb, season, targets.creationRoot(category, null));
        if (old == null) throw new Conflict("原版不存在");
        var stock = inventory(category, old, season, cachedSeconds(tmdb, season));
        if (!stock.revision().equals(revision) || stock.versions().size() < 2)
            throw new Conflict("库存已变化或仅剩一版，请重新核查");
        var version = stock.versions().stream().filter(v -> v.id().equals(versionId)).findFirst()
                .orElseThrow(() -> new Conflict("待删除版本不存在"));
        var selected = new java.util.HashMap<String, String>();
        for (var part : version.parts()) {
            if (part.identity() == null || part.identity().isBlank()
                    || stock.versions().stream().filter(v -> !v.id().equals(versionId)).flatMap(v -> v.parts().stream())
                    .noneMatch(p -> java.util.Objects.equals(part.episode(), p.episode())))
                throw new Conflict("正片身份不明或删除会造成缺集");
            selected.put(part.path(), part.identity());
        }
        var pointers = old.pointers().stream().filter(p -> selected.containsKey(path(p.source()).getFileName().toString())).toList();
        if (pointers.size() != selected.size()) throw new Conflict("删除范围与播放入口不一致");
        return new Removal(old.id(), old.directory().getFileName().toString(), version.label(), pointers, selected,
                VersionRemoval.capture(emby, old.id(), season, old.pointers(), pointers));
    }

    private final EmbyClient emby;
    private final IngestTargetRegistry targets;
    private final CloudDrive2Properties properties;
    private final ObjectMapper json;
    private final MountedVideoMetadata mountedVideos;
    private final LocalStrmDeletion strm;
    private final ManualReplacementArchive archive;

    public ManualReplacement(EmbyClient emby, IngestTargetRegistry targets, CloudDrive2Properties properties,
                             ObjectMapper json, MountedVideoMetadata mountedVideos, LocalStrmDeletion strm,
                             ManualReplacementArchive archive) {
        this.emby = emby;
        this.targets = targets;
        this.properties = properties;
        this.json = json;
        this.mountedVideos = mountedVideos;
        this.strm = strm;
        this.archive = archive;
    }

    public Existing inspect(String category, Integer tmdbId, Integer season, LibraryOrganizationPlan plan) {
        var old = inspect(category, tmdbId, season, plan, null);
        if (old != null) requireSingleVersion(old.pointers());
        return old;
    }

    Existing inspectVersions(ManualIngestPlanner.Input input, LibraryOrganizationPlan plan) {
        return inspect(input.category(), input.tmdbId(), input.season(), plan, null);
    }

    Existing inspectIsolated(ManualIngestPlanner.Input input, LibraryOrganizationPlan plan, Snapshot previous) {
        var old = inspect(input.category(), input.tmdbId(), input.season(), plan, previous);
        if (old != null) requireSingleVersion(old.pointers());
        return old;
    }

    private void requireSingleVersion(List<Pointer> pointers) {
        var seen = new HashSet<Integer>();
        for (var pointer : pointers) {
            if (pointer.episode() == null) continue;
            long last = pointer.end() == null ? pointer.episode() : pointer.end();
            for (long n = pointer.episode(); n <= last; n++)
                if (!seen.add((int) n)) throw new Conflict("旧季存在多个版本，请指定版本");
        }
    }

    private Existing inspect(String category, Integer tmdbId, Integer season, LibraryOrganizationPlan plan, Snapshot previous) {
        boolean movie = "MOVIE".equals(category);
        if ((tmdbId == null ? !"ANIME".equals(category) : tmdbId <= 0) || (!movie && (season == null || season < 0)))
            throw new Conflict("缺少准确的 TMDB 身份或季度，无法判断旧版范围");
        String proof = targets.organizationNamespaceProof();
        CategoryBinding binding = targets.bindingForPath(category, plan.targetDirectory())
                .orElseThrow(() -> new IllegalStateException("未登记目标媒体库，无法核实挂载"));
        Path root = path(binding.rootPath());
        Path output = path(binding.strmRootPath());
        Path media = mediaRoot(binding);
        Path stage = path(plan.publication().stagingDirectory());
        Path target = path(plan.targetDirectory());
        if (stage.getNameCount() < 3 || !stage.getParent().endsWith("MediaNexus-Ingest")
                || !root.startsWith(stage.getParent().getParent()) || !target.startsWith(root) || target.equals(root))
            throw new Conflict("暂存区和目标媒体库不在同一盘，已停止发布");
        Set<Integer> episodes = new HashSet<>();
        int videos = 0;
        for (var entry : plan.publication().entries()) {
            if (!"VIDEO".equals(entry.kind())) continue;
            Path source = path(entry.sourcePath());
            if (!source.startsWith(stage) || source.equals(stage) || entry.bytes() <= 0 || entry.targetName() == null)
                throw new Conflict("新正片不在任务暂存区内或清单不完整");
            if (!movie && (entry.episode() == null || !episodes.add(entry.episode())))
                throw new Conflict("新正片集号缺失或重复，无法计算缺集");
            Path mounted = media.resolve(root.relativize(source)).normalize();
            if (!sameObject(mounted, source)) throw new Conflict("新正片挂载与暂存盘不一致");
            mountedVideos.requireRegularFile(mounted.toString(), entry.bytes());
            videos++;
        }
        if (videos == 0) throw new Conflict("新资源没有可核验的正片");

        Scope old = locate(binding, tmdbId, season);
        if (previous != null) {
            if (!target.toString().equals(previous.plan().targetDirectory()) || old != null && !old.directory().equals(target))
                throw new Conflict("在库目录与历史隔离目标不一致，无法唯一定位旧版");
            if (old == null) old = isolatedScope(binding, target, season, movie);
        }
        if (old == null) {
            if (movie) archive.requireVacant(root, target, output);
            else archive.requireVacantSeason(root, target, output);
            return null;
        }
        Path directory = old.directory();
        if (!directory.equals(target)) {
            if (target.startsWith(directory) || directory.startsWith(target)) throw new Conflict("新旧目录重叠，无法隔离旧版");
            archive.requireVacant(root, target, output);
        }
        var missing = new TreeSet<>(old.episodes());
        missing.removeAll(episodes);
        Path backup = stage.getParent().getParent().resolve("MediaNexus-Backup").resolve(stage.getFileName())
                .resolve(directory.getFileName());
        var files = archive.inventory(root, directory, old.names());
        if (previous != null) {
            var expected = new java.util.HashMap<String, Long>();
            for (var file : previous.files()) {
                Path prior = path(file.finalPath());
                if (!directory.equals(prior.getParent()) || file.bytes() <= 0
                        || expected.put(prior.getFileName().toString(), file.bytes()) != null
                        || !Long.valueOf(file.bytes()).equals(files.get(prior.getFileName().toString())))
                    throw new Conflict("旧版文件路径或大小与历史隔离快照不符");
            }
            if (!expected.keySet().containsAll(old.names()))
                throw new Conflict("目录含历史快照以外的正片，停止替换");
        }
        Existing existing = new Existing(old.id(), directory.toString(), backup.toString(), proof, files, old.pointers(),
                List.copyOf(missing));
        archive.requireOriginal(existing);
        return existing;
    }

    // An incorrect Emby identity cannot establish ownership. Require every pointer to resolve
    // directly into the exact recorded directory, and compare the inventory to the frozen files.
    private Scope isolatedScope(CategoryBinding binding, Path directory, Integer season, boolean movie) {
        Path relative = path(binding.rootPath()).relativize(directory);
        Path folder = path(binding.strmRootPath()).resolve(relative);
        Path sourceFolder = mediaRoot(binding).resolve(relative);
        var pointers = new ArrayList<Pointer>();
        var episodes = new TreeSet<Integer>();
        var names = new HashSet<String>();
        for (String link : strm.strmFiles(folder)) {
            String source = strm.resolveOwnedMediaSourcePath(link);
            Path file = path(source);
            String name = file.getFileName().toString();
            if (!folder.equals(path(link).getParent()) || !sourceFolder.equals(file.getParent())
                    || !VideoFileExtensions.isVideo(name) || !names.add(name)
                    || !sameObject(file, directory.resolve(name)))
                throw new Conflict("历史 STRM 指针重复或不在原目录内");
            Integer episode = movie ? null : archive.recordedEpisode(name, season);
            if (!movie && !episodes.add(episode)) throw new Conflict("历史目录集号重复，停止替换");
            pointers.add(new Pointer(link, link, source, episode, null));
        }
        if (pointers.isEmpty() || movie && pointers.size() != 1)
            throw new Conflict("历史目录无法唯一核实旧版正片，停止替换");
        pointers.sort(Comparator.comparing(Pointer::path));
        return new Scope("isolated:" + directory, directory, pointers, names, episodes);
    }

    private record Scope(String id, Path directory, List<Pointer> pointers, Set<String> names, Set<Integer> episodes) {}

    /** 下载前只读定位。预览按当前创建盘，实际接单按最终保存路径（重试可能仍在原盘）。 */
    String previewVersion(String category, int tmdbId, Integer season) {
        Scope old = locateAt(category, tmdbId, season, targets.creationRoot(category, null));
        if (old == null) return null;
        requireSingleVersion(old.pointers());
        return version(old.id(), old.directory().toString(), old.pointers());
    }

    // 只绑定搜索时已核实的 Emby 条目和有序指针，备份前仍按完整清单复查。
    static String version(String id, String directory, List<Pointer> pointers) {
        try {
            byte[] data = VERSION_JSON.writeValueAsBytes(List.of(id, directory, pointers));
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(data));
        } catch (JsonProcessingException | java.security.NoSuchAlgorithmException failure) {
            throw new IllegalStateException("无法核实旧版标识", failure);
        }
    }

    private static final ObjectMapper VERSION_JSON = new ObjectMapper();

    boolean existingAt(String category, int tmdbId, Integer season, String destination) {
        var old = locateAt(category, tmdbId, season, destination);
        if (old == null) return false;
        requireSingleVersion(old.pointers());
        return true;
    }

    private Scope locateAt(String category, int tmdbId, Integer season, String destination) {
        var binding = targets.bindingForPath(category, destination)
                .orElseThrow(() -> new Conflict("未登记目标媒体库，无法核实同盘范围"));
        return locate(binding, tmdbId, season);
    }

    private Scope locate(CategoryBinding binding, Integer tmdbId, Integer season) {
        // 仅 Bangumi 身份只能在已核实的空目录新增。
        if (tmdbId == null) return null;
        boolean movie = "MOVIE".equals(binding.category());
        ReplacementItem old = movie ? unique(emby.replacementMovies(tmdbId)) : oldSeason(tmdbId, season);
        if (old == null) return null;
        Path output = path(binding.strmRootPath());
        Path root = path(binding.rootPath());
        Path media = mediaRoot(binding);
        Path folder = movie ? path(old.path()).getParent() : path(old.path());
        if (folder == null || !folder.startsWith(output) || folder.equals(output))
            throw new Conflict("旧版不在同盘目标媒体库内，禁止跨盘替换");
        Path directory = root.resolve(output.relativize(folder));
        List<ReplacementItem> items = movie ? List.of(old) : emby.replacementEpisodes(old.id(), season);
        if (items.isEmpty()) {
            archive.requireVacantSeason(root, directory, output);
            return null;
        }
        var pointers = new ArrayList<Pointer>();
        var episodes = new TreeSet<Integer>();
        var names = new HashSet<String>();
        var paths = new HashSet<String>();
        Path sourceFolder = media.resolve(output.relativize(folder));
        for (var item : items) {
            if (!folder.equals(path(item.path()).getParent()) || item.sources().isEmpty())
                throw new Conflict("旧版目录不唯一");
            boolean primary = false;
            for (String version : item.sources()) {
                String pointer = version.endsWith(".strm") ? version : item.path();
                if (!folder.equals(path(pointer).getParent()) || !paths.add(pointer))
                    throw new Conflict("旧版指针重复或跨目录");
                String source = strm.resolveOwnedMediaSourcePath(pointer);
                if (source == null) throw new IllegalStateException("旧版 STRM 指针暂不可读");
                Path file = path(source);
                if (!sourceFolder.equals(file.getParent()) || !(version.equals(source) || version.equals(pointer))
                        || !names.add(file.getFileName().toString()) || !VideoFileExtensions.isVideo(source)
                        || !sameObject(file, directory.resolve(file.getFileName())))
                    throw new Conflict("旧版指针与媒体源不一致、重复或跨盘，已停止替换");
                primary |= pointer.equals(item.path());
                pointers.add(new Pointer(item.id(), pointer, source, item.index(), item.end()));
            }
            if (!movie && !primary) throw new Conflict("版本主指针缺失");
            if (!movie) {
                long last = item.end() == null ? item.index() : item.end();
                for (long episode = item.index(); episode <= last; episode++) {
                    episodes.add((int) episode);
                }
            }

        }
        pointers.sort(Comparator.comparing(Pointer::path));
        return new Scope(old.id(), directory, pointers, names, episodes);
    }

    /** 旧版清理前还要排除残留版本和集号错配，单靠新路径都已收录无法证明这一点。 */
    void verifyVersions(ManualIngestPlanner.Input input, VersionPublication publication, LibraryOrganizationPlan plan) {
        if (input.season() != null) {
            verifySeasonVersions(input, publication, plan);
            return;
        }
        var current = locateAt(input.category(), input.tmdbId(), input.season(), plan.targetDirectory());
        var expected = new HashSet<String>();
        publication.videos(plan).forEach(video -> expected.add(path(video.path()).getFileName().toString()));
        if (current == null || !current.directory().equals(path(plan.targetDirectory())) || !expected.equals(current.names()))
            throw new IllegalStateException("版本收录清单不一致，等待重扫");
        emby.requireOrganizationIdentity(current.id(), input.tmdbId(), input.season());
    }

    /** 后台同集可按版本分行。逐条消耗冻结的精确路径。 */
    private void verifySeasonVersions(ManualIngestPlanner.Input input, VersionPublication publication,
                                      LibraryOrganizationPlan plan) {
        var binding = targets.bindingForPath(input.category(), plan.targetDirectory()).orElseThrow();
        var season = oldSeason(input.tmdbId(), input.season());
        Path directory = path(plan.targetDirectory());
        Path root = path(binding.rootPath());
        if (season == null || !directory.startsWith(root) || directory.equals(root))
            throw new Conflict("版本季度目录不明");
        Path relative = root.relativize(directory);
        Path folder = path(binding.strmRootPath()).resolve(relative);
        if (!folder.equals(path(season.path()))) throw new Conflict("版本季度目录不符");
        emby.requireOrganizationIdentity(season.id(), input.tmdbId(), input.season());
        Path media = mediaRoot(binding).resolve(relative);
        var expected = new java.util.HashMap<String, StrmDeliveryService.Video>();
        for (var video : publication.videos(plan)) {
            Path ingest = path(video.path());
            String name = ingest.getFileName().toString();
            Path source = media.resolve(name);
            if (!directory.equals(ingest.getParent()) || !VideoFileExtensions.isVideo(name)
                    || !sameObject(source, ingest) || SeasonDelivery.number(name, input.season()) != video.group()
                    || expected.put(name, video) != null) throw new Conflict("版本清单或集号不符");
        }
        for (var episode : emby.replacementEpisodes(season.id(), input.season())) {
            if (episode.end() != null && !episode.end().equals(episode.index())) throw new Conflict("版本集号范围不符");
            boolean primary = false;
            for (String version : episode.sources()) {
                Path file = path(version);
                String leaf = file.getFileName().toString();
                Path pointer = version.endsWith(".strm") ? file : folder.resolve(leaf.substring(0, leaf.lastIndexOf('.')) + ".strm");
                if (!folder.equals(pointer.getParent())) throw new Conflict("版本指针目录不符");
                String source = strm.resolveOwnedMediaSourcePath(pointer.toString());
                if (source == null || !media.equals(path(source).getParent())
                        || !(version.equals(source) || version.equals(pointer.toString()))) throw new Conflict("版本指向不符");
                var video = expected.remove(path(source).getFileName().toString());
                if (video == null || !episode.index().equals(video.group())) throw new Conflict("版本重复或集号不符");
                primary |= pointer.toString().equals(episode.path());
            }
            if (!primary) throw new Conflict("版本主指针缺失");
        }
        if (!expected.isEmpty()) throw new Conflict("版本收录清单不完整");
    }

    void verifyPublished(ManualIngestPlanner.Input input, LibraryOrganizationPlan plan) {
        var binding = targets.bindingForPath(input.category(), plan.targetDirectory()).orElseThrow();
        var current = locate(binding, input.tmdbId(), input.season());
        if (current == null || !current.directory().equals(path(plan.targetDirectory())))
            throw new IllegalStateException("新版尚未在目标目录唯一收录");
        var expected = new java.util.HashMap<String, Integer>();
        for (var entry : plan.publication().entries()) {
            if ("VIDEO".equals(entry.kind())) expected.put(entry.targetName(), entry.episode());
        }
        if (!expected.keySet().equals(current.names()))
            throw new IllegalStateException("新版正片清单与收录不一致");
        if ("MOVIE".equals(input.category())) return;
        for (var pointer : current.pointers()) {
            String name = path(pointer.source()).getFileName().toString();
            if (!pointer.episode().equals(expected.get(name))
                    || pointer.end() != null && !pointer.end().equals(pointer.episode()))
                throw new IllegalStateException("新版集号与收录不一致");
        }
    }

    private ReplacementItem oldSeason(int tmdbId, int season) {
        var seasons = new ArrayList<ReplacementItem>();
        var shows = emby.replacementSeries(tmdbId);
        var parents = shows.stream().map(ReplacementItem::id).collect(java.util.stream.Collectors.toSet());
        // Emby may merge seasons from multiple libraries sharing this exact TMDB identity.
        for (var series : shows) {
            var found = parents.size() == 1 ? emby.replacementSeasons(series.id())
                    : emby.replacementSeasons(series.id(), parents);
            for (var item : found) if (!seasons.contains(item)) seasons.add(item);
        }
        var selected = unique(seasons.stream().filter(s -> s.index() == season).toList());
        if (selected == null) return null;
        Path folder = path(selected.path());
        for (var other : seasons) {
            if (other == selected) continue;
            Path sibling = path(other.path());
            if (sibling.startsWith(folder) || folder.startsWith(sibling))
                throw new Conflict("旧季与其他季度共用目录，无法单独替换");
        }
        return selected;
    }

    private ReplacementItem unique(List<ReplacementItem> items) {
        if (items.size() > 1) throw new Conflict("同一 TMDB 身份存在多个旧版目标，无法唯一定位");
        return items.isEmpty() ? null : items.get(0);
    }

    private Path mediaRoot(CategoryBinding binding) {
        try {
            return path(json.readTree(binding.asRequestBodyJson()).path("media_dir").textValue());
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("无法读取媒体挂载配置");
        }
    }

    private boolean sameObject(Path source, Path ingest) {
        var paths = targets.organizationPaths(ingest.toString(), properties);
        return paths.fromMedia(source.toString()).equals(paths.fromIngest(ingest.toString()));
    }

    private static Path path(String value) {
        if (value == null || !value.startsWith("/") || value.contains("\\") || value.indexOf('\0') >= 0
                || !Path.of(value).normalize().toString().equals(value)) throw new Conflict("媒体路径无效，无法隔离替换范围");
        return Path.of(value);
    }

    void requireBackup(Existing existing, Map<String, ActionState> actions, String staging,
                       String category, boolean restoreMissing) {
        Path stage = path(staging);
        Path expected = stage.getParent().getParent().resolve("MediaNexus-Backup").resolve(stage.getFileName())
                .resolve(Path.of(existing.directory()).getFileName());
        if (!expected.equals(Path.of(existing.backupDirectory()))) throw new Conflict("备份不属于原任务");
        var binding = targets.bindingForPath(category, existing.directory()).orElseThrow();
        Path directory = path(existing.directory());
        Path root = path(binding.rootPath());
        if (!directory.startsWith(root) || directory.equals(root) || !root.startsWith(stage.getParent().getParent()))
            throw new Conflict("原版目录与备份盘不一致");
        Path relative = root.relativize(directory);
        Path output = path(binding.strmRootPath());
        Path media = mediaRoot(binding).resolve(relative);
        Set<String> links = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        Set<String> videos = new HashSet<>();
        for (Pointer pointer : existing.pointers()) {
            Path link = path(pointer.path());
            Path source = path(pointer.source());
            String name = source.getFileName().toString();
            if (!output.resolve(relative).equals(link.getParent()) || !pointer.path().endsWith(".strm")
                    || !links.add(pointer.path()) || !media.equals(source.getParent())
                    || pointer.source().chars().anyMatch(Character::isISOControl)
                    || !VideoFileExtensions.isVideo(name) || !videos.add(name)
                    || existing.files().getOrDefault(name, 0L) <= 0 || !sameObject(source, directory.resolve(name)))
                throw new Conflict("冻结指针与旧版正片或挂载映射不一致");
        }
        archive.requireBackup(existing, actions, output, videos, restoreMissing);
    }

    public void backup(Existing existing, Map<String, ActionState> actions, Checkpoint checkpoint) {
        archive.backup(existing, actions, checkpoint);
    }

    public void cleanup(Existing existing, Map<String, ActionState> actions, Checkpoint checkpoint) {
        archive.cleanup(existing, actions, checkpoint);
    }
}
