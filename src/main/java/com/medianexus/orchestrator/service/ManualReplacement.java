package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.config.CloudDrive2Properties;
import com.medianexus.orchestrator.integration.emby.EmbyClient;
import com.medianexus.orchestrator.integration.emby.EmbyClient.ReplacementItem;
import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.ActionState;
import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.Checkpoint;
import com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan;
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

    private final EmbyClient emby;
    private final IngestTargetRegistry targets;
    private final CloudDrive2Properties properties;
    private final ObjectMapper json;
    private final OrganizationMediaReadability readability;
    private final LocalStrmDeletion strm;
    private final ManualReplacementArchive archive;

    public ManualReplacement(EmbyClient emby, IngestTargetRegistry targets, CloudDrive2Properties properties,
                             ObjectMapper json, OrganizationMediaReadability readability, LocalStrmDeletion strm,
                             ManualReplacementArchive archive) {
        this.emby = emby;
        this.targets = targets;
        this.properties = properties;
        this.json = json;
        this.readability = readability;
        this.strm = strm;
        this.archive = archive;
    }

    public Existing inspect(String category, Integer tmdbId, Integer season, LibraryOrganizationPlan plan) {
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
            if (!cloudSource(mounted).equals(archive.cloud(source))) throw new Conflict("新正片挂载与暂存盘不一致");
            try {
                readability.requireReadable(mounted.toString(), entry.bytes());
            } catch (IllegalStateException unavailable) {
                throw new IllegalStateException("暂存正片挂载尚未读对，请稍后核查");
            }
            videos++;
        }
        if (videos == 0) throw new Conflict("新资源没有可核验的正片");

        // 仅 Bangumi ID 的动漫由受理入口检查在库状态，此处只允许空位新增。
        ReplacementItem old = null;
        if (tmdbId != null) old = movie ? unique(emby.replacementMovies(tmdbId)) : oldSeason(tmdbId, season);
        if (old == null) {
            archive.requireVacant(root, target, output);
            return null;
        }
        Path folder = movie ? path(old.path()).getParent() : path(old.path());
        if (folder == null || !folder.startsWith(output) || folder.equals(output))
            throw new Conflict("旧版不在同盘目标媒体库内，禁止跨盘替换");
        Path directory = root.resolve(output.relativize(folder));
        if (!directory.equals(target)) {
            if (target.startsWith(directory) || directory.startsWith(target)) throw new Conflict("新旧目录重叠，无法隔离旧版");
            archive.requireVacant(root, target, output);
        }
        List<ReplacementItem> items = movie ? List.of(old) : emby.replacementEpisodes(old.id(), season);
        if (items.isEmpty()) throw new Conflict("旧季没有可核验的正片，无法确认替换范围");
        var pointers = new ArrayList<Pointer>();
        var missing = new TreeSet<Integer>();
        var names = new HashSet<String>();
        var paths = new HashSet<String>();
        Path sourceFolder = media.resolve(output.relativize(folder));
        for (var item : items) {
            if (!folder.equals(path(item.path()).getParent()) || !paths.add(item.path()) || item.sources().size() != 1)
                throw new Conflict("旧版存在多个版本、重复指针或目录不唯一");
            String source = strm.resolveOwnedMediaSourcePath(item.path());
            if (source == null) throw new IllegalStateException("旧版 STRM 指针暂不可读");
            Path file = path(source);
            String version = item.sources().get(0);
            if (!sourceFolder.equals(file.getParent()) || !(version.equals(source) || version.equals(item.path()))
                    || !names.add(file.getFileName().toString()) || !VideoFileExtensions.isVideo(source)
                    || !cloudSource(file).equals(archive.cloud(directory.resolve(file.getFileName()))))
                throw new Conflict("旧版指针与媒体源不一致、重复或跨盘，已停止替换");
            if (!movie) {
                long last = item.end() == null ? item.index() : item.end();
                for (long episode = item.index(); episode <= last; episode++) {
                    if (!missing.add((int) episode)) throw new Conflict("旧季集号重复，无法唯一定位旧版");
                }
            }
            pointers.add(new Pointer(item.id(), item.path(), source, item.index(), item.end()));
        }
        missing.removeAll(episodes);
        pointers.sort(Comparator.comparing(Pointer::path));
        Path backup = stage.getParent().getParent().resolve("MediaNexus-Backup").resolve(stage.getFileName())
                .resolve(directory.getFileName());
        var files = archive.inventory(root, directory, names);
        Existing existing = new Existing(old.id(), directory.toString(), backup.toString(), proof, files, pointers,
                List.copyOf(missing));
        archive.requireOriginal(existing);
        return existing;
    }

    private ReplacementItem oldSeason(int tmdbId, int season) {
        var seasons = new ArrayList<ReplacementItem>();
        for (var series : emby.replacementSeries(tmdbId)) seasons.addAll(emby.replacementSeasons(series.id()));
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

    private String cloudSource(Path source) {
        return targets.toCloudDriveMediaPath(source.toString(), properties.getMediaSourcePathPrefix(), properties.getCloudDrivePathPrefix());
    }

    private static Path path(String value) {
        if (value == null || !value.startsWith("/") || value.contains("\\") || value.indexOf('\0') >= 0
                || !Path.of(value).normalize().toString().equals(value)) throw new Conflict("媒体路径无效，无法隔离替换范围");
        return Path.of(value);
    }

    public void backup(Existing existing, Map<String, ActionState> actions, Checkpoint checkpoint) {
        archive.backup(existing, actions, checkpoint);
    }

    public void cleanup(Existing existing, Map<String, ActionState> actions, Checkpoint checkpoint) {
        archive.cleanup(existing, actions, checkpoint);
    }
}
