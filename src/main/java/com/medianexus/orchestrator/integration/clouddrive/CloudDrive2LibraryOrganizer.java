package com.medianexus.orchestrator.integration.clouddrive;

import static com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.fileName;
import static com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.join;
import static com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.normalizePath;
import static com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.parentPath;

import com.medianexus.orchestrator.config.CloudDrive2Properties;
import com.medianexus.orchestrator.integration.openlist.OpenListFileInfo;
import com.medianexus.orchestrator.service.organization.RecordedFileActions;
import com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan;
import com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.MoveOperation;
import com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.RenameOperation;
import com.medianexus.orchestrator.service.organization.LibraryOrganizationProgressObserver;
import com.medianexus.orchestrator.service.settings.targets.IngestTargetRegistry;
import io.grpc.Status;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import org.springframework.stereotype.Component;

@Component
public class CloudDrive2LibraryOrganizer implements com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer {
    /** 下载提交请求中的 PAT parent_id，不使用 CD2 的路径 ID 代替。 */
    public static String adultStagingProof(String id) {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("缺少 Adult 专属暂存目录身份");
        return "adult-stage:" + id;
    }

    /** 只有手动任务本次接受的核查可以提供整目录补移许可。 */
    public interface PublishRecheck extends Checkpoint {
        default boolean consumeFileRecheck(String key, String operation, List<String> sources, List<String> targets) { return false; }
        RetryPermit permit(String key, List<String> sources, List<String> targets);
    }

    /** 由手动整理日志持久化每次观察及本轮实际授权的子集。 */
    public interface AutomaticRecovery extends PublishRecheck {
        void checkingFinalManifest();
        void deferCleanup(String key);
        void freezeSources(Map<Integer, String> stamps);
        void repairNotSent();
        void moveErrorReturned(String key);
        void confirmObservation(String key, Runnable verifyFormal);
        boolean authorizeRepair(String key, String operation, List<String> sources, List<String> targets,
                                Map<Integer, String> remaining, long settleMillis, Runnable verifyObservation);
    }

    /** 仅从冻结计划重建步骤。启动时不访问云盘，不把已完成前缀当作整份计划。 */
    public boolean publicationWritesComplete(Snapshot snapshot, Map<String, ActionState> actions) {
        if (!CloudDrive2Publication.PROVIDER.equals(snapshot.provider()) || snapshot.vacateEmptySeason()
                || actions.isEmpty() || actions.values().stream().anyMatch(value -> value != ActionState.DONE)) return false;
        var steps = new CloudDrive2PublicationSteps(snapshot, fileOperations).steps();
        int count = steps.size();
        if (count > 0 && "cleanup".equals(steps.get(count - 1).operation())) count--;
        return actions.size() == count && steps.subList(0, count).stream().allMatch(step -> actions.containsKey(step.key()));
    }

    public void verifyDelivery(Snapshot snapshot, String cleanupKey) {
        try (var publication = publication(snapshot.plan(), "verify")) {
            publication.verifyDelivery(snapshot, cleanupKey);
        }
    }

    public void cleanupStage(Snapshot snapshot, String key, Map<String, ActionState> actions, Checkpoint checkpoint) {
        try (var publication = publication(snapshot.plan(), "cleanup")) {
            publication.cleanupStage(snapshot, key, actions, checkpoint);
        }
    }

    public record RetryPermit(long registered, long checked, Runnable verifyBackup, Runnable consume) {}


    public static final String AUTOMATIC_PROVIDER = "CD2_MANIFEST";
    private static final String LEGACY_AUTOMATIC = "CD2_AUTOMATIC";

    public static boolean isAutomaticProvider(String provider) {
        return AUTOMATIC_PROVIDER.equals(provider) || LEGACY_AUTOMATIC.equals(provider);
    }

    public record Verification(String operation, String label, String location, long started, Long timeoutMs,
                               int rounds, int forced, String error, int matched, int total) {}

    // 只读进度只在当前整理调用存活期间可见，不写入恢复记录，也不改变决策版本。
    private final Map<String, CloudDrive2PublicationTiming> checking = new java.util.concurrent.ConcurrentHashMap<>();

    public Verification verification(String staging) {
        var timing = staging == null ? null : checking.get(staging);
        return timing == null ? null : timing.current();
    }

    private final IngestTargetRegistry targetRegistry;
    private final CloudDrive2FileOperations fileOperations;
    private final CloudDrive2Properties properties;

    @org.springframework.beans.factory.annotation.Autowired
    private com.medianexus.orchestrator.integration.openlist.OpenListClient openList;

    CloudDrive2LibraryOrganizer(
            CloudDrive2FileOperations fileOperations,
            CloudDrive2Properties properties,
            IngestTargetRegistry targetRegistry
    ) {
        this.targetRegistry = targetRegistry;
        this.fileOperations = fileOperations;
        this.properties = properties;
    }

    private CloudDrive2Publication publication(String path, String staging, String phase) {
        return new CloudDrive2Publication(fileOperations, properties, targetRegistry, openList,
                targetRegistry.organizationPaths(path, properties), new CloudDrive2PublicationTiming(staging, phase, checking));
    }

