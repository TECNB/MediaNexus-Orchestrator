package com.medianexus.orchestrator.integration.clouddrive;

import static com.medianexus.orchestrator.integration.clouddrive.CloudDrive2GrpcClient.MAX_MUTATION_ITEMS;
import static com.medianexus.orchestrator.integration.clouddrive.CloudDrive2GrpcClient.MUTATION_WAVE_SIZE;
import static com.medianexus.orchestrator.integration.clouddrive.CloudDrive2Publication.DIRECTORY;
import static com.medianexus.orchestrator.integration.clouddrive.CloudDrive2Publication.PROVIDER;
import static com.medianexus.orchestrator.integration.clouddrive.CloudDrive2Publication.blocked;
import static com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.fileName;
import static com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.join;
import static com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.parentPath;

import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.FileEvidence;
import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.Snapshot;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;

/** 由快照确定每一波写操作和清单变化。重启时不根据残余文件重新分组或重排步骤。 */
final class CloudDrive2PublicationSteps {
    /** 首次写入与补齐共用原批次的有序路径。归拢后的路径可能不在初始快照中。 */
    record FileBatch(int count, Consumer<List<Integer>> writeSelection) implements Runnable {
        @Override public void run() {
            writeSelection.accept(java.util.stream.IntStream.range(0, count).boxed().toList());
        }
    }

    record Step(int index, String operation, List<String> sources, List<String> targets, Consumer<Map<String, Long>> change, Runnable write) {
        String key() { return PROVIDER + ":" + index + ":" + operation; }

        boolean affectsTree() {
            return !(write instanceof FileBatch) || publishesFiles();
        }

        boolean publishesFiles() {
            return operation.equals("publishFiles") || operation.equals("supplement");
        }

        void apply(Map<String, Long> manifest) {
            change.accept(manifest);
        }
    }

