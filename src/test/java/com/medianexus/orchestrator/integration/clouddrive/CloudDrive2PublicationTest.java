package com.medianexus.orchestrator.integration.clouddrive;

import static com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.ActionState.DONE;
import static com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.ActionState.SENT;
import static com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.fileName;
import static com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.join;
import static com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.parentPath;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.integration.pikpak.PikPakPatClient;
import com.medianexus.orchestrator.integration.pikpak.PikPakPatClient.FileEntry;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.never;
import com.medianexus.orchestrator.config.CloudDrive2Properties;
import com.medianexus.orchestrator.integration.openlist.OpenListClient;
import com.medianexus.orchestrator.integration.openlist.OpenListFileInfo;
import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.ActionState;
import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.Snapshot;
import com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan;
import com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.Entry;
import com.medianexus.orchestrator.support.IngestTargetFixtures;
import io.grpc.Status;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class CloudDrive2PublicationTest {
    private static final String STAGE = "/pikpak/MediaNexus-Ingest/49db26d5-5df1-4ea3-b7bb-77d58fca2eed";
    private static final String TARGET = "/pikpak/TV/Show/Season 01";
    private static final String CLOUD = STAGE.replace("/pikpak", "/Cloud");
    private static final String FINAL = TARGET.replace("/pikpak", "/Cloud");
    private final Drive drive = new Drive();
    private final OpenListClient accounts = mock(OpenListClient.class);
    private final Map<String, ActionState> states = new LinkedHashMap<>();
    private final CloudDrive2LibraryOrganizer organizer = organizer();

    CloudDrive2PublicationTest() {
        when(accounts.offlineDirectoryForPath(anyString())).thenReturn(new OpenListClient.OfflineDirectory("account", "/", "/"));
        drive.put(CLOUD, -1);
        drive.put(parentPath(FINAL), -1);
    }

    private CloudDrive2LibraryOrganizer organizer() {
        var properties = new CloudDrive2Properties();
        properties.setCloudDrivePathPrefix("/Cloud");
        properties.setVisibilityTimeout(Duration.ofMillis(80));
        properties.setVisibilityPollInterval(Duration.ofMillis(1));
        var result = new CloudDrive2LibraryOrganizer(drive, properties, IngestTargetFixtures.legacy());
        ReflectionTestUtils.setField(result, "openList", accounts);
        return result;
    }

    private Entry source(int ordinal, String path, String name, String kind, long size) {
        drive.put(CLOUD + "/" + path, size);
        return new Entry(ordinal, STAGE + "/" + path, name, size, null, kind, "测试清单");
    }

    private LibraryOrganizationPlan plan(Entry... entries) {
        return LibraryOrganizationPlan.publish(STAGE, TARGET, List.of(entries));
    }

    @Test void patStagingUsesIngestPathsAndResumesWithoutReplayingMoves() {
        var pat = mock(PikPakPatClient.class);
        ReflectionTestUtils.setField(organizer, "pat", pat);
        var tree = new LinkedHashMap<String, FileEntry>();
        java.util.function.BiConsumer<String,String> folder = (path,id) ->
                tree.put(path, new FileEntry(id, fileName(path), "", 0, true, null));
        folder.accept("/pikpak/TV", "tv");
        folder.accept(parentPath(TARGET), "show");
        when(pat.accountRoot(anyString())).thenReturn("/pikpak");
        when(pat.children(anyString())).thenAnswer(call -> {
            String parent = call.getArgument(0);
            assertThat(parent).startsWith("/pikpak");
            return tree.entrySet().stream().filter(e -> parentPath(e.getKey()).equals(parent))
                    .map(Map.Entry::getValue).toList();
        });
        doAnswer(call -> {
            String path = call.getArgument(0);
            folder.accept(path, fileName(path));
            return null;
        }).when(pat).ensureDirectoryReady(anyString(), anyString());
        organizer.prepareStaging(STAGE);
        verify(pat).ensureDirectoryReady(STAGE, parentPath(STAGE));
        organizer.prepareParent(TARGET);
        String raw = STAGE + "/raw.mkv";
        tree.put(raw, new FileEntry("file", "raw.mkv", "stage", 42, false, "hash"));
        assertThat(organizer.readStaging(STAGE)).containsExactly(new OpenListFileInfo("raw.mkv", 42L, false, STAGE));
        when(pat.fileAtPath(anyString())).thenAnswer(call -> tree.get(call.getArgument(0)));
        when(pat.sameAccount(anyString(), anyString())).thenReturn(true);
        when(pat.directoryId(parentPath(TARGET))).thenReturn("show");
        java.util.function.BiConsumer<String,String> relocate = (from,to) -> {
            for (var path : List.copyOf(tree.keySet())) {
                if (!path.equals(from) && !path.startsWith(from + "/")) continue;
                var old = tree.remove(path);
                String next = to + path.substring(from.length());
                tree.put(next, new FileEntry(old.id(), fileName(next), "", old.bytes(), old.directory(), old.gcid()));
            }
        };
        doAnswer(call -> {
            String path = call.getArgument(0);
            relocate.accept(path, join(parentPath(path), call.getArgument(2)));
            return null;
        }).when(pat).rename(anyString(), anyString(), anyString());
        String named = join(parentPath(STAGE), fileName(TARGET));
        doAnswer(call -> { relocate.accept(named, TARGET); return null; })
                .when(pat).move(named, fileName(STAGE), "show");
        var snapshot = organizer.capture(plan(new Entry(1, raw, "01.mkv", 42, 1, "VIDEO", "")));
        assertThat(snapshot.provider()).isEqualTo("PIKPAK_STAGED");
        assertThat(snapshot.cloudPaths()).containsEntry(STAGE, STAGE);
        assertThatThrownBy(() -> organizer.resume(snapshot, Map.of("CD2_STAGED:0:rename", DONE), states::put))
                .hasMessageContaining("断点");
        organizer.resume(snapshot, states, states::put);
        organizer.verifyFiles(snapshot);
        organizer.resume(snapshot, states, states::put);
        verify(pat).move(named, fileName(STAGE), "show");
        assertThat(drive.writes()).isZero();
        assertThat(tree).containsKey(TARGET + "/01.mkv").doesNotContainKey(STAGE);
    }

    @Test void patRefusesForeignMovesAndNonStagingCleanup() {
        var pat = mock(PikPakPatClient.class);
        var files = new PikPakStagedFiles(pat);
        when(pat.accountRoot(TARGET)).thenReturn("/pikpak");
        assertThatThrownBy(() -> files.move(List.of(STAGE), "/other/TV")).hasMessageContaining("跨盘");
        assertThatThrownBy(() -> files.delete(List.of(TARGET))).hasMessageContaining("禁止清理");
        verify(pat, never()).trashById(anyString(), anyString());
    }

    @Test void oversizedTreeCannotProducePartialPlanOrWrites() {
        drive.put(CLOUD + "/movie.mkv", 42);
        drive.put(CLOUD + "/sub".repeat(65) + "/unknown.txt", 1);
        assertThatThrownBy(() -> organizer.readStaging(STAGE)).hasMessageContaining("层级");
        assertThat(drive.writes()).isZero();
    }

    @Test void createsOnlyMissingParentsAndReadsStableLogicalPaths() {
        drive.tree.clear();
        drive.put("/Cloud", -1);
        organizer.prepareStaging(STAGE);
        organizer.prepareParent(TARGET);
        organizer.prepareParent(TARGET);
        assertThat(drive.created).containsExactly(parentPath(CLOUD), CLOUD, "/Cloud/TV", parentPath(FINAL));
        assertThat(drive.tree).doesNotContainKey(FINAL);
        drive.put(CLOUD + "/Pack/E01.mkv", 42);
        drive.delayed = CLOUD + "/Pack";
        assertThat(organizer.readStaging(STAGE)).containsExactly(new OpenListFileInfo("E01.mkv", 42L, false, STAGE + "/Pack"));
        assertThatThrownBy(() -> organizer.prepareStaging(STAGE)).hasMessageContaining("非空");
        assertThatThrownBy(() -> organizer.prepareStaging("/pikpak/TV/Show")).hasMessageContaining("暂存");
    }

    @Test void singleFileUsesDedicatedDirectoryAndRoundTripsJournalWithoutPathIds() throws Exception {
        var snapshot = organizer.capture(plan(source(1, "raw.mkv", "S01E01.mkv", "VIDEO", 1024)));
        assertThat(snapshot.provider()).isEqualTo("CD2_STAGED");
        assertThat(snapshot.files().get(0).renamedPath()).isEqualTo(STAGE + "/S01E01.mkv");
        assertThat(snapshot.files().get(0).finalPath()).isEqualTo(TARGET + "/S01E01.mkv");
        assertThat(organizer.published(snapshot)).isFalse();
        var json = new ObjectMapper();
        organizer.resume(json.readValue(json.writeValueAsBytes(snapshot), Snapshot.class), states, states::put);
        assertThat(drive.moves).containsExactly(List.of("/Cloud/MediaNexus-Ingest/Season 01"));
        assertThat(drive.tree).containsEntry(FINAL + "/S01E01.mkv", 1024L).doesNotContainKey(CLOUD);
        assertThat(organizer.published(snapshot)).isTrue();
        organizer().resume(snapshot, states, states::put);
        assertThat(drive.moves).hasSize(1);
        assertThat(drive.renames).hasSize(2);
        drive.put(FINAL + "/other.txt", 2);
        assertThat(organizer.published(snapshot)).isFalse();
    }

    @Test void finalVerificationRefreshesStaleParentsWithoutWritingOrAcceptingExtraFiles() {
        var snapshot = organizer.capture(plan(source(1, "raw.mkv", "S01E01.mkv", "VIDEO", 1024)));
        organizer.resume(snapshot, states, states::put);
        int before = drive.writes();
        drive.stale = true;
        organizer.verifyFiles(snapshot);
        assertThat(drive.stale).isFalse();
        drive.stale = true;
        drive.put(FINAL + "/other.txt", 2);
        assertThatThrownBy(() -> organizer.verifyFiles(snapshot)).isInstanceOf(CloudDrive2ClientException.class);
        assertThat(drive.writes()).isEqualTo(before);
    }

    @Test void reusesNestedDirectoryAndOnlyDropsFullyDiscardedSubtrees() {
        var snapshot = organizer.capture(plan(
                source(1, "Box/Pack/episode.mkv", "Show.mkv", "VIDEO", 800),
                source(2, "Box/Pack/Extras/ch.srt", "Show.zh.srt", "SUBTITLE", 8),
                source(3, "Box/Pack/Extras/link.url", null, "DISCARD", 0),
                source(4, "Box/Ads/Nested/banner.jpg", null, "DISCARD", 1)));
        organizer.resume(snapshot, states, states::put);
        assertThat(drive.deleted).containsExactlyInAnyOrder(CLOUD + "/Box/Ads", CLOUD + "/Box/Pack/Extras/link.url",
                CLOUD + "/Box/Pack/Extras", CLOUD);
        assertThat(drive.moves).containsExactly(List.of(CLOUD + "/Box/Pack/Extras/Show.zh.srt"),
                List.of(CLOUD + "/Box/Season 01"));
        assertThat(drive.tree).containsEntry(FINAL + "/Show.mkv", 800L).containsEntry(FINAL + "/Show.zh.srt", 8L);
        organizer.verifyFiles(snapshot);
    }

    @Test void scatteredFilesAreGatheredInStagingAndPublishedByOneDirectoryMove() {
        var snapshot = organizer.capture(plan(source(0, "A/1.mkv", "E01.mkv", "VIDEO", 1),
                source(1, "B/1.mkv", "E02.mkv", "VIDEO", 2), source(2, "B/sub.srt", "E02.srt", "SUBTITLE", 3)));
        organizer.resume(snapshot, states, states::put);
        assertThat(drive.moves).containsExactly(List.of(CLOUD + "/A/E01.mkv"),
                List.of(CLOUD + "/B/E02.mkv", CLOUD + "/B/E02.srt"), List.of("/Cloud/MediaNexus-Ingest/Season 01"));
        assertThat(drive.renames.get(0)).hasSize(3);
        assertThat(drive.deleted).containsExactly(CLOUD + "/A", CLOUD + "/B");
        organizer.verifyFiles(snapshot);
    }

    @Test void rejectsUnknownMissingDuplicateAndForeignFilesBeforeWriting() {
        var video = source(1, "one.mkv", "a.mkv", "VIDEO", 10);
        var extra = source(2, "other.mkv", null, "UNKNOWN", 10);
        assertThatThrownBy(() -> organizer.capture(plan(video, extra))).hasMessageContaining("未判明");
        assertThatThrownBy(() -> organizer.capture(plan(video))).hasMessageContaining("计划外");
        assertThatThrownBy(() -> organizer.capture(plan(video, source(2, "other.mkv", "A.mkv", "VIDEO", 10))))
                .hasMessageContaining("重名");
        assertThatThrownBy(() -> organizer.capture(plan(video, new Entry(3, STAGE + "/../outside", null, 10, null,
                "DISCARD", "")))).isInstanceOf(CloudDrive2ClientException.class);
        drive.tree.remove(CLOUD + "/other.mkv");
        drive.put(CLOUD + "/one.mkv", 11);
        assertThatThrownBy(() -> organizer.capture(plan(video))).hasMessageContaining("大小");
        assertThat(drive.writes()).isZero();
    }

    @Test void changedSubtreeOrOccupiedTargetBlocksBeforeDiscard() {
        var snapshot = organizer.capture(plan(source(1, "movie.mkv", "new.mkv", "VIDEO", 5),
                source(2, "Ads/banner", null, "DISCARD", 1)));
        drive.put(CLOUD + "/Ads/late.mkv", 50);
        assertThatThrownBy(() -> organizer.resume(snapshot, states, states::put)).isInstanceOf(CloudDrive2ClientException.class);
        drive.tree.remove(CLOUD + "/Ads/late.mkv");
        drive.put(FINAL, -1);
        assertThatThrownBy(() -> organizer.resume(snapshot, states, states::put)).isInstanceOf(CloudDrive2ClientException.class);
        assertThat(states).isEmpty();
        assertThat(drive.writes()).isZero();
    }

    @Test void lateArrivalDuringIntentCommitCannotBeDeletedWithDiscardedSubtree() {
        var snapshot = organizer.capture(plan(source(1, "main.mkv", "main.mkv", "VIDEO", 77),
                source(2, "Ads/banner", null, "DISCARD", 1)));
        assertThatThrownBy(() -> organizer.resume(snapshot, states, (key, state) -> {
            states.put(key, state);
            drive.put(CLOUD + "/Ads/late.mkv", 100);
        })).hasMessageContaining("清单已改变");
        assertThat(drive.writes()).isZero();
        assertThat(states.values()).containsExactly(SENT);
    }

    @Test void noWriteIfIntentCouldNotCommitOrAccountChanged() {
        var snapshot = organizer.capture(plan(source(1, "raw.mkv", "new.mkv", "VIDEO", 77)));
        assertThatThrownBy(() -> organizer.resume(snapshot, states, (key, state) -> {
            throw new IllegalStateException("intent failed");
        })).hasMessage("intent failed");
        when(accounts.offlineDirectoryForPath(anyString())).thenReturn(new OpenListClient.OfflineDirectory("changed", "/", "/"));
        assertThatThrownBy(() -> organizer.resume(snapshot, states, states::put)).hasMessageContaining("账号");
        assertThat(drive.writes()).isZero();
    }

    @Test void lostDirectoryReceiptSettlesFromBothEndsWithImmutableActions() {
        var snapshot = organizer.capture(plan(source(1, "Season 01/show.mkv", "show.mkv", "VIDEO", 77)));
        drive.loseReceipt = true;
        organizer.resume(snapshot, Map.of(), states::put);
        assertThat(states.values()).containsOnly(DONE);
        assertThat(drive.moves).containsExactly(List.of(CLOUD + "/Season 01"));
        assertThat(organizer.published(snapshot)).isTrue();
    }

    @Test void interruptedCheckpointResumesOnlyUnsentWaves() {
        var snapshot = organizer.capture(plan(source(1, "pack/old.mkv", "new.mkv", "VIDEO", 77)));
        assertThatThrownBy(() -> organizer.resume(snapshot, states, (key, state) -> {
            if (state == DONE) throw new IllegalStateException("DB");
            states.put(key, state);
        })).hasMessage("DB");
        assertThat(states.values()).containsExactly(SENT);
        organizer().resume(snapshot, states, states::put);
        assertThat(drive.renames).hasSize(2);
        assertThat(drive.moves).hasSize(1);
        assertThat(states.values()).containsOnly(DONE);
        organizer.verifyFiles(snapshot);
    }

    @Test void partialRenameNeverResendsOrPublishesUntilEntireWaveIsObserved() {
        var snapshot = organizer.capture(plan(source(1, "1.mkv", "a.mkv", "VIDEO", 3),
                source(2, "2.mkv", "b.mkv", "VIDEO", 4)));
        drive.partial = true;
        assertThatThrownBy(() -> organizer.resume(snapshot, states, states::put)).isInstanceOf(CloudDrive2ClientException.class);
        assertThatThrownBy(() -> organizer().resume(snapshot, states, states::put)).isInstanceOf(CloudDrive2ClientException.class);
        assertThat(drive.renames).hasSize(1);
        assertThat(drive.moves).isEmpty();
        drive.relocate(CLOUD + "/2.mkv", CLOUD + "/b.mkv");
        drive.partial = false;
        organizer().resume(snapshot, states, states::put);
        organizer.verifyFiles(snapshot);
    }

    @Test void skippedMoveWithMatchingTargetAndSourceStillPresentIsNeverSuccessOrResent() {
        var snapshot = organizer.capture(plan(source(1, "Season 01/main.mkv", "main.mkv", "VIDEO", 12)));
        drive.skip = true;
        assertThatThrownBy(() -> organizer.resume(snapshot, states, states::put)).isInstanceOf(CloudDrive2ClientException.class);
        assertThat(organizer.published(snapshot)).isFalse();
        assertThatThrownBy(() -> organizer().resume(snapshot, states, states::put)).isInstanceOf(CloudDrive2ClientException.class);
        assertThat(drive.moves).hasSize(1);
        assertThat(drive.deleted).isEmpty();
        assertThat(states.values()).containsExactly(SENT);
    }

    private static final class Drive implements CloudDrive2FileOperations {
        final Map<String, Long> tree = new LinkedHashMap<>();
        final List<List<String>> moves = new ArrayList<>();
        final List<List<CloudDrive2RenameOperation>> renames = new ArrayList<>();
        final List<String> deleted = new ArrayList<>();
        final List<String> created = new ArrayList<>();
        String delayed;
        boolean stale;
        boolean partial;
        boolean skip;
        boolean loseReceipt;

        void put(String path, long size) {
            if (!path.equals("/Cloud") && !tree.containsKey(parentPath(path))) put(parentPath(path), -1);
            tree.put(path, size);
        }

        int writes() { return moves.size() + renames.size() + deleted.size() + created.size(); }

        @Override public void requireWritersQuiet() {}

        @Override public List<CloudDrive2FileEntry> list(String path, boolean forceRefresh) {
            assertThat(forceRefresh).isTrue();
            if (path.equals("/Cloud/TV")) stale = false;
            if (stale && path.equals(parentPath(FINAL)))
                throw new CloudDrive2ClientException("list", Status.Code.INTERNAL, null);
            if (path.equals(delayed) || !tree.containsKey(path)) {
                delayed = null;
                throw new CloudDrive2ClientException("pending", Status.Code.NOT_FOUND, null);
            }
            return tree.entrySet().stream().filter(entry -> parentPath(entry.getKey()).equals(path))
                    .map(entry -> new CloudDrive2FileEntry(fileName(entry.getKey()), entry.getKey(), entry.getValue(),
                            entry.getValue() == -1, "path-id:" + entry.getKey())).toList();
        }

        @Override public void createFolder(String parent, String name) {
            String path = join(parent, name);
            created.add(path);
            put(path, -1);
        }

        @Override public void rename(List<CloudDrive2RenameOperation> operations) {
            renames.add(operations);
            for (var op : operations) {
                relocate(op.sourcePath(), join(parentPath(op.sourcePath()), op.targetName()));
                if (partial) throw new CloudDrive2ClientException("timeout");
            }
        }

        @Override public void move(List<String> sources, String targetDirectory) {
            moves.add(sources);
            for (String source : sources) {
                if (skip) put(FINAL + "/main.mkv", 12);
                else relocate(source, join(targetDirectory, fileName(source)));
            }
            if (loseReceipt) throw new CloudDrive2ClientException("timeout", Status.Code.DEADLINE_EXCEEDED, null);
        }

        void relocate(String source, String destination) {
            assertThat(tree).containsKey(source).doesNotContainKey(destination);
            for (String path : List.copyOf(tree.keySet())) {
                if (path.equals(source) || path.startsWith(source + "/"))
                    tree.put(destination + path.substring(source.length()), tree.remove(path));
            }
        }

        @Override public List<String> moveKeepingBoth(String source, String targetDirectory) {
            throw new AssertionError("不得保留冲突副本");
        }

        @Override public void delete(List<String> paths) {
            deleted.addAll(paths);
            for (String path : paths) tree.keySet().removeIf(item -> item.equals(path) || item.startsWith(path + "/"));
        }
    }
}
