package com.medianexus.orchestrator.service.organization;

import java.util.List;
import java.util.Map;

/** Capture is read-only; checkpoint must commit before returning permission to write. */
public interface DurableLibraryOrganizer extends LibraryOrganizer {
    Snapshot capture(LibraryOrganizationPlan plan);

    void resume(Snapshot snapshot, Map<String, ActionState> actions, Checkpoint checkpoint);

    void verifyFiles(Snapshot snapshot);

    record OldVideo(String identity, long bytes) {}

    record Snapshot(LibraryOrganizationPlan plan, String namespaceProof, Map<String, String> cloudPaths,
                    List<FileEvidence> files, String provider, Map<String, String> directoryIds, String accountProof,
                    Map<String, Long> retainedFiles, boolean existingEmptySeason, boolean vacateEmptySeason,
                    Map<String, OldVideo> replaced, boolean serialFileMoves) {
        // 缺少 serialFileMoves 的历史 JSON 保持原波次和操作编号。
        public Snapshot(LibraryOrganizationPlan plan, String namespaceProof, Map<String, String> cloudPaths,
                        List<FileEvidence> files, String provider, Map<String, String> directoryIds, String accountProof,
                        Map<String, Long> retainedFiles, boolean existingEmptySeason, boolean vacateEmptySeason,
                        Map<String, OldVideo> replaced) {
            this(plan, namespaceProof, cloudPaths, files, provider, directoryIds, accountProof, retainedFiles,
                    existingEmptySeason, vacateEmptySeason, replaced, false);
        }
        public Snapshot(LibraryOrganizationPlan plan, String namespaceProof, Map<String, String> cloudPaths,
                        List<FileEvidence> files, String provider, Map<String, String> directoryIds, String accountProof,
                        Map<String, Long> retainedFiles, boolean existingEmptySeason, boolean vacateEmptySeason) {
            this(plan, namespaceProof, cloudPaths, files, provider, directoryIds, accountProof, retainedFiles,
                    existingEmptySeason, vacateEmptySeason, Map.of());
        }
        // 旧快照仅有 existingEmptySeason，恢复时必须沿用原 supplement 波次。
        public Snapshot(LibraryOrganizationPlan plan, String namespaceProof, Map<String, String> cloudPaths,
                        List<FileEvidence> files, String provider, Map<String, String> directoryIds, String accountProof,
                        Map<String, Long> retainedFiles) {
            this(plan, namespaceProof, cloudPaths, files, provider, directoryIds, accountProof, retainedFiles, false, false);
        }
        public Snapshot(LibraryOrganizationPlan plan, String namespaceProof, Map<String, String> cloudPaths,
                        List<FileEvidence> files, String provider, Map<String, String> directoryIds, String accountProof) {
            this(plan, namespaceProof, cloudPaths, files, provider, directoryIds, accountProof, Map.of());
        }
        public Snapshot(LibraryOrganizationPlan plan, String namespaceProof, Map<String, String> cloudPaths, List<FileEvidence> files) {
            this(plan, namespaceProof, cloudPaths, files, "CD2", Map.of(), null);
        }
        public Snapshot withSerialFileMoves() {
            return new Snapshot(plan, namespaceProof, cloudPaths, files, provider, directoryIds, accountProof,
                    retainedFiles, existingEmptySeason, vacateEmptySeason, replaced, true);
        }

        public Snapshot {
            replaced = replaced == null ? Map.of() : Map.copyOf(replaced);
            retainedFiles = retainedFiles == null ? Map.of() : Map.copyOf(retainedFiles);
            cloudPaths = Map.copyOf(cloudPaths);
            files = List.copyOf(files);
            provider = provider == null ? "CD2" : provider;
            directoryIds = directoryIds == null ? Map.of() : Map.copyOf(directoryIds);
        }
    }

    record FileEvidence(String originalPath, String renamedPath, String finalPath,
                        String providerFileId, String gcid, long bytes) {}

    enum ActionState { SENT, DONE }

    @FunctionalInterface
    interface Checkpoint {
        void save(String action, ActionState state);

        // 观察信息不参与断点判定。返回只证明调用返回，清单核验仍以 DONE 为准。
        default void scope(String key, String operation, List<String> sources, List<String> targets) {}
        default void returned(String key) {}
        default void repairing(String key) {}
        default void blockedBeforeWrite(String key) {}
    }
}
