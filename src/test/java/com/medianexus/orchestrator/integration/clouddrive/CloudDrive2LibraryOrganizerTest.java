package com.medianexus.orchestrator.integration.clouddrive;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.medianexus.orchestrator.config.CloudDrive2Properties;
import com.medianexus.orchestrator.config.LibraryOrganizerConfiguration;
import com.medianexus.orchestrator.integration.openlist.OpenListLibraryOrganizer;
import com.medianexus.orchestrator.service.organization.LibraryOrganizer;
import com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan;
import com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.DeleteOperation;
import com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.MoveOperation;
import com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.RenameOperation;
import com.medianexus.orchestrator.support.IngestTargetFixtures;
import io.grpc.Status;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

class CloudDrive2LibraryOrganizerTest {

    @Test
    void restoresAncestorsWithinTheActualSecondTargetCloudRoot() {
        IngestTargetFixtures targets = new IngestTargetFixtures();
        targets.useDefault("old");
        FakeFileOperations files = new FakeFileOperations();
        files.addFile("/NewCloud/Movies/Movie", "Movie.mkv", 1024L);
        files.failNotFound("/NewCloud/Movies/Movie", 1);
        CloudDrive2LibraryOrganizer organizer = new CloudDrive2LibraryOrganizer(files, properties(), targets.registry);

        organizer.organize(new LibraryOrganizationPlan("/new/Movies/Movie", List.of(), List.of(), List.of(),
                Set.of("Movie.mkv"), Set.of()), (message, detail) -> { });

        assertThat(files.listedPaths).containsExactly("/NewCloud/Movies/Movie", "/NewCloud", "/NewCloud/Movies",
                "/NewCloud/Movies/Movie");
    }

    @Test
    void rejectsCrossTargetPlansBeforeAnyCloudOperation() {
        IngestTargetFixtures targets = new IngestTargetFixtures();
        targets.useDefault("new");
        FakeFileOperations files = new FakeFileOperations();
        CloudDrive2LibraryOrganizer organizer = new CloudDrive2LibraryOrganizer(files, properties(), targets.registry);
        LibraryOrganizationPlan plan = new LibraryOrganizationPlan("/new/Movies/Movie",
                List.of(new RenameOperation("/old/Movies/Movie/old.mkv", "Movie.mkv")),
                List.of(new MoveOperation("/old/Movies/Movie/Movie.mkv", "/new/Movies/Movie")),
                List.of(), Set.of("Movie.mkv"), Set.of());

        assertThatThrownBy(() -> organizer.organize(plan, (message, detail) -> { }))
                .isInstanceOf(com.medianexus.orchestrator.common.exception.BusinessException.class);
        assertThat(files.events).isEmpty();
        assertThat(files.renameCalls).isEmpty();
        assertThat(files.moveCalls).isEmpty();
    }

    @Test
    void deletesRegisteredSourcesUsingEachMappingAndRejectsPrefixCollisionsBeforeMutation() {
        IngestTargetFixtures targets = new IngestTargetFixtures();
        targets.useDefault("new");
        FakeFileOperations files = new FakeFileOperations();
        files.addFile("/OldCloud/Movies/Movie", "old.mkv", 1024L);
        files.addFile("/NewCloud/Movies/Movie", "new.mkv", 1024L);
        CloudDrive2Properties config = properties();
        config.setMediaSourcePathPrefix("/mount/new2");
        CloudDrive2MediaDeletion deletion = new CloudDrive2MediaDeletion(files, config, targets.registry);
        List<String> sources = List.of("/mount/old/Movies/Movie/old.mkv", "/mount/new/Movies/Movie/new.mkv");

        assertThat(deletion.checkMediaSourcePaths(sources).existing()).containsExactlyInAnyOrderElementsOf(sources);
        files.events.clear();
        assertThatThrownBy(() -> deletion.deleteMediaSourcePaths(List.of(sources.get(0), "/mount/new2/Movies/Movie/file.mkv")))
                .isInstanceOf(com.medianexus.orchestrator.common.exception.BusinessException.class);
        assertThat(files.events).isEmpty();

        deletion.deleteMediaSourcePaths(sources);

        assertThat(files.events.stream().filter(event -> event.startsWith("delete:"))).containsExactly(
                "delete:/OldCloud/Movies/Movie/old.mkv", "delete:/NewCloud/Movies/Movie/new.mkv");
        assertThat(deletion.checkMediaSourcePaths(sources).existing()).isEmpty();
    }

    @Test
    void missingMountIsNeitherDeletionProofNorSyncCleanupPermission() {
        var targets = new IngestTargetFixtures();
        targets.useAliasSource("/ActualDrive");
        var files = new FakeFileOperations();
        files.failNotFound("/new/TV/Show", 2);
        var deletion = new CloudDrive2MediaDeletion(files, properties(), targets.registry);
        var sources = List.of("/mount/new/TV/Show/S01E01.mkv");
        assertThat(deletion.checkMediaSourcePaths(sources).failed()).containsExactlyElementsOf(sources);
        assertThatThrownBy(() -> deletion.deleteMediaSourcePaths(sources)).isInstanceOf(CloudDrive2ClientException.class);
        assertThat(files.events).noneMatch(event -> event.startsWith("delete:"));
    }

    @Test
    void checksKnownParentDirectlyWithoutRefreshingItsAncestorChain() {
        FakeFileOperations fileOperations = new FakeFileOperations();
        String target = "/WebDAV/Media/Adult/JAV/7.15";
        fileOperations.addFile(target, "DVAJ-749", 1024L);
        CloudDrive2LibraryOrganizer organizer = new CloudDrive2LibraryOrganizer(
                fileOperations,
                properties(),
                IngestTargetFixtures.legacy()
        );
        LibraryOrganizationPlan plan = new LibraryOrganizationPlan(
                "/pikpak/Media/Adult/JAV/7.15",
                List.of(),
                List.of(),
                List.of(),
                Set.of("DVAJ-749"),
                Set.of()
        );

        organizer.organize(plan, (message, detail) -> { });

        assertThat(fileOperations.listedPaths).containsExactly(target);
    }