    private CloudDrive2Publication publication(LibraryOrganizationPlan plan, String phase) {
        String staging = plan.publication() == null ? null : plan.publication().stagingDirectory();
        return publication(plan.targetDirectory(), staging, phase);
    }

    public void prepareStaging(String stagingDirectory) {
        try (var publication = publication(stagingDirectory, stagingDirectory, "prepareStaging")) {
            publication.prepareStaging(stagingDirectory);
        }
    }

    public List<OpenListFileInfo> readStaging(String stagingDirectory) {
        try (var publication = publication(stagingDirectory, stagingDirectory, "readStaging")) {
            return publication.readStaging(stagingDirectory);
        }
    }

    public Snapshot captureReplacement(LibraryOrganizationPlan plan, Map<String, Long> retained,
                                       Map<String, OldVideo> replaced, Map<String, String> staged) {
        try (var publication = publication(plan, "captureReplacement")) {
            return publication.capture(plan, retained, true, replaced, staged);
        }
    }

    public Snapshot captureSupplement(LibraryOrganizationPlan plan, Map<String, Long> retained) {
        try (var publication = publication(plan, "captureSupplement")) {
            return publication.capture(plan, retained, true);
        }
    }

    public void prepareParent(String targetDirectory) {
        prepareParent(targetDirectory, null);
    }

    public void prepareParent(String targetDirectory, String staging) {
        try (var publication = publication(targetDirectory, staging, "prepareParent")) {
            publication.prepareParent(targetDirectory);
        }
    }

    public String inspectPublication(Snapshot snapshot, Map<String, ActionState> actions) {
        try (var publication = publication(snapshot.plan(), "inspect")) {
            return publication.inspect(snapshot, actions);
        }
    }

    public boolean published(Snapshot snapshot) {
        try {
            verifyFiles(snapshot);
            return true;
        } catch (RuntimeException uncertain) {
            return false;
        }
    }

    @Override
    public void organize(LibraryOrganizationPlan plan, LibraryOrganizationProgressObserver progressObserver) {
        if (plan.publication() != null) throw blocked();
        validatePlanMapping(plan);
        progressObserver.record("正在等待 CD2 看见完整源文件", plan.targetDirectory());
        awaitPathsPresent(initialSourcePaths(plan), "CD2 源文件可见性超时");
        progressObserver.record("CD2 已看见完整源文件", plan.targetDirectory());

        if (!plan.renames().isEmpty()) {
            progressObserver.record("正在通过 CD2 批量重命名文件", "count=" + plan.renames().size());
            fileOperations.rename(plan.renames().stream()
                    .map(operation -> new CloudDrive2RenameOperation(
                            toCloudDrivePath(operation.sourcePath()),
                            operation.targetName()
                    ))
                    .toList());
            awaitPathsPresent(plan.renames().stream().map(RenameOperation::targetPath).collect(LinkedHashSet::new, Set::add, Set::addAll),
                    "CD2 重命名结果可见性超时");
            progressObserver.record("CD2 批量重命名完成", "count=" + plan.renames().size());
        }

        Map<MoveRequestGroup, List<MoveOperation>> moveOperationsByRequestGroup = new LinkedHashMap<>();
        for (MoveOperation operation : plan.moves()) {
            MoveRequestGroup requestGroup = new MoveRequestGroup(parentPath(operation.sourcePath()), operation.targetDirectory());
            moveOperationsByRequestGroup.computeIfAbsent(requestGroup, ignored -> new ArrayList<>()).add(operation);
        }
        for (Map.Entry<MoveRequestGroup, List<MoveOperation>> entry : moveOperationsByRequestGroup.entrySet()) {
            MoveRequestGroup requestGroup = entry.getKey();
            List<MoveOperation> operations = entry.getValue();
            List<MoveEvidence> evidence = captureMoveEvidence(operations, requestGroup.targetDirectory());
            String batchDetail = "srcDir=" + requestGroup.sourceDirectory()
                    + ", dstDir=" + requestGroup.targetDirectory() + ", count=" + operations.size();
            progressObserver.record("正在通过 CD2 批量移动文件到目标目录", batchDetail);
            try {
                fileOperations.move(operations.stream().map(operation -> toCloudDrivePath(operation.sourcePath())).toList(),
                        toCloudDrivePath(requestGroup.targetDirectory()));
            } catch (CloudDrive2ClientException failure) {
                progressObserver.record("CD2 批量移动请求失败，正在保留原始异常并核对已接受操作",
                        moveFailureDetail(failure, evidence));
                reconcileMoveFailure(evidence, failure, progressObserver);
            }
            progressObserver.record("CD2 批量移动完成", batchDetail);
        }
        if (!plan.moves().isEmpty()) {
            progressObserver.record("正在确认 CD2 移动源路径已消失", "count=" + plan.moves().size());
            Set<String> movedSourcePaths = plan.moves().stream()
                    .map(MoveOperation::sourcePath)
                    .collect(LinkedHashSet::new, Set::add, Set::addAll);
            awaitPathsAbsent(movedSourcePaths, "CD2 移动源路径仍然可见");
            progressObserver.record("CD2 移动源路径已消失", "count=" + plan.moves().size());
        }

        Map<String, Set<String>> deletionsByParent = namesByParent(plan.deletions().stream()
                .map(operation -> operation.path()).collect(LinkedHashSet::new, Set::add, Set::addAll));
        for (Map.Entry<String, Set<String>> entry : deletionsByParent.entrySet()) {
            Set<String> deletionPaths = entry.getValue().stream().map(name -> join(entry.getKey(), name))
                    .collect(LinkedHashSet::new, Set::add, Set::addAll);
            String batchDetail = "directory=" + entry.getKey() + ", count=" + deletionPaths.size();
            progressObserver.record("正在通过 CD2 删除辅助内容", batchDetail);
            try {
                fileOperations.delete(deletionPaths.stream().map(this::toCloudDrivePath).toList());
            } catch (CloudDrive2ClientException exception) {
                if (exception.getStatusCode() != Status.Code.DEADLINE_EXCEEDED) {
                    throw exception;
                }
                // RPC 超时不代表服务端未执行；只读确认全部路径消失，禁止重发删除请求。
                progressObserver.record("CD2 删除请求超时，正在确认辅助内容是否已消失", batchDetail);
                try {
                    awaitPathsAbsent(deletionPaths, "CD2 删除超时后仍有辅助内容可见");
                } catch (CloudDrive2ClientException verificationFailure) {
                    exception.addSuppressed(verificationFailure);
                    throw exception;
                }
                progressObserver.record("CD2 删除超时后已确认辅助内容全部消失", batchDetail);
            }
            progressObserver.record("CD2 辅助内容删除请求完成", batchDetail);
        }

        cleanupEmptySourceDirectories(plan);
        progressObserver.record("正在确认 CD2 整理结果完整可见", plan.targetDirectory());
        awaitTargetManifest(plan);
        progressObserver.record("CD2 整理结果已完整可见", plan.targetDirectory());
    }

