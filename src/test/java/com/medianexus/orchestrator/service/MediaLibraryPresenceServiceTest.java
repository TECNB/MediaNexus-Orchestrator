package com.medianexus.orchestrator.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.dto.resources.response.MediaLibraryPresenceResponse;
import com.medianexus.orchestrator.integration.emby.EmbyCatalogItem;
import com.medianexus.orchestrator.integration.emby.EmbyClient;
import com.medianexus.orchestrator.integration.emby.EmbyClientException;
import com.medianexus.orchestrator.model.User;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class MediaLibraryPresenceServiceTest {

    private final EmbyClient embyClient = mock(EmbyClient.class);
    private final AnimeMagnetSearchService animeSearchService = mock(AnimeMagnetSearchService.class);
    private final AuthService authService = mock(AuthService.class);
    private final MediaLibraryDeletionWorkflow deletionWorkflow = mock(MediaLibraryDeletionWorkflow.class);
    private final MediaLibraryPresenceService service = new MediaLibraryPresenceService(
            embyClient,
            animeSearchService,
            authService,
            deletionWorkflow
    );

    @BeforeEach
    void setUp() {
        when(authService.requireCurrentUser()).thenReturn(new User());
    }

    @Test void visibleTaskUsesOwnerAndActualType() throws Exception {
        var user = new User();
        user.setId(73L);
        when(authService.requireCurrentUser()).thenReturn(user);
        var tasks = mock(com.medianexus.orchestrator.mapper.MediaLibraryPresenceTaskMapper.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "taskMapper", tasks);
        when(tasks.findActiveSeriesTask(42, 3, null))
                .thenReturn(new MediaLibraryPresenceResponse.ActiveTask("abc", "anime"));
        assertThat(service.check("series", 42, null, 3).activeTaskId()).isNull();
        org.mockito.Mockito.verify(tasks).findActiveSeriesTask(42, 3, 73L);
        user.setRole("ADMIN");
        var json = new com.fasterxml.jackson.databind.ObjectMapper().valueToTree(service.check("series", 42, null, 3));
        assertThat(json.path("active_task_type").asText()).isEqualTo("anime");
        assertThat(json.path("active_task_id").asText()).isEqualTo("abc");
        assertThat(json.has("activeTask")).isFalse();
    }

    @Test void administratorUsesVersionInventoryWithoutLegacyFallback() {
        var admin = new User();
        admin.setRole("ADMIN");
        when(authService.requireCurrentUser()).thenReturn(admin);
        var replacement = mock(ManualReplacement.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "replacement", replacement);
        var stock = new VersionInventory("rev", List.of(new MediaVersion.Stock("id", "1080p", null, List.of())), java.util.Map.of());
        when(replacement.inventory("MOVIE", 42, null, null)).thenReturn(stock);
        when(replacement.inventory("MOVIE", 42, null, "/target")).thenReturn(stock);
        assertThat(service.checkManual("movie", 42, null, null, "MOVIE").versions()).hasSize(1);
        service.requireVersion("MOVIE", 42, null, "/target", "add:rev");
        assertThat(service.checkManual("movie", 43, null, null, "MOVIE").exists()).isFalse();
        org.mockito.Mockito.verify(authService).requireAdminUser();
        org.mockito.Mockito.verify(replacement, org.mockito.Mockito.never()).previewVersion("MOVIE", 43, null);
    }

    @Test void forgedVersionNeverReadsOrWritesStock() {
        var replacement = mock(ManualReplacement.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "replacement", replacement);
        when(authService.requireAdminUser()).thenThrow(new SecurityException("forbidden"));
        assertThatThrownBy(() -> service.requireVersion("MOVIE", 42, null, "/target", "add:" + "a".repeat(64)))
                .isInstanceOf(SecurityException.class);
        org.mockito.Mockito.verifyNoInteractions(replacement);
    }

    @Test
    void manualPreviewAndAdmissionRefuseConflictOrUnavailableEvidence() {
        var replacement = mock(ManualReplacement.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "replacement", replacement);
        when(replacement.previewVersion("TV", 42, 2)).thenReturn("a".repeat(64)).thenThrow(new ManualReplacement.Conflict("禁止跨盘替换"));
        var allowed = service.checkManual("series", 42, null, 2, "TV");
        assertThat(allowed.exists()).isTrue();
        assertThat(allowed.replacementVersion()).isNull();
        assertThat(allowed.manualReplacementEnabled()).isTrue();
        var refused = service.checkManual("series", 42, null, 2, "TV");
        assertThat(refused.replacementConflict()).contains("跨盘");
        assertThat(refused.manualReplacementEnabled()).isFalse();
        when(replacement.existingAt("TV", 42, 2, "/target")).thenThrow(new ManualReplacement.Conflict("禁止跨盘替换"))
                .thenThrow(new EmbyClientException("unavailable"));
        assertThatThrownBy(() -> service.requireManualDestination("TV", 42, 2, "/target"))
                .isInstanceOf(BusinessException.class).hasMessageContaining("跨盘");
        assertThatThrownBy(() -> service.requireManualDestination("TV", 42, 2, "/target"))
                .isInstanceOf(BusinessException.class).hasMessageContaining("暂时无法核实");
        assertThatThrownBy(() -> service.checkManual("series", 42, null, 2, "MOVIE"))
                .isInstanceOf(BusinessException.class).hasMessageContaining("类别");
    }

    @Test
    void reportsMoviePresentByTmdbId() {
        when(embyClient.findMoviesByTmdbId(36557)).thenReturn(List.of(
                new EmbyCatalogItem("movie-1", "007：大战皇家赌场", "Movie", "/movies/Casino Royale", null)
        ));

        MediaLibraryPresenceResponse response = service.check("movie", 36557, null, null);

        assertThat(response.checkAvailable()).isTrue();
        assertThat(response.exists()).isTrue();
        assertThat(response.matchedTitle()).isEqualTo("007：大战皇家赌场");
    }

    @Test
    void reportsOnlyTheSelectedSeriesSeasonPresent() {
        when(embyClient.findSeriesByTmdbId(93370)).thenReturn(List.of(
                new EmbyCatalogItem("series-1", "杀不死", "Series", "/tv/Sha bu si", null)
        ));
        when(embyClient.listSeriesSeasons("series-1")).thenReturn(List.of(
                new EmbyCatalogItem("season-1", "Season 1", "Season", "/tv/Sha bu si/Season 1", 1)
        ));

        assertThat(service.check("series", 93370, null, 1).exists()).isTrue();
        assertThat(service.check("series", 93370, null, 2).exists()).isFalse();
    }

    @Test
    void resolvesManualAnimeBangumiIdentityBeforeCheckingSeason() {
        when(animeSearchService.resolveTmdbId("400602")).thenReturn(209867);
        when(embyClient.findSeriesByTmdbId(209867)).thenReturn(List.of(
                new EmbyCatalogItem("series-2", "葬送的芙莉莲", "Series", "/anime/Frieren", null)
        ));
        when(embyClient.listSeriesSeasons("series-2")).thenReturn(List.of(
                new EmbyCatalogItem("season-2", "Season 2", "Season", "/anime/Frieren/Season 2", 2)
        ));

        MediaLibraryPresenceResponse response = service.check("series", null, "400602", 2);

        assertThat(response.tmdbId()).isEqualTo(209867);
        assertThat(response.exists()).isTrue();
    }

    @Test
    void keepsPresenceCheckNonBlockingWhenEmbyIsUnavailable() {
        when(embyClient.findMoviesByTmdbId(36557)).thenThrow(new EmbyClientException("offline"));

        MediaLibraryPresenceResponse response = service.check("movie", 36557, null, null);

        assertThat(response.checkAvailable()).isFalse();
        assertThat(response.exists()).isFalse();
    }

    @Test
    void rejectsMovieIngestWhenMovieAlreadyExists() {
        when(embyClient.findMoviesByTmdbId(36557)).thenReturn(List.of(
                new EmbyCatalogItem("movie-1", "007：大战皇家赌场", "Movie", "/movies/Casino Royale", null)
        ));

        assertThatThrownBy(() -> service.requireMovieAbsent(36557))
                .isInstanceOfSatisfying(BusinessException.class, exception -> {
                    assertThat(exception.getHttpStatus()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(exception.getMessage())
                            .isEqualTo("Emby 媒体库中已存在《007：大战皇家赌场》，禁止重复入库");
                });
    }

    @Test
    void rejectsOnlyTheExistingSeriesSeason() {
        when(embyClient.findSeriesByTmdbId(93370)).thenReturn(List.of(
                new EmbyCatalogItem("series-1", "杀不死", "Series", "/tv/Sha bu si", null)
        ));
        when(embyClient.listSeriesSeasons("series-1")).thenReturn(List.of(
                new EmbyCatalogItem("season-1", "Season 1", "Season", "/tv/Sha bu si/Season 1", 1)
        ));

        assertThatThrownBy(() -> service.requireSeriesSeasonAbsent(93370, 1))
                .isInstanceOfSatisfying(BusinessException.class, exception -> {
                    assertThat(exception.getHttpStatus()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(exception.getMessage())
                            .isEqualTo("Emby 媒体库中已存在《杀不死》第 1 季，禁止重复入库");
                });
        service.requireSeriesSeasonAbsent(93370, 2);
    }

    @Test
    void allowsReingestAfterCloudAndLocalStrmDeletion() {
        when(embyClient.findSeriesByTmdbId(93370)).thenReturn(List.of(
                new EmbyCatalogItem("series-1", "杀不死", "Series", "/tv/Sha bu si", null)
        ));
        when(embyClient.listSeriesSeasons("series-1")).thenReturn(List.of(
                new EmbyCatalogItem("season-1", "Season 1", "Season", "/tv/Sha bu si/Season 1", 1)
        ));
        when(deletionWorkflow.reingestAllowed("season-1")).thenReturn(true);

        assertThat(service.check("series", 93370, null, 1).exists()).isFalse();
    }
}
