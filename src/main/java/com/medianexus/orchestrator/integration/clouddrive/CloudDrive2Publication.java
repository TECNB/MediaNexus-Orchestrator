package com.medianexus.orchestrator.integration.clouddrive;

import static com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.fileName;
import static com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.join;
import static com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.normalizePath;
import static com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.parentPath;

import com.medianexus.orchestrator.config.CloudDrive2Properties;
import com.medianexus.orchestrator.integration.openlist.OpenListClient;
import com.medianexus.orchestrator.integration.openlist.OpenListFileInfo;
import com.medianexus.orchestrator.service.organization.RecordedFileActions;
import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.ActionState;
import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.Checkpoint;
import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.FileEvidence;
import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.Snapshot;
import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.OldVideo;
import com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan;
import com.medianexus.orchestrator.service.settings.targets.IngestTargetRegistry;
import com.medianexus.orchestrator.integration.clouddrive.CloudDrive2PublicationSteps.FileBatch;
import io.grpc.Status;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** 仅操作同盘专属暂存区。CD2 的 ID 随路径改变，恢复依据是已冻结的完整清单和已提交的写入意图。 */
final class CloudDrive2Publication implements AutoCloseable {
    private final CloudDrive2PublicationTiming timing;
    static final String ADULT_FILES = "CD2_ADULT_FILES";
    private static final String ADULT_DIRECTORY = "CD2_ADULT_DIRECTORY";

    private static boolean adultPlan(Snapshot snapshot) {
        return ADULT_FILES.equals(snapshot.provider()) || ADULT_DIRECTORY.equals(snapshot.provider());
    }
    static final String PROVIDER = "CD2_STAGED";
    private static final int MAX_TREE_ENTRIES = 20_000;
    private static final int MAX_TREE_DEPTH = 64;
    static final long DIRECTORY = -1;
    private String lastDifference;
    private final PublishedDirectory published;
    private final CloudDrive2FileOperations files;
    private final CloudDrive2Properties properties;
    private final IngestTargetRegistry registry;
    private final OpenListClient accounts;
    private final IngestTargetRegistry.OrganizationPaths paths;

    CloudDrive2Publication(CloudDrive2FileOperations files, CloudDrive2Properties properties,
                           IngestTargetRegistry registry, OpenListClient accounts,
                           IngestTargetRegistry.OrganizationPaths paths, CloudDrive2PublicationTiming timing) {
        this.timing = timing;
        this.files = files;
        this.properties = properties;
        this.registry = registry;
        this.accounts = accounts;
        this.paths = paths;
        this.published = PublishedDirectory.forAccount(paths);
    }

    @Override public void close() {
        timing.report();
    }

