package com.medianexus.orchestrator.service;

import static com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.ActionState.DONE;
import static com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.ActionState.SENT;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import com.medianexus.orchestrator.config.CloudDrive2Properties;
import com.medianexus.orchestrator.integration.clouddrive.CloudDrive2Files;
import com.medianexus.orchestrator.integration.clouddrive.CloudDrive2LibraryOrganizer;
import com.medianexus.orchestrator.service.ManualReplacement.Conflict;
import com.medianexus.orchestrator.service.ManualReplacement.Existing;
import com.medianexus.orchestrator.service.ManualReplacement.Pointer;
import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.ActionState;
import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.Checkpoint;
import com.medianexus.orchestrator.service.settings.targets.IngestTargetRegistry;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardOpenOption;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.springframework.stereotype.Component;

/** 备份操作按原任务留存断点。只接受双端及清单证明，不依赖移动后会变化的 CD2 文件 ID。 */
@Component
class ManualReplacementArchive {
    private static final String MOVE = "replacement:move";
    private static final String DELETE = "replacement:delete";
    private final CloudDrive2Files files;
    private final CloudDrive2LibraryOrganizer organizer;
    private final IngestTargetRegistry targets;
    private final CloudDrive2Properties properties;
    private final MovieSeriesFileRenameService names;
    private final LocalStrmDeletion strm;

