package com.medianexus.orchestrator.integration.clouddrive;

import static com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.fileName;
import static com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.join;
import static com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.normalizePath;
import static com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.parentPath;

import com.medianexus.orchestrator.config.CloudDrive2Properties;
import com.medianexus.orchestrator.integration.openlist.OpenListClient;
import com.medianexus.orchestrator.integration.openlist.OpenListFileInfo;
import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.ActionState;
import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.Checkpoint;
import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.FileEvidence;
import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.Snapshot;
import com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan;
import com.medianexus.orchestrator.service.settings.targets.IngestTargetRegistry;
import io.grpc.Status;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;

/** 仅操作同盘专属暂存区。CD2 的 ID 随路径改变，恢复依据是已冻结的完整清单和已提交的写入意图。 */
final class CloudDrive2Publication {
    static final String PROVIDER = "CD2_STAGED";
    private static final int MAX_TREE_ENTRIES = 20_000;
    private static final int MAX_TREE_DEPTH = 64;
    static final long DIRECTORY = -1;
    private String lastDifference;
    private final CloudDrive2FileOperations files;
    private final CloudDrive2Properties properties;
    private final IngestTargetRegistry registry;
    private final OpenListClient accounts;
    private final IngestTargetRegistry.OrganizationPaths paths;

    CloudDrive2Publication(CloudDrive2FileOperations files, CloudDrive2Properties properties,
                           IngestTargetRegistry registry, OpenListClient accounts,
                           IngestTargetRegistry.OrganizationPaths paths) {
        this.files = files;
        this.properties = properties;
        this.registry = registry;
        this.accounts = accounts;
        this.paths = paths;
    }

    void prepareStaging(String staging) {
        requireStaging(staging);
        ensureDirectory(staging);
        if (!list(staging).isEmpty()) throw blocked("任务暂存目录非空");
    }

    void prepareParent(String target) {
        requirePath(target);
        if (paths.fromIngest(target).equals(paths.root())) throw blocked("不能发布到挂载根");
        ensureDirectory(parentPath(target));
    }

    private void ensureDirectory(String directory) {
        String prefix = paths.root();
        String path = paths.fromIngest(directory);
        String current = prefix;
        for (String name : path.substring(prefix.length()).split("/")) {
            if (name.isEmpty()) continue;
            String parent = current;
            current = join(parent, name);
            if (directoryPresent(parent, name)) continue;
            await(() -> {
                files.requireWritersQuiet();
                return Boolean.TRUE;
            }, "创建目录前传输队列繁忙，未发起下载");
            if (directoryPresent(parent, name)) continue;
            writeAndConfirm(() -> files.createFolder(parent, name), () -> directoryPresent(parent, name));
        }
    }

    List<OpenListFileInfo> readStaging(String staging) {
        requireStaging(staging);
        // 下载刚完成时可能只能看到部分子目录。连续两次定向强刷一致后才交给识别器。
        var previous = new LinkedHashMap<String, Long>();
        return await(() -> {
            Tree tree = readTree(staging);
            if (!tree.manifest().equals(previous)) {
                previous.clear();
                previous.putAll(tree.manifest());
                return null;
            }
            List<OpenListFileInfo> found = new ArrayList<>();
            tree.manifest().forEach((path, size) -> {
                if (size != DIRECTORY) found.add(new OpenListFileInfo(fileName(path), size, false, parentPath(path)));
            });
            return found.isEmpty() ? null : List.copyOf(found);
        }, "CD2 暂存文件清单尚未稳定");
    }

    Snapshot capture(LibraryOrganizationPlan plan) {
        return capture(plan, Map.of());
    }