    @Test
    void checksMultipleFilesInOneDirectoryWithOneForcedListing() {
        FakeFileOperations fileOperations = new FakeFileOperations();
        String parent = "/WebDAV/Media/Adult/JAV/9.18/START-604-U";
        fileOperations.addFile(parent, "one.mp4", 1L);
        fileOperations.addFile(parent, "two.mp4", 1L);
        CloudDrive2Properties properties = properties();
        properties.setMediaSourcePathPrefix("/srv/media/CloudNAS/PikPak");
        CloudDrive2MediaDeletion deletion = new CloudDrive2MediaDeletion(fileOperations, properties, IngestTargetFixtures.legacy());

        assertThat(deletion.checkMediaSourcePaths(List.of(
                "/srv/media/CloudNAS/PikPak/Media/Adult/JAV/9.18/START-604-U/one.mp4",
                "/srv/media/CloudNAS/PikPak/Media/Adult/JAV/9.18/START-604-U/two.mp4"
        )).existing()).hasSize(2);
        assertThat(fileOperations.forcedListedPaths).containsExactly(parent);
    }

    @Test
    void refreshesAncestorChainAndRetriesWhenDirectParentIsNotFound() {
        FakeFileOperations fileOperations = new FakeFileOperations();
        String target = "/WebDAV/Media/Adult/JAV/7.15";
        fileOperations.addFile(target, "DVAJ-749", 1024L);
        fileOperations.failNotFound(target, 1);
        CloudDrive2LibraryOrganizer organizer = new CloudDrive2LibraryOrganizer(
                fileOperations,
                properties(),
                IngestTargetFixtures.legacy()
        );
        LibraryOrganizationPlan plan = new LibraryOrganizationPlan(
                "/pikpak/Media/Adult/JAV/7.15",
                List.of(),
                List.of(),
                List.of(),
                Set.of("DVAJ-749"),
                Set.of()
        );

        organizer.organize(plan, (message, detail) -> { });

        assertThat(fileOperations.listedPaths).containsExactly(
                target,
                "/WebDAV",
                "/WebDAV/Media",
                "/WebDAV/Media/Adult",
                "/WebDAV/Media/Adult/JAV",
                target
        );
    }

    @Test
    void executesOneBatchPerOperationTypeAndWaitsForTargetManifest() {
        FakeFileOperations fileOperations = new FakeFileOperations();
        String target = "/WebDAV/Media/Anime/Show/Season 01";
        String release = target + "/Release";
        fileOperations.addDirectory(target, "Release");
        fileOperations.addDirectory(target, "Scans");
        fileOperations.addFile(release, "[Group] Show - 01.mkv", 1024L);
        fileOperations.addFile(release, "[Group] Show - 02.mkv", 2048L);

        CloudDrive2LibraryOrganizer organizer = new CloudDrive2LibraryOrganizer(
                fileOperations,
                properties(),
                IngestTargetFixtures.legacy()
        );
        LibraryOrganizationPlan plan = new LibraryOrganizationPlan(
                "/pikpak/Media/Anime/Show/Season 01",
                List.of(
                        new RenameOperation(
                                "/pikpak/Media/Anime/Show/Season 01/Release/[Group] Show - 01.mkv",
                                "Show S01E01.mkv"
                        ),
                        new RenameOperation(
                                "/pikpak/Media/Anime/Show/Season 01/Release/[Group] Show - 02.mkv",
                                "Show S01E02.mkv"
                        )
                ),
                List.of(
                        new MoveOperation(
                                "/pikpak/Media/Anime/Show/Season 01/Release/Show S01E01.mkv",
                                "/pikpak/Media/Anime/Show/Season 01"
                        ),
                        new MoveOperation(
                                "/pikpak/Media/Anime/Show/Season 01/Release/Show S01E02.mkv",
                                "/pikpak/Media/Anime/Show/Season 01"
                        )
                ),
                List.of(new DeleteOperation("/pikpak/Media/Anime/Show/Season 01/Scans")),
                Set.of("Show S01E01.mkv", "Show S01E02.mkv"),
                Set.of("/pikpak/Media/Anime/Show/Season 01/Scans")
        );

        List<String> progressMessages = new ArrayList<>();
        organizer.organize(plan, (message, detail) -> progressMessages.add(message));

        assertThat(fileOperations.renameCalls).hasSize(1);
        assertThat(fileOperations.renameCalls.get(0)).hasSize(2);
        assertThat(fileOperations.moveCalls).hasSize(1);
        assertThat(fileOperations.moveCalls.get(0).sourcePaths()).hasSize(2);
        assertThat(fileOperations.listedPaths)
                .contains(target, release)
                .doesNotContain("/WebDAV", "/WebDAV/Media");
        assertThat(fileOperations.children(target))
                .extracting(CloudDrive2FileEntry::name)
                .containsExactlyInAnyOrder("Show S01E01.mkv", "Show S01E02.mkv");
        assertThat(progressMessages).contains("CD2 已看见完整源文件", "CD2 整理结果已完整可见");
    }

    @Test
    void organizesAllTwelveMixedPreviewFilesWithTheirVersionsIntact() {
        FakeFileOperations files = new FakeFileOperations();
        LibraryOrganizationPlan plan = mixedPreviewPlan(files);

        new CloudDrive2LibraryOrganizer(files, properties(), IngestTargetFixtures.legacy())
                .organize(plan, (message, detail) -> { });

        assertThat(files.renameCalls).singleElement().satisfies(batch -> assertThat(batch).hasSize(12));
        assertThat(files.moveCalls).singleElement().satisfies(batch -> assertThat(batch.sourcePaths()).hasSize(12));
        assertThat(files.children("/WebDAV/Media/Series/隐秘的角落/Season 1"))
                .extracting(CloudDrive2FileEntry::name).hasSize(12)
                .contains("隐秘的角落 - S01E01 1080p.mp4", "隐秘的角落 - S01E07 尝鲜版.mp4",
                        "隐秘的角落 - S01E12 尝鲜版.mp4");
        assertThat(files.deleteCalls).allSatisfy(batch -> assertThat(batch).noneMatch(path -> path.endsWith(".mp4")));
    }

    @Test
    void doesNotReportSuccessWhenOnlyTheSixNormalEpisodesAreVisible() {
        FakeFileOperations files = new FakeFileOperations();
        LibraryOrganizationPlan plan = mixedPreviewPlan(files);
        String target = "/WebDAV/Media/Series/隐秘的角落/Season 1";
        for (int episode = 7; episode <= 12; episode++) {
            String name = "隐秘的角落 - S01E%02d 尝鲜版.mp4".formatted(episode);
            files.hideNameFromCachedListings(target, name);
            files.hideNameFromForcedListings(target, name);
        }
        CloudDrive2Properties config = properties();
        config.setVisibilityTimeout(Duration.ofMillis(3));
        List<String> progress = new ArrayList<>();

        assertThatThrownBy(() -> new CloudDrive2LibraryOrganizer(files, config, IngestTargetFixtures.legacy())
                .organize(plan, (message, detail) -> progress.add(message)))
                .hasMessageContaining("CD2 目标文件完整性校验超时");
        assertThat(progress).doesNotContain("CD2 整理结果已完整可见");
    }