    @Override
    public Snapshot capture(LibraryOrganizationPlan plan) {
        if (plan.publication() != null) {
            try (var publication = publication(plan, "capture")) {
                return publication.capture(plan);
            }
        }
        if (openList.usesPat(plan.targetDirectory())) return captureAutomatic(plan);
        // Historical non-staged CD2 callers still require provider identity evidence.
        Snapshot captured = captureManifest(plan);
        Set<String> ids = new java.util.HashSet<>();
        List<FileEvidence> files = new ArrayList<>();
        for (FileEvidence file : captured.files()) {
            var identity = openList.readIdentity(file.originalPath());
            if (identity == null || identity.bytes() != file.bytes() || !ids.add(identity.providerFileId())) throw blocked();
            for (String path : new LinkedHashSet<>(List.of(file.renamedPath(), file.finalPath()))) {
                if (!path.equals(file.originalPath()) && openList.readIdentity(path) != null) throw blocked();
            }
            files.add(new FileEvidence(file.originalPath(), file.renamedPath(), file.finalPath(),
                    identity.providerFileId(), identity.gcid(), file.bytes()));
        }
        return new Snapshot(plan, captured.namespaceProof(), captured.cloudPaths(), files);
    }

    public Snapshot captureAutomatic(LibraryOrganizationPlan plan) {
        if (plan.publication() != null) throw blocked();
        Snapshot snapshot = captureManifest(plan);
        validateManifest(snapshot);
        return snapshot;
    }

    private Snapshot captureManifest(LibraryOrganizationPlan plan) {
        validatePlanMapping(plan);
        var account = openList.offlineDirectoryForPath(plan.targetDirectory());
        if (account.account().equals("unknown") || account.rootId().isBlank()) throw blocked();
        Map<String, String> originals = new LinkedHashMap<>();
        Map<String, String> finals = new LinkedHashMap<>();
        plan.renames().forEach(rename -> {
            if (originals.put(rename.targetPath(), rename.sourcePath()) != null) throw blocked();
        });
        plan.moves().forEach(move -> {
            if (finals.put(move.sourcePath(), join(move.targetDirectory(), fileName(move.sourcePath()))) != null) throw blocked();
        });
        Set<String> renamedPaths = new LinkedHashSet<>(originals.keySet());
        renamedPaths.addAll(finals.keySet());
        // New download directories may not yet be known to CD2; only refresh/read, never replay file mutations.
        Set<String> sources = new LinkedHashSet<>();
        renamedPaths.forEach(path -> sources.add(originals.getOrDefault(path, path)));
        Set<String> plannedFinals = new LinkedHashSet<>();
        renamedPaths.forEach(path -> plannedFinals.add(finals.getOrDefault(path, path)));
        plan.expectedTargetNames().stream().map(name -> join(plan.targetDirectory(), name))
                .filter(path -> !plannedFinals.contains(path)).forEach(sources::add);
        awaitPathsPresent(sources, "CD2 整理源证据可见性超时");
        List<FileEvidence> evidence = new ArrayList<>();
        Map<String, String> cloudPaths = new LinkedHashMap<>();
        Set<String> finalNames = new java.util.HashSet<>();
        Set<String> sourcesSeen = new java.util.HashSet<>();
        for (String renamed : renamedPaths) {
            String original = originals.getOrDefault(renamed, renamed);
            String target = finals.getOrDefault(renamed, renamed);
            if (!parentPath(target).equals(normalizePath(plan.targetDirectory()))
                    || !finalNames.add(fileName(target).toLowerCase(java.util.Locale.ROOT))) throw blocked();
            for (String path : List.of(original, renamed, target)) cloudPaths.put(path, durableCloudPath(path));
            var sourceAccount = openList.offlineDirectoryForPath(original);
            if (!account.account().equals(sourceAccount.account()) || !account.rootId().equals(sourceAccount.rootId())) throw blocked();
            CloudDrive2FileEntry source = durableEntry(original);
            if (source == null || source.directory() || source.size() <= 0) throw blocked();
            if (!sourcesSeen.add(original)) throw blocked();
            for (String path : new LinkedHashSet<>(List.of(renamed, target))) {
                if (!path.equals(original) && durableEntry(path) != null) throw blocked();
            }
            evidence.add(new FileEvidence(original, renamed, target, null, source.hash(), source.size()));
        }
        for (String name : plan.expectedTargetNames()) {
            String path = join(plan.targetDirectory(), name);
            if (finalNames.contains(name.toLowerCase(java.util.Locale.ROOT))) continue;
            cloudPaths.put(path, durableCloudPath(path));
            CloudDrive2FileEntry entry = durableEntry(path);
            if (entry == null || entry.directory() || entry.size() <= 0
                    || !finalNames.add(name.toLowerCase(java.util.Locale.ROOT))) throw blocked();
            if (!sourcesSeen.add(path)) throw blocked();
            evidence.add(new FileEvidence(path, path, path, null, entry.hash(), entry.size()));
        }
        if (evidence.isEmpty() || evidence.size() != plan.expectedTargetNames().size()) throw blocked();
        return new Snapshot(plan, targetRegistry.organizationNamespaceProof(), cloudPaths, evidence,
                AUTOMATIC_PROVIDER, Map.of(), account.account() + ":" + account.rootId());
    }

