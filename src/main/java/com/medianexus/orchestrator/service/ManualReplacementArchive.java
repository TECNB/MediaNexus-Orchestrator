package com.medianexus.orchestrator.service;

import static com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.ActionState.DONE;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import com.medianexus.orchestrator.config.CloudDrive2Properties;
import com.medianexus.orchestrator.integration.clouddrive.CloudDrive2Files;
import com.medianexus.orchestrator.integration.clouddrive.CloudDrive2LibraryOrganizer;
import com.medianexus.orchestrator.service.ManualReplacement.Conflict;
import com.medianexus.orchestrator.service.ManualReplacement.Existing;
import com.medianexus.orchestrator.service.ManualReplacement.Pointer;
import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.ActionState;
import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.Checkpoint;
import com.medianexus.orchestrator.service.organization.RecordedFileActions;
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

    void isolate(VersionPublication publication, Map<String, ActionState> actions, Checkpoint checkpoint) {
        Existing old = publication.original();
        requireMapping(old);
        var recorded = new RecordedFileActions(actions, checkpoint);
        Path original = Path.of(old.directory());
        Path backup = Path.of(old.backupDirectory());
        if (!publication.replaced().isEmpty()) {
            prepare(backup.getParent(), recorded, "version:root");
            prepare(backup, recorded, "version:task");
            prepare(backup.resolve("file"), recorded, "version:folder");
        }
        var remaining = new TreeMap<>(old.files());
        var archived = new TreeMap<String, Long>();
        for (Pointer pointer : old.pointers()) {
            String name = Path.of(pointer.source()).getFileName().toString();
            String next = publication.migrations().get(name);
            boolean replace = publication.replaced().contains(name);
            if (!replace && next == null) continue;
            String key = "version:" + name;
            if (recorded.unregistered(key)) {
                if (!remaining.equals(manifest(original)) || replace && !archived.equals(manifest(backup))
                        || !originalMatches(pointer)) throw new Conflict("写前库存已变化");
            }
            Long size = remaining.remove(name);
            if (replace) archived.put(name, size);
            else remaining.put(next, size);
            if (actions.get(key) != DONE) recorded.execute(key, () -> {
                if (replace) files.move(cloud(original.resolve(name)), cloud(backup));
                else files.rename(cloud(original.resolve(name)), next);
            }, () -> {
                if (!remaining.equals(manifest(original)) || replace && !archived.equals(manifest(backup)))
                    throw new IllegalStateException("版本文件变更待核实，禁止重发");
            });
        }
        if (!publication.retained().equals(manifest(original))
                || !archived.isEmpty() && !archived.equals(manifest(backup))) throw new Conflict("版本隔离清单不符");
    }

    /** Restore the frozen inventory after downstream failure; retries reverse this exchange without downloading. */
    void exchange(VersionPublication publication, com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan plan,
                  boolean restore, int round, Map<String, ActionState> actions, Checkpoint checkpoint) {
        var old = publication.original();
        requireMapping(old);
        var recorded = new RecordedFileActions(actions, checkpoint);
        Path root = Path.of(old.directory()), backup = Path.of(old.backupDirectory());
        Path parked = backup.resolveSibling("incoming-" + round);
        String key = "exchange:" + round + ":" + restore + ":";
        if (restore) {
            prepare(backup.getParent(), recorded, key + "root");
            prepare(backup, recorded, key + "task");
            prepare(parked.resolve("file"), recorded, key + "incoming");
        }
        var before = new TreeMap<>(publication.retained());
        for (var e : plan.publication().entries()) if (e.targetName() != null) before.put(e.targetName(), e.bytes());
        var expected = new TreeMap<>(restore ? before : old.files());
        if (restore) transferIncoming(plan, root, parked, true, key, expected, recorded, actions);
        for (var pointer : old.pointers()) {
            String name = Path.of(pointer.source()).getFileName().toString();
            String next = publication.migrations().get(name);
            if (next == null && !publication.replaced().contains(name)) continue;
            String step = key + "old:" + name;
            if (recorded.unregistered(step) && !manifest(root).equals(expected)) throw new Conflict("回滚库存已变化");
            if (next != null) expected.remove(restore ? next : name);
            if (restore || next != null) expected.put(restore ? name : next, old.files().get(name));
            else expected.remove(name);
            if (actions.get(step) == DONE) continue;
            recorded.execute(step, () -> {
                if (next != null) files.rename(cloud(root.resolve(restore ? next : name)), restore ? name : next);
                else {
                    if (restore && !old.files().get(name).equals(manifest(backup).get(name))
                            || !restore && manifest(backup).containsKey(name)) throw new Conflict("原版备份状态异常");
                    files.move(cloud((restore ? backup : root).resolve(name)), cloud(restore ? root : backup));
                }
            }, () -> {
                if (!manifest(root).equals(expected) || next == null && (restore ? manifest(backup).containsKey(name)
                        : !old.files().get(name).equals(manifest(backup).get(name)))) throw new Conflict("原版恢复待核实");
            });
        }
        if (!restore) transferIncoming(plan, root, parked, false, key, expected, recorded, actions);
        if (!manifest(root).equals(restore ? old.files() : before)) throw new Conflict("恢复清单未通过");
        exchangePointers(publication, plan, restore, round);
    }

    private void transferIncoming(com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan plan,
                                  Path root, Path parked, boolean restore, String key, Map<String, Long> expected,
                                  RecordedFileActions recorded, Map<String, ActionState> actions) {
        for (var entry : plan.publication().entries()) {
            String name = entry.targetName();
            if (name == null) continue;
            String step = key + "new:" + name;
            if (recorded.unregistered(step) && !manifest(root).equals(expected)) throw new Conflict("新版清单已变化");
            if (restore) expected.remove(name);
            else expected.put(name, entry.bytes());
            if (actions.get(step) == DONE) continue;
            recorded.execute(step, () -> {
                if (restore ? manifest(parked).containsKey(name) : !Long.valueOf(entry.bytes()).equals(manifest(parked).get(name)))
                    throw new Conflict("新版暂存状态异常");
                files.move(cloud((restore ? root : parked).resolve(name)), cloud(restore ? parked : root));
            }, () -> {
                if (!expected.equals(manifest(root)) || (restore ? !Long.valueOf(entry.bytes()).equals(manifest(parked).get(name))
                        : manifest(parked).containsKey(name))) throw new Conflict("新版隔离待核实");
            });
        }
    }

    void cleanupVersions(VersionPublication publication, com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan plan,
                         int rounds, Map<String, ActionState> actions, Checkpoint checkpoint) {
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
        if (publication.replaced().isEmpty() && rounds == 0) return;
        Path backup = Path.of(old.backupDirectory());
        Path task = backup.getParent();
        recorded.execute("version:cleanup", () -> {
            var expected = new java.util.TreeSet<String>();
            for (int i = 0; i < rounds; i++) {
                String name = "incoming-" + i;
                expected.add(name);
                if (!manifest(task.resolve(name)).isEmpty()) throw new Conflict("重试目录仍有文件，保留备份");
            }
            if (!publication.replaced().isEmpty()) {
                expected.add(backup.getFileName().toString());
                var saved = manifest(backup);
                if (!publication.replaced().equals(saved.keySet()) || !old.files().entrySet().containsAll(saved.entrySet()))
                    throw new Conflict("原版备份清单有变化");
            }
            for (var entry : files.list(cloud(task), true))
                if (!entry.directory() || !expected.remove(entry.name())) throw new Conflict("备份目录出现清单外文件");
            if (!expected.isEmpty()) throw new Conflict("备份目录不完整");
            files.delete(List.of(cloud(task)));
        }, () -> {
            if (present(task.getParent(), task)) throw new IllegalStateException("备份清理待核查");
        });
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

    private void exchangePointers(VersionPublication publication,
                                  com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan plan,
                                  boolean restore, int round) {
        var old = publication.original();
        Path folder = pointerFolder(old);
        String task = Path.of(old.backupDirectory()).getParent().getFileName().toString();
        for (var video : publication.videos(plan)) {
            Path source = Path.of(old.pointers().get(0).source()).resolveSibling(Path.of(video.path()).getFileName());
            String name = source.getFileName().toString();
            if (video.previous() == null && publication.retained().containsKey(name)) continue;
            Path pointer = folder.resolve(name.substring(0, name.lastIndexOf('.')) + ".strm");
            if (video.previous() != null && pointer.toString().equals(video.previous().path())) continue;
            Path parked = Path.of(pointer + ".incoming-" + task + "-" + round);
            try {
                Path from = restore ? pointer : parked;
                if (Files.exists(from, NOFOLLOW_LINKS)) {
                    if (!contentMatches(from, source.toString())) throw new Conflict("新版指针身份不明");
                    Files.move(from, restore ? parked : pointer);
                }
                if (video.previous() == null) continue;
                if (!restore) retirePointer(video.previous(), task);
                else if (!originalMatches(video.previous())) {
                    requireSaved(old, video.previous());
                    Files.move(saved(old, video.previous()), Path.of(video.previous().path()));
                }
            } catch (IOException failure) { throw new IllegalStateException("指针恢复待核查", failure); }
        }
        com.medianexus.orchestrator.integration.smartstrm.SubtitleLinkService.reconcile(
                Path.of(properties.getStrmPathPrefix()), old.pointers().stream().map(Pointer::path).toList());
    }

    void backup(Existing old, Map<String, ActionState> actions, Checkpoint checkpoint) {
        requireMapping(old);
        Path original = Path.of(old.directory());
        Path backup = Path.of(old.backupDirectory());
        Path task = backup.getParent();
        var recorded = new RecordedFileActions(actions, checkpoint);
        if (recorded.unregistered(MOVE)) {
            prepare(task, recorded, "replacement:root");
            prepare(backup, recorded, "replacement:task");
            requireOriginal(old);
            requireManifest(old, original);
            if (!files.list(cloud(task), true).isEmpty()) throw new Conflict("本任务备份目录已被占用");
        }
        recorded.execute(MOVE, () -> {
            var paths = targets.organizationPaths(original.toString(), properties);
            files.move(paths.fromIngest(original.toString()), paths.fromIngest(task.toString()));
        }, () -> {
            if (present(original.getParent(), original) || !present(task, backup))
                throw new IllegalStateException("旧版目录移动结果待核实，未重发移动");
            requireManifest(old, backup);
        });
        for (int i = 0; i < old.pointers().size(); i++) {
            Pointer pointer = old.pointers().get(i);
            String key = "replacement:save:" + i;
            Path from = Path.of(pointer.path());
            Path to = saved(old, pointer);
            if (recorded.unregistered(key) && (!originalMatches(pointer) || !Files.notExists(to, NOFOLLOW_LINKS)))
                throw new IllegalStateException("旧版 STRM 已变化，保留目录备份");
            recorded.execute(key, () -> {
                try { Files.move(from, to); }
                catch (IOException failure) { throw new IllegalStateException("旧版 STRM 备份结果待核实"); }
            }, () -> {
                if (!Files.notExists(from, NOFOLLOW_LINKS)) throw new IllegalStateException("旧版 STRM 仍在，未重发备份");
                requireSaved(old, pointer);
            });
        }
    }

    private void prepare(Path child, RecordedFileActions recorded, String key) {
        Path directory = child.getParent();
        Runnable verify = () -> {
            if (!present(directory.getParent(), directory)) throw new IllegalStateException("备份父目录创建结果待核实");
        };
        if (recorded.unregistered(key) && present(directory.getParent(), directory)) recorded.confirm(key, verify);
        else recorded.execute(key, () -> organizer.prepareParent(child.toString()), verify);
    }

    /** 仅由交付验收成功的原任务调用。清理期间原路径可能已由新版占用。 */
    void cleanup(Existing old, Map<String, ActionState> actions, Checkpoint checkpoint) {
        if (actions.get(DELETE) == DONE) return;
        requireMapping(old);
        if (actions.get(MOVE) != DONE) throw new IllegalStateException("旧版目录备份未确认，不能清理");
        Path backup = Path.of(old.backupDirectory());
        Path task = backup.getParent();
        var recorded = new RecordedFileActions(actions, checkpoint);
        Runnable verify = () -> {
            if (present(task.getParent(), task)) throw new IllegalStateException("旧版目录备份清理结果待核实，未重发清理");
        };
        if (!recorded.unregistered(DELETE)) {
            recorded.confirm(DELETE, verify);
            return;
        }
        String archiveRoot = cloud(task);
        requireArchive(old, task, backup, archiveRoot);
        for (int i = 0; i < old.pointers().size(); i++) {
            if (actions.get("replacement:save:" + i) != DONE) throw new IllegalStateException("指针备份未确认，不能清理");
            if (recorded.unregistered("replacement:remove:" + i)) requireSaved(old, old.pointers().get(i));
        }
        for (int i = 0; i < old.pointers().size(); i++) {
            Path saved = saved(old, old.pointers().get(i));
            recorded.execute("replacement:remove:" + i, () -> {
                try { Files.delete(saved); }
                catch (IOException failure) { throw new IllegalStateException("旧版 STRM 备份清理结果待核实"); }
            }, () -> {
                if (!Files.notExists(saved, NOFOLLOW_LINKS)) throw new IllegalStateException("旧版指针备份仍在，未重发清理");
            });
        }
        // 本地指针逐条提交期间，其他写入可能改变备份子树。只复核本任务目录。
        requireMapping(old);
        requireArchive(old, task, backup, archiveRoot);
        recorded.execute(DELETE, () -> files.delete(List.of(archiveRoot)), verify);
    }

    private void requireArchive(Existing old, Path task, Path backup, String archiveRoot) {
        if (!archiveRoot.equals(cloud(task))) throw new Conflict("备份挂载源已变化，禁止清理");
        if (files.list(archiveRoot, true).size() != 1 || !present(task, backup))
            throw new IllegalStateException("备份目录内容已变化，停止清理");
        requireManifest(old, backup);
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