    ManualReplacementArchive(CloudDrive2Files files, CloudDrive2LibraryOrganizer organizer, IngestTargetRegistry targets,
                             CloudDrive2Properties properties, MovieSeriesFileRenameService names, LocalStrmDeletion strm) {
        this.files = files;
        this.organizer = organizer;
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
        if (!remaining.stream().allMatch(name -> names.isSubtitle(name) || name.endsWith("/"))) throw new Conflict("旧目录含未匹配的文件，无法隔离替换范围");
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

    static boolean moveStarted(Map<String, ActionState> actions) {
        return actions.containsKey(MOVE);
    }

    void requireBackup(Existing old, Map<String, ActionState> actions, Path output, Set<String> videos,
                       boolean restoreMissing) {
        requireMapping(old);
        Path original = Path.of(old.directory());
        Path backup = Path.of(old.backupDirectory());
        Path task = backup.getParent();
        if (actions.get(MOVE) != DONE || actions.containsKey(DELETE) || old.files().isEmpty() || old.pointers().isEmpty()
                || present(original.getParent(), original) || files.list(cloud(task), true).size() != 1
                || !strm.strmFiles(pointerFolder(old)).isEmpty())
            throw new Conflict("旧版备份或原路径已变化，停止补移");
        if (!old.files().equals(inventory(task, backup, videos))) throw new Conflict("旧版备份清单已变化");
        var missing = new java.util.ArrayList<Pointer>();
        for (int i = 0; i < old.pointers().size(); i++) {
            Pointer pointer = old.pointers().get(i);
            if (actions.get("replacement:save:" + i) != DONE || actions.containsKey("replacement:remove:" + i)
                    || !Files.notExists(Path.of(pointer.path()), NOFOLLOW_LINKS))
                throw new Conflict("旧版 STRM 备份未确认，停止补移");
            if (Files.notExists(saved(old, pointer), NOFOLLOW_LINKS)) missing.add(pointer);
            else requireSaved(old, pointer);
        }
        if (missing.isEmpty()) return;
        // 补移许可消费前只验证，最后一轮才允许重建本任务缺失的私有备份。
        try {
            Path root = Path.of(properties.getStrmPathPrefix()).toRealPath();
            Path base = output.toRealPath();
            if (!base.startsWith(root) || !Files.isDirectory(base, NOFOLLOW_LINKS))
                throw new Conflict("旧版 STRM 根目录不可用");
            Path directory = base;
            for (Path name : output.relativize(pointerFolder(old))) {
                directory = directory.resolve(name);
                if (Files.notExists(directory, NOFOLLOW_LINKS)) {
                    if (!restoreMissing) continue;
                    Files.createDirectory(directory);
                }
                if (!Files.isDirectory(directory, NOFOLLOW_LINKS) || !directory.equals(directory.toRealPath()))
                    throw new Conflict("旧版 STRM 目录路径不安全");
            }
            if (!restoreMissing) return;
            if (!directory.equals(pointerFolder(old).toRealPath())) throw new Conflict("旧版 STRM 目录映射已变化");
            try (var stream = Files.newDirectoryStream(directory)) {
                if (!(stream instanceof SecureDirectoryStream<Path> folder)) throw new Conflict("无法安全创建私有指针备份");
                for (Pointer pointer : missing) {
                    Path target = saved(old, pointer);
                    if (!Files.notExists(Path.of(pointer.path()), NOFOLLOW_LINKS)
                            || !Files.notExists(target, NOFOLLOW_LINKS)) throw new Conflict("旧版指针路径已被占用");
                    var body = ByteBuffer.wrap(pointer.source().getBytes(StandardCharsets.UTF_8));
                    if (body.remaining() > 16384) throw new Conflict("旧版 STRM 内容超出限制");
                    try (var channel = folder.newByteChannel(target.getFileName(),
                            Set.of(StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW, NOFOLLOW_LINKS))) {
                        while (body.hasRemaining()) channel.write(body);
                    }
                }
            }
            requireBackup(old, actions, output, videos, false);
            for (Pointer pointer : old.pointers()) requireSaved(old, pointer);
        } catch (IOException failure) {
            throw new Conflict("旧版私有指针备份重建未确认，停止补移");
        }
    }

    void backup(Existing old, Map<String, ActionState> actions, Checkpoint checkpoint) {
        requireMapping(old);
        Path original = Path.of(old.directory());
        Path backup = Path.of(old.backupDirectory());
        Path task = backup.getParent();
        if (!actions.containsKey(MOVE)) {
            prepare(task, actions, checkpoint, "replacement:root");
            prepare(backup, actions, checkpoint, "replacement:task");
            requireOriginal(old);
            requireManifest(old, original);
            if (!files.list(cloud(task), true).isEmpty()) throw new Conflict("本任务备份目录已被占用");
            organizer.requireRecoveryWritersQuiet();
            var paths = targets.organizationPaths(original.toString(), properties);
            String destination = paths.fromIngest(task.toString());
            checkpoint.save(MOVE, SENT);
            files.move(paths.fromIngest(original.toString()), destination);
        }
        if (present(original.getParent(), original) || !present(task, backup))
            throw new IllegalStateException("旧版目录移动结果待核实，未重发移动");
        requireManifest(old, backup);
        if (actions.get(MOVE) != DONE) checkpoint.save(MOVE, DONE);
        for (int i = 0; i < old.pointers().size(); i++) {
            Pointer pointer = old.pointers().get(i);
            String key = "replacement:save:" + i;
            Path from = Path.of(pointer.path());
            Path to = saved(old, pointer);
            if (!actions.containsKey(key)) {
                if (!originalMatches(pointer) || !Files.notExists(to, NOFOLLOW_LINKS))
                    throw new IllegalStateException("旧版 STRM 已变化，保留目录备份");
                checkpoint.save(key, SENT);
                try { Files.move(from, to); }
                catch (IOException failure) { throw new IllegalStateException("旧版 STRM 备份结果待核实"); }
            }
            if (!Files.notExists(from, NOFOLLOW_LINKS)) throw new IllegalStateException("旧版 STRM 仍在，未重发备份");
            requireSaved(old, pointer);
            if (actions.get(key) != DONE) checkpoint.save(key, DONE);
        }
    }

    private void prepare(Path child, Map<String, ActionState> actions, Checkpoint checkpoint, String key) {
        Path directory = child.getParent();
        if (!actions.containsKey(key) && !present(directory.getParent(), directory)) {
            checkpoint.save(key, SENT);
            organizer.prepareParent(child.toString());
        }
        if (!present(directory.getParent(), directory)) throw new IllegalStateException("备份父目录创建结果待核实");
        if (actions.get(key) != DONE) checkpoint.save(key, DONE);
    }

    /** 仅由交付验收成功的原任务调用。清理期间原路径可能已由新版占用。 */
    void cleanup(Existing old, Map<String, ActionState> actions, Checkpoint checkpoint) {
        if (actions.get(DELETE) == DONE) return;
        requireMapping(old);
        if (actions.get(MOVE) != DONE) throw new IllegalStateException("旧版目录备份未确认，不能清理");
        Path backup = Path.of(old.backupDirectory());
        Path task = backup.getParent();
        if (!actions.containsKey(DELETE)) {
            String archiveRoot = cloud(task);
            if (files.list(archiveRoot, true).size() != 1 || !present(task, backup))
                throw new IllegalStateException("备份目录内容已变化，停止清理");
            requireManifest(old, backup);
            for (int i = 0; i < old.pointers().size(); i++) {
                if (actions.get("replacement:save:" + i) != DONE) throw new IllegalStateException("指针备份未确认，不能清理");
                if (!actions.containsKey("replacement:remove:" + i)) requireSaved(old, old.pointers().get(i));
            }
            for (int i = 0; i < old.pointers().size(); i++) {
                String key = "replacement:remove:" + i;
                Path saved = saved(old, old.pointers().get(i));
                if (!actions.containsKey(key)) {
                    checkpoint.save(key, SENT);
                    try { Files.delete(saved); }
                    catch (IOException failure) { throw new IllegalStateException("旧版 STRM 备份清理结果待核实"); }
                }
                if (!Files.notExists(saved, NOFOLLOW_LINKS)) throw new IllegalStateException("旧版指针备份仍在，未重发清理");
                if (actions.get(key) != DONE) checkpoint.save(key, DONE);
            }
            organizer.requireRecoveryWritersQuiet();
            if (!archiveRoot.equals(cloud(task))) throw new Conflict("备份挂载源已变化，禁止清理");
            checkpoint.save(DELETE, SENT);
            files.delete(List.of(archiveRoot));
        }
        if (present(task.getParent(), task)) throw new IllegalStateException("旧版目录备份清理结果待核实，未重发清理");
        checkpoint.save(DELETE, DONE);
    }

    private void requireMapping(Existing old) {
        if (!targets.matchesOrganizationNamespaceProof(old.namespaceProof())) throw new IllegalStateException("媒体盘映射已改变，保留现场");
    }

    private void requireManifest(Existing old, Path directory) {
        if (!old.files().equals(manifest(directory))) throw new IllegalStateException("旧版目录清单已变化，保留现场");
    }

    private static Path pointerFolder(Existing old) {
        return Path.of(old.pointers().get(0).path()).getParent();
    }

    private static Path saved(Existing old, Pointer pointer) {
        return Path.of(pointer.path() + ".bak-" + Path.of(old.backupDirectory()).getParent().getFileName());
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