    @Override
    public void resume(Snapshot snapshot, Map<String, ActionState> actions, Checkpoint checkpoint) {
        if (snapshot.plan().publication() != null || CloudDrive2Publication.PROVIDER.equals(snapshot.provider())) {
            try (var publication = publication(snapshot.plan(), "resume")) {
                publication.resume(snapshot, actions, checkpoint);
            }
            return;
        }
        validateDurableMapping(snapshot);
        // A previous RPC may still be running remotely. Settle every SENT before issuing any untouched action.
        var recorded = new RecordedFileActions(actions, checkpoint);
        for (FileEvidence file : snapshot.files()) {
            String location = durableLocation(snapshot, file);
            String renameKey = file.originalPath() + " -> " + file.renamedPath();
            String moveKey = file.renamedPath() + " -> " + file.finalPath();
            // A destination appearing before this task registered its write is a conflict.
            if (AUTOMATIC_PROVIDER.equals(snapshot.provider())) {
                if (!file.originalPath().equals(file.renamedPath()) && !location.equals(file.originalPath())
                        && recorded.unregistered(renameKey)) throw blocked();
                if (!file.renamedPath().equals(file.finalPath()) && location.equals(file.finalPath())
                        && recorded.unregistered(moveKey)) throw blocked();
            }
            if (actions.get(renameKey) == ActionState.SENT && location.equals(file.originalPath())
                    || actions.get(moveKey) == ActionState.SENT && !location.equals(file.finalPath())) throw blocked();
        }
        // No cleanup/deletion is replayed. Each file has at most one rename and one move intent.
        for (FileEvidence file : snapshot.files()) {
            if (!file.originalPath().equals(file.renamedPath())) {
                durableAction(snapshot, file, file.originalPath(), file.renamedPath(), recorded,
                        () -> fileOperations.rename(List.of(new CloudDrive2RenameOperation(
                                snapshot.cloudPaths().get(file.originalPath()), fileName(file.renamedPath())))));
            }
        }
        for (FileEvidence file : snapshot.files()) {
            if (!file.renamedPath().equals(file.finalPath())) {
                durableAction(snapshot, file, file.renamedPath(), file.finalPath(), recorded,
                        () -> fileOperations.move(List.of(snapshot.cloudPaths().get(file.renamedPath())),
                                parentPath(snapshot.cloudPaths().get(file.finalPath()))));
            }
        }
        verifyFiles(snapshot);
    }

    private void durableAction(Snapshot snapshot, FileEvidence file, String source, String target,
                               RecordedFileActions recorded, Runnable write) {
        validateDurableMapping(snapshot);
        String key = source + " -> " + target;
        String location = durableLocation(snapshot, file);
        if (!location.equals(source)) {
            if (AUTOMATIC_PROVIDER.equals(snapshot.provider()) && recorded.unregistered(key)) throw blocked();
            recorded.confirm(key, () -> {
                if (!location.equals(target) && !location.equals(file.finalPath())) throw blocked();
            });
            return;
        }
        if (!recorded.unregistered(key)) throw blocked();
        recorded.execute(key, write, () -> awaitCondition(() -> {
            try { return durableLocation(snapshot, file).equals(target); }
            catch (RuntimeException notVisible) { return false; }
        }, "持久整理结果尚不可确认", Set.of(target)));
    }

