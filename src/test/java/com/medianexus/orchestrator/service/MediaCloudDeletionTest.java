package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.config.OpenListProperties;
import com.medianexus.orchestrator.integration.openlist.OpenListClient.OfflineDirectory;
import com.medianexus.orchestrator.integration.clouddrive.MediaInventory;
import com.medianexus.orchestrator.integration.pikpak.PikPakPatClient;
import com.medianexus.orchestrator.integration.pikpak.PikPakPatClient.FileEntry;
import com.medianexus.orchestrator.support.IngestTargetFixtures;
import com.medianexus.orchestrator.service.settings.targets.IngestTargetRegistry.MediaFile;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class MediaCloudDeletionTest {
    private final MediaInventory cloud = mock(MediaInventory.class);
    private final OfflineIngestScheduler scheduler = mock(OfflineIngestScheduler.class);
    private final IngestTargetFixtures targets = new IngestTargetFixtures();
    private final MediaCloudDeletion deletion = new MediaCloudDeletion(targets.registry, cloud, scheduler,
            new AnimeEpisodeRenameService(new OpenListProperties()));
    private final String directory = "/new/TV/Show/Season 1";
    private final String path = directory + "/S01E01.mkv";
    private final FileEntry video = new FileEntry("id", "S01E01.mkv", "season", 100, false, "hash", true);
    private final Runnable checkpoint = mock(Runnable.class);

    @BeforeEach void setup() {
        targets.useAliasSource("/ActualDrive");
        when(cloud.directoryId("/new/TV")).thenReturn("root");
        when(cloud.directoryId(directory)).thenReturn("season");
        when(cloud.offlineDirectory(directory)).thenReturn(new OfflineDirectory("account","/","/TV/Show/Season 1"));
        when(cloud.children(directory)).thenReturn(List.of(video));
    }

    @Test void migratedSeasonChecksEveryPointerAndRetainsSubs() {
        targets.useMigratedTv();
        String root = "/pikpak-new/Media/From-Original/TV";
        String dir = root + "/Show/Season 1";
        String source = "/mount/new/Media/From-Original/TV/Show/Season 1/S01E01.mkv";
        var links = List.of("/strm/TV/Show/Season 1/S01E01.strm");
        var scope = AdminMediaLibraryScope.TV;
        assertThatThrownBy(() -> deletion.resolve(scope, List.of(source), links)).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> deletion.resolve(scope, List.of(source.replace("/new/", "/old/")), links, l -> source))
                .isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> deletion.resolve(scope, List.of(source), links, l -> source.replace("E01", "E02")))
                .hasMessageContaining("入口不匹配");
        var files = deletion.resolve(scope, List.of(source), links, l -> source);
        var subs = new FileEntry("subs", "Subs", "season", 0, true, "");
        when(cloud.directoryId(root)).thenReturn("root");
        when(cloud.directoryId(dir)).thenReturn("season");
        when(cloud.offlineDirectory(dir)).thenReturn(new OfflineDirectory("new", "/", dir));
        when(cloud.children(dir)).thenReturn(List.of(subs));
        assertThatThrownBy(() -> deletion.manifest(files)).hasMessageContaining("不完整");
        when(cloud.children(dir)).thenReturn(List.of(video, subs, new FileEntry("extra","extra.mp4","season",10,false,"")));
        assertThatThrownBy(() -> deletion.manifest(files)).hasMessageContaining("清单外");
        verify(cloud, never()).delete(anyList());
        when(cloud.children(dir)).thenReturn(List.of(video, subs));
        var manifest = deletion.manifest(files);
        assertThat(manifest.retained()).containsExactly(subs);
        doAnswer(call -> {
            when(cloud.children(dir)).thenReturn(List.of(subs));
            return null;
        }).when(cloud).delete(List.of(dir + "/S01E01.mkv"));
        deletion.remove(files, manifest, checkpoint);
        verify(cloud).delete(List.of(dir + "/S01E01.mkv"));
    }

    @Test void onlySentMigrationMayVerifyTwiceOnNativeAccount() {
        targets.useMigratedTv();
        String source = "/mount/new/Media/From-Original/TV/Show/Season 1/S01E01.mkv";
        var files = deletion.resolve(AdminMediaLibraryScope.TV, List.of(source),
                List.of("/strm/TV/Show/Season 1/S01E01.strm"), l -> source);
        var file = files.get(0);
        String dir = java.nio.file.Path.of(file.path()).getParent().toString();
        when(cloud.directoryId(file.root())).thenReturn("root");
        when(cloud.offlineDirectory(dir)).thenReturn(new OfflineDirectory("new", "/", dir));
        when(cloud.directoryId(dir)).thenThrow(new com.medianexus.orchestrator.integration.clouddrive.CloudDrive2ClientException(
                "list response code not 207", io.grpc.Status.Code.INTERNAL, null));
        var saved = List.of(new MediaCloudDeletion.Target(file, "new", "root", null, video));
        var sent = new MediaCloudDeletion.Manifest(saved, true, List.of());
        assertThatThrownBy(() -> deletion.remove(files, new MediaCloudDeletion.Manifest(saved, false, List.of()), checkpoint))
                .hasMessageContaining("not 207");
        verify(cloud, never()).nativeListing(anyString());
        var empty = new MediaInventory.NativeListing("folder", List.of());
        var present = new MediaInventory.NativeListing("folder", List.of(video));
        when(cloud.nativeListing(dir)).thenReturn(empty, present, empty, empty);
        assertThatThrownBy(() -> deletion.remove(files, sent, checkpoint)).hasMessageContaining("不一致");
        deletion.remove(files, sent, checkpoint);
        verify(cloud, times(4)).nativeListing(dir);
        verify(cloud, never()).delete(anyList());
        verifyNoInteractions(checkpoint);
    }

    private List<MediaFile> files() {
        return deletion.resolve(AdminMediaLibraryScope.TV, List.of("/mount" + path),
                List.of("/strm" + directory + "/S01E01.strm"));
    }

    @Test void scopedRemovalKeepsSiblingAndSubtitleAndDoesNotReplayOrRemoveReplacement() throws Exception {
        var files = files();
        var sibling = new FileEntry("other", "Show - S01E01 - 720p.mkv", "season", 50, false, "other");
        var subtitle = new FileEntry("sub", "Show - S01E01.zh.srt", "season", 10, false, "sub");
        when(cloud.children(directory)).thenReturn(List.of(video, sibling, subtitle));
        var manifest = deletion.versionManifest(files, java.util.Map.of(video.name(), video.id()));
        doAnswer(call -> {
            when(cloud.children(directory)).thenReturn(List.of(sibling, subtitle));
            return null;
        }).when(cloud).delete(List.of(path));
        deletion.remove(files, manifest, checkpoint);
        var sent = new MediaCloudDeletion.Manifest(manifest.targets(), true, manifest.retained());
        deletion.remove(files, sent, checkpoint);
        when(cloud.children(directory)).thenReturn(List.of(sibling, subtitle, new FileEntry("new", video.name(), "season", 100, false, "new")));
        assertThatThrownBy(() -> deletion.remove(files, sent, checkpoint)).isInstanceOf(IllegalStateException.class);
        verify(cloud, times(1)).delete(anyList());
        verify(cloud).delete(List.of(path));
    }

    @Test void mapsPlaybackAliasToIngestAndRequiresFreshAbsenceAndIdReceipt() throws Exception {
        var files = files();
        assertThat(files.get(0).path()).isEqualTo(path);
        var initial = deletion.inspect(files);
        var mapper = new ObjectMapper();
        var manifest = mapper.readValue(mapper.writeValueAsString(new MediaCloudDeletion.Manifest(initial,false)),
                MediaCloudDeletion.Manifest.class);
        doAnswer(invocation -> {
            when(cloud.children(directory)).thenReturn(List.of());
            return null;
        }).when(cloud).delete(List.of(path));
        deletion.remove(files,manifest,checkpoint);
        var order = inOrder(checkpoint,cloud);
        order.verify(checkpoint).run();
        order.verify(cloud).delete(List.of(path));
        order.verify(cloud, atLeastOnce()).children(directory);
        deletion.remove(files,new MediaCloudDeletion.Manifest(initial,true),checkpoint);
        verify(cloud,times(1)).delete(anyList());
    }

    @Test void rejectsRemainingFilesAndDoesNotReplayOnRestart() {
        var files = files();
        var initial = deletion.inspect(files);
        for (boolean sent : List.of(false,true)) {
            assertThatThrownBy(() -> deletion.remove(files,new MediaCloudDeletion.Manifest(initial,sent),checkpoint))
                    .hasMessageContaining("仍有正片");
        }
        verify(cloud,times(1)).delete(anyList());
        when(cloud.children(directory)).thenReturn(List.of());
        deletion.remove(files,new MediaCloudDeletion.Manifest(initial,true),checkpoint);
    }

    @Test void refusesUnavailableRootAndUnexpectedVideosBeforeAnyWrite() {
        var files = files();
        when(cloud.children(directory)).thenReturn(List.of(video,new FileEntry("extra","S01E02.mp4","season",10,false,"")));
        assertThatThrownBy(() -> deletion.inspect(files)).hasMessageContaining("清单外");
        when(cloud.directoryId("/new/TV")).thenReturn(null);
        assertThatThrownBy(() -> deletion.inspect(files)).hasMessageContaining("根目录");
        verify(cloud,never()).delete(anyList());
    }

    @Test void recyclesOnlyAnExclusiveMovieFolderAndConfirmsItsAbsence() {
        String folder = "/new/Movies/Film";
        String movie = folder + "/Film.mkv";
        var files = deletion.resolve(AdminMediaLibraryScope.MOVIES, List.of("/mount" + movie),
                List.of("/strm/new/Movies/Film/Film.strm"));
        var film = new FileEntry("film","Film.mkv","folder",100,false,"hash",true);
        when(cloud.directoryId("/new/Movies")).thenReturn("movies");
        when(cloud.directoryId(folder)).thenReturn("folder");
        when(cloud.offlineDirectory(folder)).thenReturn(new OfflineDirectory("account","/","/Movies/Film"));
        when(cloud.children(folder)).thenReturn(List.of(film, new FileEntry("extra", "other.mkv", "folder", 10, false, null)));
        assertThatThrownBy(() -> deletion.inspect(files)).hasMessageContaining("清单外");
        when(cloud.children(folder)).thenReturn(List.of(film));
        var manifest = new MediaCloudDeletion.Manifest(deletion.inspect(files),false);
        doAnswer(invocation -> {
            when(cloud.directoryId(folder)).thenReturn(null);
            return null;
        }).when(cloud).delete(List.of(folder));
        deletion.remove(files,manifest,checkpoint);
    }

    @Test void refusesSameNameReplacementBeforeMutation() {
        var files = files();
        var manifest = new MediaCloudDeletion.Manifest(deletion.inspect(files),false);
        var other = new FileEntry("new","S01E01.mkv","season",100,false,"hash",true);
        when(cloud.children(directory)).thenReturn(List.of(other));
        assertThatThrownBy(() -> deletion.remove(files,manifest,checkpoint)).hasMessageContaining("已变化");
        verifyNoInteractions(checkpoint);
        verify(cloud,never()).delete(anyList());
    }
}
