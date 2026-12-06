package com.medianexus.orchestrator.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.integration.emby.EmbyClient;
import java.nio.file.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class SubtitleMetadataSyncTest {
    @TempDir Path temp;
    ObjectMapper json = new ObjectMapper();
    EmbyClient emby = mock(EmbyClient.class);
    SubtitleMetadataSync sync;
    JsonNode item;
    Path bundle;
    final String video = "/strm/Movie/Video.strm";

    @BeforeEach void setup() throws Exception {
        item = json.readTree("""
            {"Id":"42","Path":"/strm/Movie/Video.strm","ProviderIds":{"Tmdb":"7"},
             "Chapters":[{"StartPositionTicks":0,"Name":"Chapter 1"}],
             "MediaSources":[{"Id":"source","Path":"/cloud/Video.mkv","Size":100,"RunTimeTicks":200,"Container":"mkv",
               "MediaStreams":[{"Index":0,"Type":"Video","Codec":"h264","IsExternal":false,"Protocol":"File"},
                 {"Index":1,"Type":"Audio","Codec":"aac","IsExternal":false,"Protocol":"File"}]}]}
            """);
        bundle = temp.resolve("bundles/strm/Movie/Video-mediainfo.json"); Files.createDirectories(bundle.getParent());
        var b = json.createObjectNode(); b.set("MediaSourceInfo", item.path("MediaSources").get(0)); b.set("Chapters", item.path("Chapters"));
        Files.writeString(bundle, json.writeValueAsString(java.util.List.of(b)));
        when(emby.subtitleMetadataItem(video)).thenAnswer(c -> item.deepCopy());
        sync = new SubtitleMetadataSync(emby, json, temp.resolve("bundles").toString(), temp.resolve("state").toString());
    }

    @Test void verifiedRoundTripSendsOnceAndPreservesOriginalInformation() throws Exception {
        sync.synchronize("batch", video);
        verify(emby).syncSubtitleMetadata(eq("42"), eq(video), any());
        assertThat(Files.walk(temp.resolve("state")).filter(p -> p.getFileName().toString().equals("complete")).count()).isEqualTo(1);
        assertThat(sync.verifyPriorAttempt("batch", video)).isTrue();
        assertThatThrownBy(() -> sync.synchronize("another-batch", video)).hasMessageContaining("跨批次");
        sync.confirmReadable("batch", video);
        assertThatThrownBy(() -> sync.synchronize("batch", video)).hasMessageContaining("已有发送记录");
        verify(emby, times(1)).syncSubtitleMetadata(anyString(), anyString(), any());
    }

    @Test void payloadPreservesCurrentFieldsAbsentFromPersistedSnapshot() throws Exception {
        ((com.fasterxml.jackson.databind.node.ObjectNode) item.path("MediaSources").get(0).path("MediaStreams").get(1)).put("Title", "Current audio title");
        sync.synchronize("batch", video);
        var payload = org.mockito.ArgumentCaptor.forClass(JsonNode.class);
        verify(emby).syncSubtitleMetadata(eq("42"), eq(video), payload.capture());
        assertThat(payload.getValue().get(0).path("MediaSourceInfo").path("MediaStreams").get(1).path("Title").asText())
                .isEqualTo("Current audio title");
    }

    @Test void staleSnapshotCannotOverwriteCurrentMediaStreams() throws Exception {
        ((com.fasterxml.jackson.databind.node.ObjectNode) item.path("MediaSources").get(0).path("MediaStreams").get(1)).put("Codec", "eac3");
        assertThatThrownBy(() -> sync.synchronize("batch", video)).hasMessageContaining("原媒体流与快照不一致");
        verify(emby, never()).syncSubtitleMetadata(anyString(), anyString(), any());
    }

    @Test void unknownSyncIsNotReplayedAndIsReconciledReadOnly() throws Exception {
        doThrow(new IllegalStateException("response lost")).when(emby).syncSubtitleMetadata(anyString(), anyString(), any());
        assertThatThrownBy(() -> sync.synchronize("batch", video)).hasMessageContaining("response lost");
        assertThatThrownBy(() -> sync.synchronize("another-batch", video)).hasMessageContaining("跨批次");
        assertThat(sync.verifyPriorAttempt("batch", video)).isTrue();
        assertThatThrownBy(() -> sync.synchronize("another-batch", video)).hasMessageContaining("跨批次");
        sync.confirmReadable("batch", video);
        assertThatThrownBy(() -> sync.synchronize("batch", video)).hasMessageContaining("已有发送记录");
        verify(emby, times(1)).syncSubtitleMetadata(anyString(), anyString(), any());
    }

    @Test void postSyncMutationNeverPassesPreservationCheck() throws Exception {
        JsonNode changed = item.deepCopy(); ((com.fasterxml.jackson.databind.node.ObjectNode) changed.path("MediaSources").get(0)).put("Size", 999);
        when(emby.subtitleMetadataItem(video)).thenReturn(item, changed);
        assertThatThrownBy(() -> sync.synchronize("batch", video)).hasMessageContaining("媒体源身份变化");
        when(emby.subtitleMetadataItem(video)).thenReturn(changed);
        assertThatThrownBy(() -> sync.verifyPriorAttempt("batch", video)).hasMessageContaining("媒体源身份变化");
    }

    @Test void missingBundleAndChapterMismatchRefuseWithoutWrites() throws Exception {
        ((com.fasterxml.jackson.databind.node.ObjectNode) item).putArray("Chapters");
        assertThatThrownBy(() -> sync.synchronize("batch", video)).hasMessageContaining("章节");
        Files.delete(bundle);
        assertThatThrownBy(() -> sync.synchronize("batch", video)).hasMessageContaining("完整媒体信息快照");
        verify(emby, never()).syncSubtitleMetadata(anyString(), anyString(), any());
    }
    @Test void absentIntentAllowsFirstSyncAndChangedChapterFieldsBlockAcceptance() throws Exception {
        assertThat(sync.verifyPriorAttempt("batch", video)).isFalse();
        ((com.fasterxml.jackson.databind.node.ObjectNode) item.path("Chapters").get(0)).put("ImageTag", "original");
        JsonNode changed = item.deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode) changed.path("Chapters").get(0)).put("ImageTag", "changed");
        when(emby.subtitleMetadataItem(video)).thenReturn(item, changed);
        assertThatThrownBy(() -> sync.synchronize("batch", video)).hasMessageContaining("原媒体信息变化");
        when(emby.subtitleMetadataItem(video)).thenReturn(changed);
        assertThatThrownBy(() -> sync.verifyPriorAttempt("batch", video)).hasMessageContaining("原媒体信息变化");
        verify(emby, times(1)).syncSubtitleMetadata(anyString(), anyString(), any());
    }

    @Test void importedBundleKeepsAllCurrentChaptersAndInternalStreams() throws Exception {
        ((com.fasterxml.jackson.databind.node.ObjectNode) item.path("Chapters").get(0)).put("ImageTag", "chapter-art");
        sync.synchronize("batch", video);
        var payload = org.mockito.ArgumentCaptor.forClass(JsonNode.class);
        verify(emby).syncSubtitleMetadata(eq("42"), eq(video), payload.capture());
        assertThat(payload.getValue().get(0).path("Chapters")).isEqualTo(item.path("Chapters"));
        assertThat(payload.getValue().get(0).path("MediaSourceInfo").path("MediaStreams"))
                .isEqualTo(item.path("MediaSources").get(0).path("MediaStreams"));
    }
}