    @Override
    public void verifyFiles(Snapshot snapshot) {
        if (snapshot.plan().publication() != null || CloudDrive2Publication.PROVIDER.equals(snapshot.provider())) {
            try (var publication = publication(snapshot.plan(), "verify")) {
                publication.verifyFiles(snapshot);
            }
            return;
        }
        validateDurableMapping(snapshot);
        for (FileEvidence file : snapshot.files()) {
            if (!durableLocation(snapshot, file).equals(file.finalPath())) throw blocked();
        }
    }

    private String durableLocation(Snapshot snapshot, FileEvidence evidence) {
        if (AUTOMATIC_PROVIDER.equals(snapshot.provider())) {
            String location = null;
            for (String path : new LinkedHashSet<>(List.of(evidence.originalPath(), evidence.renamedPath(), evidence.finalPath()))) {
                var entry = durableEntry(path);
                if (entry == null) continue;
                if (location != null || entry.directory() || entry.size() != evidence.bytes()
                        || evidence.gcid() != null && !evidence.gcid().equals(entry.hash())) throw blocked();
                location = path;
            }
            if (location == null) throw blocked();
            return location;
        }
        try (var round = openList.identityRound()) {
            return locateByIdentity(evidence);
        }
    }

    private String locateByIdentity(FileEvidence evidence) {
        String location = null;
        for (String path : new LinkedHashSet<>(List.of(evidence.originalPath(), evidence.renamedPath(), evidence.finalPath()))) {
            CloudDrive2FileEntry entry = durableEntry(path);
            var identity = openList.readIdentity(path);
            if (entry == null && identity == null) continue;
            if (entry == null || identity == null || location != null || entry.directory() || entry.size() != evidence.bytes()) throw blocked();
            if (identity.bytes() != evidence.bytes() || !evidence.providerFileId().equals(identity.providerFileId())
                    || !evidence.gcid().equals(identity.gcid())) throw blocked();
            var account = openList.offlineDirectoryForPath(path);
            var targetAccount = openList.offlineDirectoryForPath(parentPath(evidence.finalPath()));
            if (account.account().equals("unknown") || !account.account().equals(targetAccount.account())
                    || !account.rootId().equals(targetAccount.rootId())) throw blocked();
            location = path;
        }
        if (location == null) throw blocked();
        return location;
    }

    private CloudDrive2FileEntry durableEntry(String path) {
        String cloudPath = durableCloudPath(path);
        Map<String, CloudDrive2FileEntry> entries;
        try {
            entries = entriesByName(fileOperations.list(parentPath(cloudPath), true));
        } catch (CloudDrive2ClientException failure) {
            if (failure.getStatusCode() == Status.Code.NOT_FOUND) return null;
            throw failure;
        }
        CloudDrive2FileEntry entry = entryByName(entries, fileName(cloudPath));
        if (entry != null && (!entry.name().equals(fileName(cloudPath)) || !cloudPath.equals(entry.fullPath()))) throw blocked();
        return entry;
    }

    private void requireDurablePath(String path) {
        if (!path.startsWith("/") || path.contains("\\") || java.util.Arrays.stream(path.split("/", -1))
                .anyMatch(segment -> segment.equals("..") || segment.equals("."))) throw blocked();
    }

    private String durableCloudPath(String path) {
        requireDurablePath(path);
        return toCloudDrivePath(path);
    }

    private void validateDurableMapping(Snapshot snapshot) {
        if (!targetRegistry.matchesOrganizationNamespaceProof(snapshot.namespaceProof())) throw blocked();
        String root = snapshot.plan().targetDirectory();
        var mapping = targetRegistry.organizationPaths(root, properties);
        snapshot.cloudPaths().forEach((path, cloud) -> {
            requireDurablePath(path);
            if (!mapping.fromIngest(path).equals(cloud)) throw blocked();
        });
        for (FileEvidence file : snapshot.files()) {
            for (String path : List.of(file.originalPath(), file.renamedPath(), file.finalPath())) {
                if (!snapshot.cloudPaths().containsKey(path)) throw blocked();
            }
        }
        if (!AUTOMATIC_PROVIDER.equals(snapshot.provider()) && openList.usesPat(root)) throw blocked();
        if (!isAutomaticProvider(snapshot.provider())) return;
        var account = openList.offlineDirectoryForPath(root);
        if (!(account.account() + ":" + account.rootId()).equals(snapshot.accountProof())) throw blocked();
        if (AUTOMATIC_PROVIDER.equals(snapshot.provider())) {
            validateManifest(snapshot);
            return;
        }
        if (openList.usesPat(root)) {
            for (String path : snapshot.cloudPaths().keySet()) {
                if (!path.startsWith(root + "/") || !snapshot.directoryIds().containsKey(parentPath(path))) throw blocked();
            }
        } else if (!snapshot.directoryIds().isEmpty()) throw blocked();
        try (var round = openList.identityRound()) {
            snapshot.directoryIds().forEach((path, id) -> {
                if (!id.equals(openList.organizationDirectoryId(path))) throw blocked();
            });
        }
    }

