package com.medianexus.orchestrator.integration.pikpak;

import static com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.fileName;
import static com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.parentPath;

import com.medianexus.orchestrator.integration.pikpak.PikPakPatClient.FileEntry;
import com.medianexus.orchestrator.service.MovieSeriesFileRenameService;
import com.medianexus.orchestrator.service.OrganizationVerificationException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import org.springframework.stereotype.Component;

/** Freezes the Adult staging tree by PAT identity before permitting any cleanup or promotion. */
@Component
public class AdultPatPublication {
    public record ObjectAtPath(String path, FileEntry entry) {}
    public record Video(String path, long bytes, String id, String gcid) {}
    public record Move(ObjectAtPath object, String destination, List<ObjectAtPath> retainedTree) {}
    public record Plan(String target, String account, String targetId, List<Move> moves,
                       List<ObjectAtPath> deletions, List<Video> videos, int kept, int deleted) {}
    public record Progress(Plan plan, int completed, boolean sent) {}

    private final PikPakPatClient pat;
    private final MovieSeriesFileRenameService videos;

    public AdultPatPublication(PikPakPatClient pat, MovieSeriesFileRenameService videos) {
        this.pat = pat;
        this.videos = videos;
    }

    public Plan capture(String staging, String target) {
        if (!parentPath(staging).equals(target) || !pat.sameAccount(target, staging)) throw conflict();
        try (var round = pat.readRound()) {
            String account = pat.offlineDirectory(target).account();
            String targetId = pat.directoryId(target);
            if (targetId == null || targetId.isBlank()) throw conflict();
            Set<String> reserved = new HashSet<>();
            for (FileEntry entry : pat.children(target)) reserved.add(entry.name().toLowerCase(Locale.ROOT));
            var roots = children(staging);
            roots.sort(Comparator.comparing((ObjectAtPath o) -> o.entry().name().matches(".*\\(\\d+\\)$"))
                    .thenComparing(o -> o.entry().name()));
            List<ObjectAtPath> deletions = new ArrayList<>();
            List<Move> moves = new ArrayList<>();
            List<Video> manifest = new ArrayList<>();
            Set<String> ids = new HashSet<>();
            Set<String> outputNames = new HashSet<>();
            Map<List<String>, ObjectAtPath> uniqueContent = new HashMap<>();
            int kept = 0;
            for (ObjectAtPath root : roots) {
                List<ObjectAtPath> tree = new ArrayList<>();
                collect(root, tree, ids, 0);
                var features = tree.stream().filter(this::qualified).toList();
                var signature = features.stream().map(o -> o.entry().name() + "\n" + o.entry().bytes()
                        + "\n" + o.entry().gcid()).sorted().toList();
                boolean provenIdentity = !features.isEmpty() && features.stream().allMatch(o ->
                        o.entry().gcid() != null && !o.entry().gcid().isBlank());
                boolean duplicate = provenIdentity && uniqueContent.putIfAbsent(signature, root) != null;
                if (duplicate || features.isEmpty()) {
                    // A directory is only trashed after every captured descendant has settled.
                    for (int i = tree.size() - 1; i >= 0; i--) deletions.add(tree.get(i));
                    continue;
                }
                kept += features.size();
                tree.stream().filter(o -> !o.entry().directory() && !qualified(o)).forEach(deletions::add);
                if (!reserved.add(root.entry().name().toLowerCase(Locale.ROOT))) continue;
                String destination = target + "/" + root.entry().name();
                moves.add(new Move(root, destination,
                        tree.stream().filter(o -> o.entry().directory() || qualified(o)).toList()));
                for (ObjectAtPath feature : features) {
                    String path = destination + feature.path().substring(root.path().length());
                    String name = fileName(path);
                    String output = parentPath(path) + "/" + name.substring(0, name.lastIndexOf('.'));
                    if (!outputNames.add(output.toLowerCase(Locale.ROOT))) throw conflict();
                    manifest.add(new Video(path, feature.entry().bytes(), feature.entry().id(), feature.entry().gcid()));
                }
            }
            return new Plan(target, account, targetId, List.copyOf(moves), List.copyOf(deletions),
                    List.copyOf(manifest), kept, (int) deletions.stream().filter(o -> !o.entry().directory()).count());
        }
    }

