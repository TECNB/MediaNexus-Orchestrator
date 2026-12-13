package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.mapper.MovieMagnetIngestTaskLogMapper;
import com.medianexus.orchestrator.mapper.SeriesMagnetIngestTaskLogMapper;
import com.medianexus.orchestrator.model.MovieMagnetIngestTaskLog;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class IngestTaskEventsTest {
    @Test void writesAnimeOrganizationBoundaryOnlyOnce() {
        var events = new IngestTaskEvents(mock(MovieMagnetIngestTaskLogMapper.class),
                mock(SeriesMagnetIngestTaskLogMapper.class), new ObjectMapper());
        var anime = mock(com.medianexus.orchestrator.mapper.AnimeMagnetIngestTaskLogMapper.class);
        org.springframework.test.util.ReflectionTestUtils.setField(events, "anime", anime);
        when(anime.selectCount(any())).thenReturn(0L, 1L);
        events.milestone("anime", "task", "organizing", "文件整理完成", null);
        events.milestone("anime", "task", "organizing", "文件整理完成", null);
        var captured = ArgumentCaptor.forClass(com.medianexus.orchestrator.model.AnimeMagnetIngestTaskLog.class);
        verify(anime).insert(captured.capture());
        assertThat(captured.getValue().getTaskId()).isEqualTo("task");
        assertThat(captured.getValue().getMessage()).isEqualTo("文件整理完成");
        assertThat(captured.getValue().getCreatedAt()).isNotNull();
    }
    @Test void alwaysCollectsDebugWithOnlyAllowedFieldsAndRestoresRecoveryContext() throws Exception {
        var movies = mock(MovieMagnetIngestTaskLogMapper.class);
        var series = mock(SeriesMagnetIngestTaskLogMapper.class);
        var json = new ObjectMapper();
        var events = new IngestTaskEvents(movies, series, json);
        try (var context = IngestStageTiming.task("movie", "task-id")) {
            events.debugCurrent("pat.http", Map.of("provider", "PIKPAK_PAT", "endpoint", "/drive/v1/files?token=secret",
                    "token", "secret", "cookie", "session", "body", "magnet:?private=1", "duration_ms", 12));
        }
        var captured = ArgumentCaptor.forClass(MovieMagnetIngestTaskLog.class);
        verify(movies).insert(captured.capture());
        var row = captured.getValue();
        assertThat(row.getLevel()).isEqualTo("DEBUG");
        assertThat(row.getStage()).isEqualTo("debug.pat.http");
        assertThat(row.getTaskId()).isEqualTo("task-id");
        assertThat(row.getDetail()).doesNotContain("secret", "session", "magnet", "cookie");
        assertThat(json.readTree(row.getDetail()).path("endpoint").asText()).isEqualTo("/drive/v1/files");
        assertThatCode(() -> java.time.Instant.parse(json.readTree(row.getDetail()).path("event_at").asText())).doesNotThrowAnyException();
        assertThat(IngestStageTiming.context()).isNull();
    }
    @Test void actionFieldsRetainFilePathsWithoutCollectingSecretsOrSignedUrls() throws Exception {
        var movies = mock(MovieMagnetIngestTaskLogMapper.class);
        var json = new ObjectMapper();
        var events = new IngestTaskEvents(movies, mock(SeriesMagnetIngestTaskLogMapper.class), json);
        events.debug("movie", "id", "organization.action", Map.of("result", "SENT", "operation_id", "stable-hash",
                "file_id", "official-id", "source_path", "/电影/Old Name (2026).mkv", "target_path", "/电影/New Name.mkv",
                "parent_id", "parent-id", "token", "secret", "cookie", "session", "body", "private"));
        var captured = ArgumentCaptor.forClass(MovieMagnetIngestTaskLog.class);
        verify(movies).insert(captured.capture());
        var detail = json.readTree(captured.getValue().getDetail());
        assertThat(detail.path("file_id").asText()).isEqualTo("official-id");
        assertThat(detail.path("parent_id").asText()).isEqualTo("parent-id");
        assertThat(detail.path("source_path").asText()).isEqualTo("/电影/Old Name (2026).mkv");
        assertThat(detail.path("target_path").asText()).isEqualTo("/电影/New Name.mkv");
        assertThat(detail.toString()).doesNotContain("secret", "session", "private");
        clearInvocations(movies);
        events.debug("movie", "id", "organization.action", Map.of("source_path", "https://host/file?signature=secret",
                "target_path", "/file?signature=secret"));
        verify(movies).insert(captured.capture());
        assertThat(captured.getValue().getDetail()).doesNotContain("signature", "secret");
    }

    @Test void loggingFailureCannotTurnAcceptedWriteIntoFailure() {
        var movies = mock(MovieMagnetIngestTaskLogMapper.class);
        doThrow(new IllegalStateException("log down")).when(movies).insert(any(MovieMagnetIngestTaskLog.class));
        var events = new IngestTaskEvents(movies, mock(SeriesMagnetIngestTaskLogMapper.class), new ObjectMapper());
        assertThatCode(() -> events.debug("movie", "id", "pat.http", Map.of("result", "OK"))).doesNotThrowAnyException();
    }
}
