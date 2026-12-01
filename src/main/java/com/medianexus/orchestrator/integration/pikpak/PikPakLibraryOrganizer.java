package com.medianexus.orchestrator.integration.pikpak;

import static com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.*;
import com.medianexus.orchestrator.config.CloudDrive2Properties;
import com.medianexus.orchestrator.service.organization.*;
import com.medianexus.orchestrator.service.settings.targets.IngestTargetRegistry;
import com.medianexus.orchestrator.service.OrganizationVerificationException;
import java.util.*;
import org.springframework.stereotype.Component;

/** PAT write authority is bound to frozen official IDs, never reconstructed from download URLs. */
@Component
public class PikPakLibraryOrganizer implements DurableLibraryOrganizer {
    private final PikPakPatClient pat;
    private final IngestTargetRegistry targets;
    private final CloudDrive2Properties properties;
    public PikPakLibraryOrganizer(PikPakPatClient pat, IngestTargetRegistry targets, CloudDrive2Properties properties) {
        this.pat = pat; this.targets = targets; this.properties = properties;
    }
    public boolean matches(String path) { return pat.matches(path); }
    @Override public void organize(LibraryOrganizationPlan plan, LibraryOrganizationProgressObserver observer) {
        throw new IllegalStateException("PAT 整理必须先持久化 journal");
    }
    @Override public void requireRecoveryWritersQuiet() {
        // Per-path PAT queues are checked by the journal; there is no CD2 writer involved.
    }
    @Override public Snapshot capture(LibraryOrganizationPlan plan) {
        try (var round = pat.readRound()) {
        String root = plan.targetDirectory();
        if (!matches(root)) throw blocked();
        var account = pat.offlineDirectory(root);
        Map<String, String> originals = new LinkedHashMap<>(), finals = new LinkedHashMap<>();
        for (var rename : plan.renames()) if (originals.put(rename.targetPath(), rename.sourcePath()) != null) throw blocked();
        for (var move : plan.moves()) if (finals.put(move.sourcePath(), join(move.targetDirectory(), fileName(move.sourcePath()))) != null) throw blocked();
        Set<String> intermediate = new LinkedHashSet<>(originals.keySet()); intermediate.addAll(finals.keySet());
        Map<String, String> cloud = new LinkedHashMap<>(), directories = new LinkedHashMap<>();
        List<FileEvidence> files = new ArrayList<>();
        Set<String> names = new HashSet<>(), ids = new HashSet<>();
        for (String renamed : intermediate) {
            captureFile(root, originals.getOrDefault(renamed, renamed), renamed, finals.getOrDefault(renamed, renamed),
                    files, cloud, directories, names, ids);
        }
        for (String name : plan.expectedTargetNames()) if (!names.contains(name.toLowerCase(Locale.ROOT))) {
            String path = join(root, name);
            captureFile(root, path, path, path, files, cloud, directories, names, ids);
        }
        if (files.isEmpty() || files.size() != plan.expectedTargetNames().size()) throw blocked();
        return new Snapshot(plan, targets.organizationNamespaceProof(), cloud, files, "PIKPAK_PAT", directories,
                account.account() + ":" + account.rootId());
        }
    }
    private void captureFile(String root, String original, String renamed, String target, List<FileEvidence> files,
                             Map<String,String> cloud, Map<String,String> directories, Set<String> names, Set<String> ids) {
        if (!parentPath(target).equals(root) || !names.add(fileName(target).toLowerCase(Locale.ROOT))) throw blocked();
        for (String path : new LinkedHashSet<>(List.of(original, renamed, target))) {
            if (!path.startsWith(root + "/") || !matches(path) || !pat.sameAccount(root, path)) throw blocked();
            cloud.put(path, cloudPath(path));
            directories.computeIfAbsent(parentPath(path), parent -> {
                String id = pat.directoryId(parent); if (id == null) throw blocked(); return id;
            });
            if (!path.equals(original) && pat.fileAtPath(path) != null) throw blocked();
        }
        var source = pat.fileAtPath(original);
        if (source == null || !source.completed() || source.directory() || source.bytes() <= 0 || !ids.add(source.id())
                || !directories.get(parentPath(original)).equals(source.parentId())) throw blocked();
        files.add(new FileEvidence(original, renamed, target, source.id(), source.gcid(), source.bytes()));
    }
    private String cloudPath(String path) {
        return targets.toCloudDrivePath(path, properties.getIngestPathPrefix(), properties.getCloudDrivePathPrefix());
    }
    private void validate(Snapshot snapshot) {
        try (var round = pat.readRound()) {
        if (!"PIKPAK_PAT".equals(snapshot.provider()) || !snapshot.namespaceProof().equals(targets.organizationNamespaceProof())) throw blocked();
        var account = pat.offlineDirectory(snapshot.plan().targetDirectory());
        if (!(account.account() + ":" + account.rootId()).equals(snapshot.accountProof())) throw blocked();
        snapshot.cloudPaths().forEach((path, mapped) -> {
            if (!pat.sameAccount(snapshot.plan().targetDirectory(), path) || !mapped.equals(cloudPath(path))) throw blocked();
        });
        snapshot.directoryIds().forEach((path, id) -> { if (!id.equals(pat.directoryId(path))) throw blocked(); });
        }
    }
    @Override public void resume(Snapshot snapshot, Map<String, ActionState> actions, Checkpoint checkpoint) {
        validate(snapshot);
        Map<String, String> locations = new HashMap<>();
        // Only unknown requests need pre-recovery by ID; normal actions read their source once.
        for (FileEvidence file : snapshot.files()) {
            if (actions.get(key(file.originalPath(), file.renamedPath())) != ActionState.SENT
                    && actions.get(key(file.renamedPath(), file.finalPath())) != ActionState.SENT) continue;
            String location = location(snapshot, file);
            locations.put(file.providerFileId(), location);
            if (actions.get(key(file.originalPath(), file.renamedPath())) == ActionState.SENT && location.equals(file.originalPath())
                    || actions.get(key(file.renamedPath(), file.finalPath())) == ActionState.SENT && !location.equals(file.finalPath())) throw pending();
        }
        for (FileEvidence file : snapshot.files()) if (!file.originalPath().equals(file.renamedPath()))
            action(snapshot, file, file.originalPath(), file.renamedPath(), actions, checkpoint, locations,
                    () -> pat.rename(snapshot.plan().targetDirectory(), file.providerFileId(), fileName(file.renamedPath())));
        for (FileEvidence file : snapshot.files()) if (!file.renamedPath().equals(file.finalPath()))
            action(snapshot, file, file.renamedPath(), file.finalPath(), actions, checkpoint, locations,
                    () -> pat.move(snapshot.plan().targetDirectory(), file.providerFileId(), snapshot.directoryIds().get(parentPath(file.finalPath()))));
        validate(snapshot);
        for (FileEvidence file : snapshot.files())
            if (!locations.computeIfAbsent(file.providerFileId(), id -> location(snapshot, file)).equals(file.finalPath())) throw pending();
    }
    private void action(Snapshot snapshot, FileEvidence file, String source, String target, Map<String, ActionState> actions,
                        Checkpoint checkpoint, Map<String, String> locations, Runnable write) {
        String key = key(source, target);
        String location = locations.computeIfAbsent(file.providerFileId(), id -> location(snapshot, file));
        if (location.equals(target) || location.equals(file.finalPath())) { checkpoint.save(key, ActionState.DONE); return; }
        if (!location.equals(source) || actions.containsKey(key)) throw pending();
        if (pat.fileAtPath(target) != null) throw blocked();
        checkpoint.save(key, ActionState.SENT);
        write.run();
        // A write invalidates every pre-write observation, including other files settled above.
        locations.clear();
        String fresh = location(snapshot, file);
        locations.put(file.providerFileId(), fresh);
        if (!fresh.equals(target)) throw pending();
        checkpoint.save(key, ActionState.DONE);
    }
    @Override public void verifyFiles(Snapshot snapshot) {
        validate(snapshot);
        for (FileEvidence file : snapshot.files()) if (!location(snapshot, file).equals(file.finalPath())) throw pending();
    }
    private String location(Snapshot snapshot, FileEvidence evidence) {
        var current = pat.fileById(snapshot.plan().targetDirectory(), evidence.providerFileId());
        if (current == null || !current.completed() || current.directory() || current.bytes() != evidence.bytes()
                || evidence.gcid() != null && !evidence.gcid().isBlank() && !evidence.gcid().equalsIgnoreCase(current.gcid())) throw blocked();
        for (String path : new LinkedHashSet<>(List.of(evidence.finalPath(), evidence.renamedPath(), evidence.originalPath())))
            if (fileName(path).equals(current.name()) && Objects.equals(snapshot.directoryIds().get(parentPath(path)), current.parentId())) return path;
        throw blocked();
    }
    private String key(String source, String target) { return source + " -> " + target; }
    private OrganizationVerificationException blocked() { return new OrganizationVerificationException("PAT_IDENTITY_OR_MAPPING_CONFLICT", true); }
    private OrganizationVerificationException pending() { return new OrganizationVerificationException("PAT_WRITE_OUTCOME_UNKNOWN", false); }
}