    private final CloudDrive2FileOperations files;
    private final int moveBatchSize;
    private final String stage;
    private final String target;
    private final String sourceCloud;
    private final String targetCloud;
    private final Set<String> roots = new LinkedHashSet<>();
    private final List<Step> steps = new ArrayList<>();
    private final Map<String, Long> initial = new LinkedHashMap<>();
    private final Map<String, Long> current = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);

    CloudDrive2PublicationSteps(Snapshot snapshot, CloudDrive2FileOperations files) {
        this.files = files;
        boolean adult = CloudDrive2Publication.ADULT_FILES.equals(snapshot.provider());
        moveBatchSize = adult ? 1 : snapshot.serialFileMoves() ? MAX_MUTATION_ITEMS : MUTATION_WAVE_SIZE;
        var publication = snapshot.plan().publication();
        stage = publication.stagingDirectory();
        target = snapshot.plan().targetDirectory();
        sourceCloud = snapshot.cloudPaths().get(stage);
        targetCloud = snapshot.cloudPaths().get(target);
        roots.add(stage);
        roots.add(target);
        initial.put(stage, DIRECTORY);
        for (String directory : snapshot.directoryIds().keySet()) {
            if (stage.equals(directory)) continue; // 暂存根身份仅用于后台清理。
            CloudDrive2Publication.requirePath(directory);
            if (!directory.startsWith(stage + "/")) throw blocked("目录不属于当前暂存区");
            initial.put(directory, DIRECTORY);
        }
        publication.entries().forEach(entry -> initial.put(entry.sourcePath(), entry.bytes()));
        current.putAll(initial);
        if (current.size() != initial.size()) throw blocked("源清单有大小写冲突");
        for (String path : initial.keySet()) {
            if (!path.equals(stage) && !Long.valueOf(DIRECTORY).equals(initial.get(parentPath(path))))
                throw blocked("源目录链不完整");
        }
        if (adult || publication.entries().stream().anyMatch(entry -> "RETAIN".equals(entry.kind()))) {
            // 混有未选视频时仅删除计划明确列出的附件，保留其余所有文件及目录。
            var keep = new LinkedHashSet<>(current.keySet());
            publication.entries().stream().filter(entry -> "DISCARD".equals(entry.kind()))
                    .forEach(entry -> keep.remove(entry.sourcePath()));
            removeUnretained(keep);
            publishSelected(snapshot);
            return;
        }
        // 散落文件先在暂存区内归拢。自带目录直接复用，单文件在根时直接使用专属根。
        Set<String> retained = new LinkedHashSet<>();
        String common = parentPath(snapshot.files().get(0).originalPath());
        for (FileEvidence file : snapshot.files()) {
            String path = file.originalPath();
            while (!path.startsWith(common + "/")) common = parentPath(common);
            while (retained.add(path) && !path.equals(stage)) path = parentPath(path);
        }
        removeUnretained(retained);
        renameFiles(snapshot.files());
        gather(snapshot.files(), common);
        Set<String> assembled = new LinkedHashSet<>();
        for (String name : snapshot.plan().expectedTargetNames()) assembled.add(join(common, name));
        String ancestor = common;
        while (!ancestor.equals(stage)) {
            assembled.add(ancestor);
            ancestor = parentPath(ancestor);
        }
        assembled.add(stage);
        if (current.entrySet().stream().anyMatch(item -> item.getValue() != DIRECTORY && !assembled.contains(item.getKey())))
            throw blocked("归拢后仍有残余文件");
        removeUnretained(assembled);
        if (!snapshot.replaced().isEmpty() && snapshot.retainedFiles().isEmpty()) {
            String named = prepareDirectory(common);
            existingTarget(snapshot);
            removeOld(snapshot, true);
            publish(named);
        } else if (snapshot.vacateEmptySeason()) {
            if (!snapshot.existingEmptySeason() || !snapshot.retainedFiles().isEmpty()
                    || publication.entries().stream().noneMatch(e -> "VIDEO".equals(e.kind()) && e.episode() != null))
                throw blocked("空季度发布快照与季清单不符");
            publishSeason(common);
        } else if (snapshot.existingEmptySeason() || !snapshot.retainedFiles().isEmpty()) {
            supplement(snapshot, common);
        } else {
            publish(prepareDirectory(common));
        }
    }

    // 保留区参与每次双端核验。只移动冻结的视频和字幕，不删除文件、空目录或暂存根。
    private void publishSelected(Snapshot snapshot) {
        if (snapshot.existingEmptySeason() || !snapshot.retainedFiles().isEmpty() || !snapshot.replaced().isEmpty()) {
            existingTarget(snapshot);
        } else {
            add("createTarget", List.of(), List.of(target), manifest -> manifest.put(target, DIRECTORY),
                    () -> files.createFolder(parentPath(targetCloud), fileName(targetCloud)));
        }
        if (CloudDrive2Publication.ADULT_FILES.equals(snapshot.provider()))
            snapshot.files().forEach(file -> renameFiles(List.of(file)));
        else renameFiles(snapshot.files());
        removeOld(snapshot, false);
        var groups = new LinkedHashMap<String, List<String>>();
        for (var file : snapshot.files())
            groups.computeIfAbsent(parentPath(file.renamedPath()), ignored -> new ArrayList<>()).add(file.renamedPath());
        groups.values().forEach(paths -> moveFiles("publishFiles", paths, target, targetCloud));
    }

    private void existingTarget(Snapshot snapshot) {
        // 旧文件仅作为每一步都必须吻合的只读证据，永不进入删除、改名或移动源。
        initial.put(target, DIRECTORY);
        current.put(target, DIRECTORY);
        snapshot.retainedFiles().forEach((name, size) -> {
            boolean folder = name.endsWith("/");
            String leaf = folder ? name.substring(0, name.length() - 1) : name;
            String path = join(target, leaf);
            CloudDrive2Publication.requirePath(path);
            if (!target.equals(parentPath(path)) || current.putIfAbsent(path, folder ? DIRECTORY : size) != null)
                throw blocked("补集目标目录不明确");
            initial.put(path, folder ? DIRECTORY : size);
        });
    }

    // 删除也是有序波次。SENT 只能核实消失，不能再次按路径删除。
    private void removeOld(Snapshot snapshot, boolean whole) {
        if (snapshot.replaced().isEmpty()) return;
        var names = snapshot.replaced().keySet().stream().sorted().toList();
        for (String name : names) {
            String path = join(target, name);
            CloudDrive2Publication.requirePath(path);
            var old = snapshot.replaced().get(name);
            if (!target.equals(parentPath(path)) || old.bytes() <= 0 || old.identity() == null || old.identity().isBlank()
                    || current.putIfAbsent(path, old.bytes()) != null) throw blocked("替换清单越界或重名");
            initial.put(path, old.bytes());
        }
        if (whole) {
            add("removeOld", List.of(target), List.of(),
                    manifest -> manifest.keySet().removeIf(p -> p.equals(target) || p.startsWith(target + "/")),
                    () -> files.delete(List.of(targetCloud)));
            return;
        }
        for (int i = 0; i < names.size(); i += MAX_MUTATION_ITEMS) {
            var part = names.subList(i, Math.min(i + MAX_MUTATION_ITEMS, names.size()));
            var sources = part.stream().map(n -> join(target, n)).toList();
            var cloud = part.stream().map(n -> join(targetCloud, n)).toList();
            add("removeOld", sources, List.of(), manifest -> sources.forEach(manifest::remove), () -> files.delete(cloud));
        }
    }

    private void supplement(Snapshot snapshot, String common) {
        existingTarget(snapshot);
        removeOld(snapshot, false);
        var paths = snapshot.files().stream().map(file -> join(common, fileName(file.finalPath()))).toList();
        moveFiles("supplement", paths, target, targetCloud);
        add("cleanup", List.of(stage), List.of(),
                manifest -> manifest.keySet().removeIf(path -> path.equals(stage) || path.startsWith(stage + "/")),
                () -> files.delete(List.of(sourceCloud)));
    }

    private void removeUnretained(Set<String> retained) {
        // 仅选取无保留后代的最高一级子树。
        var byParent = new LinkedHashMap<String, List<String>>();
        for (var item : current.entrySet()) {
            String path = item.getKey();
            if (retained.contains(path)) continue;
            if (retained.contains(parentPath(path)))
                byParent.computeIfAbsent(parentPath(path), ignored -> new ArrayList<>()).add(path);
        }
        for (List<String> candidates : byParent.values()) {
            for (int i = 0; i < candidates.size(); i += MAX_MUTATION_ITEMS) {
                var paths = candidates.subList(i, Math.min(i + MAX_MUTATION_ITEMS, candidates.size()));
                var cloudPaths = paths.stream().map(this::cloud).toList();
                add("discard", List.copyOf(paths), List.of(), manifest -> manifest.keySet().removeIf(path -> paths.stream()
                        .anyMatch(root -> root.equals(path) || path.startsWith(root + "/"))),
                        () -> files.delete(cloudPaths));
            }
        }
    }

    private void renameFiles(List<FileEvidence> evidence) {
        var changes = evidence.stream().filter(file -> !file.originalPath().equals(file.renamedPath())).toList();
        for (FileEvidence file : changes) {
            if (!file.originalPath().equalsIgnoreCase(file.renamedPath()) && current.containsKey(file.renamedPath()))
                throw blocked("暂存改名路径冲突");
        }
        for (int i = 0; i < changes.size(); i += MUTATION_WAVE_SIZE) {
            var wave = changes.subList(i, Math.min(i + MUTATION_WAVE_SIZE, changes.size()));
            var operations = wave.stream().map(file -> new CloudDrive2RenameOperation(cloud(file.originalPath()),
                    fileName(file.renamedPath()))).toList();
            add("rename", wave.stream().map(FileEvidence::originalPath).toList(), wave.stream().map(FileEvidence::renamedPath).toList(),
                    manifest -> wave.forEach(file -> relocate(manifest, file.originalPath(), file.renamedPath())),
                    new FileBatch(wave.size(), indices -> files.renameStaged(indices.stream().map(operations::get).toList())));
        }
    }

    private void gather(List<FileEvidence> evidence, String directory) {
        var byParent = new LinkedHashMap<String, List<String>>();
        for (var file : evidence) {
            String parent = parentPath(file.renamedPath());
            if (!directory.equals(parent)) byParent.computeIfAbsent(parent, ignored -> new ArrayList<>()).add(file.renamedPath());
        }
        byParent.values().forEach(paths -> moveFiles("gather", paths, directory, cloud(directory)));
    }

    private void moveFiles(String operation, List<String> paths, String directory, String destination) {
        for (int i = 0; i < paths.size(); i += moveBatchSize) {
            var wave = List.copyOf(paths.subList(i, Math.min(i + moveBatchSize, paths.size())));
            var sources = wave.stream().map(this::cloud).toList();
            add(operation, wave, wave.stream().map(path -> join(directory, fileName(path))).toList(),
                    manifest -> wave.forEach(path -> relocate(manifest, path, join(directory, fileName(path)))),
                    new FileBatch(wave.size(), indices -> {
                        var selected = indices.stream().map(sources::get).toList();
                        if (moveBatchSize <= MAX_MUTATION_ITEMS) files.moveStagedBatch(selected, destination);
                        else files.move(selected, destination);
                    }));
        }
    }

    // CD2 无条件删除可能连同迟到文件一起删除。先挪开空壳，双端清单始终包含它，发布后再清理。
    private void publishSeason(String common) {
        initial.put(target, DIRECTORY);
        current.put(target, DIRECTORY);
        String name = ".medianexus-empty-" + fileName(stage);
        String parked = join(parentPath(target), name);
        String parkedCloud = join(parentPath(targetCloud), name);
        if (parked.equalsIgnoreCase(target)) throw blocked("空季临时目录冲突");
        roots.add(parked);
        String named = prepareDirectory(common);
        var rename = new CloudDrive2RenameOperation(targetCloud, name);
        add("vacate", List.of(target), List.of(parked),
                manifest -> relocate(manifest, target, parked), () -> files.rename(List.of(rename)));
        publish(named);
        add("cleanupEmpty", List.of(parked), List.of(),
                manifest -> manifest.remove(parked), () -> files.delete(List.of(parkedCloud)));
    }

    private String prepareDirectory(String directory) {
        String named = join(parentPath(directory), fileName(target));
        if (!directory.equals(named)) {
            if (directory.equals(stage) && !directory.equalsIgnoreCase(named)) roots.add(named);
            var rename = new CloudDrive2RenameOperation(cloud(directory), fileName(target));
            add("directory", List.of(directory), List.of(named),
                    manifest -> relocateTree(manifest, directory, named), () -> files.rename(List.of(rename)));
        }
        return named;
    }

    private void publish(String named) {
        add("publish", List.of(named), List.of(target), manifest -> relocateTree(manifest, named, target),
                () -> files.move(List.of(cloud(named)), parentPath(targetCloud)));
        if (named.startsWith(stage + "/")) {
            add("cleanup", List.of(stage), List.of(),
                    manifest -> manifest.keySet().removeIf(path -> path.equals(stage) || path.startsWith(stage + "/")),
                    () -> files.delete(List.of(sourceCloud)));
        }
    }

    private static void relocateTree(Map<String, Long> manifest, String source, String destination) {
        var paths = manifest.keySet().stream().filter(path -> path.equals(source) || path.startsWith(source + "/")).toList();
        for (String path : paths) relocate(manifest, path, destination + path.substring(source.length()));
    }

    private static void relocate(Map<String, Long> manifest, String source, String destination) {
        Long bytes = manifest.remove(source);
        if (bytes == null || manifest.putIfAbsent(destination, bytes) != null) throw blocked("暂存区路径冲突");
    }

    private void add(String operation, List<String> sources, List<String> targets, Consumer<Map<String, Long>> change, Runnable write) {
        change.accept(current);
        steps.add(new Step(steps.size(), operation, sources, targets, change, write));
    }

    private String cloud(String path) {
        return parentPath(sourceCloud) + path.substring(parentPath(stage).length());
    }

    // 旧任务已腾空，隐藏目录不可枚举时不再操作它。仅允许略过未登记的最后一个清理动作。
    void preserveParkedDirectory(String parked) {
        Step last = steps.get(steps.size() - 1);
        if (!last.operation().equals("cleanupEmpty") || !last.sources().equals(List.of(parked)))
            throw blocked("旧空季目录断点不一致");
        steps.remove(steps.size() - 1);
        roots.remove(parked);
    }

    List<Step> steps() { return steps; }
    Set<String> roots() { return roots; }
    Map<String, Long> initial() { return initial; }
    Map<String, Long> complete() { return Map.copyOf(current); }
}