    private LibraryOrganizationPlan mixedPreviewPlan(FakeFileOperations files) {
        String target = "/pikpak/Media/Series/隐秘的角落/Season 1";
        String cloudTarget = "/WebDAV/Media/Series/隐秘的角落/Season 1";
        String release = target + "/Release";
        files.addDirectory(cloudTarget, "Release");
        List<RenameOperation> renames = new ArrayList<>();
        List<MoveOperation> moves = new ArrayList<>();
        Set<String> targets = new LinkedHashSet<>();
        var naming = new com.medianexus.orchestrator.service.MovieSeriesFileRenameService();
        for (int episode = 1; episode <= 12; episode++) {
            String suffix = episode <= 6 ? "第" + episode + "集-蓝光1080P"
                    : "尝鲜版%02d%s".formatted(episode, episode == 12 ? "End" : "");
            String source = "【大陆剧网www.daluju123.com】隐秘的角落" + suffix + ".mp4";
            String renamed = naming.seriesVideo(source, "隐秘的角落", 1).orElseThrow().fileName();
            files.addFile(cloudTarget + "/Release", source, 200_000_000L);
            renames.add(new RenameOperation(release + "/" + source, renamed));
            moves.add(new MoveOperation(release + "/" + renamed, target));
            targets.add(renamed);
        }
        assertThat(targets).hasSize(12);
        return new LibraryOrganizationPlan(target, renames, moves, List.of(), targets, Set.of());
    }

    @Test
    void sendsSeparateMoveRequestsForSourcesFromDifferentParentDirectories() {
        FakeFileOperations fileOperations = new FakeFileOperations();
        fileOperations.rejectMixedSourceParents();
        String target = "/WebDAV/Media/Adult/JAV/7.15";
        String firstSourceDirectory = target + "/adult-task-01";
        String secondSourceDirectory = target + "/adult-task-02";
        fileOperations.addDirectory(target, "adult-task-01");
        fileOperations.addDirectory(target, "adult-task-02");
        fileOperations.addDirectory(firstSourceDirectory, "DVAJ-749");
        fileOperations.addDirectory(secondSourceDirectory, "PRED-877-U");
        CloudDrive2LibraryOrganizer organizer = new CloudDrive2LibraryOrganizer(
                fileOperations,
                properties(),
                IngestTargetFixtures.legacy()
        );
        LibraryOrganizationPlan plan = new LibraryOrganizationPlan(
                "/pikpak/Media/Adult/JAV/7.15",
                List.of(),
                List.of(
                        new MoveOperation(
                                "/pikpak/Media/Adult/JAV/7.15/adult-task-01/DVAJ-749",
                                "/pikpak/Media/Adult/JAV/7.15"
                        ),
                        new MoveOperation(
                                "/pikpak/Media/Adult/JAV/7.15/adult-task-02/PRED-877-U",
                                "/pikpak/Media/Adult/JAV/7.15"
                        )
                ),
                List.of(),
                Set.of("DVAJ-749", "PRED-877-U"),
                Set.of()
        );

        organizer.organize(plan, (message, detail) -> { });

        assertThat(fileOperations.moveCalls).hasSize(2);
        assertThat(fileOperations.moveCalls)
                .allSatisfy(call -> assertThat(call.sourcePaths()).hasSize(1));
        assertThat(fileOperations.children(target))
                .extracting(CloudDrive2FileEntry::name)
                .containsExactlyInAnyOrder("DVAJ-749", "PRED-877-U");
    }

    @Test
    void readsFinalTargetManifestFromCd2MoveCacheBeforeFallingBackToForcedRefresh() {
        FakeFileOperations fileOperations = new FakeFileOperations();
        String target = "/WebDAV/Media/Adult/JAV/7.15";
        String sourceDirectory = target + "/adult-task-01";
        fileOperations.addDirectory(target, "adult-task-01");
        fileOperations.addDirectory(sourceDirectory, "DVAJ-749");
        fileOperations.hideNameFromForcedListings(target, "DVAJ-749");
        CloudDrive2Properties properties = properties();
        properties.setVisibilityTimeout(Duration.ofMillis(10));
        CloudDrive2LibraryOrganizer organizer = new CloudDrive2LibraryOrganizer(
                fileOperations,
                properties,
                IngestTargetFixtures.legacy()
        );
        LibraryOrganizationPlan plan = new LibraryOrganizationPlan(
                "/pikpak/Media/Adult/JAV/7.15",
                List.of(),
                List.of(new MoveOperation(
                        "/pikpak/Media/Adult/JAV/7.15/adult-task-01/DVAJ-749",
                        "/pikpak/Media/Adult/JAV/7.15"
                )),
                List.of(),
                Set.of("DVAJ-749"),
                Set.of()
        );

        organizer.organize(plan, (message, detail) -> { });

        assertThat(fileOperations.cachedListedPaths).contains(target);
        // 移动前强制读取目标清单用于冲突检查，最终完整性仍允许读取 CD2 移动缓存。
        assertThat(fileOperations.forcedListedPaths.stream().filter(target::equals)).hasSize(1);
    }

    @Test
    void fallsBackToForcedRefreshWhenFinalTargetIsMissingFromCd2Cache() {
        FakeFileOperations fileOperations = new FakeFileOperations();
        String target = "/WebDAV/Media/Adult/JAV/7.15";
        fileOperations.addDirectory(target, "DVAJ-749");
        fileOperations.hideNameFromCachedListings(target, "DVAJ-749");
        CloudDrive2LibraryOrganizer organizer = new CloudDrive2LibraryOrganizer(
                fileOperations,
                properties(),
                IngestTargetFixtures.legacy()
        );
        LibraryOrganizationPlan plan = new LibraryOrganizationPlan(
                "/pikpak/Media/Adult/JAV/7.15",
                List.of(),
                List.of(),
                List.of(),
                Set.of("DVAJ-749"),
                Set.of()
        );

        organizer.organize(plan, (message, detail) -> { });

        assertThat(fileOperations.cachedListedPaths).contains(target);
        assertThat(fileOperations.forcedListedPaths).contains(target);
    }

