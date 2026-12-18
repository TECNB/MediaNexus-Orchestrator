package com.medianexus.orchestrator.service;

import static com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.ActionState.DONE;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import com.medianexus.orchestrator.config.CloudDrive2Properties;
import com.medianexus.orchestrator.integration.clouddrive.CloudDrive2Files;
import com.medianexus.orchestrator.service.ManualReplacement.Conflict;
import com.medianexus.orchestrator.service.ManualReplacement.Existing;
import com.medianexus.orchestrator.service.ManualReplacement.Pointer;
import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.ActionState;
import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.Checkpoint;
import com.medianexus.orchestrator.service.organization.RecordedFileActions;
import com.medianexus.orchestrator.service.settings.targets.IngestTargetRegistry;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.springframework.stereotype.Component;

/** 库存与旧名迁移。仅按任务清理已核实的旧 STRM。 */
@Component
class ManualReplacementArchive {
    private final CloudDrive2Files files;
    private final IngestTargetRegistry targets;
    private final CloudDrive2Properties properties;
    private final MovieSeriesFileRenameService names;
    private final LocalStrmDeletion strm;

    ManualReplacementArchive(CloudDrive2Files files, IngestTargetRegistry targets,
                             CloudDrive2Properties properties, MovieSeriesFileRenameService names, LocalStrmDeletion strm) {
        this.files = files;
        this.targets = targets;
        this.properties = properties;
        this.names = names;
        this.strm = strm;
    }

    String cloud(Path path) {
        return targets.organizationPaths(path.toString(), properties).fromIngest(path.toString());
    }

    void requireVacant(Path root, Path directory, Path output) {
        Path pointers = output.resolve(root.relativize(directory));
        if (present(root, directory) || !strm.strmFiles(pointers).isEmpty())
            throw new Conflict("发布目录或 STRM 已被占用，不能作为新增或覆盖其他版本");
    }

    void requireVacantSeason(Path root, Path directory, Path output) {
        if (!strm.strmFiles(output.resolve(root.relativize(directory))).isEmpty()
                || present(root, directory) && !files.list(cloud(directory), true).isEmpty())
            throw new Conflict("发布目录或 STRM 已被占用，不能作为新增或覆盖其他版本");
    }

    private boolean present(Path root, Path directory) {
        Path parent = root;
        for (Path part : root.relativize(directory)) {
            Path child = parent.resolve(part);
            var matches = files.list(cloud(parent), true).stream()
                    .filter(f -> part.toString().equalsIgnoreCase(f.name())).toList();
            if (matches.isEmpty()) return false;
            if (matches.size() != 1 || !matches.get(0).directory() || !part.toString().equals(matches.get(0).name())
                    || !cloud(child).equals(matches.get(0).fullPath()))
                throw new Conflict("CD2 目录路径存在重名或类型冲突");
            parent = child;
        }
        return true;
    }

    int recordedEpisode(String name, int season) {
        return names.episodeNumber(name, season).orElseThrow(() -> new Conflict("历史正片集号不明，停止替换"));
    }

    Map<String, Long> inventory(Path root, Path directory, Set<String> videos) {
        if (!present(root, directory)) throw new IllegalStateException("CD2 暂未看到旧版目录");
        Map<String, Long> manifest = manifest(directory);
        Set<String> remaining = new HashSet<>(manifest.keySet());
        if (!remaining.containsAll(videos)) throw new IllegalStateException("旧版指针对应的 CD2 正片清单不完整");
        remaining.removeAll(videos);
        if (!remaining.stream().allMatch(name -> names.isSubtitle(name) || name.matches("(?i).+[.](nfo|png|jpe?g|webp)") || name.endsWith("/"))) throw new Conflict("旧目录含未匹配的文件，无法隔离替换范围");
        return manifest;
    }

    private Map<String, Long> manifest(Path directory) {
        String folder = cloud(directory);
        var manifest = new TreeMap<String, Long>(String.CASE_INSENSITIVE_ORDER);
        var seen = new java.util.TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
        for (var f : files.list(folder, true)) {
            if (f.name() == null || f.name().isBlank() || !seen.add(f.name()) || f.name().contains("/") || f.name().contains("\\")
                    || f.name().equals(".") || f.name().equals("..") || !(folder + "/" + f.name()).equals(f.fullPath()))
                throw new Conflict("旧版目录路径异常，无法确认整目录范围");
            // Legacy downloads may leave an empty release folder. Freeze it and recheck it before cleanup.
            if (f.directory()) {
                if (!files.list(f.fullPath(), true).isEmpty())
                    throw new Conflict("旧版目录包含非空子目录，停止替换");
                manifest.put(f.name() + "/", 0L);
            } else {
                if (f.size() <= 0) throw new Conflict("旧版文件大小不明，无法确认整目录范围");
                manifest.put(f.name(), f.size());
            }
        }
        return Map.copyOf(manifest);
    }

    void requireOriginal(Existing old) {
        Path folder = pointerFolder(old);
        Set<String> expected = new HashSet<>();
        for (Pointer pointer : old.pointers()) {
            expected.add(pointer.path());
            if (!originalMatches(pointer) || !Files.notExists(saved(old, pointer), NOFOLLOW_LINKS))
                throw new Conflict("旧版 STRM 已变化或已有备份，停止替换");
        }
        if (!expected.equals(new HashSet<>(strm.strmFiles(folder)))) throw new Conflict("旧版目录还有其他 STRM 指针，无法隔离替换");
    }