    private void validateManifest(Snapshot snapshot) {
        String root = snapshot.plan().targetDirectory();
        if (snapshot.files().isEmpty() || !snapshot.directoryIds().isEmpty()) throw blocked();
        for (String path : snapshot.cloudPaths().keySet()) {
            if (!path.startsWith(root + "/") || openList.usesPat(root) != openList.usesPat(path)) throw blocked();
        }
    }

    private CloudDrive2ClientException blocked() {
        return new CloudDrive2ClientException("整理证据冲突、身份缺失或写入结果未结清；仅允许只读核对，禁止重发");
    }

    /** 映射命名空间禁止重叠，因此共同祖先可映射才证明整个计划属于同一目标。 */
    private void validatePlanMapping(LibraryOrganizationPlan plan) {
        Set<String> paths = new LinkedHashSet<>(initialSourcePaths(plan));
        paths.add(plan.targetDirectory());
        plan.renames().forEach(operation -> paths.add(operation.targetPath()));
        plan.moves().forEach(operation -> {
            paths.add(operation.sourcePath());
            paths.add(operation.targetDirectory());
        });
        String commonRoot = normalizePath(plan.targetDirectory());
        for (String path : paths) {
            toCloudDrivePath(path);
            String normalized = normalizePath(path);
            while (!normalized.equals(commonRoot) && !normalized.startsWith(commonRoot + "/")) {
                if ("/".equals(commonRoot)) {
                    break;
                }
                commonRoot = parentPath(commonRoot);
            }
        }
        toCloudDrivePath(commonRoot);
    }

    private Set<String> initialSourcePaths(LibraryOrganizationPlan plan) {
        Map<String, String> initialPathByRenamedTarget = new LinkedHashMap<>();
        for (RenameOperation rename : plan.renames()) {
            initialPathByRenamedTarget.put(rename.targetPath(), rename.sourcePath());
        }
        Set<String> sourcePaths = new LinkedHashSet<>(initialPathByRenamedTarget.values());
        for (MoveOperation move : plan.moves()) {
            sourcePaths.add(initialPathByRenamedTarget.getOrDefault(move.sourcePath(), move.sourcePath()));
        }
        plan.deletions().forEach(operation -> sourcePaths.add(operation.path()));
        return sourcePaths;
    }

    private void awaitTargetManifest(LibraryOrganizationPlan plan) {
        Set<String> expectedTargetPaths = new LinkedHashSet<>();
        for (String expectedTargetName : plan.expectedTargetNames()) {
            expectedTargetPaths.add(join(plan.targetDirectory(), expectedTargetName));
        }
        awaitFinalTargetPathsPresent(expectedTargetPaths);

        Set<String> deletedPaths = new LinkedHashSet<>();
        plan.deletions().forEach(operation -> deletedPaths.add(operation.path()));
        awaitPathsAbsent(deletedPaths, "CD2 删除结果可见性超时");
    }

    private void cleanupEmptySourceDirectories(LibraryOrganizationPlan plan) {
        String targetDirectory = normalizePath(plan.targetDirectory());
        Set<String> candidates = new LinkedHashSet<>();
        for (MoveOperation move : plan.moves()) {
            addCleanupCandidates(candidates, targetDirectory, parentPath(move.sourcePath()));
        }
        plan.deletions().forEach(operation ->
                addCleanupCandidates(candidates, targetDirectory, parentPath(operation.path())));
        candidates.stream()
                .sorted(Comparator.comparingInt(String::length).reversed())
                .filter(candidate -> !plan.cleanupExcludedDirectories().contains(candidate))
                .forEach(candidate -> {
                    String cloudDriveCandidate = toCloudDrivePath(candidate);
                    try {
                        if (fileOperations.list(cloudDriveCandidate, true).isEmpty()) {
                            fileOperations.delete(List.of(cloudDriveCandidate));
                        }
                    } catch (CloudDrive2ClientException exception) {
                        if (exception.getStatusCode() != Status.Code.NOT_FOUND) {
                            throw exception;
                        }
                    }
                });
    }

    private void addCleanupCandidates(Set<String> candidates, String targetDirectory, String sourceDirectory) {
        String current = normalizePath(sourceDirectory);
        while (!current.equals(targetDirectory) && current.startsWith(targetDirectory + "/")) {
            candidates.add(current);
            current = parentPath(current);
        }
    }

    private void awaitPathsPresent(Set<String> ingestPaths, String timeoutMessage) {
        if (ingestPaths.isEmpty()) {
            return;
        }
        Set<String> missing = new LinkedHashSet<>();
        awaitCondition(() -> {
            missing.clear();
            missing.addAll(missingPathsAfterForcedRefresh(ingestPaths));
            return missing.isEmpty();
        }, timeoutMessage, missing);
    }

    private void awaitFinalTargetPathsPresent(Set<String> ingestPaths) {
        if (ingestPaths.isEmpty() || missingPathsFromCache(ingestPaths).isEmpty()) {
            return;
        }
        awaitPathsPresent(ingestPaths, "CD2 目标文件完整性校验超时");
    }

    private void awaitPathsAbsent(Set<String> ingestPaths, String timeoutMessage) {
        if (ingestPaths.isEmpty()) {
            return;
        }
        Set<String> remaining = new LinkedHashSet<>();
        awaitCondition(() -> {
            remaining.clear();
            remaining.addAll(existingPaths(ingestPaths));
            return remaining.isEmpty();
        }, timeoutMessage, remaining);
    }