    Snapshot capture(LibraryOrganizationPlan plan, Map<String, Long> retained) {
        files.requireWritersQuiet();
        String proof = registry.organizationNamespaceProof();
        String stage = plan.publication().stagingDirectory();
        String account = accountProof(stage, plan.targetDirectory());
        List<FileEvidence> evidence = evidence(plan);
        var expected = new LinkedHashMap<String, Long>();
        plan.publication().entries().forEach(entry -> expected.put(entry.sourcePath(), entry.bytes()));
        Tree source = await(() -> {
            Tree tree = readTree(stage);
            for (var item : tree.manifest().entrySet()) {
                if (item.getValue() != DIRECTORY && !expected.containsKey(item.getKey()))
                    throw blocked("暂存区有计划外文件");
            }
            return tree.manifest().entrySet().containsAll(expected.entrySet()) ? tree : null;
        }, "CD2 暂存源文件或大小与计划不符");
        String destination = paths.fromIngest(plan.targetDirectory());
        // Only an already empty season may reuse the directory. matches() checks the entire tree before each wave.
        boolean emptySeason = retained.isEmpty() && plan.publication().entries().stream()
                .anyMatch(entry -> "VIDEO".equals(entry.kind()) && entry.episode() != null)
                && directoryPresent(parentPath(destination), fileName(destination));
        Snapshot snapshot = new Snapshot(plan, proof, mappings(plan, evidence), evidence, PROVIDER,
                source.directoryIds(), account, retained, emptySeason, emptySeason);
        var layout = new CloudDrive2PublicationSteps(snapshot, files);
        if (!layout.initial().entrySet().containsAll(source.manifest().entrySet()) || !matches(layout, layout.initial()))
            throw blocked("源清单变化或发布目标已存在");
        return snapshot;
    }

    void resume(Snapshot snapshot, Map<String, ActionState> actions, Checkpoint checkpoint) {
        var layout = validated(snapshot);
        files.requireWritersQuiet();
        var expected = new LinkedHashMap<>(layout.initial());
        int next = replay(layout, actions, expected);
        if (next < layout.steps().size() && actions.get(layout.steps().get(next).key()) == ActionState.SENT) {
            var pending = layout.steps().get(next++);
            pending.apply(expected);
            awaitManifest(layout, expected);
            checkpoint.save(pending.key(), ActionState.DONE);
        } else {
            awaitManifest(layout, expected);
        }
        for (int i = next; i < layout.steps().size(); i++) {
            var step = layout.steps().get(i);
            requireMapping(snapshot);
            await(() -> {
                files.requireWritersQuiet();
                return Boolean.TRUE;
            }, "传输队列尚未结清，稍后可从原断点继续");
            if (step.affectsTree()) awaitManifest(layout, expected);
            checkpoint.save(step.key(), ActionState.SENT);
            // 落库期间可能有迟到文件。整棵目录写入前必须重新确认归属，不能把它们一并删除或发布。
            if (step.affectsTree() && !matches(layout, expected)) throw blocked("写入前目录清单已改变，保留现场 · " + lastDifference);
            step.apply(expected);
            writeAndConfirm(step.write(), () -> matches(layout, expected));
            checkpoint.save(step.key(), ActionState.DONE);
        }
    }

    private int replay(CloudDrive2PublicationSteps layout, Map<String, ActionState> actions, Map<String, Long> expected) {
        int next = 0;
        for (var step : layout.steps()) {
            if (actions.get(step.key()) != ActionState.DONE) break;
            step.apply(expected);
            next++;
        }
        // 只有一个未落定的波次可以位于已完成前缀之后，不能跳过后面的 SENT 先写前面的步骤。
        for (int i = next + 1; i < layout.steps().size(); i++) {
            if (actions.containsKey(layout.steps().get(i).key())) throw blocked("整理断点顺序冲突");
        }
        for (String key : actions.keySet()) {
            if ((key.startsWith(PROVIDER + ":") || actions.get(key) == ActionState.SENT)
                    && layout.steps().stream().noneMatch(step -> step.key().equals(key)))
                throw blocked("整理断点与计划不符");
        }
        return next;
    }