    @Test
    void rejectsPlanOutsideConfiguredIngestPrefixBeforeCallingCloudDrive() {
        FakeFileOperations fileOperations = new FakeFileOperations();
        CloudDrive2LibraryOrganizer organizer = new CloudDrive2LibraryOrganizer(
                fileOperations,
                properties(),
                IngestTargetFixtures.legacy()
        );
        LibraryOrganizationPlan plan = new LibraryOrganizationPlan(
                "/other/Season 01",
                List.of(),
                List.of(),
                List.of(),
                Set.of("Show S01E01.mkv"),
                Set.of()
        );

        assertThatThrownBy(() -> organizer.organize(plan, (message, detail) -> { }))
                .isInstanceOf(com.medianexus.orchestrator.common.exception.BusinessException.class);
        assertThat(fileOperations.listCalls).isZero();
    }

    @Test
    void bothOrganizersKeepProtectedSubtitleDirectoriesEvenWhenListingLooksEmpty() {
        String root = "/pikpak/Media/Movie/Example (2026)";
        String cloudRoot = "/WebDAV/Media/Movie/Example (2026)";
        FakeFileOperations files = new FakeFileOperations();
        files.addDirectory(cloudRoot, "subs");
        files.addFile(cloudRoot + "/subs", "sample.txt", 16L);
        LibraryOrganizationPlan plan = new LibraryOrganizationPlan(root, List.of(), List.of(),
                List.of(new DeleteOperation(root + "/subs/sample.txt")), Set.of(), Set.of())
                .preservingSourceFiles(Set.of(root + "/subs/original.srt"));

        new CloudDrive2LibraryOrganizer(files, properties(), IngestTargetFixtures.legacy())
                .organize(plan, (message, detail) -> { });

        assertThat(files.children(cloudRoot)).extracting(CloudDrive2FileEntry::name).contains("subs");
        com.medianexus.orchestrator.integration.openlist.OpenListClient client =
                org.mockito.Mockito.mock(com.medianexus.orchestrator.integration.openlist.OpenListClient.class);
        new OpenListLibraryOrganizer(client).organize(plan, (message, detail) -> { });
        org.mockito.Mockito.verify(client).remove(root + "/subs", List.of("sample.txt"));
        org.mockito.Mockito.verify(client, org.mockito.Mockito.never()).remove(root, List.of("subs"));
    }

    @Test
    void confirmsDeletionSourceBeforeDeletingAndRemovesItsEmptyParent() {
        FakeFileOperations fileOperations = new FakeFileOperations();
        String target = "/WebDAV/Media/Movie/Example (2026)";
        String release = target + "/Release";
        String junk = release + "/sample.txt";
        fileOperations.addDirectory(target, "Release");
        fileOperations.addFile(release, "sample.txt", 16L);
        CloudDrive2LibraryOrganizer organizer = new CloudDrive2LibraryOrganizer(
                fileOperations,
                properties(),
                IngestTargetFixtures.legacy()
        );
        LibraryOrganizationPlan plan = new LibraryOrganizationPlan(
                "/pikpak/Media/Movie/Example (2026)",
                List.of(),
                List.of(),
                List.of(new DeleteOperation("/pikpak/Media/Movie/Example (2026)/Release/sample.txt")),
                Set.of(),
                Set.of()
        );

        organizer.organize(plan, (message, detail) -> { });

        assertThat(fileOperations.events.indexOf("list:" + release))
                .isLessThan(fileOperations.events.indexOf("delete:" + junk));
        assertThat(fileOperations.children(target))
                .extracting(CloudDrive2FileEntry::name)
                .doesNotContain("Release");
    }

    @Test
    void boundsAuxiliaryDeleteRequestsToEachParentDirectory() {
        FakeFileOperations files = new FakeFileOperations();
        String target = "/pikpak/Media/Movie/Liz";
        String cloudTarget = "/WebDAV/Media/Movie/Liz";
        files.addDirectory(cloudTarget, "CLIPINF");
        files.addDirectory(cloudTarget, "PLAYLIST");
        files.addFile(cloudTarget, "Liz.m2ts", 20_000_000_000L);
        files.addFile(cloudTarget + "/CLIPINF", "00000.clpi", 100L);
        files.addFile(cloudTarget + "/CLIPINF", "00001.clpi", 100L);
        files.addFile(cloudTarget + "/PLAYLIST", "00000.mpls", 100L);
        LibraryOrganizationPlan plan = new LibraryOrganizationPlan(target, List.of(), List.of(), List.of(
                new DeleteOperation(target + "/CLIPINF/00000.clpi"),
                new DeleteOperation(target + "/PLAYLIST/00000.mpls"),
                new DeleteOperation(target + "/CLIPINF/00001.clpi")), Set.of("Liz.m2ts"), Set.of());

        new CloudDrive2LibraryOrganizer(files, properties(), IngestTargetFixtures.legacy())
                .organize(plan, (message, detail) -> { });

        assertThat(files.deleteCalls.get(0)).containsExactly(
                cloudTarget + "/CLIPINF/00000.clpi", cloudTarget + "/CLIPINF/00001.clpi");
        assertThat(files.deleteCalls.get(1)).containsExactly(cloudTarget + "/PLAYLIST/00000.mpls");
        assertThat(files.children(cloudTarget)).extracting(CloudDrive2FileEntry::name).containsExactly("Liz.m2ts");
    }

    @Test
    void confirmsAll57AuxiliaryPathsAfterDeleteDeadlineWithoutRepeatingDeletion() {
        FakeFileOperations files = new FakeFileOperations();
        LibraryOrganizationPlan plan = bdmvPlan(files);
        files.deleteFailure = new CloudDrive2ClientException("delete deadline", Status.Code.DEADLINE_EXCEEDED, null);
        List<String> progress = new ArrayList<>();

        new CloudDrive2LibraryOrganizer(files, properties(), IngestTargetFixtures.legacy())
                .organize(plan, (message, detail) -> progress.add(message));

        assertThat(files.deleteCalls.get(0)).hasSize(57);
        assertThat(files.renameCalls).hasSize(1);
        assertThat(files.moveCalls).hasSize(1);
        assertThat(files.cachedListedPaths).doesNotContain("/WebDAV/Media/Movie/Liz/BDMV/CLIPINF");
        assertThat(files.forcedListedPaths.stream()
                .filter(path -> path.equals("/WebDAV/Media/Movie/Liz/BDMV/CLIPINF")).count()).isGreaterThan(1);
        assertThat(files.deleteCalls.stream().skip(1)).allSatisfy(paths ->
                assertThat(paths).noneMatch(path -> path.endsWith(".clpi")));
        assertThat(files.children("/WebDAV/Media/Movie/Liz"))
                .extracting(CloudDrive2FileEntry::name).containsExactly("Liz.m2ts");
        assertThat(progress).containsSubsequence("CD2 移动源路径已消失", "CD2 删除请求超时，正在确认辅助内容是否已消失",
                "CD2 删除超时后已确认辅助内容全部消失", "CD2 整理结果已完整可见");
    }