    private Set<String> missingPathsAfterForcedRefresh(Set<String> ingestPaths) {
        Set<String> missing = new LinkedHashSet<>();
        for (Map.Entry<String, Set<String>> entry : namesByParent(ingestPaths).entrySet()) {
            Set<String> visibleNames = forcedVisibleNamesWithAncestorRecovery(entry.getKey());
            addMissingPaths(missing, entry, visibleNames);
        }
        return missing;
    }

    private Set<String> missingPathsFromCache(Set<String> ingestPaths) {
        Set<String> missing = new LinkedHashSet<>();
        for (Map.Entry<String, Set<String>> entry : namesByParent(ingestPaths).entrySet()) {
            Set<String> visibleNames = cachedVisibleNamesWithAncestorRecovery(entry.getKey());
            addMissingPaths(missing, entry, visibleNames);
        }
        return missing;
    }

    private void addMissingPaths(
            Set<String> missing,
            Map.Entry<String, Set<String>> expectedNamesByDirectory,
            Set<String> visibleNames
    ) {
        if (visibleNames == null) {
            expectedNamesByDirectory.getValue().forEach(name ->
                    missing.add(join(expectedNamesByDirectory.getKey(), name)));
            return;
        }
        for (String name : expectedNamesByDirectory.getValue()) {
            if (!visibleNames.contains(name)) {
                missing.add(join(expectedNamesByDirectory.getKey(), name));
            }
        }
    }

    private Set<String> forcedVisibleNamesWithAncestorRecovery(String ingestDirectory) {
        String cloudDriveDirectory = toCloudDrivePath(ingestDirectory);
        try {
            return forcedVisibleNames(cloudDriveDirectory);
        } catch (CloudDrive2ClientException exception) {
            if (exception.getStatusCode() != Status.Code.NOT_FOUND) {
                throw exception;
            }
        }

        refreshAncestorDirectories(ingestDirectory);
        try {
            return forcedVisibleNames(cloudDriveDirectory);
        } catch (CloudDrive2ClientException exception) {
            if (exception.getStatusCode() == Status.Code.NOT_FOUND) {
                return null;
            }
            throw exception;
        }
    }

    private Set<String> cachedVisibleNamesWithAncestorRecovery(String ingestDirectory) {
        String cloudDriveDirectory = toCloudDrivePath(ingestDirectory);
        try {
            return cachedVisibleNames(cloudDriveDirectory);
        } catch (CloudDrive2ClientException exception) {
            if (exception.getStatusCode() != Status.Code.NOT_FOUND) {
                throw exception;
            }
        }

        refreshAncestorDirectories(ingestDirectory);
        try {
            return cachedVisibleNames(cloudDriveDirectory);
        } catch (CloudDrive2ClientException exception) {
            if (exception.getStatusCode() == Status.Code.NOT_FOUND) {
                return null;
            }
            throw exception;
        }
    }

    private Set<String> forcedVisibleNames(String cloudDriveDirectory) {
        return fileOperations.list(cloudDriveDirectory, true).stream()
                .map(CloudDrive2FileEntry::name)
                .collect(LinkedHashSet::new, Set::add, Set::addAll);
    }

    private Set<String> cachedVisibleNames(String cloudDriveDirectory) {
        return fileOperations.list(cloudDriveDirectory, false).stream()
                .map(CloudDrive2FileEntry::name)
                .collect(LinkedHashSet::new, Set::add, Set::addAll);
    }

    private void refreshAncestorDirectories(String ingestDirectory) {
        var paths = targetRegistry.organizationPaths(ingestDirectory, properties);
        String cloudDriveDirectory = paths.fromIngest(ingestDirectory);
        String cloudDrivePrefix = paths.root();
        String relativeDirectory = cloudDriveDirectory.substring(cloudDrivePrefix.length());
        String current = cloudDrivePrefix;
        for (String segment : relativeDirectory.split("/")) {
            if (segment.isBlank()) {
                continue;
            }
            try {
                fileOperations.list(current, true);
            } catch (CloudDrive2ClientException exception) {
                if (exception.getStatusCode() == Status.Code.NOT_FOUND) {
                    return;
                }
                throw exception;
            }
            current = join(current, segment);
        }
    }

    private Set<String> existingPaths(Set<String> ingestPaths) {
        Set<String> existing = new LinkedHashSet<>();
        for (Map.Entry<String, Set<String>> entry : namesByParent(ingestPaths).entrySet()) {
            Set<String> visibleNames;
            try {
                visibleNames = fileOperations.list(toCloudDrivePath(entry.getKey()), true).stream()
                        .map(CloudDrive2FileEntry::name)
                        .collect(LinkedHashSet::new, Set::add, Set::addAll);
            } catch (CloudDrive2ClientException exception) {
                if (exception.getStatusCode() == Status.Code.NOT_FOUND) {
                    continue;
                }
                throw exception;
            }
            for (String name : entry.getValue()) {
                if (visibleNames.contains(name)) {
                    existing.add(join(entry.getKey(), name));
                }
            }
        }
        return existing;
    }