    /** Only a readback can settle SENT. Observing the original state does not authorize replay. */
    public void resume(Progress progress, Consumer<Progress> save) {
        Plan plan = progress.plan();
        if (!plan.account().equals(pat.offlineDirectory(plan.target()).account())
                || !plan.targetId().equals(pat.directoryId(plan.target()))) throw conflict();
        int deleted = plan.deletions().size();
        for (int i = progress.completed(); i < deleted + plan.moves().size(); i++) {
            boolean sent = i == progress.completed() && progress.sent();
            var intent = new Progress(plan, i, true);
            if (i < deleted) trash(plan, plan.deletions().get(i), sent, () -> save.accept(intent));
            else move(plan, plan.moves().get(i - deleted), sent, () -> save.accept(intent));
            save.accept(new Progress(plan, i + 1, false));
        }
        for (Video video : plan.videos()) {
            FileEntry entry = pat.fileById(plan.target(), video.id());
            if (entry == null || !entry.equals(pat.fileAtPath(video.path())) || entry.directory() || !entry.completed()
                    || entry.bytes() != video.bytes() || !java.util.Objects.equals(video.gcid(), entry.gcid())) throw pending();
        }
    }

    private void trash(Plan plan, ObjectAtPath source, boolean sent, Runnable checkpoint) {
        FileEntry expected = source.entry();
        if (sent) {
            if (!pat.confirmTrashed(plan.target(), expected.id())) throw pending();
            return;
        }
        if (!expected.equals(pat.fileAtPath(source.path()))
                || expected.directory() && !pat.children(source.path()).isEmpty()) throw conflict();
        checkpoint.run();
        try { pat.trashById(plan.target(), expected.id()); }
        catch (RuntimeException unknown) { /* Only the independent ID readback below may settle the write. */ }
        if (!pat.confirmTrashed(plan.target(), expected.id())) throw pending();
    }

    private void move(Plan plan, Move move, boolean sent, Runnable checkpoint) {
        FileEntry expected = move.object().entry();
        if (!sent) {
            if (!expected.equals(pat.fileAtPath(move.object().path()))) throw conflict();
            List<ObjectAtPath> observed = new ArrayList<>();
            collect(move.object(), observed, new HashSet<>(), 0);
            if (!Set.copyOf(observed).equals(Set.copyOf(move.retainedTree()))) throw conflict();
            if (pat.children(plan.target()).stream().anyMatch(o -> o.name().equalsIgnoreCase(expected.name()))) throw conflict();
            checkpoint.run();
            try { pat.move(plan.target(), expected.id(), plan.targetId()); }
            catch (RuntimeException unknown) { /* Only the independent ID readback below may settle the write. */ }
        }
        FileEntry current = pat.fileById(plan.target(), expected.id());
        FileEntry occupant = pat.fileAtPath(move.destination());
        if (current == null || !current.equals(occupant) || !expected.name().equals(current.name())
                || !plan.targetId().equals(current.parentId()) || expected.directory() != current.directory()
                || !expected.directory() && (expected.bytes() != current.bytes()
                || !java.util.Objects.equals(expected.gcid(), current.gcid()))) throw pending();
    }

    private List<ObjectAtPath> children(String path) {
        List<ObjectAtPath> children = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (FileEntry entry : pat.children(path)) {
            String name = entry.name();
            if (name.isBlank() || name.indexOf('\\') >= 0 || name.indexOf('/') >= 0 || name.indexOf('\n') >= 0
                    || name.indexOf('\r') >= 0 || name.equals(".") || name.equals("..")
                    || !names.add(name.toLowerCase(Locale.ROOT)) || !entry.completed()) throw conflict();
            children.add(new ObjectAtPath(Path.of(path).resolve(name).toString(), entry));
        }
        return children;
    }

    private void collect(ObjectAtPath object, List<ObjectAtPath> tree, Set<String> ids, int depth) {
        if (depth > 32 || !ids.add(object.entry().id()) || ids.size() > 10_000) throw conflict();
        tree.add(object);
        if (object.entry().directory()) {
            for (ObjectAtPath child : children(object.path())) {
                if (!object.entry().id().equals(child.entry().parentId())) throw conflict();
                collect(child, tree, ids, depth + 1);
            }
        }
    }

    private boolean qualified(ObjectAtPath object) {
        FileEntry entry = object.entry();
        return !entry.directory() && videos.isMovieFeatureVideo(entry.name(), entry.bytes());
    }

    private static OrganizationVerificationException conflict() {
        return new OrganizationVerificationException("ADULT_PAT_IDENTITY_OR_TARGET_CONFLICT", true);
    }

    private static OrganizationVerificationException pending() {
        return new OrganizationVerificationException("ADULT_PAT_WRITE_OUTCOME_UNKNOWN", false);
    }
}