    @Test
    void preservesDeleteDeadlineWhenOneOf57AuxiliaryPathsRemains() {
        FakeFileOperations files = new FakeFileOperations();
        LibraryOrganizationPlan plan = bdmvPlan(files);
        files.deletesBeforeFailure = 56;
        files.deleteFailure = new CloudDrive2ClientException("delete deadline", Status.Code.DEADLINE_EXCEEDED, null);
        CloudDrive2Properties config = properties();
        config.setVisibilityTimeout(Duration.ofMillis(3));

        assertThatThrownBy(() -> new CloudDrive2LibraryOrganizer(files, config, IngestTargetFixtures.legacy())
                .organize(plan, (message, detail) -> { }))
                .isSameAs(files.deleteFailure)
                .satisfies(failure -> assertThat(failure.getSuppressed()).singleElement()
                        .satisfies(suppressed -> assertThat(suppressed).hasMessageContaining("aux-56.clpi")));
        assertThat(files.deleteCalls).hasSize(1);
    }

    @Test
    void preservesDeleteDeadlineWhenNoneOf57AuxiliaryPathsWereDeleted() {
        FakeFileOperations files = new FakeFileOperations();
        LibraryOrganizationPlan plan = bdmvPlan(files);
        files.deletesBeforeFailure = 0;
        files.deleteFailure = new CloudDrive2ClientException("delete deadline", Status.Code.DEADLINE_EXCEEDED, null);
        CloudDrive2Properties config = properties();
        config.setVisibilityTimeout(Duration.ofMillis(3));

        assertThatThrownBy(() -> new CloudDrive2LibraryOrganizer(files, config, IngestTargetFixtures.legacy())
                .organize(plan, (message, detail) -> { })).isSameAs(files.deleteFailure);
        assertThat(files.deleteCalls).hasSize(1);
    }

    @Test
    void doesNotReconcileAnExplicitDeleteRejection() {
        FakeFileOperations files = new FakeFileOperations();
        LibraryOrganizationPlan plan = bdmvPlan(files);
        files.deleteFailure = new CloudDrive2ClientException("delete rejected");

        assertThatThrownBy(() -> new CloudDrive2LibraryOrganizer(files, properties(), IngestTargetFixtures.legacy())
                .organize(plan, (message, detail) -> { })).isSameAs(files.deleteFailure);
        assertThat(files.deleteCalls).hasSize(1);
        assertThat(files.events.get(files.events.size() - 1)).startsWith("delete:");
    }

    @Test
    void preservesDeleteDeadlineWhenForcedVerificationFails() {
        FakeFileOperations files = new FakeFileOperations();
        LibraryOrganizationPlan plan = bdmvPlan(files);
        files.deleteFailure = new CloudDrive2ClientException("delete deadline", Status.Code.DEADLINE_EXCEEDED, null);
        files.listFailureAfterDelete = new CloudDrive2ClientException("list unavailable", Status.Code.UNAVAILABLE, null);

        assertThatThrownBy(() -> new CloudDrive2LibraryOrganizer(files, properties(), IngestTargetFixtures.legacy())
                .organize(plan, (message, detail) -> { }))
                .isSameAs(files.deleteFailure)
                .satisfies(failure -> assertThat(failure.getSuppressed()).containsExactly(files.listFailureAfterDelete));
        assertThat(files.deleteCalls).hasSize(1);
    }

    @Test
    void stillRequiresTheMainFeatureAfterConfirmingDeletionFollowingDeadline() {
        FakeFileOperations files = new FakeFileOperations();
        LibraryOrganizationPlan plan = bdmvPlan(files);
        files.deleteFailure = new CloudDrive2ClientException("delete deadline", Status.Code.DEADLINE_EXCEEDED, null);
        files.hideNameFromCachedListings("/WebDAV/Media/Movie/Liz", "Liz.m2ts");
        files.hideNameFromForcedListings("/WebDAV/Media/Movie/Liz", "Liz.m2ts");
        CloudDrive2Properties config = properties();
        config.setVisibilityTimeout(Duration.ofMillis(3));

        assertThatThrownBy(() -> new CloudDrive2LibraryOrganizer(files, config, IngestTargetFixtures.legacy())
                .organize(plan, (message, detail) -> { })).hasMessageContaining("CD2 目标文件完整性校验超时");
    }

    private LibraryOrganizationPlan bdmvPlan(FakeFileOperations files) {
        String target = "/pikpak/Media/Movie/Liz";
        String cloudTarget = "/WebDAV/Media/Movie/Liz";
        files.addDirectory(cloudTarget, "BDMV");
        files.addDirectory(cloudTarget + "/BDMV", "STREAM");
        files.addDirectory(cloudTarget + "/BDMV", "CLIPINF");
        files.addFile(cloudTarget + "/BDMV/STREAM", "00000.m2ts", 20_000_000_000L);
        List<DeleteOperation> deletions = new ArrayList<>();
        for (int index = 0; index < 57; index++) {
            String name = "aux-" + index + ".clpi";
            files.addFile(cloudTarget + "/BDMV/CLIPINF", name, 100L);
            deletions.add(new DeleteOperation(target + "/BDMV/CLIPINF/" + name));
        }
        return new LibraryOrganizationPlan(target,
                List.of(new RenameOperation(target + "/BDMV/STREAM/00000.m2ts", "Liz.m2ts")),
                List.of(new MoveOperation(target + "/BDMV/STREAM/Liz.m2ts", target)),
                deletions, Set.of("Liz.m2ts"), Set.of());
    }

    @Test
    void legacyPartialMoveNeverCompensatesUsingPathDerivedIds() {
        FakeFileOperations files = new FakeFileOperations();
        LibraryOrganizationPlan plan = residualMovePlan(files);
        files.movesBeforeFailure = 1;
        files.moveFailure = new CloudDrive2ClientException("partial INTERNAL", Status.Code.INTERNAL, null);
        List<String> progress = new ArrayList<>();

        assertThatThrownBy(() -> residualOrganizer(files).organize(plan, (message, detail) -> progress.add(message + ":" + detail)))
                .isSameAs(files.moveFailure);
        assertThat(files.moveCalls).hasSize(1);
        assertThat(files.deleteCalls).isEmpty();
    }