    private Map<String, Set<String>> namesByParent(Set<String> paths) {
        Map<String, Set<String>> result = new LinkedHashMap<>();
        for (String path : paths) {
            result.computeIfAbsent(parentPath(path), ignored -> new LinkedHashSet<>()).add(fileName(path));
        }
        return result;
    }

    private void awaitCondition(
            BooleanSupplier condition,
            String timeoutMessage,
            Set<String> incompletePaths
    ) {
        Instant deadline = Instant.now().plus(properties.getVisibilityTimeout());
        do {
            if (condition.getAsBoolean()) {
                return;
            }
            sleep(properties.getVisibilityPollInterval());
        } while (Instant.now().isBefore(deadline));
        throw new CloudDrive2ClientException(timeoutMessage + ": " + String.join(", ", incompletePaths));
    }

    private void sleep(Duration duration) {
        try {
            Thread.sleep(duration.toMillis());
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new CloudDrive2ClientException("等待 CloudDrive2 目录可见时任务被中断");
        }
    }

    private String toCloudDrivePath(String ingestPath) {
        return targetRegistry.organizationPaths(ingestPath, properties).fromIngest(ingestPath);
    }

    private List<MoveEvidence> captureMoveEvidence(List<MoveOperation> operations, String targetDirectory) {
        String sourceDirectory = toCloudDrivePath(parentPath(operations.get(0).sourcePath()));
        String cloudTargetDirectory = toCloudDrivePath(targetDirectory);
        Map<String, CloudDrive2FileEntry> sources = entriesByName(fileOperations.list(sourceDirectory, true));
        Map<String, CloudDrive2FileEntry> targets = entriesByName(fileOperations.list(cloudTargetDirectory, true));
        List<MoveEvidence> evidence = new ArrayList<>();
        for (MoveOperation operation : operations) {
            String name = fileName(operation.sourcePath());
            CloudDrive2FileEntry source = entryByName(sources, name);
            if (source == null || source.size() < 0) {
                throw new CloudDrive2ClientException("CD2 移动源身份或字节不可见，拒绝写入: " + operation.sourcePath());
            }
            if (containsNameIgnoreCase(targets, name)) {
                throw new CloudDrive2ClientException("CD2 移动目标存在冲突，拒绝写入: " + join(targetDirectory, name));
            }
            evidence.add(new MoveEvidence(toCloudDrivePath(operation.sourcePath()), cloudTargetDirectory,
                    name, source.size(), source.id(), source.directory()));
        }
        return List.copyOf(evidence);
    }

    private boolean containsNameIgnoreCase(Map<String, CloudDrive2FileEntry> entries, String name) {
        return entries.keySet().stream().anyMatch(existing -> existing.equalsIgnoreCase(name));
    }

    private CloudDrive2FileEntry entryByName(Map<String, CloudDrive2FileEntry> entries, String name) {
        return entries.entrySet().stream().filter(entry -> entry.getKey().equalsIgnoreCase(name))
                .map(Map.Entry::getValue).findFirst().orElse(null);
    }

    private void reconcileMoveFailure(List<MoveEvidence> evidence, CloudDrive2ClientException originalFailure,
                                      LibraryOrganizationProgressObserver progressObserver) {
        // CD2 IDs encode paths. Neither a nonempty ID nor source-present/target-absent can settle
        // an accepted legacy batch or authorize compensation. Movie/TV use the durable official identity path.
        progressObserver.record("CD2 移动结果未知，保留文件和原始异常；禁止基于路径 ID 补发", "count=" + evidence.size());
        throw originalFailure;
    }


    // 大小写别名、重复项或路径不一致的上游目录不能作为残余写入的证据。
    private Map<String, CloudDrive2FileEntry> entriesByName(List<CloudDrive2FileEntry> entries) {
        Map<String, CloudDrive2FileEntry> result = new LinkedHashMap<>();
        for (CloudDrive2FileEntry entry : entries) {
            if (containsNameIgnoreCase(result, entry.name())) {
                throw new CloudDrive2ClientException("CD2 目录清单存在重名冲突: " + entry.name());
            }
            result.put(entry.name(), entry);
        }
        return result;
    }

    private String moveFailureDetail(CloudDrive2ClientException failure, List<MoveEvidence> evidence) {
        return "status=" + failure.getStatusCode() + ", error=" + failure.getMessage()
                + ", evidence=" + evidence.stream().map(move -> move.name() + "(" + move.size() + "," + move.id() + ")").toList();
    }

    private String moveFailureEvidence(List<MoveEvidence> evidence, MoveObservation observation) {
        return evidence.stream().map(move -> move.name() + " source="
                + (observation.sources().containsKey(move.name()) ? "present" : "absent")
                + " target=" + (observation.targets().containsKey(move.name()) ? "present" : "absent")).toList().toString();
    }

    private record MoveEvidence(String sourcePath, String targetDirectory, String name, long size, String id,
                                boolean directory) {
    }

    private record MoveObservation(Map<String, CloudDrive2FileEntry> sources,
                                   Map<String, CloudDrive2FileEntry> targets) {
    }

    private record MoveRequestGroup(String sourceDirectory, String targetDirectory) {
    }
}