    void migrate(VersionPublication publication, Map<String, ActionState> actions, Checkpoint checkpoint) {
        if (!publication.replaced().isEmpty()) throw new Conflict("不能在替换时迁移旁版");
        Existing old = publication.original();
        requireMapping(old);
        var recorded = new RecordedFileActions(actions, checkpoint);
        Path original = Path.of(old.directory());
        var remaining = new TreeMap<>(old.files());
        for (Pointer pointer : old.pointers()) {
            String name = Path.of(pointer.source()).getFileName().toString();
            String next = publication.migrations().get(name);
            if (next == null) continue;
            String key = "version:" + name;
            var before = Map.copyOf(remaining);
            remaining.put(next, remaining.remove(name));
            if (actions.get(key) == DONE) continue;
            recorded.execute(key, () -> {
                if (!before.equals(manifest(original)) || !originalMatches(pointer)) throw new Conflict("写前库存已变化");
                var part = publication.prior().stream().filter(p -> name.equals(p.path())).findFirst().orElseThrow();
                if (files.list(cloud(original), true).stream().noneMatch(f -> name.equals(f.name())
                        && part.identity().equals(f.identity()) && part.bytes() == f.size() && !f.directory()))
                    throw new Conflict("旧版文件身份变化，禁止改名");
                files.rename(cloud(original.resolve(name)), next);
            }, () -> {
                if (!remaining.equals(manifest(original))) throw new IllegalStateException("版本改名待核实，禁止重发");
            });
        }
        if (!publication.retained().equals(manifest(original))) throw new Conflict("版本迁移清单不符");
    }

    void cleanupVersions(VersionPublication publication, com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan plan,
                         Map<String, ActionState> actions, Checkpoint checkpoint) {
        var old = publication.original();
        requireMapping(old);
        var recorded = new RecordedFileActions(actions, checkpoint);
        var names = new HashSet<String>();
        for (var video : publication.videos(plan)) {
            String leaf = Path.of(video.path()).getFileName().toString();
            names.add(leaf.substring(0, leaf.lastIndexOf('.')) + ".strm");
        }
        for (var video : publication.videos(plan)) {
            Pointer pointer = video.previous();
            if (pointer == null || names.contains(Path.of(pointer.path()).getFileName().toString())) continue;
            Path backup = saved(old, pointer);
            recorded.execute("version:remove:" + backup.getFileName(), () -> {
                requireSaved(old, pointer);
                try { Files.delete(backup); }
                catch (IOException e) { throw new IllegalStateException("旧指针备份清理待核查", e); }
            }, () -> {
                if (!Files.notExists(backup, NOFOLLOW_LINKS)) throw new Conflict("旧指针备份仍在");
            });
        }
        // 仅移除任务自己的旧 STRM 指针。历史云端备份保留原现场。
    }

    void retirePointer(Pointer pointer, String task) {
        Path from = Path.of(pointer.path());
        Path to = Path.of(pointer.path() + ".bak-" + task);
        if (Files.notExists(from, NOFOLLOW_LINKS) && contentMatches(to, pointer.source())) return;
        if (!originalMatches(pointer)) throw new Conflict("原指针已变化");
        try { Files.move(from, to); }
        catch (IOException e) { throw new IllegalStateException("旧指针隔离待核查", e); }
        if (!contentMatches(to, pointer.source())) throw new Conflict("指针备份未核实");
    }

    private void requireMapping(Existing old) {
        if (!targets.matchesOrganizationNamespaceProof(old.namespaceProof())) throw new IllegalStateException("媒体盘映射已改变，保留现场");
    }

    private static Path pointerFolder(Existing old) {
        return Path.of(old.pointers().get(0).path()).getParent();
    }

    private static Path saved(Existing old, Pointer pointer) {
        return Path.of(pointer.path() + ".bak-" + Path.of(old.pointerScope()).getParent().getFileName());
    }

    private boolean originalMatches(Pointer pointer) {
        return pointer.source().equals(strm.resolveOwnedMediaSourcePath(pointer.path()))
                && contentMatches(Path.of(pointer.path()), pointer.source());
    }

    private void requireSaved(Existing old, Pointer pointer) {
        if (!contentMatches(saved(old, pointer), pointer.source())) throw new IllegalStateException("旧版 STRM 备份内容与确认时不符");
    }

    private boolean contentMatches(Path backup, String source) {
        try {
            if (!Files.isRegularFile(backup, NOFOLLOW_LINKS)
                    || !backup.toRealPath().startsWith(Path.of(properties.getStrmPathPrefix()).toRealPath()))
                return false;
            try (var input = Files.newInputStream(backup, NOFOLLOW_LINKS)) {
                byte[] body = input.readNBytes(16385);
                return body.length <= 16384 && source.equals(new String(body, StandardCharsets.UTF_8).strip());
            }
        } catch (IOException unavailable) { throw new IllegalStateException("旧版 STRM 暂不可读"); }
    }
}