    @Test
    void observesAllMovedDespiteInternalFailureWithoutReplaying() {
        FakeFileOperations files = new FakeFileOperations();
        LibraryOrganizationPlan plan = residualMovePlan(files);
        files.moveFailure = new CloudDrive2ClientException("response lost", Status.Code.INTERNAL, null);

        assertThatThrownBy(() -> residualOrganizer(files).organize(plan, (message, detail) -> {})).isSameAs(files.moveFailure);

        assertThat(files.moveCalls).hasSize(1);
    }

    @Test
    void observesInternalResponseWithDelayedVisibilityBeforeConsideringResiduals() {
        FakeFileOperations files = new FakeFileOperations();
        LibraryOrganizationPlan plan = residualMovePlan(files);
        files.moveFailure = new CloudDrive2ClientException("late INTERNAL", Status.Code.INTERNAL, null);
        files.targetListingsUntilMoveVisible = 3;

        assertThatThrownBy(() -> residualOrganizer(files).organize(plan, (message, detail) -> {})).isSameAs(files.moveFailure);

        assertThat(files.moveCalls).hasSize(1);
    }

    @Test
    void preservesOriginalMoveFailureWhenFreshListingIsUnavailable() {
        FakeFileOperations files = new FakeFileOperations();
        LibraryOrganizationPlan plan = residualMovePlan(files);
        files.movesBeforeFailure = 1;
        files.moveFailure = new CloudDrive2ClientException("partial", Status.Code.INTERNAL, null);
        files.listFailureAfterMove = new CloudDrive2ClientException("list unavailable", Status.Code.UNAVAILABLE, null);

        assertThatThrownBy(() -> residualOrganizer(files).organize(plan, (message, detail) -> { }))
                .isSameAs(files.moveFailure);
        assertThat(files.moveCalls).hasSize(1);
        assertThat(files.deleteCalls).isEmpty();
    }

    @Test
    void neverReplaysUnknownOutcomeEvenWhenSourceStillLooksPresent() {
        FakeFileOperations files = new FakeFileOperations();
        LibraryOrganizationPlan plan = residualMovePlan(files);
        files.movesBeforeFailure = 0;
        files.moveFailure = new CloudDrive2ClientException("unknown", Status.Code.DEADLINE_EXCEEDED, null);

        assertThatThrownBy(() -> residualOrganizer(files).organize(plan, (message, detail) -> { }))
                .isSameAs(files.moveFailure);
        assertThat(files.moveCalls).hasSize(1);
        assertThat(files.deleteCalls).isEmpty();
    }

    @Test
    void neverReplaysReplacedSourceOrNewCollisionAfterPartialMove() {
        for (boolean collision : List.of(false, true)) {
            FakeFileOperations files = new FakeFileOperations();
            LibraryOrganizationPlan plan = residualMovePlan(files);
            files.movesBeforeFailure = 1;
            files.moveFailure = new CloudDrive2ClientException("partial", Status.Code.INTERNAL, null);
            files.afterFirstMove = () -> {
                String parent = "/WebDAV/Media/Movie/Recovery" + (collision ? "" : "/Release");
                files.entries.get(parent).put("two.mkv",
                        new CloudDrive2FileEntry("two.mkv", parent + "/two.mkv", 100L, false, "replacement"));
            };

            assertThatThrownBy(() -> residualOrganizer(files).organize(plan, (message, detail) -> { }))
                    .isSameAs(files.moveFailure);
            assertThat(files.moveCalls).hasSize(1);
            assertThat(files.deleteCalls).isEmpty();
        }
    }

    @Test
    void waitsForUnknownMoveOutcomeToBecomeVisibleWithoutDuplicateWrites() {
        FakeFileOperations files = new FakeFileOperations();
        LibraryOrganizationPlan plan = residualMovePlan(files);
        files.moveFailure = new CloudDrive2ClientException("response unknown", Status.Code.DEADLINE_EXCEEDED, null);
        files.targetListingsUntilMoveVisible = 3;

        assertThatThrownBy(() -> residualOrganizer(files).organize(plan, (message, detail) -> {})).isSameAs(files.moveFailure);

        assertThat(files.moveCalls).hasSize(1);
    }

    @Test
    void doesNotReplayResidualWhenMovedTargetBytesOrIdentityConflict() {
        for (boolean wrongIdentity : List.of(false, true)) {
            FakeFileOperations files = new FakeFileOperations();
            LibraryOrganizationPlan plan = residualMovePlan(files);
            files.movesBeforeFailure = 1;
            files.moveFailure = new CloudDrive2ClientException("partial", Status.Code.INTERNAL, null);
            files.afterFirstMove = () -> files.entries.get("/WebDAV/Media/Movie/Recovery").put("one.mkv",
                    new CloudDrive2FileEntry("one.mkv", "/WebDAV/Media/Movie/Recovery/one.mkv",
                            wrongIdentity ? 100L : 99L, false, wrongIdentity ? "foreign-id" : "id-one.mkv"));

            assertThatThrownBy(() -> residualOrganizer(files).organize(plan, (message, detail) -> { }))
                    .isSameAs(files.moveFailure);
            assertThat(files.moveCalls).hasSize(1);
            assertThat(files.deleteCalls).isEmpty();
        }
    }

    @Test
    void rejectsPreexistingTargetCollisionBeforeMoving() {
        FakeFileOperations files = new FakeFileOperations();
        LibraryOrganizationPlan plan = residualMovePlan(files);
        files.addFile("/WebDAV/Media/Movie/Recovery", "TWO.mkv", 100L);

        assertThatThrownBy(() -> residualOrganizer(files).organize(plan, (message, detail) -> { }))
                .hasMessageContaining("冲突");
        assertThat(files.moveCalls).isEmpty();
        assertThat(files.deleteCalls).isEmpty();
    }

    @Test
    void preservesOriginalFailureAndStopsAfterSecondResidualFailure() {
        FakeFileOperations files = new FakeFileOperations();
        LibraryOrganizationPlan plan = residualMovePlan(files);
        files.movesBeforeFailure = 1;
        files.moveFailure = new CloudDrive2ClientException("original partial", Status.Code.INTERNAL, null);
        files.residualMoveFailure = new CloudDrive2ClientException("residual failed", Status.Code.INTERNAL, null);

        assertThatThrownBy(() -> residualOrganizer(files).organize(plan, (message, detail) -> { }))
                .isSameAs(files.moveFailure);
        assertThat(files.moveCalls).hasSize(1);
        assertThat(files.deleteCalls).isEmpty();
    }