    String inspect(Snapshot snapshot, Map<String, ActionState> actions) {
        var layout = validated(snapshot);
        var expected = new LinkedHashMap<>(layout.initial());
        int next = replay(layout, actions, expected);
        String step = "最终验收";
        if (next < layout.steps().size()) {
            var pending = layout.steps().get(next);
            step = pending.operation();
            if (actions.get(pending.key()) == ActionState.SENT) {
                pending.apply(expected);
                step += "（已发送，只核实结果）";
            }
        }
        String delta = difference(layout, expected);
        if (delta != null) return step + " · " + delta;
        files.requireWritersQuiet();
        return step + " · 源与目标清单吻合，已核对 " + snapshot.files().size() + " 个文件，未执行写入";
    }

    void verifyFiles(Snapshot snapshot) {
        var layout = validated(snapshot);
        if (!matches(layout, layout.complete())) throw blocked("CD2 最终清单不符 · " + lastDifference);
    }

    /** DAV 新建或更名后可能持有过期的父目录视图。仅重读已登记根下的祖先，不重放写操作。 */
    private List<CloudDrive2FileEntry> refreshedList(String mapped) {
        try {
            return files.list(mapped, true);
        } catch (CloudDrive2ClientException stale) {
            String root = paths.root();
            if (!Set.of(Status.Code.INTERNAL, Status.Code.NOT_FOUND, Status.Code.UNKNOWN).contains(stale.getStatusCode())
                    || !mapped.startsWith(root + "/")) throw stale;
            String parent = root;
            for (String name : mapped.substring(root.length() + 1).split("/")) {
                if (!present(files.list(parent, true), parent, name)) throw stale;
                parent = join(parent, name);
            }
            return files.list(mapped, true);
        }
    }

    private CloudDrive2PublicationSteps validated(Snapshot snapshot) {
        if (!PROVIDER.equals(snapshot.provider()) || snapshot.plan().publication() == null
                || !evidence(snapshot.plan()).equals(snapshot.files())) throw blocked("发布快照不符");
        requireMapping(snapshot);
        return new CloudDrive2PublicationSteps(snapshot, files);
    }

    private void requireMapping(Snapshot snapshot) {
        var plan = snapshot.plan();
        if (!paths.equals(registry.organizationPaths(plan.targetDirectory(), properties))
                || !registry.matchesOrganizationNamespaceProof(snapshot.namespaceProof())
                || !accountProof(plan.publication().stagingDirectory(), plan.targetDirectory()).equals(snapshot.accountProof())
                || !mappings(plan, snapshot.files()).equals(snapshot.cloudPaths())) throw blocked("发布账号或路径映射已改变");
    }

    private List<FileEvidence> evidence(LibraryOrganizationPlan plan) {
        String stage = plan.publication().stagingDirectory();
        var ordinals = new HashSet<Integer>();
        var sources = new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
        var targets = new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
        List<FileEvidence> result = new ArrayList<>();
        boolean video = false;
        for (var entry : plan.publication().entries()) {
            String path = entry.sourcePath();
            requirePath(path);
            if (!path.startsWith(stage + "/") || !ordinals.add(entry.ordinal()) || !sources.add(path)
                    || entry.bytes() < 0) throw blocked("源文件越界、重复或大小未知");
            if (("DISCARD".equals(entry.kind()) || "RETAIN".equals(entry.kind())) && entry.targetName() == null) continue;
            if (!("VIDEO".equals(entry.kind()) || "SUBTITLE".equals(entry.kind())) || entry.bytes() == 0)
                throw blocked("有未判明或不完整的文件");
            String name = entry.targetName();
            requireName(name);
            if (!targets.add(name)) throw blocked("目标文件重名");
            video |= "VIDEO".equals(entry.kind());
            result.add(new FileEvidence(path, join(parentPath(path), name), join(plan.targetDirectory(), name),
                    null, null, entry.bytes()));
        }
        if (!video || !Set.copyOf(targets).equals(plan.expectedTargetNames()) || !plan.renames().isEmpty()
                || !plan.moves().isEmpty() || !plan.deletions().isEmpty()) throw blocked("发布计划缺少正片或清单不一致");
        return result;
    }