    void prepareStaging(String staging) {
        requireStaging(staging);
        ensureDirectory(staging);
        if (!list(staging, accounts.usesAdultPat(staging) ? new View() : fresh("stagingEmpty")).isEmpty()) throw blocked("任务暂存目录非空");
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
            try {
                if (present(read(parent, false, "mkdirLookup"), parent, name)) continue;
            } catch (CloudDrive2ClientException failure) {
                if (!stalePath(failure)) throw failure;
            }
            if (fresh("mkdirGuard").directoryPresent(parent, name)) continue;
            writeAndConfirm("mkdir", () -> files.createFolder(parent, name),
                    view -> verified(() -> view.check(parent,
                            entries -> present(entries, parent, name) ? null : "缺少新建目录") == null));
        }
    }

    List<OpenListFileInfo> readStaging(String staging) {
        requireStaging(staging);
        boolean adult = accounts.usesAdultPat(staging);
        var previous = new LinkedHashMap<String, Long>();
        return await("handoff", "核对下载清单", () -> {
            Tree tree = verified(() -> readTree(staging, !adult && previous.isEmpty() ? fresh("patHandoff") : new View()));
            if (!tree.manifest().equals(previous)) {
                previous.clear();
                previous.putAll(tree.manifest());
                return null;
            }
            List<OpenListFileInfo> found = new ArrayList<>();
            tree.manifest().forEach((path, size) -> {
                if (size != DIRECTORY) found.add(new OpenListFileInfo(fileName(path), size, false, parentPath(path), tree.identities().get(path)));
            });
            return found.isEmpty() ? null : List.copyOf(found);
        }, "CD2 暂存文件清单尚未稳定");
    }

    Snapshot capture(LibraryOrganizationPlan plan) {
        return capture(plan, Map.of(), false);
    }

    Snapshot capture(LibraryOrganizationPlan plan, Map<String, Long> retained, boolean supplement) {
        return capture(plan, retained, supplement, Map.of(), Map.of());
    }

    Snapshot capture(LibraryOrganizationPlan plan, Map<String, Long> retained, boolean supplement,
                     Map<String, OldVideo> replaced, Map<String, String> staged) {
        String proof = registry.organizationNamespaceProof();
        String stage = plan.publication().stagingDirectory();
        String account = accountProof(stage, plan.targetDirectory());
        List<FileEvidence> evidence = evidence(plan);
        var expected = new LinkedHashMap<String, Long>();
        plan.publication().entries().forEach(entry -> expected.put(entry.sourcePath(), entry.bytes()));
        Tree source = await("handoff", "核对暂存文件与大小", () -> {
            Tree tree = verified(() -> readTree(stage, new View()));
            for (var item : tree.manifest().entrySet()) {
                if (item.getValue() != DIRECTORY && !expected.containsKey(item.getKey()))
                    throw blocked("暂存区有计划外文件");
            }
            int matched = (int) expected.entrySet().stream().filter(tree.manifest().entrySet()::contains).count();
            timing.files(matched, expected.size());
            return matched == expected.size() ? tree : null;
        }, "CD2 暂存源文件或大小与计划不符");
        evidence = evidence.stream().map(f -> new FileEvidence(f.originalPath(), f.renamedPath(), f.finalPath(),
                replaced.isEmpty() ? null : source.identities().get(f.originalPath()),
                source.hashes().get(f.originalPath()), f.bytes())).toList();
        if (!replaced.isEmpty()) {
            var videos = plan.publication().entries().stream().filter(e -> "VIDEO".equals(e.kind()))
                    .map(e -> e.sourcePath()).collect(java.util.stream.Collectors.toSet());
            if (!videos.equals(staged.keySet()) || videos.size() != replaced.size()
                    || staged.entrySet().stream().anyMatch(e -> !e.getValue().equals(source.identities().get(e.getKey()))))
                throw blocked("暂存正片身份或数量已变化");
        }
        timing.begin("publish", "核验目标目录及已有文件", null);
        String destination = paths.fromIngest(plan.targetDirectory());
        boolean adult = accounts.usesAdultPat(stage) && !supplement && retained.isEmpty() && replaced.isEmpty();
        var baseline = adult ? new View() : fresh("targetCapture");
        boolean emptySeason = supplement && retained.isEmpty() || retained.isEmpty() && plan.publication().entries().stream()
                .anyMatch(entry -> "VIDEO".equals(entry.kind()) && entry.episode() != null)
                && baseline.directoryPresent(parentPath(destination), fileName(destination));
        String mappedStage = paths.fromIngest(stage);
        var directories = new LinkedHashMap<>(source.directoryIds());
        baseline.entries(parentPath(mappedStage)).stream().filter(e -> mappedStage.equals(e.fullPath()))
                .map(CloudDrive2FileEntry::stamp).filter(id -> id != null && !id.isBlank()).findFirst()
                .ifPresent(id -> directories.put(stage, id));
        // 同一父目录且不含旁版时沿用整目录发布，避免将一次移动拆成多个文件操作。
        boolean whole = evidence.stream().map(file -> parentPath(file.originalPath())).distinct().count() == 1
                && plan.publication().entries().stream().noneMatch(entry -> "RETAIN".equals(entry.kind()));
        String provider = !adult ? PROVIDER : whole ? ADULT_DIRECTORY : ADULT_FILES;
        Snapshot snapshot = new Snapshot(plan, proof, mappings(plan, evidence), evidence, provider,
                directories, account, retained, emptySeason && replaced.isEmpty(), false, replaced);
        var layout = new CloudDrive2PublicationSteps(snapshot, files);
        // 同一轮捕获只枚举一次暂存树，额外核验根的归属和正式目标。
        if (!layout.initial().entrySet().containsAll(source.manifest().entrySet())
                || !baseline.directoryPresent(parentPath(paths.fromIngest(stage)), fileName(stage))
                || !matches(layout.roots().stream().filter(path -> !path.equals(stage)).toList(), layout.initial(), baseline))
            throw blocked("源清单变化或发布目标已存在");
        return snapshot;
    }

    private CloudDrive2PublicationSteps recoveryLayout(Snapshot snapshot, Map<String, ActionState> actions) {
        var layout = validated(snapshot);
        if (!snapshot.vacateEmptySeason()) return layout;
        var last = layout.steps().get(layout.steps().size() - 1);
        if (!last.operation().equals("cleanupEmpty") || actions.containsKey(last.key())) return layout;
        var vacated = layout.steps().stream().anyMatch(step -> step.operation().equals("vacate")
                && actions.get(step.key()) == ActionState.DONE);
        if (!vacated) return layout;
        String parked = last.sources().get(0);
        String mapped = paths.fromIngest(parked);
        timing.begin("vacate", "核查旧任务暂移的空目录", null);
        if (!fresh("parkedParent").directoryPresent(parentPath(mapped), fileName(mapped))) return layout;
        try {
            read(mapped, true, "parkedCheck");
        } catch (CloudDrive2ClientException failure) {
            // 非 207 不证明为空。保留这个已隔离的旧目录，绝不把读取异常当作删除许可。
            if (failure.getStatusCode() != Status.Code.INTERNAL || !String.valueOf(failure.getMessage()).contains("list response code not 207"))
                throw failure;
            layout.preserveParkedDirectory(parked);
            timing.retainedParked();
        }
        return layout;
    }

    void resume(Snapshot snapshot, Map<String, ActionState> actions, Checkpoint checkpoint) {
        var layout = recoveryLayout(snapshot, actions);
        if (adultPlan(snapshot)) {
            resumeAdult(snapshot, layout, actions, checkpoint);
            return;
        }
        var recorded = new RecordedFileActions(actions, checkpoint);
        var expected = new LinkedHashMap<>(layout.initial());
        int next = replay(layout, actions, expected);
        if (next == layout.steps().size() - 1 && defer(layout.steps().get(next), checkpoint)) return;
        if (next < layout.steps().size() && actions.get(layout.steps().get(next).key()) == ActionState.SENT) {
            var pending = layout.steps().get(next++);
            var before = new LinkedHashMap<>(expected);
            pending.apply(expected);
            var result = expected;
            timing.begin(pending.operation(), "续接前核对" + operationLabel(pending.operation()), null);
            recorded.confirm(pending.key(), () -> {
                if (pending.write() instanceof FileBatch batch) {
                    new FileWave(snapshot, layout, pending, batch, result).recheck(checkpoint);
                    return;
                }
                if (retryPublish(snapshot, layout, pending, before, result, checkpoint)) return;
                if (checkpoint instanceof CloudDrive2LibraryOrganizer.AutomaticRecovery recovery) {
                    if (!matches(layout.roots(), result, new View())) throw blocked("等待双端清单一致 · " + lastDifference);
                    recovery.confirmObservation(pending.key(), () -> {
                        if (!matches(layout.roots(), result, formalView(snapshot)))
                            throw blocked("正式目录与双端观测不一致 · " + lastDifference);
                    });
                    return;
                }
                awaitManifest(layout, result, "sentRecovery");
            });
        } else if (checkpoint instanceof CloudDrive2LibraryOrganizer.AutomaticRecovery recovery) {
            // 无延期清理的计划在重启后会先读完整清单，不能把仅完成前几批当作终验。
            if (next == layout.steps().size()) recovery.checkingFinalManifest();
            if (!matches(layout.roots(), expected, new View())) throw blocked("源与目标清单不符 · " + lastDifference);
        } else awaitManifest(layout, expected, next == 0 ? "sourceGate" : "resume");
        var firstSources = fresh("freezeSources");
        if (next == 0 && !snapshot.replaced().isEmpty()) {
            var source = readTree(snapshot.plan().publication().stagingDirectory(), firstSources);
            for (var file : snapshot.files()) {
                if (file.providerFileId() == null || !file.providerFileId().equals(source.identities().get(file.originalPath())))
                    throw blocked("暂存文件已变化，未开始替换");
            }
        }
        for (int i = next; i < layout.steps().size(); i++) {
            var step = layout.steps().get(i);
            if (i == layout.steps().size() - 1 && defer(step, checkpoint)) return;
            requireMapping(snapshot);
            var after = new LinkedHashMap<>(expected);
            step.apply(after);
            var touched = changedParents(expected, after);
            // 自动恢复在 SENT 提交后仍有独立写前门禁，避免在提交前重复强刷整树。
            if (!(checkpoint instanceof CloudDrive2LibraryOrganizer.AutomaticRecovery) && i > next
                    && (step.operation().equals("publish") || step.operation().equals("removeOld") || step.publishesFiles()))
                awaitManifest(layout, expected, step.operation() + "Gate");
            timing.begin(step.operation(), operationLabel(step.operation()) + "前核验", null);
            checkpoint.scope(step.key(), step.operation(), step.sources(), step.targets());
            if (checkpoint instanceof CloudDrive2LibraryOrganizer.AutomaticRecovery recovery && step.write() instanceof FileBatch) {
                var stamps = sourceStamps(step, i == next ? firstSources : fresh("freezeSources"),
                        java.util.stream.IntStream.range(0, step.sources().size()).boxed().toList());
                // 部分身份不能作为完整发送范围，否则缺失的身份会被误计为移动进展。
                recovery.freezeSources(stamps.size() == step.sources().size() ? stamps : Map.of());
            }
            var before = expected;
            recorded.start(step.key(), () -> {
                // 意图提交期间可能有迟到文件，删除前重新核对被删除子树，不能复用上一波的结果。
                try {
                    if (step.affectsTree() && !safeToWrite(snapshot, layout, step, before, after, touched))
                        throw blocked("写入前目录清单已改变，保留现场 · " + lastDifference);
                } catch (RuntimeException unsent) {
                    checkpoint.blockedBeforeWrite(step.key());
                    throw unsent;
                }
                timing.end();
                if (step.write() instanceof FileBatch batch) {
                    new FileWave(snapshot, layout, step, batch, after).execute(checkpoint);
                    return;
                }
                if (checkpoint instanceof CloudDrive2LibraryOrganizer.AutomaticRecovery) {
                    observeWrite(step, layout, after, checkpoint);
                    return;
                }
                writeAndConfirm(step.operation(), () -> {
                    step.write().run();
                    checkpoint.returned(step.key());
                }, view -> matches(layout.roots(), after,
                        step.operation().equals("removeOld") ? fresh("removed") : view));
            });
            expected = after;
        }
    }

    private void resumeAdult(Snapshot snapshot, CloudDrive2PublicationSteps layout, Map<String, ActionState> actions,
                             Checkpoint checkpoint) {
        var expected = new LinkedHashMap<>(layout.initial());
        var primary = new LinkedHashMap<>(actions);
        for (var step : layout.steps()) {
            if (!step.publishesFiles()) continue;
            for (String prefix : List.of("retry:", "duplicate:")) {
                if (primary.remove(prefix + step.key()) != null && !actions.containsKey(step.key()))
                    throw blocked("缺少原移动断点");
            }
        }
        int next = replay(layout, primary, expected);
        var recorded = new RecordedFileActions(actions, checkpoint);
        for (int i = next; i < layout.steps().size(); i++) {
            var step = layout.steps().get(i);
            requireMapping(snapshot);
            var after = new LinkedHashMap<>(expected);
            step.apply(after);
            var before = expected;
            if (recorded.unregistered(step.key())) {
                var gate = new View();
                requireAdultManifest(snapshot, layout, before, gate);
                if (io.grpc.Context.current().isCancelled()) throw blocked("本轮核验时间已用尽");
                recorded.start(step.key(), () -> {
                    if (step.publishesFiles()) {
                        var source = adultEntry(step.sources().get(0), gate);
                        if (source.stamp() != null && !source.stamp().isBlank())
                            checkpoint.save("source:" + step.key() + ":" + source.stamp(), ActionState.DONE);
                    }
                    if ("discard".equals(step.operation()) || "cleanup".equals(step.operation())) {
                        var guard = fresh(step.operation());
                        requireAdultManifest(snapshot, layout, before, guard);
                        for (String source : step.sources()) {
                            String stamp = adultEntry(source, gate).stamp();
                            if (stamp == null || stamp.isBlank() || !stamp.equals(adultEntry(source, guard).stamp())
                                    || "cleanup".equals(step.operation()) && !stamp.equals(snapshot.directoryIds().get(source)))
                                throw blocked("暂存附件身份变化");
                        }
                    }
                    var failure = submit(step.operation(), step.write());
                    if (step.publishesFiles()) saveReceipt(checkpoint, step.key(), failure);
                    var view = new View();
                    requireAdultManifest(snapshot, layout, after, view);
                    if (failure != null && step.publishesFiles()) requireMovedIdentity(snapshot, step, view);
                });
            } else {
                recorded.confirm(step.key(), () -> {
                    if (step.publishesFiles())
                        reconcileAdultMove(snapshot, layout, step, before, after, actions, recorded, checkpoint);
                    else requireAdultManifest(snapshot, layout, after, new View());
                });
            }
            expected = after;
        }
    }

    private void requireAdultManifest(Snapshot snapshot, CloudDrive2PublicationSteps layout,
                                      Map<String, Long> expected, View view) {
        if (!matches(layout.roots(), expected, view)) throw blocked("Adult 双端清单未确认");
        for (var file : snapshot.files()) {
            if (file.gcid() == null) continue;
            String path = expected.containsKey(file.finalPath()) ? file.finalPath()
                    : expected.containsKey(file.originalPath()) ? file.originalPath() : file.renamedPath();
            if (!expected.containsKey(path)) {
                // 整目录已改名但尚未移出暂存区。
                var paths = expected.keySet().stream().filter(candidate -> fileName(candidate).equals(fileName(file.finalPath()))
                        && expected.get(candidate) == file.bytes()).toList();
                if (paths.size() != 1) throw blocked("Adult 目录改名后文件归属不明");
                path = paths.get(0);
            }
            if (!file.gcid().equals(adultEntry(path, view).hash())) throw blocked("Adult 文件摘要变化");
        }
    }

    private CloudDrive2FileEntry adultEntry(String path, View view) {
        return list(parentPath(path), view).stream().filter(entry -> entry.name().equals(fileName(path)))
                .findFirst().orElse(null);
    }

    private FileEvidence movedFile(Snapshot snapshot, CloudDrive2PublicationSteps.Step step) {
        return snapshot.files().stream().filter(file -> file.finalPath().equals(step.targets().get(0)))
                .findFirst().orElseThrow();
    }

    private void requireMovedIdentity(Snapshot snapshot, CloudDrive2PublicationSteps.Step step, View view) {
        var file = movedFile(snapshot, step);
        if (file.gcid() == null || !file.gcid().equals(adultEntry(file.finalPath(), view).hash()))
            throw blocked("无法核实移动文件身份");
    }

    private void saveReceipt(Checkpoint checkpoint, String key, CloudDrive2ClientException failure) {
        if (failure == null) checkpoint.save("returned:" + key, ActionState.DONE);
        else if (failure instanceof CloudDrive2MoveFailure move && move.returnedError())
            checkpoint.save("rejected:" + key, ActionState.DONE);
    }

    private void reconcileAdultMove(Snapshot snapshot, CloudDrive2PublicationSteps layout,
            CloudDrive2PublicationSteps.Step step, Map<String, Long> before, Map<String, Long> after,
            Map<String, ActionState> actions, RecordedFileActions recorded, Checkpoint checkpoint) {
        var file = movedFile(snapshot, step);
        String source = file.renamedPath();
        String target = file.finalPath();
        var ordinary = new View();
        var listedSource = adultEntry(source, ordinary);
        var listedTarget = adultEntry(target, ordinary);
        String last = actions.containsKey("duplicate:" + step.key()) ? "duplicate:" + step.key()
                : actions.containsKey("retry:" + step.key()) ? "retry:" + step.key() : step.key();
        boolean rejectedTargetOnly = listedSource == null && listedTarget != null && file.gcid() == null
                && last.equals(step.key()) && actions.get("rejected:" + last) == ActionState.DONE;
        if (listedSource == null && listedTarget != null && !rejectedTargetOnly) {
            requireAdultManifest(snapshot, layout, after, ordinary);
            if (file.gcid() != null || actions.get("returned:" + last) != ActionState.DONE)
                requireMovedIdentity(snapshot, step, ordinary);
            return;
        }
        // 未知回执后仍只见原文件，不能排除远端正在执行，也没有列表矛盾需要 PAT 仲裁。
        if (listedSource != null && listedTarget == null && actions.get("returned:" + last) != ActionState.DONE
                && actions.get("rejected:" + last) != ActionState.DONE)
            throw blocked("原移动回执未知，只读复核");
        // 普通列表与已发移动矛盾。PAT 只能核实身份，不能单独授权 CD2 写入。

        OpenListClient.FileIdentity original;
        OpenListClient.FileIdentity destination;
        try (var round = accounts.identityRound()) {
            if (file.gcid() == null) {
                String stage = snapshot.plan().publication().stagingDirectory();
                String id = accounts.organizationDirectoryId(stage);
                if (id == null || id.isBlank() || actions.get(CloudDrive2LibraryOrganizer.adultStagingProof(id)) != ActionState.DONE)
                    throw blocked("PAT 暂存根身份不符");
                original = accounts.readAdultChild(source);
                destination = accounts.readAdultChild(target);
            } else {
                original = accounts.readIdentity(source);
                destination = accounts.readIdentity(target);
            }
        }
        if (original == null && file.gcid() != null && sameContent(file, destination, target)) {
            requireAdultManifest(snapshot, layout, after, refreshedMoveParents(source, target));
            return;
        }
        // 明确拒绝后缓存可能仍显示已落位。只有原暂存根下的源和空目标均获确认才刷新。
        if (rejectedTargetOnly && (!sameContent(file, original, source) || destination != null))
            throw blocked("无法核实移动文件身份");
        var view = rejectedTargetOnly ? refreshedMoveParents(source, target) : ordinary;
        var from = adultEntry(source, view);
        var to = adultEntry(target, view);
        if (!sameContent(file, original, source) || from == null
                || file.gcid() != null && !file.gcid().equals(from.hash()) || from.stamp() == null || from.stamp().isBlank()
                || actions.get("source:" + step.key() + ":" + from.stamp()) != ActionState.DONE)
            throw blocked("移动源待复核");
        var gate = new LinkedHashMap<>(before);
        String key;
        Runnable write;
        if (destination == null && to == null) {
            key = "retry:" + step.key();
            write = step.write();
        } else if (sameContent(file, destination, target) && to != null
                && (file.gcid() == null || file.gcid().equals(to.hash()))
                && original.gcid() != null && original.gcid().matches("(?i)[0-9a-f]{40}")
                && original.gcid().equalsIgnoreCase(destination.gcid())
                && !original.providerFileId().equals(destination.providerFileId())) {
            gate.put(target, file.bytes());
            key = "duplicate:" + step.key();
            write = () -> files.delete(List.of(snapshot.cloudPaths().get(source)));
        } else throw blocked("源与目标身份不一致");
        requireAdultManifest(snapshot, layout, gate, view);
        if (!recorded.unregistered(key) || actions.containsKey("duplicate:" + step.key()))
            throw blocked("补偿操作已发出，只读复核");
        recorded.start(key, () -> {
            requireMapping(snapshot);
            var latest = destination == null ? new View() : fresh("adultDuplicate");
            requireAdultManifest(snapshot, layout, gate, latest);
            if (!from.equals(adultEntry(source, latest)) || !java.util.Objects.equals(to, adultEntry(target, latest)))
                throw blocked("补偿前文件身份变化");
            var failure = submit(destination == null ? step.operation() : "discard", write);
            saveReceipt(checkpoint, key, failure);
            var observed = new View();
            requireAdultManifest(snapshot, layout, after, observed);
            if (failure != null) requireMovedIdentity(snapshot, step, observed);
        });
    }

    private View refreshedMoveParents(String source, String target) {
        return new View() {
            @Override List<CloudDrive2FileEntry> load(String path) {
                if (path.equals(paths.fromIngest(parentPath(source))) || path.equals(paths.fromIngest(parentPath(target))))
                    return read(path, true, "adultConflict");
                return super.load(path);
            }
        };
    }

    private static boolean sameContent(FileEvidence file, OpenListClient.FileIdentity identity, String path) {
        return identity != null && path.equals(identity.path()) && identity.bytes() == file.bytes()
                && (file.gcid() == null || file.gcid().equalsIgnoreCase(identity.gcid()))
                && identity.providerFileId() != null && !identity.providerFileId().isBlank();
    }

    private CloudDrive2ClientException submit(String operation, Runnable write) {
        long start = System.nanoTime();
        try {
            write.run();
            return null;
        } catch (CloudDrive2ClientException failure) {
            if (failure instanceof CloudDrive2MoveFailure move) timing.uncertainMove(operation, move);
            return failure;
        } finally {
            timing.write(operation, start);
        }
    }

    private void observeWrite(CloudDrive2PublicationSteps.Step step, CloudDrive2PublicationSteps layout,
                              Map<String, Long> after, Checkpoint checkpoint) {
        var uncertain = submit(step.operation(), step.write());
        if (uncertain == null) checkpoint.returned(step.key());
        timing.begin(step.operation(), "核对" + operationLabel(step.operation()) + "结果", null);
        try {
            if (!matches(layout.roots(), after, new View())) throw blocked("等待写后双端清单一致 · " + lastDifference);
        } catch (RuntimeException failure) {
            if (uncertain != null) failure.addSuppressed(uncertain);
            throw failure;
        }
        if (uncertain != null) throw uncertain;
    }

    private boolean defer(CloudDrive2PublicationSteps.Step step, Checkpoint checkpoint) {
        if (!"cleanup".equals(step.operation()) || !(checkpoint instanceof CloudDrive2LibraryOrganizer.AutomaticRecovery recovery))
            return false;
        recovery.deferCleanup(step.key());
        return true;
    }

    // 只接受原计划中最后一个专属暂存根清理。已发出的删除即使没有回执也只读回查。
    void cleanupStage(Snapshot snapshot, String key, Map<String, ActionState> actions, Checkpoint checkpoint) {
        var layout = validated(snapshot);
        var before = new LinkedHashMap<>(layout.initial());
        int next = replay(layout, actions, before);
        String stage = snapshot.plan().publication().stagingDirectory();
        if (next != layout.steps().size() - 1) throw blocked("清理断点顺序不符");
        var step = layout.steps().get(next);
        if (!key.equals(step.key()) || !"cleanup".equals(step.operation()) || !step.sources().equals(List.of(stage)))
            throw blocked("清理范围不符");
        if (stagePresent(snapshot, stage, before)) {
            if (actions.containsKey(key)) throw blocked("已发送删除，仅等待目录消失");
            checkpoint.scope(key, "cleanup", step.sources(), step.targets());
            checkpoint.save(key, ActionState.SENT);
            try {
                requireMapping(snapshot);
                if (!stagePresent(snapshot, stage, before)) {
                    checkpoint.save(key, ActionState.DONE);
                    return;
                }
            } catch (RuntimeException unsent) {
                checkpoint.blockedBeforeWrite(key);
                throw unsent;
            }
            // CD2 DeleteFiles 递归删除。挂载端只允许对冻结的目录逐层 rmdir。
            for (String directory : before.keySet().stream()
                    .filter(path -> path.equals(stage) || path.startsWith(stage + "/"))
                    .sorted(java.util.Comparator.reverseOrder()).toList()) {
                var relative = java.nio.file.Path.of(paths.ingest()).relativize(java.nio.file.Path.of(directory));
                var mount = java.nio.file.Path.of(paths.media());
                if (!paths.fromMedia(mount.resolve(relative).toString()).equals(paths.fromIngest(directory)))
                    throw blocked("清理挂载路径不符");
                files.removeEmptyDirectory(mount, relative);
            }
            checkpoint.returned(key);
            if (stagePresent(snapshot, stage, before)) throw blocked("等待清理结果");
        }
        checkpoint.save(key, ActionState.DONE);
    }

    private boolean stagePresent(Snapshot snapshot, String stage, Map<String, Long> before) {
        var view = fresh("cleanupStage");
        String mapped = paths.fromIngest(stage);
        if (!view.directoryPresent(parentPath(mapped), fileName(mapped))) {
            if (fresh("cleanupAbsent").directoryPresent(parentPath(mapped), fileName(mapped)))
                throw blocked("暂存目录可见性尚未稳定");
            return false;
        }
        if (!matches(Set.of(stage), before, view)) throw blocked("暂存目录有新增内容");
        for (var item : before.entrySet()) {
            String path = item.getKey();
            if (!path.equals(stage) && !path.startsWith(stage + "/")) continue;
            String stamp = snapshot.directoryIds().get(path);
            String cloud = paths.fromIngest(path);
            if (item.getValue() != DIRECTORY || stamp == null || stamp.isBlank()
                    || view.entries(parentPath(cloud)).stream().noneMatch(e -> e.directory()
                    && cloud.equals(e.fullPath()) && stamp.equals(e.stamp())))
                throw blocked("暂存目录身份变化或仍有文件");
        }
        return true;
    }

    private Map<Integer, String> sourceStamps(CloudDrive2PublicationSteps.Step step, View view, List<Integer> indices) {
        var stamps = new LinkedHashMap<Integer, String>();
        for (int index : indices) {
            String path = paths.fromIngest(step.sources().get(index));
            view.entries(parentPath(path)).stream().filter(e -> !e.directory() && path.equals(e.fullPath()))
                    .map(CloudDrive2FileEntry::stamp).filter(id -> id != null && !id.isBlank()).findFirst()
                    .ifPresent(id -> stamps.put(index, id));
        }
        return stamps;
    }

    private final class FileWave {
        private final Snapshot snapshot;
        private final CloudDrive2PublicationSteps layout;
        private final FileBatch batch;
        private final String title;
        private final String verb;
        private final CloudDrive2PublicationSteps.Step step;
        private final Map<String, Long> after;
        private final Set<String> directories = new LinkedHashSet<>();
        private final Map<String, Long> expected = new LinkedHashMap<>();
        private final Map<String, String> hashes = new LinkedHashMap<>();
        private final Map<String, String> labels = new LinkedHashMap<>();

        FileWave(Snapshot snapshot, CloudDrive2PublicationSteps layout, CloudDrive2PublicationSteps.Step step,
                 FileBatch batch, Map<String, Long> after) {
            this.layout = layout;
            this.batch = batch;
            title = switch (step.operation()) {
                case "rename" -> "暂存文件重命名";
                case "gather" -> "暂存文件归拢";
                case "supplement" -> "补集文件移动";
                case "publishFiles" -> "选中文件移动";
                default -> throw new IllegalArgumentException("未登记的文件操作");
            };
            verb = "rename".equals(step.operation()) ? "补改" : "补移";
            this.snapshot = snapshot;
            this.step = step;
            this.after = after;
            // CD2 stamp 包含路径，跨路径只比较原清单已有的同算法摘要。
            for (var file : snapshot.files()) {
                if (file.gcid() != null && file.gcid().matches("[0-9a-f]{40}"))
                    hashes.put(fileName(file.finalPath()), file.gcid());
            }
            step.sources().forEach(path -> directories.add(parentPath(path)));
            step.targets().forEach(path -> directories.add(parentPath(path)));
            after.forEach((path, size) -> {
                if (directories.contains(parentPath(path))) expected.put(path, size);
            });
            for (var entry : snapshot.plan().publication().entries()) {
                if (entry.episode() != null && entry.targetName() != null) labels.put(entry.targetName(), "第" + entry.episode() + "集"
                        + ("SUBTITLE".equals(entry.kind()) ? "字幕" : ""));
            }
        }

        private void recordResponse(Checkpoint checkpoint, CloudDrive2ClientException failure) {
            if (failure == null) checkpoint.returned(step.key());
            else if (snapshot.serialFileMoves() && failure instanceof CloudDrive2MoveFailure move && move.returnedError()
                    && checkpoint instanceof CloudDrive2LibraryOrganizer.AutomaticRecovery recovery)
                recovery.moveErrorReturned(step.key());
        }

        void execute(Checkpoint checkpoint) {
            var failure = submit(step.operation(), batch);
            recordResponse(checkpoint, failure);
            timing.begin(step.operation(), "核对" + operationLabel(step.operation()) + "结果", null);
            var check = ordinary();
            if (checkpoint instanceof CloudDrive2LibraryOrganizer.AutomaticRecovery) {
                observeResult(failure, check);
                return;
            }
            if (check != null && check.complete()) {
                if (step.publishesFiles() || failure != null) finish("普通读取已齐，双端复核未通过", failure, check);
                return;
            }
            if (failure != null) {
                // INTERNAL、超时及混合波次都不能证明服务端已停止写入。
                finish("原请求结果未知，未自动" + verb, failure, check);
                return;
            }
            check = reconcile(check, "未自动" + verb);
            if (check.complete()) return;
            if (!check.canRepair()) throw review(check, "清单不一致，未自动" + verb);
            pause();
            var confirmed = refreshed("补齐前核对两端", layout.roots());
            if (confirmed.complete()) return;
            if (!confirmed.equals(check)) throw review(confirmed, "双端状态仍在变化，未自动" + verb);
            requireMapping(snapshot);
            checkpoint.repairing(step.key());
            var failureOnRepair = submitRepair(check);
            if (failureOnRepair == null) checkpoint.returned(step.key());
            var result = ordinary();
            if (step.publishesFiles() || result == null || !result.complete() || failureOnRepair != null)
                finish("已自动" + verb + "一次", failureOnRepair, result);
        }

        private void observeResult(CloudDrive2ClientException failure, FileCheck check) {
            if (check == null) {
                var unavailable = new CloudDrive2FileReview(title + "待核查 · 双端列表不可用");
                if (failure != null) unavailable.addSuppressed(failure);
                throw unavailable;
            }
            if (failure == null && check.complete()) return;
            String reason = failure == null ? "等待下一轮双端复查" : "回执未知，等待跨缓存期复查";
            if (failure instanceof CloudDrive2MoveFailure move && move.returnedError())
                reason = "移动已返回错误，等待双端复查";
            var pending = review(check, reason);
            if (failure != null) pending.addSuppressed(failure);
            throw pending;
        }

        private void confirmObservation(CloudDrive2LibraryOrganizer.AutomaticRecovery recovery) {
            recovery.confirmObservation(step.key(), () -> {
                var independent = proof("正式目录独立核验", layout.roots(), formalView(snapshot));
                if (!independent.complete()) throw review(independent, "正式目录与双端观测不一致");
            });
        }

        void recheck(Checkpoint checkpoint) {
            var view = checkpoint instanceof CloudDrive2LibraryOrganizer.AutomaticRecovery ? new View() : fresh("recovery");
            var check = proof("核对上次操作结果", layout.roots(), view);
            if (check.complete()) {
                if (checkpoint instanceof CloudDrive2LibraryOrganizer.AutomaticRecovery recovery)
                    confirmObservation(recovery);
                return;
            }
            if (!check.canRepair()) throw review(check, "清单不一致，未" + verb);
            Map<Integer, String> stamps = sourceStamps(step, view, check.remaining());
            if (checkpoint instanceof CloudDrive2LibraryOrganizer.AutomaticRecovery recovery) {
                if (stamps.size() != check.remaining().size()) throw review(check, "缺少源文件身份，未补齐");
                if (!recovery.authorizeRepair(step.key(), step.operation(), step.sources(), step.targets(), stamps,
                        properties.getOperationTimeout().plus(properties.getVisibilityTimeout()).toMillis(), () -> {
                            // 首次差额不能只来自缓存。稳定后由登记后的 repairGate 复核整树及源身份。
                            var refreshed = fresh("repairObservation");
                            var verified = inspect(refreshed::entries);
                            if (!check.equals(verified) || !stamps.equals(sourceStamps(step, refreshed, check.remaining())))
                                throw review(verified, "普通与刷新证据矛盾，未补移");
                        }))
                    throw review(check, "等待稳定的双端证据");
            } else if (!(checkpoint instanceof CloudDrive2LibraryOrganizer.PublishRecheck manual)
                    || !manual.consumeFileRecheck(step.key(), step.operation(), step.sources(), step.targets()))
                throw review(check, "上次请求已登记，未重复提交");
            FileCheck latest;
            try {
                var latestView = fresh("repairGate");
                latest = proof("登记后复查", layout.roots(), latestView);
                if (!latest.complete()) {
                    if (!latest.equals(check) || !stamps.equals(sourceStamps(step, latestView, latest.remaining())))
                        throw review(latest, "补齐范围已变化，停止写入");
                    requireMapping(snapshot);
                }
            } catch (RuntimeException unsent) {
                if (checkpoint instanceof CloudDrive2LibraryOrganizer.AutomaticRecovery recovery) recovery.repairNotSent();
                throw unsent;
            }
            if (latest.complete()) {
                if (checkpoint instanceof CloudDrive2LibraryOrganizer.AutomaticRecovery recovery) {
                    recovery.repairNotSent();
                    confirmObservation(recovery);
                }
                return;
            }
            var failure = submitRepair(check);
            recordResponse(checkpoint, failure);
            if (checkpoint instanceof CloudDrive2LibraryOrganizer.AutomaticRecovery) {
                observeResult(failure, ordinary());
                return;
            }
            var confirmed = refreshed("本次核查已" + verb + "一次", layout.roots());
            if (!confirmed.complete()) {
                var pending = review(confirmed, "本次核查已" + verb + "一次");
                if (failure != null) pending.addSuppressed(failure);
                throw pending;
            }
        }

        private CloudDrive2ClientException submitRepair(FileCheck check) {
            timing.end();
            var failure = submit(step.operation() + "Repair", () -> batch.writeSelection().accept(check.remaining()));
            timing.begin(step.operation(), "核对" + verb + "结果", null);
            return failure;
        }

        // 同盘移动时强刷也可能短暂落后。只有读数矛盾才再取一次，不能用矛盾结果扩大补移范围。
        private FileCheck reconcile(FileCheck ordinary, String attempt) {
            // 私有目录内的核验只读涉及的目录，正式发布与中断续接才需核对全部根。
            var roots = step.publishesFiles() ? layout.roots() : Set.<String>of();
            var proof = refreshed(attempt, roots);
            if (proof.complete() || ordinary == null || ordinary.equals(proof)) return proof;
            var latest = refreshed(attempt, roots);
            if (latest.complete() || ordinary.complete() && proof.missingOnly() && latest.missingOnly()) return latest;
            if ((!latest.equals(proof) && !latest.equals(ordinary))
                    || !ordinary.remaining().containsAll(latest.remaining()))
                throw review(latest, attempt + "，两次目录结果不一致，已停止写入");
            return latest;
        }

        private void finish(String attempt, CloudDrive2ClientException failure, FileCheck ordinary) {
            String detail = failure == null ? attempt : attempt + "（" + failure.getStatusCode() + "）";
            try {
                var result = reconcile(ordinary, detail);
                if (!result.complete()) throw review(result, detail);
            } catch (CloudDrive2FileReview review) {
                if (failure != null) review.addSuppressed(failure);
                throw review;
            }
        }

        private FileCheck ordinary() {
            try {
                var view = new View();
                return inspect(hashes.isEmpty() ? view::observed : view::entries);
            } catch (CloudDrive2ClientException unavailable) {
                return null;
            }
        }

        private FileCheck refreshed(String attempt, Set<String> roots) {
            Instant deadline = Instant.now().plus(properties.getVisibilityTimeout());
            for (int round = 0; ; round++) {
                try {
                    var result = proof(attempt, roots);
                    if (!result.missingOnly() || round >= 2 || !Instant.now().isBefore(deadline)) return result;
                } catch (CloudDrive2ClientException failure) {
                    if (!stalePath(failure) || round >= 2 || !Instant.now().isBefore(deadline))
                        throw new CloudDrive2FileReview(title + "待核查 · " + attempt + "，CD2 目录核对失败（"
                                + failure.getStatusCode() + "），暂时无法确认完成数量");
                }
                pause();
            }
        }

        private FileCheck proof(String attempt, Set<String> roots) {
            return proof(attempt, roots, fresh(step.operation() + "Proof"));
        }

        private FileCheck proof(String attempt, Set<String> roots, View view) {
            var result = inspect(hashes.isEmpty() ? view::observed : view::entries);
            if (!roots.isEmpty() && (result.complete() || result.canRepair())) {
                var current = new LinkedHashMap<>(after);
                result.remaining().forEach(i -> current.put(step.sources().get(i), current.remove(step.targets().get(i))));
                if (!matches(roots, current, view))
                    throw review(result, attempt + "，其他目录清单有变化 · " + lastDifference);
            }
            return result;
        }

        private FileCheck inspect(Function<String, List<CloudDrive2FileEntry>> listing) {
            return verified(() -> {
                var actual = new LinkedHashMap<String, Long>();
                var observedHashes = new LinkedHashMap<String, String>();
                for (String directory : directories) {
                    String mapped = paths.fromIngest(directory);
                    var entries = listing.apply(mapped);
                    validateChildren(mapped, entries);
                    for (var entry : entries) {
                        String path = join(directory, entry.name());
                        actual.put(path, entry.directory() ? DIRECTORY : entry.size());
                        observedHashes.put(path, entry.hash());
                    }
                }
                var remaining = new ArrayList<Integer>();
                var pending = new ArrayList<String>();
                var differences = new LinkedHashSet<String>();
                var planned = new LinkedHashMap<>(expected);
                var visible = new LinkedHashMap<>(expected);
                for (int i = 0; i < step.sources().size(); i++) {
                    String source = step.sources().get(i);
                    String target = step.targets().get(i);
                    Long size = expected.get(target);
                    String hash = hashes.get(fileName(target));
                    if (hash != null && (observedHashes.get(target) != null && !hash.equals(observedHashes.get(target))
                            || observedHashes.get(source) != null && !hash.equals(observedHashes.get(source))))
                        throw new CloudDrive2FileReview(title + "待核查 · 文件摘要与冻结清单不符");
                    if (size.equals(actual.get(target)) && !actual.containsKey(source)) continue;
                    String name = leaf(target);
                    pending.add(labels.getOrDefault(fileName(target), name.length() > 36 ? name.substring(0, 35) + "…" : name));
                    if (size.equals(actual.get(source)) && !actual.containsKey(target)) {
                        remaining.add(i);
                        differences.add("rename".equals(step.operation()) ? "仍显示原名" : "仍在源目录，目标目录未发现");
                        planned.remove(target);
                        planned.put(source, size);
                    } else if (actual.containsKey(source) && actual.containsKey(target)) {
                        differences.add("源和目标同时存在，未覆盖");
                    } else if (!actual.containsKey(source) && !actual.containsKey(target)) {
                        visible.remove(target);
                        differences.add("源和目标均未找到");
                    } else differences.add("文件大小或类型不符");
                }
                timing.files(step.sources().size() - pending.size(), step.sources().size());
                boolean consistent = actual.equals(planned);
                if (!consistent && remaining.size() == pending.size()) differences.add("目录还有其他清单差异");
                return new FileCheck(remaining, pending, consistent, !consistent && actual.equals(visible), String.join("、", differences));
            });
        }

        private CloudDrive2FileReview review(FileCheck result, String attempt) {
            int total = step.sources().size();
            int count = result.pending().size();
            String progress = "本批已确认 " + (total - count) + "/" + total + " 个文件";
            int limit = result.pending().stream().anyMatch(name -> name.length() > 12) ? 3 : 10;
            String detail = count == 0 ? "" : "，" + result.reason() + "（"
                    + String.join("、", result.pending().stream().limit(limit).toList()) + (count > limit ? "等" + count + "个文件" : "") + "）";
            if (count == 0 && !result.consistent()) detail = "，" + result.reason();
            return new CloudDrive2FileReview(title + "待核查 · " + progress + "，" + attempt + detail);
        }
    }

    private record FileCheck(List<Integer> remaining, List<String> pending, boolean consistent, boolean missingOnly, String reason) {
        boolean complete() { return consistent && pending.isEmpty(); }
        boolean canRepair() { return consistent && !pending.isEmpty() && pending.size() == remaining.size(); }
    }

    private boolean retryPublish(Snapshot snapshot, CloudDrive2PublicationSteps layout,
                                 CloudDrive2PublicationSteps.Step pending, Map<String, Long> before,
                                 Map<String, Long> after, Checkpoint checkpoint) {
        String stage = snapshot.plan().publication().stagingDirectory();
        if (!(checkpoint instanceof CloudDrive2LibraryOrganizer.PublishRecheck manual)
                || !"publish".equals(pending.operation()) || snapshot.existingEmptySeason()
                || snapshot.vacateEmptySeason() || !snapshot.retainedFiles().isEmpty()
                || pending.sources().size() != 1 || !pending.sources().get(0).startsWith(stage + "/")
                || !pending.targets().equals(List.of(snapshot.plan().targetDirectory()))) return false;
        var permit = manual.permit(pending.key(), pending.sources(), pending.targets());
        if (permit == null) return false;
        long visibility = properties.getVisibilityTimeout().toMillis();
        long now = System.currentTimeMillis();
        if (permit.checked() > now || permit.checked() - permit.registered() < visibility
                || now - permit.registered() < properties.getOperationTimeout().toMillis() + visibility) return false;
        if (matches(layout.roots(), after, fresh("recheckResult"))) return true;

        // 仅接受完整、稳定的写前状态。
        var identities = retryEvidence(snapshot, layout, before, permit);
        pause();
        if (!identities.equals(retryEvidence(snapshot, layout, before, permit)))
            throw blocked("补移前文件身份变化");
        permit.consume().run();
        if (!identities.equals(retryEvidence(snapshot, layout, before, permit)))
            throw blocked("补移登记后文件身份变化");
        if (checkpoint instanceof CloudDrive2LibraryOrganizer.AutomaticRecovery) {
            observeWrite(pending, layout, after, checkpoint);
            return true;
        }
        writeAndConfirm("publish", () -> {
            pending.write().run();
            checkpoint.returned(pending.key());
        }, view -> matches(layout.roots(), after, view.ordinary() ? fresh("retryResult") : view));
        return true;
    }

    private Map<String, String> retryEvidence(Snapshot snapshot, CloudDrive2PublicationSteps layout,
                                              Map<String, Long> before, CloudDrive2LibraryOrganizer.RetryPermit permit) {
        permit.verifyBackup().run();
        requireMapping(snapshot);
        var view = fresh("retrySource");
        if (!matches(layout.roots(), before, view)) throw blocked("补移前双端清单不符 · " + lastDifference);
        String root = paths.fromIngest(snapshot.plan().publication().stagingDirectory());
        var identities = new LinkedHashMap<String, String>();
        view.parents.values().forEach(entries -> entries.forEach(entry -> {
            if (entry.fullPath().equals(root) || entry.fullPath().startsWith(root + "/"))
                identities.put(entry.fullPath(), entry.stamp());
        }));
        return identities;
    }

    private boolean safeToWrite(Snapshot snapshot, CloudDrive2PublicationSteps layout, CloudDrive2PublicationSteps.Step step,
                                Map<String, Long> before, Map<String, Long> after, Set<String> touched) {
        View view = fresh("before_" + step.operation());
        return switch (step.operation()) {
            case "cleanup", "cleanupEmpty" -> matches(layout.roots(), before, view);
            case "removeOld" -> {
                if (!matches(layout.roots(), before, view)) yield false;
                String directory = snapshot.plan().targetDirectory();
                var entries = view.entries(paths.fromIngest(directory));
                // 清理改名后只比对已有同算法哈希，不使用跨路径 CD2 ID。
                for (var file : snapshot.files()) {
                    if (file.gcid() == null) continue;
                    var candidates = before.keySet().stream().filter(p -> !p.startsWith(directory + "/")
                            && fileName(p).equals(fileName(file.finalPath())) && before.get(p) == file.bytes()).toList();
                    if (candidates.size() != 1 || view.entries(paths.fromIngest(parentPath(candidates.get(0)))).stream()
                            .noneMatch(f -> f.name().equals(fileName(file.finalPath())) && file.gcid().equals(f.hash())))
                        throw blocked("暂存文件哈希与原清单不一致");
                }
                for (var old : snapshot.replaced().entrySet()) {
                    if (!before.containsKey(join(directory, old.getKey()))) continue;
                    if (entries.stream().noneMatch(f -> old.getKey().equals(f.name()) && old.getValue().identity().equals(f.stamp())))
                        throw blocked("待删版本身份变化，保留现场");
                }
                yield true;
            }
            case "discard" -> matches(layout.roots(), before, view);
            case "directory" -> {
                // 只有改名暂存根会占用共享父目录的名称。私有目录后续整树移入前另有独立强核。
                boolean renamesRoot = layout.roots().stream()
                        .anyMatch(root -> before.containsKey(root) && !after.containsKey(root));
                if (renamesRoot) yield matches(layout.roots(), before, view);
                var privateDirectories = new LinkedHashSet<>(touched);
                privateDirectories.retainAll(before.keySet());
                yield matchesDirectories(privateDirectories, before, new View());
            }
            default -> matches(layout.roots(), before, view);
        };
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
        var layout = recoveryLayout(snapshot, actions);
        var expected = new LinkedHashMap<>(layout.initial());
        int next = replay(layout, actions, expected);
        String step = "最终验收";
        if (next < layout.steps().size()) {
            var pending = layout.steps().get(next);
            step = pending.operation();
            if (actions.get(pending.key()) == ActionState.SENT) {
                pending.apply(expected);
                if (pending.write() instanceof FileBatch batch) {
                    var wave = new FileWave(snapshot, layout, pending, batch, expected);
                    var check = wave.refreshed("只读核查，未执行写入", layout.roots());
                    if (!check.complete()) return wave.review(check, "只读核查，未执行写入").getMessage();
                    return wave.title + " · 源与目标清单吻合，本批已确认 " + pending.sources().size() + " 个文件，未执行写入";
                }
                step += "（已登记，只核实结果）";
            }
        }
        String delta = verified(() -> difference(layout.roots(), expected, fresh("inspect")));
        if (delta != null) return step + " · " + delta;
        return step + " · 源与目标清单吻合，已核对 " + snapshot.files().size() + " 个文件，未执行写入";
    }

    void verifyDelivery(Snapshot snapshot, String cleanupKey) {
        var layout = validated(snapshot);
        var last = layout.steps().get(layout.steps().size() - 1);
        if (!last.key().equals(cleanupKey) || !"cleanup".equals(last.operation())
                || !last.sources().equals(List.of(snapshot.plan().publication().stagingDirectory())))
            throw blocked("待清理目录不属于原任务");
        var roots = new LinkedHashSet<>(layout.roots());
        roots.removeAll(last.sources());
        if (!matches(roots, layout.complete(), fresh("delivery"))) throw blocked("正式清单尚未确认 · " + lastDifference);
    }

    void verifyFiles(Snapshot snapshot) {
        timing.begin("final", "终验正式清单", null);
        var layout = validated(snapshot);
        // 旧版隔离目录独立于交付清单。删除结果仍由 cleanupEmpty 自己的断点核实。
        var roots = new LinkedHashSet<>(layout.roots());
        if (snapshot.vacateEmptySeason()) layout.steps().stream().filter(step -> step.operation().equals("cleanupEmpty"))
                .forEach(step -> roots.removeAll(step.sources()));
        var complete = layout.complete();
        if (adultPlan(snapshot)) {
            requireAdultManifest(snapshot, layout, complete, new View());
            return;
        }
        poll(() -> matches(roots, complete, fresh("final")) ? Boolean.TRUE : null, "CD2 最终清单不符");
    }

    private List<CloudDrive2FileEntry> read(String path, boolean force, String reason) {
        long start = System.nanoTime();
        try {
            timing.reading(path, force);
            return files.list(path, force);
        } catch (CloudDrive2ClientException failure) {
            timing.readFailure(path, reason, failure.getStatusCode());
            timing.issue("目录读取异常 · " + failure.getStatusCode());
            throw failure;
        } finally {
            timing.read(force, reason, start);
        }
    }

    /** 强刷本级仍报旧路径时，只沿已登记挂载根修复祖先视图。 */
    private List<CloudDrive2FileEntry> refreshedList(String mapped, String reason) {
        try {
            return read(mapped, true, reason);
        } catch (CloudDrive2ClientException stale) {
            String root = paths.root();
            if (!stalePath(stale) || !mapped.startsWith(root + "/")) throw stale;
            String parent = root;
            for (String name : mapped.substring(root.length() + 1).split("/")) {
                if (!present(read(parent, true, "staleAncestor"), parent, name)) throw stale;
                parent = join(parent, name);
            }
            return read(mapped, true, "stalePath");
        }
    }

    private boolean stalePath(CloudDrive2ClientException failure) {
        return Set.of(Status.Code.INTERNAL, Status.Code.NOT_FOUND, Status.Code.UNKNOWN).contains(failure.getStatusCode());
    }

    private View fresh(String reason) {
        return new View(reason);
    }

    private View formalView(Snapshot snapshot) {
        String target = paths.fromIngest(snapshot.plan().targetDirectory());
        return new View() {
            @Override List<CloudDrive2FileEntry> load(String path) {
                if (path.equals(target) || path.equals(parentPath(target)) || path.startsWith(target + "/"))
                    return read(path, true, "uncertainFormal");
                return super.load(path);
            }
        };
    }

    /** 只在一次核验内复用同父目录的列表。重试、写入、断点及跨阶段均创建新视图。 */
    private class View {
        private final String forceReason;
        private final Map<String, List<CloudDrive2FileEntry>> parents = new LinkedHashMap<>();

        View() { this(null); }
        View(String forceReason) { this.forceReason = forceReason; }
        boolean ordinary() { return forceReason == null; }

        List<CloudDrive2FileEntry> entries(String path) {
            return parents.computeIfAbsent(path, this::load);
        }

        List<CloudDrive2FileEntry> load(String path) {
            return ordinary() ? read(path, false, "normal") : refreshedList(path, forceReason);
        }

        boolean directoryPresent(String parent, String name) {
            return present(entries(parent), parent, name);
        }

        List<CloudDrive2FileEntry> observed(String path) {
            // 来源身份、破坏性操作以及补移复核仍由 CD2 提供。
            if (published != null && (forceReason == null || !Set.of("before_removeOld", "before_cleanup",
                    "before_cleanupEmpty", "before_discard", "repairGate", "repairObservation").contains(forceReason))) {
                var listed = published.list(path);
                if (listed != null) {
                    timing.publishedRead();
                    return listed;
                }
            }
            return entries(path);
        }

        String check(String path, Function<List<CloudDrive2FileEntry>, String> compare) {
            return compare.apply(observed(path));
        }
    }

    private CloudDrive2PublicationSteps validated(Snapshot snapshot) {
        if (!(PROVIDER.equals(snapshot.provider()) || adultPlan(snapshot)) || snapshot.plan().publication() == null
                || !evidence(snapshot.plan()).equals(snapshot.files().stream().map(f -> new FileEvidence(
                        f.originalPath(), f.renamedPath(), f.finalPath(), null, null, f.bytes())).toList()))
            throw blocked("发布快照不符");
        requireMapping(snapshot);
        return new CloudDrive2PublicationSteps(snapshot, files);
    }

    private void requireMapping(Snapshot snapshot) {
        var plan = snapshot.plan();
        if (adultPlan(snapshot) && (!accounts.usesAdultPat(plan.targetDirectory())
                || !accounts.usesAdultPat(plan.publication().stagingDirectory()) || !snapshot.replaced().isEmpty()
                || !snapshot.retainedFiles().isEmpty() || snapshot.vacateEmptySeason() || snapshot.existingEmptySeason()))
            throw blocked("Adult 发布账号或原计划不符");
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

    private void awaitManifest(CloudDrive2PublicationSteps layout, Map<String, Long> expected, String reason) {
        String operation = reason.endsWith("Gate") && !reason.equals("sourceGate")
                ? reason.substring(0, reason.length() - 4) : "handoff";
        String label = switch (reason) {
            case "sourceGate" -> "核对发布前源清单";
            case "sentRecovery" -> "核对上次写入结果";
            case "resume" -> "续接前核对源与目标";
            default -> "移入前核对源与目标";
        };
        await(operation, label, () -> matches(layout.roots(), expected, fresh(reason)) ? Boolean.TRUE : null,
                "CD2 写入结果未结清或清单不符，禁止重发");
    }

    private boolean matches(Iterable<String> roots, Map<String, Long> expected, View view) {
        lastDifference = verified(() -> difference(roots, expected, view));
        if (lastDifference != null) timing.issue("目录清单与计划不一致");
        return lastDifference == null;
    }

    private boolean matchesDirectories(Set<String> directories, Map<String, Long> expected, View view) {
        lastDifference = verified(() -> checkDirectories(directories, expected, view));
        return lastDifference == null;
    }

    private <T> T verified(Supplier<T> check) {
        long start = System.nanoTime();
        try {
            return check.get();
        } finally {
            timing.verified(start);
        }
    }

    private String difference(Iterable<String> roots, Map<String, Long> expected, View view) {
        var byParent = new LinkedHashMap<String, List<String>>();
        var directories = new LinkedHashSet<String>();
        for (String root : roots) {
            String parent = parentPath(paths.fromIngest(root));
            byParent.computeIfAbsent(parent, ignored -> new ArrayList<>()).add(root);
            if (!expected.containsKey(root)) continue;
            expected.forEach((path, size) -> {
                if (size == DIRECTORY && (path.equals(root) || path.startsWith(root + "/"))) directories.add(path);
            });
        }
        for (var group : byParent.entrySet()) {
            String delta = view.check(group.getKey(), entries -> {
                for (String root : group.getValue()) {
                    if (present(entries, group.getKey(), fileName(root)) != expected.containsKey(root))
                        return (expected.containsKey(root) ? "缺少目录 " : "目录已占用 ") + leaf(root);
                }
                return null;
            });
            if (delta != null) return delta;
        }
        return checkDirectories(directories, expected, view);
    }

    private Set<String> changedParents(Map<String, Long> before, Map<String, Long> after) {
        var parents = new LinkedHashSet<String>();
        for (String path : before.keySet()) {
            if (after.containsKey(path)) continue;
            parents.add(parentPath(path));
            // 删除空目录前也要枚举其内容，不能只核对父级目录项。
            if (before.get(path) == DIRECTORY) parents.add(path);
        }
        for (String path : after.keySet()) if (!before.containsKey(path)) parents.add(parentPath(path));
        return parents;
    }

    // 逐目录比对直接子项。任一未计划子树在其父级即被拒绝，不能跟随未知路径。
    private String checkDirectories(Set<String> directories, Map<String, Long> expected, View view) {
        var children = new LinkedHashMap<String, Map<String, Long>>();
        for (String path : directories) children.put(path, new LinkedHashMap<>());
        expected.forEach((path, size) -> {
            var siblings = children.get(parentPath(path));
            if (siblings != null) siblings.put(fileName(path), size);
        });
        int total = (int) children.values().stream().flatMap(items -> items.values().stream()).filter(size -> size != DIRECTORY).count();
        int matched = 0;
        timing.files(0, total);
        for (var group : children.entrySet()) {
            String mapped = paths.fromIngest(group.getKey());
            String delta = view.check(mapped, entries -> compareChildren(mapped, entries, group.getValue()));
            if (delta != null) return delta;
            matched += (int) group.getValue().values().stream().filter(size -> size != DIRECTORY).count();
            timing.files(matched, total);
        }
        return null;
    }

    private String compareChildren(String mapped, List<CloudDrive2FileEntry> entries, Map<String, Long> planned) {
        validateChildren(mapped, entries);
        var missing = new HashSet<>(planned.keySet());
        for (var entry : entries) {
            Long size = planned.get(entry.name());
            if (size == null) return "计划外的文件或目录 " + leaf(entry.name());
            long actual = entry.directory() ? DIRECTORY : entry.size();
            if (size != actual) return leaf(entry.name()) + " 大小或类型不符，计划 " + size + "，实际 " + actual;
            missing.remove(entry.name());
        }
        return missing.isEmpty() ? null : "缺少 " + leaf(missing.iterator().next());
    }

    private static String leaf(String path) {
        String name = fileName(path).replaceAll("[\\p{Cntrl}]", " ");
        return name.substring(0, Math.min(120, name.length()));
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

    private record Tree(Map<String, Long> manifest, Map<String, String> directoryIds, Map<String, String> identities, Map<String, String> hashes) {}

    private Tree readTree(String path, View view) {
        var manifest = new LinkedHashMap<String, Long>();
        var directories = new LinkedHashMap<String, String>();
        var identities = new LinkedHashMap<String, String>();
        var hashes = new LinkedHashMap<String, String>();
        var queue = new ArrayDeque<String>();
        queue.add(path);
        manifest.put(path, DIRECTORY);
        while (!queue.isEmpty()) {
            String parent = queue.removeFirst();
            var children = list(parent, view);
            if (children.size() > MAX_TREE_ENTRIES - (manifest.size() - 1))
                throw blocked("CD2 目录清单超过读取上限，禁止使用部分清单");
            for (var entry : children) {
                String child = join(parent, entry.name());
                if (entry.directory()) {
                    if (child.substring(path.length()).chars().filter(c -> c == '/').count() > MAX_TREE_DEPTH)
                        throw blocked("CD2 目录层级超过读取上限，禁止使用部分清单");
                    queue.addLast(child);
                    directories.put(child, entry.stamp() == null ? "" : entry.stamp());
                    manifest.put(child, DIRECTORY);
                } else {
                    identities.put(child, entry.stamp());
                    hashes.put(child, entry.hash());
                    manifest.put(child, entry.size());
                }
            }
        }
        return new Tree(manifest, directories, identities, hashes);
    }

    private List<CloudDrive2FileEntry> list(String parent, View view) {
        String mapped = paths.fromIngest(parent);
        var entries = view.entries(mapped);
        validateChildren(mapped, entries);
        return entries;
    }

    private void validateChildren(String mapped, List<CloudDrive2FileEntry> entries) {
        var names = new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
        for (var entry : entries) {
            requireName(entry.name());
            if (!entry.directory() && entry.size() < 0) throw blocked("CD2 文件大小未知");
            if (!names.add(entry.name()) || !join(mapped, entry.name()).equals(entry.fullPath()))
                throw blocked("CD2 子项重名或路径不符");
        }
    }

    private static String operationLabel(String operation) {
        return switch (operation) {
            case "rename" -> "文件重命名";
            case "directory" -> "目录重命名";
            case "vacate" -> "暂移空目录";
            case "gather" -> "暂存归拢";
            case "supplement", "publishFiles" -> "文件移入";
            case "publish" -> "整目录移入";
            case "removeOld", "discard", "cleanup", "cleanupEmpty" -> "清理";
            default -> "目录创建";
        };
    }

    private void writeAndConfirm(String operation, Runnable write, Predicate<View> confirmed) {
        timing.end();
        var uncertain = submit(operation, write);
        try {
            if (uncertain == null) {
                await(operation, "核对" + operationLabel(operation) + "结果", () -> confirmed.test(new View()) ? Boolean.TRUE : null, "CD2 写入后双端清单未确认，禁止重发");
                return;
            }
            await(operation, "核对" + operationLabel(operation) + "结果", () -> confirmed.test(fresh("uncertain")) ? Boolean.TRUE : null, "CD2 写入后双端清单未确认，禁止重发");
        } catch (CloudDrive2ClientException failure) {
            if (uncertain != null) failure.addSuppressed(uncertain);
            throw failure;
        }
    }

    private <T> T await(String operation, String label, Supplier<T> read, String message) {
        timing.begin(operation, label, properties.getVisibilityTimeout().toMillis());
        try {
            return poll(read, message);
        } finally {
            timing.end();
        }
    }

    private <T> T poll(Supplier<T> read, String message) {
        Instant deadline = Instant.now().plus(properties.getVisibilityTimeout());
        int rounds = 0;
        do {
            try {
                timing.round();
                T result = read.get();
                if (result != null) return result;
            } catch (CloudDrive2ClientException failure) {
                lastDifference = "目录读取异常 " + failure.getStatusCode();
                if (!Set.of(Status.Code.NOT_FOUND, Status.Code.UNAVAILABLE, Status.Code.DEADLINE_EXCEEDED,
                        Status.Code.INTERNAL, Status.Code.UNKNOWN).contains(failure.getStatusCode())) throw failure;
            }
            if (++rounds >= 3 || !Instant.now().isBefore(deadline)) break;
            pause();
        } while (Instant.now().isBefore(deadline));
        var progress = timing.current();
        String context = progress == null ? "" : progress.label() + " · 已强刷 " + progress.forced() + " 次 · ";
        throw blocked(context + message + (lastDifference == null ? "" : " · " + lastDifference));
    }

    private void pause() {
        try {
            Thread.sleep(properties.getVisibilityPollInterval().toMillis());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw blocked("等待读取 CD2 清单时被中断");
        }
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
