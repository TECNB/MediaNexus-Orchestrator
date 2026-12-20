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
import com.medianexus.orchestrator.config.CloudDrive2Properties;
import com.medianexus.orchestrator.integration.clouddrive.proto.CloudDriveFileSrvGrpc;
import com.medianexus.orchestrator.integration.openlist.OpenListClient;
import com.medianexus.orchestrator.integration.openlist.OpenListFileInfo;
import com.medianexus.orchestrator.service.ManualIngestPlanner;
import com.medianexus.orchestrator.service.MovieReleaseAliases;
import com.medianexus.orchestrator.service.MovieSeriesFileRenameService;
import com.medianexus.orchestrator.service.ReleaseTarget;
import com.medianexus.orchestrator.service.ReleaseTitleTagParser;
import com.medianexus.orchestrator.service.SeriesReleaseAliases;
import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.ActionState;
import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.Snapshot;
import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.Checkpoint;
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
    @Test void rmdirNeverFollowsLinksOrRemovesLateFiles(@org.junit.jupiter.api.io.TempDir java.nio.file.Path mount) throws Exception {
        var relative = java.nio.file.Path.of("stage/task");
        var task = java.nio.file.Files.createDirectories(mount.resolve(relative));
        var late = java.nio.file.Files.createFile(task.resolve("late.txt"));
        try (var root = java.nio.file.Files.newDirectoryStream(mount)) {
            if (!(root instanceof java.nio.file.SecureDirectoryStream<?>)) {
                org.assertj.core.api.Assertions.assertThatThrownBy(() -> drive.removeEmptyDirectory(mount, relative))
                        .isInstanceOf(IllegalStateException.class).hasMessageContaining("不支持安全删除");
                assertThat(late).exists();
                return;
            }
        }
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> drive.removeEmptyDirectory(mount, relative))
                .isInstanceOf(java.io.UncheckedIOException.class);
        assertThat(late).exists();
        java.nio.file.Files.delete(late);
        java.nio.file.Files.createSymbolicLink(mount.resolve("alias"), task.getParent());
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> drive.removeEmptyDirectory(mount, java.nio.file.Path.of("alias/task")))
                .isInstanceOf(java.io.UncheckedIOException.class);
        assertThat(task).exists();
        drive.removeEmptyDirectory(mount, relative);
        assertThat(task).doesNotExist();
    }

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

    @Test void organizerProtocolExcludesInstanceWideTaskCounts() {
        assertThat(CloudDriveFileSrvGrpc.getServiceDescriptor().getMethods())
                .extracting(method -> method.getBareMethodName())
                .doesNotContain("GetAllTasksCount");
    }

    @Test void aliasPublishesThroughActualCd2RootAndRejectsRemappedRecovery() {
        var targets = new IngestTargetFixtures();
        targets.useAliasSource("/Cloud");
        var cd2 = new CloudDrive2LibraryOrganizer(drive, new CloudDrive2Properties(), targets.registry);
        ReflectionTestUtils.setField(cd2, "openList", accounts);
        String stage = STAGE.replace("/pikpak", "/new");
        String target = TARGET.replace("/pikpak", "/new");
        cd2.prepareStaging(stage);
        drive.put(CLOUD + "/raw.mkv", 42);
        var plan = LibraryOrganizationPlan.publish(stage, target,
                List.of(new Entry(1, stage + "/raw.mkv", "01.mkv", 42, 1, "VIDEO", "")));
        var snapshot = cd2.capture(plan);
        assertThat(snapshot.provider()).isEqualTo("CD2_STAGED");
        assertThat(snapshot.cloudPaths()).containsEntry(stage, CLOUD).containsEntry(target, FINAL);
        targets.useAliasSource("/Different");
        assertThatThrownBy(() -> cd2.resume(snapshot, states, states::put)).hasMessageContaining("映射已改变");
        assertThat(drive.writes()).isZero();
        targets.useAliasSource("/Cloud");
        cd2.resume(snapshot, states, states::put);
        cd2.verifyFiles(snapshot);
        assertThat(drive.tree).containsEntry(FINAL + "/01.mkv", 42L);
        assertThat(drive.moves).containsExactly(List.of("/Cloud/MediaNexus-Ingest/Season 01"));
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
        assertThat(organizer.readStaging(STAGE)).containsExactly(new OpenListFileInfo(
                "E01.mkv", 42L, false, STAGE + "/Pack", "path-id:" + CLOUD + "/Pack/E01.mkv"));
        assertThatThrownBy(() -> organizer.prepareStaging(STAGE)).hasMessageContaining("非空");
        assertThatThrownBy(() -> organizer.prepareStaging("/pikpak/TV/Show")).hasMessageContaining("暂存");
    }

    private Snapshot replacement(boolean shared) {
        drive.put(FINAL + "/old.mkv", 40);
        if (shared) {
            drive.put(FINAL + "/other.mkv", 41);
            drive.put(FINAL + "/shared.srt", 5);
        }
        var plan = plan(source(1, "raw.mkv", "old.mkv", "VIDEO", 42),
                source(2, "ad.txt", null, "DISCARD", 4));
        var old = new com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.OldVideo(
                "path-id:" + FINAL + "/old.mkv", 40);
        return organizer.captureReplacement(plan, shared ? Map.of("other.mkv", 41L, "shared.srt", 5L) : Map.of(),
                Map.of("old.mkv", old), Map.of(STAGE + "/raw.mkv", "path-id:" + CLOUD + "/raw.mkv"));
    }

    @Test void exclusiveReplacementRestartsAfterDeletionWithoutDeletingNewFile() throws Exception {
        var snapshot = replacement(false);
        assertThatThrownBy(() -> organizer.resume(snapshot, states, (key, state) -> {
            if (key.endsWith(":removeOld") && state == DONE) throw new IllegalStateException("restart");
            states.put(key, state);
        })).hasMessage("restart");
        assertThat(drive.deleted).containsExactly(CLOUD + "/ad.txt", FINAL);
        assertThat(drive.renames).hasSize(2);
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var restored = mapper.readValue(mapper.writeValueAsString(snapshot), Snapshot.class);
        organizer().resume(restored, states, states::put);
        organizer().resume(restored, states, states::put);
        assertThat(drive.tree).containsEntry(FINAL + "/old.mkv", 42L);
        assertThat(drive.deleted).containsExactly(CLOUD + "/ad.txt", FINAL);
        assertThat(drive.moves).hasSize(1);
    }

    @Test void sharedReplacementPreservesOtherVersionAndSubtitles() {
        var snapshot = replacement(true);
        organizer.resume(snapshot, states, states::put);
        assertThat(drive.deleted).containsExactly(CLOUD + "/ad.txt", FINAL + "/old.mkv", CLOUD);
        assertThat(drive.tree).containsEntry(FINAL + "/old.mkv", 42L).containsEntry(FINAL + "/other.mkv", 41L)
                .containsEntry(FINAL + "/shared.srt", 5L);
    }

    @Test void staleReplacementCannotStartWithSwappedStagingFile() {
        var snapshot = replacement(false);
        drive.changed = CLOUD + "/raw.mkv";
        assertThatThrownBy(() -> organizer.resume(snapshot, states, states::put)).hasMessageContaining("暂存文件已变化");
        assertThat(drive.writes()).isZero();
    }

    @Test void staleReplacementCannotDeleteSameSizeNewOccupant() {
        var snapshot = replacement(false);
        assertThatThrownBy(() -> organizer.resume(snapshot, states, (key, state) -> {
            states.put(key, state);
            if (key.endsWith(":removeOld")) drive.changed = FINAL + "/old.mkv";
        })).hasMessageContaining("身份变化");
        assertThat(drive.deleted).containsExactly(CLOUD + "/ad.txt");
        assertThat(drive.tree).containsEntry(FINAL + "/old.mkv", 40L);
    }

    @Test void supplementsResumeWithFrozenOldFilesWithoutReplacingThem() throws Exception {
        drive.put(FINAL, -1);
        drive.put(FINAL + "/S01E01.mkv", 99);
        var plan = plan(source(1, "raw.mkv", "S01E02.mkv", "VIDEO", 1024));
        var snapshot = organizer.captureSupplement(plan, Map.of("S01E01.mkv", 99L));
        var json = new ObjectMapper();
        var persisted = json.readValue(json.writeValueAsBytes(snapshot), Snapshot.class);
        organizer.resume(persisted, states, states::put);
        organizer().resume(persisted, states, states::put);
        assertThat(drive.moves).hasSize(1);
        assertThat(drive.tree).containsEntry(FINAL + "/S01E01.mkv", 99L)
                .containsEntry(FINAL + "/S01E02.mkv", 1024L).doesNotContainKey(CLOUD);
        assertThat(organizer.published(persisted)).isTrue();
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

    @Test void newSeasonDeletesOnlyTwoPromosBeforeOneDirectoryMove() throws Exception {
        var aliases = mock(SeriesReleaseAliases.class);
        var target = ReleaseTarget.of("山花烂漫时", null, null, null, 1, null);
        when(aliases.enrich(42, target)).thenReturn(new ReleaseTarget(target.titles(), null, 1, null, 23, true, 0));
        var planner = new ManualIngestPlanner(new MovieSeriesFileRenameService(), new ReleaseTitleTagParser(),
                mock(MovieReleaseAliases.class), aliases);
        var files = new ArrayList<OpenListFileInfo>();
        for (int i = 1; i <= 23; i++)
            files.add(new OpenListFileInfo("山花烂漫时.S01E%02d.mkv".formatted(i), 210000000L, false, STAGE + "/Pack"));
        String suffix = "【更多剧集打包下载请访问 www.example.org】";
        for (String promo : List.of("【更多电视剧集下载请访问 www.example.org】" + suffix + ".MKV",
                "【更多高清剧集下载请访问 www.example.org】" + suffix + ".mkv"))
            files.add(new OpenListFileInfo(promo, 636976L, false, STAGE + "/Pack"));
        files.forEach(file -> drive.put(CLOUD + "/Pack/" + file.name(), file.size()));
        var input = new ManualIngestPlanner.Input("TV", 42, "山花烂漫时", null, null, 1, "山花烂漫时 S01", null);
        var decision = planner.plan(STAGE, TARGET, files, input);
        assertThat(decision.verdict()).as(decision.checks().toString()).isEqualTo("PASS");
        var json = new ObjectMapper();
        var saved = json.readValue(json.writeValueAsBytes(decision), ManualIngestPlanner.Decision.class);
        var snapshot = organizer.capture(saved.forNewSeason().plan());
        organizer.resume(snapshot, states, states::put);
        assertThat(states.keySet().stream().map(k -> k.substring(k.lastIndexOf(':') + 1)))
                .containsExactly("discard", "rename", "directory", "publish", "cleanup");
        assertThat(drive.deleted).containsExactlyInAnyOrder(CLOUD + "/Pack/" + files.get(23).name(),
                CLOUD + "/Pack/" + files.get(24).name(), CLOUD);
        assertThat(drive.moves).containsExactly(List.of(CLOUD + "/Season 01"));
        assertThat(snapshot.files()).hasSize(23);
        organizer.verifyFiles(snapshot);
    }

    @Test void selectedSeasonDeletesOnlyListedSidecarsAlongsideUnselectedVideo() {
        var snapshot = organizer.capture(plan(
                source(1, "Pack/main.mkv", "Show.mkv", "VIDEO", 800),
                source(2, "Pack/other.mp4", null, "RETAIN", 42),
                source(3, "Pack/bilgi.txt", null, "DISCARD", 20)));
        organizer.resume(snapshot, states, states::put);
        organizer.verifyFiles(snapshot);
        assertThat(drive.deleted).containsExactly(CLOUD + "/Pack/bilgi.txt");
        assertThat(drive.tree).containsEntry(CLOUD + "/Pack/other.mp4", 42L).containsEntry(FINAL + "/Show.mkv", 800L);
    }

    @Test void retainedTreeSurvivesRestartAndLostReceiptWithoutRepublishing() throws Exception {
        var snapshot = organizer.capture(plan(
                source(1, "Pack/main.mkv", "Show.mkv", "VIDEO", 800),
                source(2, "Pack/Subs/english.srt", "Show.en.srt", "SUBTITLE", 8),
                source(3, "Pack/readme.txt", null, "RETAIN", 42),
                source(4, "Art/cover.jpg", null, "RETAIN", 20)));
        assertThatThrownBy(() -> organizer.resume(snapshot, states, (key, state) -> {
            if (key.endsWith(":publishFiles") && state == DONE) throw new IllegalStateException("shutdown");
            states.put(key, state);
        })).hasMessage("shutdown");
        assertThat(drive.moves).hasSize(1);
        var json = new ObjectMapper();
        var saved = json.readValue(json.writeValueAsBytes(snapshot), Snapshot.class);
        drive.loseReceipt = true;
        organizer().resume(saved, states, states::put);
        organizer().resume(saved, states, states::put);
        organizer.verifyFiles(saved);
        assertThat(drive.deleted).isEmpty();
        assertThat(drive.moves).containsExactly(List.of(CLOUD + "/Pack/Show.mkv"), List.of(CLOUD + "/Pack/Subs/Show.en.srt"));
        assertThat(drive.tree).containsEntry(CLOUD + "/Pack/readme.txt", 42L).containsEntry(CLOUD + "/Art/cover.jpg", 20L)
                .containsEntry(FINAL + "/Show.mkv", 800L).containsEntry(FINAL + "/Show.en.srt", 8L);
        drive.put(FINAL + "/readme.txt", 42);
        assertThatThrownBy(() -> organizer.verifyFiles(saved)).hasMessageContaining("清单不符");
        drive.tree.remove(FINAL + "/readme.txt");
        drive.tree.remove(CLOUD + "/Art/cover.jpg");
        assertThatThrownBy(() -> organizer.verifyFiles(saved)).hasMessageContaining("清单不符");
    }

    @Test void lateAttachmentBlocksBeforeAnyWrite() {
        var snapshot = organizer.capture(plan(source(1, "a.mkv", "main.mkv", "VIDEO", 42),
                source(2, "notes.doc", null, "RETAIN", 20)));
        drive.put(CLOUD + "/late.txt", 21);
        assertThatThrownBy(() -> organizer.resume(snapshot, states, states::put)).isInstanceOf(CloudDrive2ClientException.class);
        assertThat(drive.writes()).isZero();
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

    @Test void cleanupReportsLateObjectWithoutDeletingStage() {
        var snapshot = organizer.capture(plan(source(1, "Box/main.mkv", "main.mkv", "VIDEO", 77)));
        var blocked = new ArrayList<String>();
        var moves = new ArrayList<String>();
        Checkpoint checkpoint = new Checkpoint() {
            @Override public void save(String key, ActionState state) {
                states.put(key, state);
                if (key.endsWith(":cleanup") && state == SENT) drive.put(CLOUD + "/extra.mkv", 100);
            }
            @Override public void scope(String key, String operation, List<String> sources, List<String> targets) {
                if (operation.equals("publish")) moves.addAll(targets);
            }
            @Override public void blockedBeforeWrite(String key) { blocked.add(key); }
        };
        assertThatThrownBy(() -> organizer.resume(snapshot, states, checkpoint)).hasMessageContaining("extra.mkv");
        assertThat(blocked).hasSize(1);
        assertThat(states.get(blocked.get(0))).isEqualTo(SENT);
        assertThat(moves).containsExactly(TARGET);
        assertThat(drive.tree).containsEntry(CLOUD + "/extra.mkv", 100L);
        assertThat(drive.deleted).doesNotContain(CLOUD);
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

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {27, 13, 24, 8})
    void nestedSeasonResumesAtPublishAfterDirectoryCheckpoint(int count) throws Exception {
        Entry[] entries = new Entry[count];
        for (int i = 0; i < count; i++) entries[i] = source(i, "pack/" + i + ".mkv", "E" + i + ".mkv", "VIDEO", 100 + i);
        var snapshot = organizer.capture(plan(entries));
        assertThatThrownBy(() -> organizer.resume(snapshot, states, (key, state) -> {
            states.put(key, state);
            if (key.endsWith(":directory") && state == DONE) throw new IllegalStateException("shutdown");
        })).hasMessage("shutdown");
        int before = drive.writes();
        drive.stale = true;
        var json = new ObjectMapper();
        var saved = json.readValue(json.writeValueAsBytes(snapshot), Snapshot.class);
        drive.put(CLOUD + "/Season 01/extra.mkv", 777);
        assertThat(organizer().inspectPublication(saved, states)).contains("extra.mkv");
        drive.tree.remove(CLOUD + "/Season 01/extra.mkv");
        assertThat(organizer().inspectPublication(saved, states)).contains("publish", "吻合");
        assertThat(drive.writes()).isEqualTo(before);
        drive.stale = true;
        organizer().resume(saved, states, states::put);
        assertThat(drive.stale).isFalse();
        organizer().resume(saved, states, states::put);
        assertThat(drive.moves).hasSize(1);
        organizer.verifyFiles(saved);
    }

    private Snapshot interruptedPublish() {
        Entry[] entries = new Entry[27];
        for (int i = 0; i < entries.length; i++)
            entries[i] = source(i, "pack/" + i + ".mkv", "E" + i + ".mkv", "VIDEO", 100 + i);
        var snapshot = organizer.capture(plan(entries));
        assertThatThrownBy(() -> organizer.resume(snapshot, states, (key, state) -> {
            states.put(key, state);
            if (key.endsWith(":publish") && state == SENT) throw new IllegalStateException("shutdown");
        })).hasMessage("shutdown");
        return snapshot;
    }

    private CloudDrive2LibraryOrganizer.PublishRecheck recheck(Runnable verify, Runnable consume) {
        return new CloudDrive2LibraryOrganizer.PublishRecheck() {
            public void save(String key, ActionState state) { states.put(key, state); }
            public CloudDrive2LibraryOrganizer.RetryPermit permit(String key, List<String> sources, List<String> targets) {
                assertThat(key).isEqualTo("CD2_STAGED:2:publish");
                assertThat(sources).containsExactly(STAGE + "/Season 01");
                assertThat(targets).containsExactly(TARGET);
                return new CloudDrive2LibraryOrganizer.RetryPermit(1, 500, verify, consume);
            }
        };
    }

    @Test void recheckMovesOnlyStableWholeSeasonOnce() {
        var snapshot = interruptedPublish();
        assertThatThrownBy(() -> organizer.resume(snapshot, states, states::put)).hasMessageContaining("禁止重发");
        var order = new ArrayList<String>();
        drive.loseReceipt = true;
        organizer.resume(snapshot, states, recheck(() -> order.add("check"), () -> {
            assertThat(drive.moves).isEmpty();
            order.add("consume");
        }));
        assertThat(order).containsExactly("check", "check", "consume", "check");
        organizer.resume(snapshot, states, states::put);
        assertThat(drive.moves).containsExactly(List.of(CLOUD + "/Season 01"));
        organizer.verifyFiles(snapshot);
    }

    @Test void recheckStopsOnPartialSourceOrLateMove() {
        var snapshot = interruptedPublish();
        drive.put(CLOUD + "/Season 01/unexpected.mkv", 17);
        assertThatThrownBy(() -> organizer.resume(snapshot, states, recheck(() -> {}, () -> {
            throw new AssertionError("must not consume");
        }))).hasMessageContaining("清单不符");
        drive.tree.remove(CLOUD + "/Season 01/unexpected.mkv");
        assertThatThrownBy(() -> organizer.resume(snapshot, states, recheck(() -> {},
                () -> drive.relocate(CLOUD + "/Season 01", FINAL)))).hasMessageContaining("清单不符");
        organizer.resume(snapshot, states, recheck(() -> {}, () -> { throw new AssertionError("already moved"); }));
        assertThat(drive.moves).isEmpty();
        organizer.verifyFiles(snapshot);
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

    private Snapshot incompleteWave(String operation, int omissions) {
        if ("rename".equals(operation)) {
            drive.omitLast = omissions;
            return organizer.capture(plan(source(1, "1.mkv", "a.mkv", "VIDEO", 3),
                    source(2, "2.mkv", "b.mkv", "VIDEO", 4)));
        }
        drive.omitMoves = omissions;
        drive.omitDestination = "gather".equals(operation) ? CLOUD : FINAL;
        var a = source(1, "pack/a.mkv", "a.mkv", "VIDEO", 3);
        var b = source(2, "pack/b.mkv", "b.mkv", "VIDEO", 4);
        return switch (operation) {
            case "gather" -> organizer.capture(plan(a, b, source(3, "c.mkv", "c.mkv", "VIDEO", 5)));
            case "publishFiles" -> organizer.capture(plan(a, b, source(3, "notes.txt", null, "RETAIN", 5)));
            case "supplement" -> {
                drive.put(FINAL + "/old.mkv", 7);
                yield organizer.captureSupplement(plan(a, b), Map.of("old.mkv", 7L));
            }
            default -> throw new AssertionError(operation);
        };
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"rename", "gather", "publishFiles", "supplement"})
    void fileWavesRepairOnlyTheMissingFile(String operation) {
        var snapshot = incompleteWave(operation, 1);
        organizer.resume(snapshot, states, states::put);
        if ("rename".equals(operation)) {
            assertThat(drive.renames.get(1)).containsExactly(new CloudDrive2RenameOperation(CLOUD + "/2.mkv", "b.mkv"));
        } else {
            assertThat(drive.moves.get(0)).containsExactly(CLOUD + "/pack/a.mkv", CLOUD + "/pack/b.mkv");
            assertThat(drive.moves.get(1)).containsExactly(CLOUD + "/pack/b.mkv");
        }
        organizer.verifyFiles(snapshot);
        assertThat(states.values()).containsOnly(DONE);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"rename", "gather", "publishFiles", "supplement"})
    void fileWavesPauseThenResumeOnlyOnExplicitRecheck(String operation) {
        var snapshot = incompleteWave(operation, 2);
        assertThatThrownBy(() -> organizer.resume(snapshot, states, states::put))
                .isInstanceOf(CloudDrive2FileReview.class).hasMessageContaining("1/2").hasMessageContaining("已自动补");
        assertThat(drive.deleted).isEmpty();
        int writes = drive.writes();
        assertThat(organizer().inspectPublication(snapshot, states)).contains("1/2", "未执行写入");
        assertThatThrownBy(() -> organizer().resume(snapshot, states, states::put)).hasMessageContaining("未重复提交");
        assertThat(drive.writes()).isEqualTo(writes);
        organizer().resume(snapshot, states, new CloudDrive2LibraryOrganizer.PublishRecheck() {
            public void save(String key, ActionState state) { states.put(key, state); }
            public CloudDrive2LibraryOrganizer.RetryPermit permit(String key, List<String> sources, List<String> targets) { return null; }
            public boolean consumeFileRecheck(String key, String op, List<String> sources, List<String> targets) {
                assertThat(op).isEqualTo(operation);
                assertThat(key).endsWith(":" + op);
                return true;
            }
        });
        if ("rename".equals(operation)) assertThat(drive.renames.get(2)).hasSize(1);
        else assertThat(drive.moves.get(2)).containsExactly(CLOUD + "/pack/b.mkv");
        organizer.verifyFiles(snapshot);
    }

    @Test void secondEpisodeReviewSurvivesRestartAndKeepsBothSiblingEpisodes() throws Exception {
        String one = "Show - S01E01 - 1080p.mkv", two = "Show - S01E02 - 1080p.mkv";
        var kept = Map.of("Show - S01E01 - 720p.mkv", 17L, "Show - S01E02 - 720p.mkv", 19L);
        kept.forEach((name, size) -> drive.put(FINAL + "/" + name, size));
        drive.omitDestination = FINAL;
        drive.omitMoves = 2;
        var snapshot = organizer.captureSupplement(plan(source(1, "pack/" + one, one, "VIDEO", 3),
                source(2, "pack/" + two, two, "VIDEO", 4)), kept);
        assertThatThrownBy(() -> organizer.resume(snapshot, states, states::put))
                .isInstanceOf(CloudDrive2FileReview.class).hasMessageContaining("1/2");
        var json = new ObjectMapper();
        var restored = json.readValue(json.writeValueAsBytes(snapshot), Snapshot.class);
        Map<String, ActionState> journal = json.readValue(json.writeValueAsBytes(states),
                new com.fasterxml.jackson.core.type.TypeReference<>() {});
        var resumed = organizer();
        int before = drive.writes();
        assertThat(resumed.inspectPublication(restored, journal)).contains("1/2");
        assertThatThrownBy(() -> resumed.resume(restored, journal, journal::put)).hasMessageContaining("未重复提交");
        assertThat(drive.writes()).isEqualTo(before);
        resumed.resume(restored, journal, new CloudDrive2LibraryOrganizer.PublishRecheck() {
            public void save(String key, ActionState state) { journal.put(key, state); }
            public CloudDrive2LibraryOrganizer.RetryPermit permit(String key, List<String> from, List<String> to) { return null; }
            public boolean consumeFileRecheck(String key, String op, List<String> from, List<String> to) {
                return op.equals("supplement") && journal.get(key) == SENT;
            }
        });
        resumed.verifyFiles(restored);
        assertThat(drive.moves).hasSize(3);
        assertThat(drive.moves.get(1)).containsExactly(CLOUD + "/pack/" + two);
        assertThat(drive.moves.get(2)).containsExactly(CLOUD + "/pack/" + two);
        kept.forEach((name, size) -> assertThat(drive.tree).containsEntry(FINAL + "/" + name, size));
        assertThat(drive.tree).containsEntry(FINAL + "/" + one, 3L).containsEntry(FINAL + "/" + two, 4L);
    }

    @Test void supplementUsesGatheredSourceForRepair() {
        drive.put(FINAL + "/old.mkv", 7);
        var snapshot = organizer.captureSupplement(plan(source(1, "a.mkv", "a.mkv", "VIDEO", 3),
                source(2, "pack/raw.mkv", "b.mkv", "VIDEO", 4)), Map.of("old.mkv", 7L));
        drive.omitMoves = 1;
        drive.omitDestination = FINAL;
        organizer.resume(snapshot, states, states::put);
        assertThat(drive.moves.get(2)).containsExactly(CLOUD + "/b.mkv");
        assertThat(drive.tree).containsEntry(FINAL + "/old.mkv", 7L);
        organizer.verifyFiles(snapshot);
    }

    @Test void contradictoryReadRecoversWithoutResending() {
        var snapshot = incompleteWave("publishFiles", 0);
        drive.staleMovedTargetRefreshes = 4;
        organizer.resume(snapshot, states, states::put);
        assertThat(drive.moves).hasSize(1);
        organizer.verifyFiles(snapshot);
    }

    @Test void sameSizeAtBothEndsNeverTriggersRepairOrCleanup() {
        drive.put(FINAL + "/old.mkv", 7);
        var snapshot = organizer.captureSupplement(plan(source(1, "main.mkv", "main.mkv", "VIDEO", 12)),
                Map.of("old.mkv", 7L));
        drive.skip = true;
        assertThatThrownBy(() -> organizer.resume(snapshot, states, states::put))
                .hasMessageContaining("源和目标同时存在").hasMessageContaining("未自动补移");
        assertThat(drive.moves).hasSize(1);
        assertThat(drive.deleted).isEmpty();
        assertThat(drive.tree).containsEntry(CLOUD + "/main.mkv", 12L).containsEntry(FINAL + "/main.mkv", 12L);
    }

    @Test void internalAfterPartialMoveNeverReplaysUnconfirmedWrite() {
        var snapshot = incompleteWave("supplement", 1);
        drive.internal = true;
        assertThatThrownBy(() -> organizer.resume(snapshot, states, states::put)).hasMessageContaining("INTERNAL");
        assertThatThrownBy(() -> organizer().resume(snapshot, states, states::put)).hasMessageContaining("未重复提交");
        assertThat(drive.moves).hasSize(1);
        assertThat(drive.deleted).isEmpty();
    }

    @Test void moveTimeoutNeverTriggersAutomaticRepair() {
        var snapshot = incompleteWave("supplement", 1);
        drive.loseReceipt = true;
        assertThatThrownBy(() -> organizer.resume(snapshot, states, states::put))
                .hasMessageContaining("DEADLINE_EXCEEDED").hasMessageContaining("未自动补移");
        assertThat(drive.moves).hasSize(1);
        assertThat(drive.deleted).isEmpty();
    }

    @Test void renameRepairsOnlyMissingItems() {
        var snapshot = organizer.capture(plan(source(1, "1.mkv", "a.mkv", "VIDEO", 3),
                source(2, "2.mkv", "b.mkv", "VIDEO", 4)));
        drive.omitLast = 1;
        organizer.resume(snapshot, states, states::put);
        assertThat(drive.renames.get(1)).containsExactly(new CloudDrive2RenameOperation(CLOUD + "/2.mkv", "b.mkv"));
        organizer.verifyFiles(snapshot);
    }

    @Test void renameFallsBackToOneRefreshAfterRepair() {
        var snapshot = organizer.capture(plan(source(1, "1.mkv", "a.mkv", "VIDEO", 3)));
        drive.omitLast = 1;
        drive.staleRepair = true;
        organizer.resume(snapshot, states, (key, state) -> {
            if (key.endsWith(":rename")) {
                if (state == SENT) drive.reads.clear();
                else assertThat(drive.reads).startsWith("N " + CLOUD).contains("F " + CLOUD);
            }
            states.put(key, state);
        });
        organizer.verifyFiles(snapshot);
    }

    @Test void renameRejectsSizeMismatch() {
        var snapshot = organizer.capture(plan(source(1, "1.mkv", "a.mkv", "VIDEO", 3)));
        drive.wrongSize = true;
        assertThatThrownBy(() -> organizer.resume(snapshot, states, states::put))
                .isInstanceOf(CloudDrive2FileReview.class).hasMessageContaining("未自动补改");
        assertThat(drive.renames).hasSize(1);
        assertThat(drive.moves).isEmpty();
    }

    @Test void renameReviewReportsRemainingEpisodesAndRechecksOnce() {
        drive.put(CLOUD + "/2.mkv", 4);
        var snapshot = organizer.capture(plan(source(1, "1.mkv", "a.mkv", "VIDEO", 3),
                new Entry(2, STAGE + "/2.mkv", "b.mkv", 4, 19, "VIDEO", "测试清单")));
        drive.omitLast = 2;
        assertThatThrownBy(() -> organizer.resume(snapshot, states, states::put))
                .isInstanceOf(CloudDrive2FileReview.class).hasMessageContaining("1/2")
                .hasMessageContaining("已自动补改一次").hasMessageContaining("第19集");
        assertThat(organizer().inspectPublication(snapshot, states)).contains("第19集", "未执行写入").doesNotContain("计划外");
        assertThatThrownBy(() -> organizer().resume(snapshot, states, states::put)).hasMessageContaining("未重复提交");
        assertThat(drive.renames).hasSize(2);
        assertThat(drive.moves).isEmpty();
        organizer().resume(snapshot, states, new CloudDrive2LibraryOrganizer.PublishRecheck() {
            public void save(String key, ActionState state) { states.put(key, state); }
            public CloudDrive2LibraryOrganizer.RetryPermit permit(String key, List<String> sources, List<String> targets) { return null; }
            public boolean consumeFileRecheck(String key, String operation, List<String> sources, List<String> targets) { return true; }
        });
        assertThat(drive.renames.get(2)).containsExactly(new CloudDrive2RenameOperation(CLOUD + "/2.mkv", "b.mkv"));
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

    @Test void finalVerificationForcesBothEndsEvenWithWarmCache() {
        var snapshot = organizer.capture(plan(source(1, "raw.mkv", "movie.mkv", "VIDEO", 42)));
        organizer.resume(snapshot, states, states::put);
        drive.reads.clear();
        organizer.verifyFiles(snapshot);
        assertThat(drive.reads).contains("F " + parentPath(CLOUD), "F " + parentPath(FINAL), "F " + FINAL);
    }

    @Test void privateDirectoryRenameUsesOrdinaryReadsUntilPublishGate() {
        var snapshot = organizer.capture(plan(source(1, "pack/raw.mkv", "main.mkv", "VIDEO", 42)));
        organizer.resume(snapshot, states, (key, state) -> {
            if (key.endsWith(":directory") && state == SENT) drive.reads.clear();
            if (key.endsWith(":directory") && state == DONE) {
                assertThat(drive.reads).startsWith("N " + CLOUD, "N " + CLOUD + "/pack")
                        .allMatch(read -> read.startsWith("N "));
                drive.reads.clear();
            }
            if (key.endsWith(":publish") && state == SENT)
                assertThat(drive.reads).contains("F " + CLOUD + "/Season 01", "F " + parentPath(FINAL));
            states.put(key, state);
        });
        assertThat(drive.renames).hasSize(2);
        assertThat(drive.moves).hasSize(1);
    }

    @Test void sharedSiblingIsForceCheckedBeforeRenamingStagingRoot() {
        var snapshot = organizer.capture(plan(source(1, "main.mkv", "main.mkv", "VIDEO", 42)));
        assertThatThrownBy(() -> organizer.resume(snapshot, states, (key, state) -> {
            if (key.endsWith(":directory") && state == SENT) {
                drive.reads.clear();
                drive.put(parentPath(CLOUD) + "/Season 01", -1);
            }
            states.put(key, state);
        })).hasMessageContaining("清单已改变");
        assertThat(drive.reads).contains("F " + parentPath(CLOUD));
        assertThat(drive.writes()).isZero();
    }

    @Test void waitsForRenamedDirectoryAndRefreshesBothEndsBeforeCleanup() {
        var snapshot = organizer.capture(plan(source(1, "pack/main.mkv", "main.mkv", "VIDEO", 42)));
        organizer.resume(snapshot, states, (key, state) -> {
            if (key.endsWith(":directory") && state == DONE) drive.staleRenameRefreshes = 1;
            if (key.endsWith(":publish") && state == SENT) assertThat(drive.staleRenameRefreshes).isZero();
            if (key.endsWith(":publish") && state == DONE) drive.reads.clear();
            states.put(key, state);
        });
        assertThat(drive.reads).filteredOn(read -> read.startsWith("F "))
                .contains("F " + parentPath(CLOUD), "F " + CLOUD, "F " + FINAL);
        assertThat(drive.moves).hasSize(1);
        assertThat(drive.deleted).containsExactly(CLOUD);
    }

    @Test void cachedPublishFilesCannotCompleteOrAdvanceToNextWave() {
        var snapshot = organizer.capture(plan(source(1, "A/main.mkv", "main.mkv", "VIDEO", 42),
                source(2, "B/sub.srt", "sub.srt", "SUBTITLE", 12),
                source(3, "notes.doc", null, "RETAIN", 20)));
        drive.cachedFileMove = true;
        assertThatThrownBy(() -> organizer.resume(snapshot, states, states::put)).hasMessageContaining("待核查");
        assertThat(states.values()).containsExactly(DONE, SENT);
        assertThatThrownBy(() -> organizer().resume(snapshot, states, states::put)).hasMessageContaining("待核查");
        assertThat(drive.moves).containsExactly(List.of(CLOUD + "/A/main.mkv"));
        assertThat(drive.tree).containsEntry(CLOUD + "/B/sub.srt", 12L).containsEntry(CLOUD + "/notes.doc", 20L);
        assertThat(drive.deleted).isEmpty();
    }

    @Test void publishFilesWaitsForPreviousWaveVisibilityBeforeSavingNextIntent() {
        var snapshot = organizer.capture(plan(source(1, "A/main.mkv", "main.mkv", "VIDEO", 42),
                source(2, "B/sub.srt", "sub.srt", "SUBTITLE", 12),
                source(3, "notes.doc", null, "RETAIN", 20)));
        organizer.resume(snapshot, states, (key, state) -> {
            if (key.endsWith(":publishFiles") && drive.moves.size() == 1) {
                if (state == DONE) drive.staleMovedTargetRefreshes = 1;
                else assertThat(drive.staleMovedTargetRefreshes).isZero();
            }
            states.put(key, state);
        });
        assertThat(states.values()).containsExactly(DONE, DONE, DONE);
        assertThat(drive.moves).hasSize(2);
        assertThat(drive.deleted).isEmpty();
    }

    @Test void cachedSupplementNeverAuthorizesCleanupOrResend() {
        drive.put(FINAL + "/old.mkv", 20);
        var snapshot = organizer.captureSupplement(plan(source(1, "new.mkv", "new.mkv", "VIDEO", 42)),
                Map.of("old.mkv", 20L));
        drive.cachedFileMove = true;
        assertThatThrownBy(() -> organizer.resume(snapshot, states, states::put)).hasMessageContaining("待核查");
        assertThatThrownBy(() -> organizer().resume(snapshot, states, states::put)).hasMessageContaining("待核查");
        assertThat(states.values()).containsExactly(SENT);
        assertThat(drive.moves).hasSize(1);
        assertThat(drive.deleted).isEmpty();
    }

    @Test void patHandoffAndRenameUseSeparateReadScopes() {
        var plan = plan(source(1, "raw.mkv", "movie.mkv", "VIDEO", 42));
        organizer.readStaging(STAGE);
        assertThat(drive.reads).containsExactly("F " + CLOUD, "N " + CLOUD);
        var snapshot = organizer.capture(plan);
        organizer.resume(snapshot, states, (key, state) -> {
            if (key.endsWith(":rename")) {
                if (state == SENT) drive.reads.clear();
                else assertThat(drive.reads).containsExactly("N " + CLOUD);
            }
            states.put(key, state);
        });
    }

    @Test void timingIncludesTaskAndPhaseWithoutPathsOrFileNames() {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(CloudDrive2PublicationTiming.class);
        var logs = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        logs.start();
        logger.addAppender(logs);
        try {
            var snapshot = organizer.capture(plan(source(1, "raw.mkv", "movie.mkv", "VIDEO", 42)));
            organizer.resume(snapshot, states, states::put);
            organizer.verifyFiles(snapshot);
            assertThat(logs.list).hasSize(3);
            assertThat(logs.list.get(1).getFormattedMessage()).contains("taskId=" + fileName(STAGE), "phase=resume",
                    "ordinaryMs=", "forcedMs=", "verifyMs=", "writeCount=3", "writeMs=", "before_publish=")
                    .doesNotContain("/Cloud", "raw.mkv", "movie.mkv", "Season 01", "account");
            assertThat(logs.list.get(2).getFormattedMessage()).contains("phase=verify", "forcedCount=0", "writeCount=0");
        } finally {
            logger.detachAppender(logs);
            logs.stop();
        }
    }

    private static final String HASH = "a".repeat(40);

    private Snapshot adultWebDav() {
        when(accounts.usesAdultPat(anyString())).thenReturn(true);
        when(accounts.organizationDirectoryId(STAGE)).thenReturn("pat-stage");
        states.put(CloudDrive2LibraryOrganizer.adultStagingProof("pat-stage"), DONE);
        var snapshot = organizer.capture(plan(source(1, "main.mkv", "main.mkv", "VIDEO", 12),
                source(2, "extra.mkv", null, "RETAIN", 15)));
        assertThat(snapshot.files().get(0).gcid()).isNull();
        return snapshot;
    }

    @Test void adultHashlessWebDavRetriesOnlyUnderOriginalPatRoot() {
        var snapshot = adultWebDav();
        pendingAdultMove(snapshot);
        when(accounts.organizationDirectoryId(STAGE)).thenReturn("replacement", "pat-stage");
        when(accounts.readAdultChild(STAGE + "/main.mkv")).thenReturn(
                new OpenListClient.FileIdentity("pat-source", null, 12, STAGE + "/main.mkv"));
        assertThatThrownBy(() -> organizer.resume(snapshot, states, states::put)).hasMessageContaining("暂存根身份不符");
        assertThat(drive.moves).hasSize(1);
        drive.changed = CLOUD + "/main.mkv";
        assertThatThrownBy(() -> organizer.resume(snapshot, states, states::put)).hasMessageContaining("待复核");
        assertThat(drive.moves).hasSize(1);
        drive.changed = null;
        organizer.resume(snapshot, Map.copyOf(states), states::put);
        organizer.verifyFiles(snapshot);
        assertThat(drive.moves).containsExactly(List.of(CLOUD + "/main.mkv"), List.of(CLOUD + "/main.mkv"));
        assertThat(drive.deleted).isEmpty();
    }

    @Test void adultHashlessRejectionCorrectsFalseSuccessOnlyAfterPatAndBothParentChecks() {
        var snapshot = adultWebDav();
        drive.reject = true;
        drive.falseSuccess = true;
        pendingAdultMove(snapshot);
        drive.reject = false;
        when(accounts.readAdultChild(STAGE + "/main.mkv")).thenReturn(
                new OpenListClient.FileIdentity("pat-source", null, 12, STAGE + "/main.mkv"));
        when(accounts.readAdultChild(TARGET + "/main.mkv")).thenReturn(
                new OpenListClient.FileIdentity("occupied", null, 12, TARGET + "/main.mkv"), null);
        assertThatThrownBy(() -> organizer.resume(snapshot, Map.copyOf(states), states::put)).hasMessageContaining("无法核实");
        assertThat(drive.reads).noneMatch(line -> line.startsWith("F "));
        organizer.resume(snapshot, Map.copyOf(states), states::put);
        organizer.resume(snapshot, Map.copyOf(states), states::put);
        organizer.verifyFiles(snapshot);
        assertThat(drive.reads).filteredOn(line -> line.startsWith("F ")).containsExactly("F " + CLOUD, "F " + FINAL);
        assertThat(drive.moves).containsExactly(List.of(CLOUD + "/main.mkv"), List.of(CLOUD + "/main.mkv"));
        assertThat(drive.deleted).isEmpty();
    }

    @Test void adultHashlessFalseSuccessRejectsChangedStampAndUnexpectedSibling() {
        var snapshot = adultWebDav();
        drive.reject = true;
        drive.falseSuccess = true;
        pendingAdultMove(snapshot);
        when(accounts.readAdultChild(STAGE + "/main.mkv")).thenReturn(
                new OpenListClient.FileIdentity("pat-source", null, 12, STAGE + "/main.mkv"));
        drive.changed = CLOUD + "/main.mkv";
        assertThatThrownBy(() -> organizer.resume(snapshot, states, states::put)).hasMessageContaining("待复核");
        drive.falseSuccess = true;
        drive.changed = null;
        drive.put(CLOUD + "/unexpected.mkv", 12);
        assertThatThrownBy(() -> organizer.resume(snapshot, states, states::put)).hasMessageContaining("双端清单");
        assertThat(drive.moves).hasSize(1);
        assertThat(states.keySet()).noneMatch(key -> key.startsWith("retry:"));
        assertThat(drive.deleted).isEmpty();
    }

    @Test void adultHashlessRejectedRetryNeverAcceptsTargetBySizeOrRetriesAgain() {
        var snapshot = adultWebDav();
        drive.reject = true;
        drive.falseSuccess = true;
        pendingAdultMove(snapshot);
        when(accounts.readAdultChild(STAGE + "/main.mkv")).thenReturn(
                new OpenListClient.FileIdentity("pat-source", null, 12, STAGE + "/main.mkv"));
        for (int i = 0; i < 2; i++)
            assertThatThrownBy(() -> organizer.resume(snapshot, Map.copyOf(states), states::put)).hasMessageContaining("无法核实移动文件身份");
        assertThat(states.keySet()).anyMatch(key -> key.startsWith("rejected:retry:"));
        assertThat(drive.moves).hasSize(2);
        assertThat(drive.deleted).isEmpty();
    }

    @Test void adultHashlessUnknownReceiptWithFalseSuccessNeverRetries() {
        var snapshot = adultWebDav();
        drive.loseReceipt = true;
        drive.falseSuccess = true;
        pendingAdultMove(snapshot);
        assertThatThrownBy(() -> organizer.resume(snapshot, Map.copyOf(states), states::put)).hasMessageContaining("无法核实移动文件身份");
        assertThat(drive.moves).hasSize(1);
        assertThat(drive.reads).noneMatch(line -> line.startsWith("F "));
        org.mockito.Mockito.verify(accounts, org.mockito.Mockito.never()).identityRound();
    }

    @Test void adultHashlessRetryLostReceiptCannotInheritOriginalSuccess() {
        var snapshot = adultWebDav();
        pendingAdultMove(snapshot);
        when(accounts.readAdultChild(STAGE + "/main.mkv")).thenReturn(
                new OpenListClient.FileIdentity("pat-source", null, 12, STAGE + "/main.mkv"));
        drive.loseReceipt = true;
        for (int i = 0; i < 2; i++)
            assertThatThrownBy(() -> organizer.resume(snapshot, Map.copyOf(states), states::put)).hasMessageContaining("无法核实移动文件身份");
        assertThat(drive.moves).hasSize(2);
        assertThat(drive.deleted).isEmpty();
    }

    @Test void adultHashlessSuccessfulRetryAcceptsLateTargetAfterOriginalRejection() {
        var snapshot = adultWebDav();
        drive.reject = true;
        pendingAdultMove(snapshot);
        drive.reject = false;
        drive.omitMoves = 1;
        when(accounts.readAdultChild(STAGE + "/main.mkv")).thenReturn(
                new OpenListClient.FileIdentity("pat-source", null, 12, STAGE + "/main.mkv"));
        assertThatThrownBy(() -> organizer.resume(snapshot, states, states::put)).hasMessageContaining("双端清单");
        assertThat(states.keySet()).anyMatch(key -> key.startsWith("returned:retry:"));
        drive.relocate(CLOUD + "/main.mkv", FINAL + "/main.mkv");
        organizer.resume(snapshot, Map.copyOf(states), states::put);
        organizer.verifyFiles(snapshot);
        assertThat(drive.moves).hasSize(2);
    }

    @Test void adultHashlessDuplicateRequiresIndependentIdsAndMatchingPatDigest() {
        var snapshot = adultWebDav();
        drive.skip = true;
        assertThatThrownBy(() -> organizer.resume(snapshot, states, states::put)).isInstanceOf(CloudDrive2ClientException.class);
        when(accounts.readAdultChild(STAGE + "/main.mkv")).thenReturn(
                new OpenListClient.FileIdentity("pat-source", HASH, 12, STAGE + "/main.mkv"));
        when(accounts.readAdultChild(TARGET + "/main.mkv")).thenReturn(
                new OpenListClient.FileIdentity("pat-source", HASH, 12, TARGET + "/main.mkv"),
                new OpenListClient.FileIdentity("copy", null, 12, TARGET + "/main.mkv"),
                new OpenListClient.FileIdentity("copy", HASH, 12, TARGET + "/main.mkv"));
        for (int i = 0; i < 2; i++) {
            assertThatThrownBy(() -> organizer.resume(snapshot, states, states::put)).hasMessageContaining("身份不一致");
            assertThat(drive.deleted).isEmpty();
        }
        organizer.resume(snapshot, states, states::put);
        assertThat(drive.deleted).containsExactly(CLOUD + "/main.mkv");
        assertThat(drive.tree).containsEntry(CLOUD + "/extra.mkv", 15L).containsEntry(FINAL + "/main.mkv", 12L);
    }

    @Test void adultHashlessNormalDirectoryUsesOneMoveAndNoPat() {
        when(accounts.usesAdultPat(anyString())).thenReturn(true);
        var snapshot = organizer.capture(plan(source(1, "raw.mkv", "main.mkv", "VIDEO", 12),
                source(2, "raw.srt", "main.srt", "SUBTITLE", 2)));
        organizer.resume(snapshot, states, states::put);
        organizer.verifyFiles(snapshot);
        assertThat(drive.moves).containsExactly(List.of("/Cloud/MediaNexus-Ingest/Season 01"));
        assertThat(drive.reads).allMatch(read -> read.startsWith("N "));
        org.mockito.Mockito.verify(accounts, org.mockito.Mockito.never()).identityRound();
    }

    @Test void adultPatChildRejectsUnrelatedParentDespiteSameNameAndSize() {
        var pat = mock(com.medianexus.orchestrator.integration.pikpak.PikPakPatClient.class);
        var config = new com.medianexus.orchestrator.config.OpenListProperties();
        config.setTimeout(Duration.ofSeconds(1));
        var client = new OpenListClient(config, new ObjectMapper(), pat);
        String path = STAGE + "/main.mkv";
        when(pat.matches(path)).thenReturn(true);
        when(pat.usesAdultAccount(path)).thenReturn(true);
        when(pat.directoryId(STAGE)).thenReturn("owned");
        when(pat.fileAtPath(path)).thenReturn(new com.medianexus.orchestrator.integration.pikpak.PikPakPatClient.FileEntry(
                "file-id", "main.mkv", "owned", 12, false, HASH));
        when(pat.fileById(path, "file-id")).thenReturn(new com.medianexus.orchestrator.integration.pikpak.PikPakPatClient.FileEntry(
                "file-id", "main.mkv", "other", 12, false, HASH));
        assertThatThrownBy(() -> client.readAdultChild(path)).hasMessageContaining("父子身份不符");
    }

    private Snapshot adultFiles() {
        when(accounts.usesAdultPat(anyString())).thenReturn(true);
        drive.hash = HASH;
        return organizer.capture(plan(source(1, "main.mkv", "main.mkv", "VIDEO", 12),
                source(2, "extra.mkv", null, "RETAIN", 15)));
    }

    private void pendingAdultMove(Snapshot snapshot) {
        drive.omitDestination = FINAL;
        drive.omitMoves = 1;
        assertThatThrownBy(() -> organizer.resume(snapshot, states, states::put))
                .isInstanceOf(CloudDrive2ClientException.class);
        assertThat(drive.moves).containsExactly(List.of(CLOUD + "/main.mkv"));
    }

    @Test void adultNormalAndLostReceiptNeedNoPatOrRefresh() {
        var snapshot = adultFiles();
        drive.loseReceipt = true;
        organizer.resume(snapshot, states, states::put);
        organizer.resume(snapshot, states, states::put);
        organizer.verifyFiles(snapshot);
        assertThat(drive.moves).hasSize(1);
        assertThat(drive.tree).containsEntry(CLOUD + "/extra.mkv", 15L);
        assertThat(drive.reads).allMatch(read -> read.startsWith("N "));
        org.mockito.Mockito.verify(accounts, org.mockito.Mockito.never()).readIdentity(anyString());
    }

    @Test void adultOnlyRetriesConfirmedSourceOnce() {
        var snapshot = adultFiles();
        pendingAdultMove(snapshot);
        when(accounts.readIdentity(STAGE + "/main.mkv")).thenReturn(
                new OpenListClient.FileIdentity("original", HASH, 12, STAGE + "/main.mkv"));
        organizer.resume(snapshot, states, states::put);
        organizer.resume(snapshot, states, states::put);
        assertThat(drive.moves).containsExactly(List.of(CLOUD + "/main.mkv"), List.of(CLOUD + "/main.mkv"));
        assertThat(drive.deleted).isEmpty();
        org.mockito.Mockito.verify(accounts).readIdentity(TARGET + "/main.mkv");
    }

    @Test void adultTimeoutThenLateSuccessNeverReplays() throws Exception {
        var snapshot = adultFiles();
        drive.loseReceipt = true;
        pendingAdultMove(snapshot);
        when(accounts.readIdentity(STAGE + "/main.mkv")).thenReturn(
                new OpenListClient.FileIdentity("original", HASH, 12, STAGE + "/main.mkv"));
        assertThatThrownBy(() -> organizer.resume(snapshot, states, states::put)).hasMessageContaining("只读复核");
        org.mockito.Mockito.verify(accounts, org.mockito.Mockito.never()).readIdentity(anyString());
        drive.relocate(CLOUD + "/main.mkv", FINAL + "/main.mkv");
        var json = new ObjectMapper();
        organizer.resume(json.readValue(json.writeValueAsBytes(snapshot), Snapshot.class), Map.copyOf(states), states::put);
        organizer.verifyFiles(snapshot);
        assertThat(drive.moves).hasSize(1);
        assertThat(drive.deleted).isEmpty();
    }

    @Test void adultFailedRetryCannotMoveAgainAfterRestart() {
        var snapshot = adultFiles();
        pendingAdultMove(snapshot);
        drive.omitMoves = 1;
        when(accounts.readIdentity(STAGE + "/main.mkv")).thenReturn(
                new OpenListClient.FileIdentity("original", HASH, 12, STAGE + "/main.mkv"));
        assertThatThrownBy(() -> organizer.resume(snapshot, states, states::put)).isInstanceOf(CloudDrive2ClientException.class);
        assertThatThrownBy(() -> organizer.resume(snapshot, Map.copyOf(states), states::put)).hasMessageContaining("只读复核");
        assertThat(drive.moves).hasSize(2);
        assertThat(drive.deleted).isEmpty();
    }

    @Test void adultBothAbsentOnlyReadsUntilDestinationAppears() {
        var snapshot = adultFiles();
        pendingAdultMove(snapshot);
        drive.tree.remove(CLOUD + "/main.mkv");
        assertThatThrownBy(() -> organizer.resume(snapshot, states, states::put)).hasMessageContaining("待复核");
        org.mockito.Mockito.verify(accounts).readIdentity(STAGE + "/main.mkv");
        org.mockito.Mockito.verify(accounts).readIdentity(TARGET + "/main.mkv");
        drive.put(FINAL + "/main.mkv", 12);
        organizer.resume(snapshot, states, states::put);
        assertThat(drive.moves).hasSize(1);
        assertThat(drive.deleted).isEmpty();
    }

    @Test void adultBothPresentCleansOnlyVerifiedSourceAndNeverSibling() {
        var snapshot = adultFiles();
        drive.skip = true;
        assertThatThrownBy(() -> organizer.resume(snapshot, states, states::put)).isInstanceOf(CloudDrive2ClientException.class);
        when(accounts.readIdentity(STAGE + "/main.mkv")).thenReturn(
                new OpenListClient.FileIdentity("original", HASH, 12, STAGE + "/main.mkv"));
        when(accounts.readIdentity(TARGET + "/main.mkv")).thenReturn(
                new OpenListClient.FileIdentity("other", "b".repeat(40), 12, TARGET + "/main.mkv"),
                new OpenListClient.FileIdentity("copy", HASH, 12, TARGET + "/main.mkv"));
        assertThatThrownBy(() -> organizer.resume(snapshot, states, states::put)).hasMessageContaining("身份不一致");
        assertThat(drive.deleted).isEmpty();
        drive.changed = CLOUD + "/main.mkv";
        assertThatThrownBy(() -> organizer.resume(snapshot, states, states::put)).hasMessageContaining("待复核");
        assertThat(drive.deleted).isEmpty();
        drive.changed = null;
        organizer.resume(snapshot, states, states::put);
        organizer.verifyFiles(snapshot);
        assertThat(drive.deleted).containsExactly(CLOUD + "/main.mkv");
        assertThat(drive.moves).hasSize(1);
        assertThat(drive.tree).containsEntry(FINAL + "/main.mkv", 12L).containsEntry(CLOUD + "/extra.mkv", 15L);
    }

    private static final class Drive implements CloudDrive2FileOperations {
        String hash;
        final Map<String, Long> tree = new LinkedHashMap<>();
        final List<List<String>> moves = new ArrayList<>();
        final List<List<CloudDrive2RenameOperation>> renames = new ArrayList<>();
        final List<String> deleted = new ArrayList<>();
        final List<String> created = new ArrayList<>();
        final List<String> reads = new ArrayList<>();
        int staleTargetReads;
        int staleRenameRefreshes;
        boolean cachedFileMove;
        int staleMovedTargetRefreshes;
        String delayed;
        boolean stale;
        boolean partial;
        int omitLast;
        boolean staleRepair;
        boolean wrongSize;
        int omitMoves;
        String omitDestination;
        boolean parkedUnreadable;
        Runnable onList = () -> {};
        boolean skip;
        String changed;
        boolean internal;
        boolean falseSuccess;
        boolean reject;
        boolean loseReceipt;

        void put(String path, long size) {
            if (!path.equals("/Cloud") && !tree.containsKey(parentPath(path))) put(parentPath(path), -1);
            tree.put(path, size);
        }

        int writes() { return moves.size() + renames.size() + deleted.size() + created.size(); }


        @Override public List<CloudDrive2FileEntry> list(String path, boolean forceRefresh) {
            onList.run();
            if (parkedUnreadable && path.contains("/.medianexus-empty-"))
                throw new CloudDrive2ClientException("list response code not 207", Status.Code.INTERNAL, null);
            if (staleRepair && renames.size() == 2 && !forceRefresh && path.equals(CLOUD)) {
                staleRepair = false;
                return List.of();
            }
            reads.add((forceRefresh ? "F " : "N ") + path);
            if (falseSuccess && !moves.isEmpty()) {
                if (forceRefresh && path.equals(FINAL)) falseSuccess = false;
                if (!forceRefresh && path.equals(CLOUD))
                    return List.of(new CloudDrive2FileEntry("extra.mkv", CLOUD + "/extra.mkv", 15, false, "extra"));
                if (!forceRefresh && path.equals(FINAL))
                    return List.of(new CloudDrive2FileEntry("main.mkv", FINAL + "/main.mkv", 12, false, "stale"));
            }
            if (forceRefresh && path.equals(CLOUD) && staleRenameRefreshes > 0) {
                staleRenameRefreshes--;
                return List.of();
            }
            if (path.equals(FINAL) && !forceRefresh && staleTargetReads > 0) {
                staleTargetReads--;
                return List.of();
            }
            if (path.equals(FINAL) && forceRefresh && !moves.isEmpty()) {
                if (cachedFileMove) return List.of();
                if (staleMovedTargetRefreshes > 0) {
                    staleMovedTargetRefreshes--;
                    return List.of();
                }
            }
            if (path.equals("/Cloud/TV")) stale = false;
            if (stale && path.equals(parentPath(FINAL)))
                throw new CloudDrive2ClientException("list", Status.Code.INTERNAL, null);
            if (path.equals(delayed) || !tree.containsKey(path)) {
                delayed = null;
                throw new CloudDrive2ClientException("pending", Status.Code.NOT_FOUND, null);
            }
            return tree.entrySet().stream().filter(entry -> parentPath(entry.getKey()).equals(path))
                    .map(entry -> new CloudDrive2FileEntry(fileName(entry.getKey()), entry.getKey(), entry.getValue(),
                            entry.getValue() == -1, (entry.getKey().equals(changed) ? "changed:" : "path-id:") + entry.getKey(),
                            hash, (entry.getKey().equals(changed) ? "changed:" : "path-id:") + entry.getKey())).toList();
        }

        @Override public void createFolder(String parent, String name) {
            String path = join(parent, name);
            created.add(path);
            put(path, -1);
        }

        @Override public void rename(List<CloudDrive2RenameOperation> operations) {
            renames.add(operations);
            if (wrongSize) {
                tree.put(operations.get(0).sourcePath(), 999L);
                return;
            }
            if (omitLast > 0) {
                omitLast--;
                operations = operations.subList(0, operations.size() - 1);
            }
            for (var op : operations) {
                relocate(op.sourcePath(), join(parentPath(op.sourcePath()), op.targetName()));
                if (partial) throw new CloudDrive2ClientException("timeout");
            }
        }

        @Override public void move(List<String> sources, String targetDirectory) {
            moves.add(sources);
            if (omitMoves > 0 && targetDirectory.equals(omitDestination)) {
                omitMoves--;
                sources = sources.subList(0, sources.size() - 1);
            }
            for (String source : sources) {
                if (skip) put(FINAL + "/main.mkv", 12);
                else relocate(source, join(targetDirectory, fileName(source)));
            }
            if (reject) throw CloudDrive2MoveFailure.recordFailure(null, "rejected", 1, System.nanoTime());
            if (internal) throw new CloudDrive2ClientException("internal", Status.Code.INTERNAL, null);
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

    private Snapshot emptySeason() {
        drive.put(FINAL, -1);
        drive.put(CLOUD + "/Pack/raw.mkv", 1024);
        drive.put(CLOUD + "/Pack/next.mkv", 512);
        return organizer.capture(plan(
                new Entry(1, STAGE + "/Pack/raw.mkv", "S01E01.mkv", 1024, 1, "VIDEO", ""),
                new Entry(2, STAGE + "/Pack/next.mkv", "S01E02.mkv", 512, 2, "VIDEO", "")));
    }

    private Snapshot legacyVacate() {
        var original = emptySeason();
        return new Snapshot(original.plan(), original.namespaceProof(), original.cloudPaths(), original.files(),
                original.provider(), original.directoryIds(), original.accountProof(), original.retainedFiles(), true, true);
    }

    @Test void legacyVacatedSeasonPreservesUnreadableParkedDirectory() {
        var snapshot = legacyVacate();
        assertThatThrownBy(() -> organizer.resume(snapshot, states, (key, state) -> {
            states.put(key, state);
            if (key.endsWith(":vacate") && state == DONE) throw new IllegalStateException("exit");
        })).hasMessage("exit");
        int renames = drive.renames.size();
        drive.parkedUnreadable = true;
        organizer().resume(snapshot, states, states::put);
        organizer().resume(snapshot, states, states::put);
        assertThat(drive.renames).hasSize(renames);
        assertThat(drive.moves).containsExactly(List.of(CLOUD + "/Season 01"));
        assertThat(drive.deleted).containsExactly(CLOUD);
        assertThat(drive.tree).containsKey(parentPath(FINAL) + "/.medianexus-empty-" + fileName(CLOUD));
        assertThat(organizer.published(snapshot)).isTrue();
    }

    @Test void publishGateShowsLiveRetryWithoutRegisteringMove() {
        var snapshot = organizer.capture(plan(source(1, "pack/main.mkv", "main.mkv", "VIDEO", 42)));
        var seen = new ArrayList<CloudDrive2LibraryOrganizer.Verification>();
        organizer.resume(snapshot, states, (key, state) -> {
            states.put(key, state);
            if (key.endsWith(":directory") && state == DONE) {
                drive.staleRenameRefreshes = 1;
                drive.onList = () -> {
                    var live = organizer.verification(STAGE);
                    if (live != null && live.label().equals("移入前核对源与目标")) {
                        assertThat(drive.moves).isEmpty();
                        seen.add(live);
                    }
                };
            }
        });
        assertThat(seen).anyMatch(v -> v.rounds() == 2 && v.forced() > 1 && v.error() != null);
        assertThat(organizer.verification(STAGE)).isNull();
    }

    @Test void liveChecksTrackActualReadsAndClearAfterExit() {
        drive.put(CLOUD + "/main.mkv", 12);
        var observations = new ArrayList<CloudDrive2LibraryOrganizer.Verification>();
        drive.onList = () -> {
            observations.add(organizer.verification(STAGE));
            assertThat(organizer.verification(STAGE + "-other")).isNull();
        };
        organizer.readStaging(STAGE);
        assertThat(observations).hasSize(2);
        var latest = observations.get(1);
        assertThat(latest.label()).isEqualTo("核对下载清单");
        assertThat(latest.forced()).isEqualTo(1);
        assertThat(latest.rounds()).isEqualTo(2);
        assertThat(latest.timeoutMs()).isEqualTo(80);
        assertThat(organizer.verification(STAGE)).isNull();
        drive.onList = () -> { throw new IllegalStateException("exit"); };
        assertThatThrownBy(() -> organizer.readStaging(STAGE)).hasMessage("exit");
        assertThat(organizer.verification(STAGE)).isNull();
    }

    @Test void emptySeasonReusesExistingDirectory() throws Exception {
        var json = new ObjectMapper();
        var saved = json.readValue(json.writeValueAsBytes(emptySeason()), Snapshot.class);
        organizer.resume(saved, states, states::put);
        organizer().resume(saved, states, states::put);
        assertThat(drive.moves).containsExactly(List.of(CLOUD + "/Pack/S01E01.mkv", CLOUD + "/Pack/S01E02.mkv"));
        assertThat(drive.renames).hasSize(1);
        assertThat(states.keySet()).noneMatch(key -> key.endsWith(":vacate") || key.endsWith(":cleanupEmpty"));
        assertThat(drive.tree).containsEntry(FINAL + "/S01E01.mkv", 1024L)
                .containsEntry(FINAL + "/S01E02.mkv", 512L);
        assertThat(drive.deleted).containsExactly(CLOUD);
        assertThat(organizer.published(saved)).isTrue();
    }

    @Test void nonEmptySeasonCannotBeVacated() {
        drive.put(FINAL + "/.metadata", 0);
        assertThatThrownBy(this::emptySeason).hasMessageContaining("目标已存在");
        assertThat(drive.writes()).isZero();
    }

    @Test void lateFileInEmptySeasonStopsMove() {
        var snapshot = emptySeason();
        assertThatThrownBy(() -> organizer.resume(snapshot, states, (key, state) -> {
            states.put(key, state);
            if (key.endsWith(":supplement") && state == SENT) drive.put(FINAL + "/late.nfo", 80);
        })).hasMessageContaining("清单已改变");
        assertThat(drive.tree).containsEntry(FINAL + "/late.nfo", 80L);
        assertThat(drive.moves).isEmpty();
        assertThat(drive.deleted).isEmpty();
    }

    @Test void parkedSeasonWithLateFileCannotBeCleaned() {
        var snapshot = legacyVacate();
        String late = parentPath(FINAL) + "/.medianexus-empty-" + fileName(CLOUD) + "/late.srt";
        assertThatThrownBy(() -> organizer.resume(snapshot, states, (key, state) -> {
            states.put(key, state);
            if (key.endsWith(":cleanupEmpty") && state == SENT) drive.put(late, 50);
        })).hasMessageContaining("清单已改变");
        assertThat(drive.tree).containsEntry(late, 50L);
        assertThat(drive.deleted).containsExactly(CLOUD);
    }

    @Test void legacyMoveKeepsItsOriginalCheckpointWhenNewPlansSplitAtTen() throws Exception {
        drive.put(FINAL, -1);
        var entries = java.util.stream.IntStream.rangeClosed(1, 16).mapToObj(i ->
                source(i, "Pack/" + i + ".mkv", i + ".mkv", "VIDEO", 100 + i)).toArray(Entry[]::new);
        var captured = organizer.captureSupplement(plan(entries), Map.of());
        assertThat(captured.serialFileMoves()).isFalse();
        var snapshot = captured.withSerialFileMoves();
        var json = new ObjectMapper();
        var node = (com.fasterxml.jackson.databind.node.ObjectNode) json.valueToTree(snapshot);
        node.remove("serialFileMoves");
        var legacy = json.treeToValue(node, Snapshot.class);
        assertThat(new CloudDrive2PublicationSteps(snapshot, drive).steps()).extracting(s -> s.sources().size())
                .containsExactly(10, 6, 1);
        assertThat(new CloudDrive2PublicationSteps(legacy, drive).steps()).extracting(s -> s.sources().size())
                .containsExactly(16, 1);
        states.put("CD2_STAGED:0:supplement", SENT);
        assertThatThrownBy(() -> organizer().resume(legacy, states, states::put)).hasMessageContaining("待核查");
        assertThat(drive.moves).isEmpty();
    }

    @Test void legacyEmptySeasonKeepsSentSupplement() throws Exception {
        var json = new ObjectMapper();
        var node = json.valueToTree(emptySeason());
        ((com.fasterxml.jackson.databind.node.ObjectNode) node).remove("vacateEmptySeason");
        var legacy = json.treeToValue(node, Snapshot.class);
        assertThatThrownBy(() -> organizer.resume(legacy, states, (key, state) -> {
            states.put(key, state);
            if (key.endsWith(":supplement") && state == SENT) throw new IllegalStateException("interrupted");
        })).hasMessage("interrupted");
        assertThatThrownBy(() -> organizer().resume(legacy, states, states::put)).hasMessageContaining("待核查");
        assertThat(drive.moves).isEmpty();
        assertThat(drive.deleted).isEmpty();
    }
}