    @Test
    void doesNotReplayWithoutPositiveBytesOrStableIdentity() {
        for (boolean missingId : List.of(false, true)) {
            FakeFileOperations files = new FakeFileOperations();
            LibraryOrganizationPlan plan = residualMovePlan(files);
            files.entries.get("/WebDAV/Media/Movie/Recovery/Release").put("two.mkv",
                    new CloudDrive2FileEntry("two.mkv", "/WebDAV/Media/Movie/Recovery/Release/two.mkv",
                            missingId ? 100L : 0L, false, missingId ? "" : "id-two.mkv"));
            files.movesBeforeFailure = 1;
            files.moveFailure = new CloudDrive2ClientException("partial", Status.Code.INTERNAL, null);

            assertThatThrownBy(() -> residualOrganizer(files).organize(plan, (message, detail) -> { }))
                    .isSameAs(files.moveFailure);
            assertThat(files.moveCalls).hasSize(1);
            assertThat(files.deleteCalls).isEmpty();
        }
    }

    private CloudDrive2LibraryOrganizer residualOrganizer(FakeFileOperations files) {
        CloudDrive2Properties config = properties();
        config.setVisibilityTimeout(Duration.ofMillis(15));
        return new CloudDrive2LibraryOrganizer(files, config, IngestTargetFixtures.legacy());
    }

    private LibraryOrganizationPlan residualMovePlan(FakeFileOperations files) {
        String target = "/pikpak/Media/Movie/Recovery";
        String cloudTarget = "/WebDAV/Media/Movie/Recovery";
        files.addDirectory(cloudTarget, "Release");
        for (String name : List.of("one.mkv", "two.mkv", "three.mkv")) {
            files.entries.get(cloudTarget + "/Release").put(name,
                    new CloudDrive2FileEntry(name, cloudTarget + "/Release/" + name, 100L, false, "id-" + name));
        }
        files.addFile(cloudTarget + "/Release", "junk.txt", 1L);
        return new LibraryOrganizationPlan(target, List.of(),
                List.of("one.mkv", "two.mkv", "three.mkv").stream()
                        .map(name -> new MoveOperation(target + "/Release/" + name, target)).toList(),
                List.of(new DeleteOperation(target + "/Release/junk.txt")),
                Set.of("one.mkv", "two.mkv", "three.mkv"), Set.of());
    }

    @Test
    void selectsCloudDrivePerProductAndKeepsIndependentOpenListFallback() {
        CloudDrive2Properties properties = properties();
        properties.setOrganizationEnabled(true);
        properties.setAnimeOrganizationEnabled(true);
        properties.setMovieOrganizationEnabled(false);
        properties.setSeriesOrganizationEnabled(true);
        properties.setAdultOrganizationEnabled(false);
        CloudDrive2LibraryOrganizer cloudDrive2Organizer = new CloudDrive2LibraryOrganizer(
                new FakeFileOperations(),
                properties,
                IngestTargetFixtures.legacy()
        );
        OpenListLibraryOrganizer openListOrganizer = new OpenListLibraryOrganizer(null);
        StaticListableBeanFactory beanFactory = new StaticListableBeanFactory();
        beanFactory.addBean("cloudDrive2LibraryOrganizer", cloudDrive2Organizer);
        LibraryOrganizerConfiguration configuration = new LibraryOrganizerConfiguration();

        LibraryOrganizer anime = configuration.animeLibraryOrganizer(
                properties,
                openListOrganizer,
                beanFactory.getBeanProvider(CloudDrive2LibraryOrganizer.class)
        );
        LibraryOrganizer movie = configuration.movieLibraryOrganizer(
                properties,
                openListOrganizer,
                beanFactory.getBeanProvider(CloudDrive2LibraryOrganizer.class)
        );
        LibraryOrganizer series = configuration.seriesLibraryOrganizer(
                properties,
                openListOrganizer,
                beanFactory.getBeanProvider(CloudDrive2LibraryOrganizer.class)
        );
        LibraryOrganizer adult = configuration.adultLibraryOrganizer(
                properties,
                openListOrganizer,
                beanFactory.getBeanProvider(CloudDrive2LibraryOrganizer.class)
        );

        assertThat(anime).isSameAs(cloudDrive2Organizer);
        assertThat(movie).isSameAs(openListOrganizer);
        assertThat(series).isSameAs(cloudDrive2Organizer);
        assertThat(adult).isSameAs(openListOrganizer);

        properties.setOrganizationEnabled(false);

        assertThat(configuration.animeLibraryOrganizer(
                properties,
                openListOrganizer,
                beanFactory.getBeanProvider(CloudDrive2LibraryOrganizer.class)
        )).isSameAs(openListOrganizer);
        assertThat(configuration.seriesLibraryOrganizer(
                properties,
                openListOrganizer,
                beanFactory.getBeanProvider(CloudDrive2LibraryOrganizer.class)
        )).isSameAs(openListOrganizer);
    }

    private CloudDrive2Properties properties() {
        CloudDrive2Properties properties = new CloudDrive2Properties();
        properties.setIngestPathPrefix("/pikpak");
        properties.setCloudDrivePathPrefix("/WebDAV");
        properties.setVisibilityTimeout(Duration.ofSeconds(1));
        properties.setVisibilityPollInterval(Duration.ofMillis(1));
        return properties;
    }

    private static final class FakeFileOperations implements CloudDrive2FileOperations {

        private final Map<String, LinkedHashMap<String, CloudDrive2FileEntry>> entries = new LinkedHashMap<>();
        private final Map<String, Integer> notFoundCallsRemaining = new LinkedHashMap<>();
        private final List<List<CloudDrive2RenameOperation>> renameCalls = new ArrayList<>();
        private final List<MoveCall> moveCalls = new ArrayList<>();
        private final List<String> listedPaths = new ArrayList<>();
        private final List<String> cachedListedPaths = new ArrayList<>();
        private final List<String> forcedListedPaths = new ArrayList<>();
        private final List<String> events = new ArrayList<>();
        private final List<List<String>> deleteCalls = new ArrayList<>();
        private CloudDrive2ClientException moveFailure;
        private CloudDrive2ClientException listFailureAfterMove;
        private CloudDrive2ClientException residualMoveFailure;
        private int movesBeforeFailure = Integer.MAX_VALUE;
        private int targetListingsUntilMoveVisible;
        private Runnable afterFirstMove;
        private final Map<String, List<CloudDrive2FileEntry>> preMoveListings = new LinkedHashMap<>();
        private CloudDrive2ClientException deleteFailure;
        private CloudDrive2ClientException listFailureAfterDelete;
        private int deletesBeforeFailure = Integer.MAX_VALUE;
        private final Map<String, Set<String>> hiddenNamesFromCachedListings = new LinkedHashMap<>();
        private final Map<String, Set<String>> hiddenNamesFromForcedListings = new LinkedHashMap<>();
        private int listCalls;
        private boolean rejectMixedSourceParents;

