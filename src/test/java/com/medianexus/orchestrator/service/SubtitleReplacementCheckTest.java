package com.medianexus.orchestrator.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.integration.emby.EmbyClient;
import com.medianexus.orchestrator.integration.openlist.OpenListClient;
import com.medianexus.orchestrator.support.IngestTargetFixtures;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SubtitleReplacementCheckTest {
    @TempDir Path temp;

    @Test
    void verifiesExactCloudAndIndexedPathsBeforeReplacingAndRemovesLocalCopy() throws Exception {
        var cloud = mock(OpenListClient.class);
        var emby = mock(EmbyClient.class);
        var fixtures = new IngestTargetFixtures(); fixtures.useDefault("new");
        when(cloud.joinPath(anyString(), anyString())).thenAnswer(c -> c.getArgument(0) + "/" + c.getArgument(1));
        doAnswer(c -> { Files.writeString(c.getArgument(2), "old subtitle"); return null; })
                .when(cloud).readSubtitle(eq("/new/Movies/Movie/Film.zh-CN.srt"), eq("old-id"), any());
        doAnswer(c -> { assertThat(Files.readString(c.getArgument(2))).isEqualTo("old subtitle"); return null; })
                .when(emby).verifyExistingSubtitleContent(eq("/strm/new/Movies/Movie/Film.strm"),
                        eq(Set.of("/strm/new/Movies/Movie/Film.zh-CN.srt", "/mount/new/Movies/Movie/Film.zh-CN.srt")), any(), eq("zh-CN"));
        var check = new SubtitleReplacementCheck(cloud, emby, fixtures.registry, new ObjectMapper());
        check.verify("MOVIE", "/new/Movies/Movie", "Film.zh-CN.srt", "old-id", temp);
        verify(emby).verifyExistingSubtitleContent(anyString(), anySet(), any(), eq("zh-CN"));
        try (var files = Files.list(temp)) { assertThat(files.toList()).isEmpty(); }
        verify(cloud, never()).replaceFile(any(), anyString(), anyString());
    }

    @Test
    void rejectsUnregisteredPlaybackBindingBeforeCloudRead() {
        var cloud = mock(OpenListClient.class);
        var emby = mock(EmbyClient.class);
        var check = new SubtitleReplacementCheck(cloud, emby, new IngestTargetFixtures().registry, new ObjectMapper());
        assertThatThrownBy(() -> check.verify("MOVIE", "/movies/Movie", "Film.zh-CN.srt", "old-id", temp))
                .hasMessageContaining("缺少已登记播放路径");
        verifyNoInteractions(cloud, emby);
    }
}