    private String accountProof(String stage, String target) {
        requireStaging(stage);
        requirePath(target);
        String stagingRoot = parentPath(stage) + "/";
        if (paths.fromIngest(target).equals(paths.root())
                || (target + "/").regionMatches(true, 0, stagingRoot, 0, stagingRoot.length()))
            throw blocked("发布目标跨盘或与暂存区重叠");
        var source = accounts.offlineDirectoryForPath(stage);
        var destination = accounts.offlineDirectoryForPath(target);
        if (source.account().isBlank() || source.account().equals("unknown") || source.rootId().isBlank()
                || !source.account().equals(destination.account()) || !source.rootId().equals(destination.rootId()))
            throw blocked("无法确认同盘账号");
        return source.account() + ":" + source.rootId();
    }

    private Map<String, String> mappings(LibraryOrganizationPlan plan, List<FileEvidence> evidence) {
        String stage = plan.publication().stagingDirectory();
        String target = plan.targetDirectory();
        String sourceRoot = paths.fromIngest(stage);
        String targetRoot = paths.fromIngest(target);
        var mapped = new LinkedHashMap<String, String>();
        mapped.put(stage, sourceRoot);
        mapped.put(target, targetRoot);
        plan.publication().entries().forEach(entry -> mapped.put(entry.sourcePath(), sourceRoot + entry.sourcePath().substring(stage.length())));
        for (var file : evidence) {
            mapped.put(file.renamedPath(), sourceRoot + file.renamedPath().substring(stage.length()));
            mapped.put(file.finalPath(), targetRoot + file.finalPath().substring(target.length()));
        }
        return mapped;
    }

    private void awaitManifest(CloudDrive2PublicationSteps layout, Map<String, Long> expected) {
        await(() -> matches(layout, expected) ? Boolean.TRUE : null, "CD2 写入结果未结清或清单不符，禁止重发");
    }

    private boolean matches(CloudDrive2PublicationSteps layout, Map<String, Long> expected) {
        lastDifference = difference(layout, expected);
        return lastDifference == null;
    }

    private String difference(CloudDrive2PublicationSteps layout, Map<String, Long> expected) {
        for (String path : layout.roots()) {
            String mapped = paths.fromIngest(path);
            if (directoryPresent(parentPath(mapped), fileName(mapped)) != expected.containsKey(path))
                return (expected.containsKey(path) ? "缺少目录 " : "目录已占用 ") + leaf(path);
            if (!expected.containsKey(path)) continue;
            var actual = readTree(path).manifest();
            for (var entry : actual.entrySet()) {
                Long planned = expected.get(entry.getKey());
                if (planned == null) return "计划外的文件或目录 " + leaf(entry.getKey());
                if (!planned.equals(entry.getValue())) return leaf(entry.getKey()) + " 大小或类型不符，计划 "
                        + planned + "，实际 " + entry.getValue();
            }
            for (String name : expected.keySet()) {
                if (name.startsWith(path + "/") && !actual.containsKey(name)) return "缺少 " + leaf(name);
            }
        }
        return null;
    }

    private static String leaf(String path) {
        String name = fileName(path).replaceAll("[\\p{Cntrl}]", " ");
        return name.substring(0, Math.min(120, name.length()));
    }

    private boolean directoryPresent(String parent, String name) {
        return present(refreshedList(parent), parent, name);
    }

    private boolean present(List<CloudDrive2FileEntry> children, String parent, String name) {
        boolean found = false;
        for (var entry : children) {
            if (!name.equalsIgnoreCase(entry.name())) continue;
            if (found || !entry.directory() || !entry.name().equals(name) || !join(parent, name).equals(entry.fullPath()))
                throw blocked("目录名冲突或路径不符");
            found = true;
        }
        return found;
    }

    private record Tree(Map<String, Long> manifest, Map<String, String> directoryIds) {}

