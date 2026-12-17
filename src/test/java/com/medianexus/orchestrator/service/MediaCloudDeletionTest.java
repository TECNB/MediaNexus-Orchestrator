package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.config.OpenListProperties;
import com.medianexus.orchestrator.integration.openlist.OpenListClient.OfflineDirectory;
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
    private final PikPakPatClient cloud = mock(PikPakPatClient.class);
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
        when(cloud.fileAtPath(path)).thenReturn(video);
        when(cloud.children(directory)).thenReturn(List.of(video));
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
            when(cloud.fileAtPath(path)).thenReturn(null);
            when(cloud.children(directory)).thenReturn(List.of(sibling, subtitle));
            return null;
        }).when(cloud).trashMediaFiles(path, List.of("id"));
        when(cloud.confirmTrashed(path, "id")).thenReturn(true);
        deletion.remove(files, manifest, checkpoint);
        var sent = new MediaCloudDeletion.Manifest(manifest.targets(), true, manifest.retained());
        deletion.remove(files, sent, checkpoint);
        when(cloud.fileAtPath(path)).thenReturn(new FileEntry("new", video.name(), "season", 100, false, "new"));
        assertThatThrownBy(() -> deletion.remove(files, sent, checkpoint)).isInstanceOf(IllegalStateException.class);
        verify(cloud, times(1)).trashMediaFiles(anyString(), anyList());
        verify(cloud).trashMediaFiles(path, List.of("id"));
    }

    @Test void mapsPlaybackAliasToIngestAndRequiresFreshAbsenceAndIdReceipt() throws Exception {
        var files = files();
        assertThat(files.get(0).path()).isEqualTo(path);
        var initial = deletion.inspect(files);
        var mapper = new ObjectMapper();
        var manifest = mapper.readValue(mapper.writeValueAsString(new MediaCloudDeletion.Manifest(initial,false)),
                MediaCloudDeletion.Manifest.class);
        doAnswer(invocation -> {
            when(cloud.fileAtPath(path)).thenReturn(null);
            when(cloud.children(directory)).thenReturn(List.of());
            return null;
        }).when(cloud).trashMediaFiles(path,List.of("id"));
        when(cloud.confirmTrashed(path,"id")).thenReturn(true);
        deletion.remove(files,manifest,checkpoint);
        var order = inOrder(checkpoint,cloud);
        order.verify(checkpoint).run();
        order.verify(cloud).trashMediaFiles(path,List.of("id"));
        order.verify(cloud).fileAtPath(path);
        order.verify(cloud).confirmTrashed(path,"id");
        deletion.remove(files,new MediaCloudDeletion.Manifest(initial,true),checkpoint);
        verify(cloud,times(1)).trashMediaFiles(anyString(),anyList());
    }

    @Test void rejectsRemainingFilesAndDoesNotReplayOnRestart() {
        var files = files();
        var initial = deletion.inspect(files);
        for (boolean sent : List.of(false,true)) {
            assertThatThrownBy(() -> deletion.remove(files,new MediaCloudDeletion.Manifest(initial,sent),checkpoint))
                    .hasMessageContaining("仍有正片");
        }
        verify(cloud,times(1)).trashMediaFiles(anyString(),anyList());
        when(cloud.fileAtPath(path)).thenReturn(null);
        when(cloud.children(directory)).thenReturn(List.of());
        assertThatThrownBy(() -> deletion.remove(files,new MediaCloudDeletion.Manifest(initial,true),checkpoint))
                .hasMessageContaining("回收结果未核实");
    }

    @Test void refusesUnavailableRootAndUnexpectedVideosBeforeAnyWrite() {
        var files = files();
        when(cloud.children(directory)).thenReturn(List.of(video,new FileEntry("extra","S01E02.mp4","season",10,false,"")));
        assertThatThrownBy(() -> deletion.inspect(files)).hasMessageContaining("清单外");
        when(cloud.directoryId("/new/TV")).thenReturn(null);
        assertThatThrownBy(() -> deletion.inspect(files)).hasMessageContaining("根目录");
        verify(cloud,never()).trashMediaFiles(anyString(),anyList());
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
        when(cloud.fileAtPath(movie)).thenReturn(film);
        when(cloud.children(folder)).thenReturn(List.of(film, video));
        assertThatThrownBy(() -> deletion.inspect(files)).hasMessageContaining("清单外");
        when(cloud.children(folder)).thenReturn(List.of(film));
        var manifest = new MediaCloudDeletion.Manifest(deletion.inspect(files),false);
        doAnswer(invocation -> {
            when(cloud.directoryId(folder)).thenReturn(null);
            when(cloud.fileAtPath(movie)).thenReturn(null);
            return null;
        }).when(cloud).trashMediaFiles(movie,List.of("folder"));
        when(cloud.confirmTrashed(movie,"folder")).thenReturn(true);
        deletion.remove(files,manifest,checkpoint);
        verify(cloud).confirmTrashed(movie,"folder");
    }

    @Test void refusesSameNameReplacementBeforeMutation() {
        var files = files();
        var manifest = new MediaCloudDeletion.Manifest(deletion.inspect(files),false);
        var other = new FileEntry("new","S01E01.mkv","season",100,false,"hash",true);
        when(cloud.fileAtPath(path)).thenReturn(other);
        when(cloud.children(directory)).thenReturn(List.of(other));
        assertThatThrownBy(() -> deletion.remove(files,manifest,checkpoint)).hasMessageContaining("已变化");
        verifyNoInteractions(checkpoint);
        verify(cloud,never()).trashMediaFiles(anyString(),anyList());
    }
}