        @Override
        public void requireWritersQuiet() { }

        @Override
        public void createFolder(String parentPath, String folderName) {
            throw new AssertionError("历史整理不能新建目录");
        }

        @Override
        public List<CloudDrive2FileEntry> list(String path, boolean forceRefresh) {
            listCalls++;
            listedPaths.add(path);
            (forceRefresh ? forcedListedPaths : cachedListedPaths).add(path);
            events.add("list:" + path);
            if (!deleteCalls.isEmpty() && listFailureAfterDelete != null) {
                throw listFailureAfterDelete;
            }
            if (!moveCalls.isEmpty() && listFailureAfterMove != null) throw listFailureAfterMove;
            int notFoundCalls = notFoundCallsRemaining.getOrDefault(path, 0);
            if (notFoundCalls > 0) {
                notFoundCallsRemaining.put(path, notFoundCalls - 1);
                throw new CloudDrive2ClientException("not found: " + path, Status.Code.NOT_FOUND, null);
            }
            if (!moveCalls.isEmpty() && targetListingsUntilMoveVisible > 0) {
                if (path.equals(moveCalls.get(0).targetDirectory())) {
                    targetListingsUntilMoveVisible--;
                }
                return preMoveListings.getOrDefault(path, List.of());
            }
            Map<String, Set<String>> hiddenNamesByPath = forceRefresh
                    ? hiddenNamesFromForcedListings
                    : hiddenNamesFromCachedListings;
            Set<String> hiddenNames = hiddenNamesByPath.getOrDefault(path, Set.of());
            return children(path).stream()
                    .filter(entry -> !hiddenNames.contains(entry.name()))
                    .toList();
        }

        @Override
        public void rename(List<CloudDrive2RenameOperation> operations) {
            renameCalls.add(List.copyOf(operations));
            for (CloudDrive2RenameOperation operation : operations) {
                String parent = parent(operation.sourcePath());
                CloudDrive2FileEntry source = entries.get(parent).remove(name(operation.sourcePath()));
                entries.get(parent).put(operation.targetName(), new CloudDrive2FileEntry(
                        operation.targetName(),
                        parent + "/" + operation.targetName(),
                        source.size(),
                        source.directory()
                ));
            }
        }

        @Override
        public void move(List<String> sourcePaths, String targetDirectory) {
            if (rejectMixedSourceParents && sourcePaths.stream().map(FakeFileOperations::parent).distinct().count() > 1) {
                throw new CloudDrive2ClientException("CloudDrive2 move failed");
            }
            moveCalls.add(new MoveCall(List.copyOf(sourcePaths), targetDirectory));
            if (moveCalls.size() > 1 && residualMoveFailure != null) {
                throw residualMoveFailure;
            }
            entries.forEach((path, children) -> preMoveListings.putIfAbsent(path, List.copyOf(children.values())));
            entries.computeIfAbsent(targetDirectory, ignored -> new LinkedHashMap<>());
            List<String> appliedPaths = moveFailure != null && moveCalls.size() == 1
                    ? sourcePaths.subList(0, Math.min(movesBeforeFailure, sourcePaths.size())) : sourcePaths;
            for (String sourcePath : appliedPaths) {
                String sourceParent = parent(sourcePath);
                CloudDrive2FileEntry source = entries.get(sourceParent).remove(name(sourcePath));
                entries.get(targetDirectory).put(source.name(), new CloudDrive2FileEntry(
                        source.name(),
                        targetDirectory + "/" + source.name(),
                        source.size(),
                        source.directory(), source.id()
                ));
            }
            if (moveFailure != null && moveCalls.size() == 1) {
                if (afterFirstMove != null) afterFirstMove.run();
                throw moveFailure;
            }
        }

        @Override
        public List<String> moveKeepingBoth(String sourcePath, String targetDirectory) {
            throw new UnsupportedOperationException("Telegram operation not used in organizer tests");
        }

        @Override
        public void delete(List<String> paths) {
            deleteCalls.add(List.copyOf(paths));
            List<String> appliedPaths = deleteFailure != null && deleteCalls.size() == 1
                    ? paths.subList(0, Math.min(deletesBeforeFailure, paths.size())) : paths;
            for (String path : appliedPaths) {
                events.add("delete:" + path);
                LinkedHashMap<String, CloudDrive2FileEntry> parentEntries = entries.get(parent(path));
                if (parentEntries != null) {
                    parentEntries.remove(name(path));
                }
                entries.remove(path);
            }
            if (deleteFailure != null && deleteCalls.size() == 1) {
                throw deleteFailure;
            }
        }

        void addDirectory(String parent, String name) {
            entries.computeIfAbsent(parent, ignored -> new LinkedHashMap<>())
                    .put(name, new CloudDrive2FileEntry(name, parent + "/" + name, 0L, true));
            entries.computeIfAbsent(parent + "/" + name, ignored -> new LinkedHashMap<>());
        }

        void addFile(String parent, String name, long size) {
            entries.computeIfAbsent(parent, ignored -> new LinkedHashMap<>())
                    .put(name, new CloudDrive2FileEntry(name, parent + "/" + name, size, false));
        }

        void failNotFound(String path, int calls) {
            notFoundCallsRemaining.put(path, calls);
        }

        void rejectMixedSourceParents() {
            rejectMixedSourceParents = true;
        }

        void hideNameFromForcedListings(String path, String name) {
            hiddenNamesFromForcedListings.computeIfAbsent(path, ignored -> new LinkedHashSet<>())
                    .add(name);
        }

        void hideNameFromCachedListings(String path, String name) {
            hiddenNamesFromCachedListings.computeIfAbsent(path, ignored -> new LinkedHashSet<>())
                    .add(name);
        }

        List<CloudDrive2FileEntry> children(String path) {
            return new ArrayList<>(entries.getOrDefault(path, new LinkedHashMap<>()).values());
        }

        private static String parent(String path) {
            return path.substring(0, path.lastIndexOf('/'));
        }

        private static String name(String path) {
            return path.substring(path.lastIndexOf('/') + 1);
        }

        private record MoveCall(List<String> sourcePaths, String targetDirectory) {
        }
    }
}