    private Tree readTree(String path) {
        var manifest = new LinkedHashMap<String, Long>();
        var directories = new LinkedHashMap<String, String>();
        var queue = new ArrayDeque<String>();
        queue.add(path);
        manifest.put(path, DIRECTORY);
        while (!queue.isEmpty()) {
            String parent = queue.removeFirst();
            var children = list(parent);
            if (children.size() > MAX_TREE_ENTRIES - (manifest.size() - 1))
                throw blocked("CD2 目录清单超过读取上限，禁止使用部分清单");
            for (var entry : children) {
                String child = join(parent, entry.name());
                if (entry.directory()) {
                    if (child.substring(path.length()).chars().filter(c -> c == '/').count() > MAX_TREE_DEPTH)
                        throw blocked("CD2 目录层级超过读取上限，禁止使用部分清单");
                    queue.addLast(child);
                    directories.put(child, entry.id() == null ? "" : entry.id());
                    manifest.put(child, DIRECTORY);
                } else {
                    if (entry.size() < 0) throw blocked("CD2 文件大小未知");
                    manifest.put(child, entry.size());
                }
            }
        }
        return new Tree(manifest, directories);
    }

    private List<CloudDrive2FileEntry> list(String parent) {
        String mapped = paths.fromIngest(parent);
        var entries = refreshedList(mapped);
        var names = new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
        for (var entry : entries) {
            requireName(entry.name());
            if (!names.add(entry.name()) || !join(mapped, entry.name()).equals(entry.fullPath()))
                throw blocked("CD2 子项重名或路径不符");
        }
        return entries;
    }

    private void writeAndConfirm(Runnable write, Supplier<Boolean> confirmed) {
        CloudDrive2ClientException uncertain = null;
        try {
            write.run();
        } catch (CloudDrive2ClientException failure) {
            uncertain = failure;
        }
        try {
            await(() -> confirmed.get() ? Boolean.TRUE : null, "CD2 写入后双端清单未确认，禁止重发");
        } catch (CloudDrive2ClientException failure) {
            if (uncertain != null) failure.addSuppressed(uncertain);
            throw failure;
        }
    }

    private <T> T await(Supplier<T> read, String message) {
        Instant deadline = Instant.now().plus(properties.getVisibilityTimeout());
        do {
            try {
                T result = read.get();
                if (result != null) return result;
            } catch (CloudDrive2ClientException failure) {
                lastDifference = "目录或队列读取异常 " + failure.getStatusCode();
                if (!Set.of(Status.Code.NOT_FOUND, Status.Code.UNAVAILABLE, Status.Code.DEADLINE_EXCEEDED,
                        Status.Code.INTERNAL, Status.Code.UNKNOWN).contains(failure.getStatusCode())) throw failure;
            }
            try {
                Thread.sleep(properties.getVisibilityPollInterval().toMillis());
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw blocked("等待读取 CD2 清单时被中断");
            }
        } while (Instant.now().isBefore(deadline));
        throw blocked(message + (lastDifference == null ? "" : " · " + lastDifference));
    }

    private void requireStaging(String path) {
        requirePath(path);
        if (!parentPath(paths.fromIngest(path)).equals(join(paths.root(), "MediaNexus-Ingest"))) throw blocked("非任务暂存目录");
    }

    static void requirePath(String path) {
        if (path == null || !path.startsWith("/") || !path.equals(normalizePath(path))) throw blocked("非绝对规范路径");
        for (String name : path.substring(1).split("/")) requireName(name);
    }

    private static void requireName(String name) {
        if (name == null || name.isBlank() || !name.equals(name.trim()) || name.equals(".") || name.equals("..")
                || name.contains("/") || name.contains("\\") || name.indexOf('\0') >= 0) throw blocked("非法路径段");
    }

    static CloudDrive2ClientException blocked(String reason) {
        return new CloudDrive2ClientException(reason, Status.Code.FAILED_PRECONDITION, null);
    }
}
