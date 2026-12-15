package com.medianexus.orchestrator.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.medianexus.orchestrator.config.OpenListProperties;
import com.medianexus.orchestrator.dto.magnet.request.MovieMagnetIngestRequest;
import com.medianexus.orchestrator.dto.magnet.request.SeriesMagnetIngestRequest;
import com.medianexus.orchestrator.dto.resources.request.MovieReleaseOpenListIngestRequest;
import com.medianexus.orchestrator.dto.resources.request.SeriesReleaseOpenListIngestRequest;
import com.medianexus.orchestrator.dto.taskcenter.request.OpenListReleaseRetryRequest;
import com.medianexus.orchestrator.integration.guangya.GuangyaClient;
import com.medianexus.orchestrator.integration.guangya.TorrentFileTable;
import com.medianexus.orchestrator.integration.pansou.PanSouMagnetIdentity;
import com.medianexus.orchestrator.integration.openlist.OpenListFileInfo;
import com.medianexus.orchestrator.integration.guangya.GuangyaException;
import com.medianexus.orchestrator.integration.openlist.OpenListClient;
import com.medianexus.orchestrator.integration.prowlarr.ProwlarrClient;
import com.medianexus.orchestrator.mapper.*;
import com.medianexus.orchestrator.model.MovieMagnetIngestTask;
import com.medianexus.orchestrator.model.SeriesMagnetIngestTask;
import com.medianexus.orchestrator.model.User;
import com.medianexus.orchestrator.service.organization.LibraryOrganizer;
import com.medianexus.orchestrator.support.IngestTargetFixtures;
import java.util.List;
import java.util.concurrent.ExecutorService;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

class ReleaseSubmissionAcceptanceTest {
    private static final String MAGNET = "magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567";
    private final MovieMagnetIngestTaskMapper movies = mock(MovieMagnetIngestTaskMapper.class);
    private final SeriesMagnetIngestTaskMapper series = mock(SeriesMagnetIngestTaskMapper.class);
    private final MovieMagnetIngestTaskLogMapper movieLogs = mock(MovieMagnetIngestTaskLogMapper.class);
    private final UserActionQuotaService quota = mock(UserActionQuotaService.class);
    private final ExecutorService executor = mock(ExecutorService.class);
    private final OpenListClient downloads = mock(OpenListClient.class);
    private final User owner = new User();
    private MagnetIngestService ingest;
    private ProwlarrReleaseIngestService selected;

    @BeforeEach
    void setUp() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "movie"), MovieMagnetIngestTask.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "series"), SeriesMagnetIngestTask.class);
        owner.setId(1L);
        AuthService auth = mock(AuthService.class);
        when(auth.requireCurrentUser()).thenReturn(owner);
        OpenListProperties paths = new OpenListProperties();
        paths.setMovieRootPath("/movies");
        paths.setTvRootPath("/series");
        paths.setAnimePathTemplate("/anime/{title}/Season {season}");
        when(downloads.joinPath(anyString(), anyString())).thenAnswer(call -> call.getArgument(0) + "/" + call.getArgument(1));
        var organizer = mock(LibraryOrganizer.class);
        ingest = new MagnetIngestService(movies, movieLogs, series, mock(SeriesMagnetIngestTaskLogMapper.class),
                downloads, paths, new MovieSeriesFileRenameService(), organizer, organizer, organizer,
                auth, quota, mock(AutoSymlinkRefreshService.class), mock(MediaLibraryPresenceService.class),
                IngestTargetFixtures.legacy(), executor, mock(IngestTaskNotifier.class));
        var resolver = mock(GuangyaClient.class);
        when(resolver.resolve(anyString(), any())).thenThrow(new GuangyaException(GuangyaException.Reason.UNAVAILABLE, "超时"));
        ReflectionTestUtils.setField(ingest, "submissionSafety", new ReleaseSubmissionSafety(
                new ReleaseFileTables(resolver, mock(ProwlarrClient.class)),
                new ReleaseFileAssessment(new MovieSeriesFileRenameService(), new ReleaseTitleTagParser())));
        var prowlarr = mock(ProwlarrClient.class);
        when(prowlarr.resolveTorrent(any(), any())).thenReturn(new com.medianexus.orchestrator.integration.prowlarr.ResolvedTorrent(MAGNET, java.util.Optional.empty()));
        selected = new ProwlarrReleaseIngestService(auth, ingest,
                mock(AnimeMagnetIngestTaskService.class), mock(ReleaseCandidateComparison.class), new ReleaseFileTables(resolver, prowlarr));
    }

    @Test
    void rawMovieSeriesAnimeSeasonAndRetryRejectBeforeQuotaWritesOrDownload() {
        assertThatThrownBy(() -> ingest.createMovieTask(new MovieMagnetIngestRequest(MAGNET, "Arrival", null, 2016)))
                .hasMessageContaining("accept_unverified_risk");
        assertThatThrownBy(() -> ingest.createSeriesTask(new SeriesMagnetIngestRequest(MAGNET, "Show", null, 1)))
                .hasMessageContaining("accept_unverified_risk");
        assertThatThrownBy(() -> ingest.createAnimeSeasonSeriesTask(new SeriesMagnetIngestRequest(MAGNET, "Show", null, 1), ReleaseIngestMetadata.manual()))
                .hasMessageContaining("accept_unverified_risk");
        assertThatThrownBy(() -> ingest.createMovieRetryTask(movieTask(), MAGNET, chain())).hasMessageContaining("accept_unverified_risk");
        assertThatThrownBy(() -> ingest.createSeriesRetryTask(seriesTask(), MAGNET, chain())).hasMessageContaining("accept_unverified_risk");
        verifyNoInteractions(quota, executor, movieLogs);
        verify(movies, never()).insert(any(MovieMagnetIngestTask.class));
        verify(downloads, never()).addOfflineDownload(anyString(), anyString());
        verify(series, never()).insert(any(SeriesMagnetIngestTask.class));
    }

    @Test
    void rawPermissionReachesCommonSafetyAndWritesExplicitRiskLog() {
        ingest.createMovieTask(new MovieMagnetIngestRequest(MAGNET, "Arrival", null, 2016, null, true));
        verify(quota).consumeDailyContentCreate(eq(owner), any());
        verify(movies).insert(any(MovieMagnetIngestTask.class));
        ArgumentCaptor<com.medianexus.orchestrator.model.MovieMagnetIngestTaskLog> logs = ArgumentCaptor.forClass(com.medianexus.orchestrator.model.MovieMagnetIngestTaskLog.class);
        verify(movieLogs, times(2)).insert(logs.capture());
        assertThat(logs.getAllValues()).anySatisfy(log -> assertThat(log.getDetail()).contains("显式接受未核验风险"));
        // Worker is mocked: this suite never creates an actual download.
        verify(executor).submit(any(Runnable.class));
    }

    @Test
    void resolvedProwlarrMovieSelectedAndRetryCannotBypassCommonSafety() {
        var request = new MovieReleaseOpenListIngestRequest("Arrival", null, 2016, "Arrival 2016 1080p",
                "Indexer", null, 1, "opaque-ref", List.of("1080p"), List.of(), null, false);
        assertThatThrownBy(() -> selected.ingestSelectedMovie(request)).hasMessageContaining("accept_unverified_risk");
        assertThatThrownBy(() -> selected.ingestSelectedMovieRetry(movieTask(), new OpenListReleaseRetryRequest(
                request.releaseTitle(), request.indexer(), null, 1, request.downloadRef(), List.of("1080p"), List.of()), chain()))
                .hasMessageContaining("accept_unverified_risk");
        verifyNoInteractions(quota, executor);
        selected.ingestSelectedMovie(new MovieReleaseOpenListIngestRequest("Arrival", null, 2016, request.releaseTitle(),
                request.indexer(), null, 1, request.downloadRef(), List.of("1080p"), List.of(), null, true));
        verify(movies).insert(any(MovieMagnetIngestTask.class));
    }

    @Test
    void seriesAndAnimeSeasonSelectedPermissionAndRetryAreClosed() {
        for (String type : List.of("SERIES", "ANIME")) {
            assertThatThrownBy(() -> selected.ingestSelectedSeries(seriesRequest(type, false)))
                    .hasMessageContaining("accept_unverified_risk");
            selected.ingestSelectedSeries(seriesRequest(type, true));
        }
        verify(series, times(2)).insert(any(SeriesMagnetIngestTask.class));
        assertThatThrownBy(() -> selected.ingestSelectedSeriesRetry(seriesTask(), new OpenListReleaseRetryRequest(
                "Show S01 1080p", "Indexer", null, 1, "opaque", List.of("1080p"), List.of()), chain()))
                .hasMessageContaining("accept_unverified_risk");
        selected.ingestSelectedSeriesRetry(seriesTask(), new OpenListReleaseRetryRequest(
                "Show S01 1080p", "Indexer", null, 1, "opaque", List.of("1080p"), List.of(), true), chain());
        verify(series, times(3)).insert(any(SeriesMagnetIngestTask.class));
    }

    @Test
    void ownerIsolationCannotFallBackToTheLibraryWhenStagingIsUnavailable() {
        when(downloads.normalizePath(anyString())).thenAnswer(call -> call.getArgument(0));
        var safety = mock(ReleaseSubmissionSafety.class);
        when(safety.checkMovie(eq(42), eq(MAGNET), any(), any())).thenReturn("ISOLATED; reason=仅交付正片");
        ReflectionTestUtils.setField(ingest, "submissionSafety", safety);
        var request = new MovieMagnetIngestRequest(MAGNET, "Arrival", null, 2016, 42);
        assertThatThrownBy(() -> ingest.createMovieTaskForOwner(request, ReleaseIngestMetadata.manual(), owner))
                .hasMessageContaining("独立暂存区");
        verifyNoInteractions(quota, executor);
        var staging = mock(ManualIngestPaths.class);
        when(staging.enabled()).thenReturn(true);
        when(staging.media(anyString(), eq("MOVIE"), anyString())).thenAnswer(call -> "/MediaNexus-Ingest/" + call.getArgument(0));
        ReflectionTestUtils.setField(ingest, "manualPaths", staging);
        when(safety.checkManualMovie(eq(42), eq(MAGNET), any(), any())).thenReturn("MANUAL; reason=正片已核验");
        ingest.createMovieTaskForOwner(request, ReleaseIngestMetadata.manual(), owner);
        var saved = ArgumentCaptor.forClass(MovieMagnetIngestTask.class);
        verify(movies).insert(saved.capture());
        assertThat(saved.getValue().getTempPath()).isEqualTo("/MediaNexus-Ingest/" + saved.getValue().getId())
                .isNotEqualTo(saved.getValue().getSavePath());
        verify(quota).consumeDailyContentCreate(eq(owner), any());
        verify(downloads, never()).addOfflineDownload(anyString(), anyString());
    }

    @Test
    void webAndBackgroundUseSameStagingForOrdinarySeriesAndAnime() {
        when(downloads.normalizePath(anyString())).thenAnswer(call -> call.getArgument(0));
        var staging = mock(ManualIngestPaths.class);
        when(staging.enabled()).thenReturn(true);
        when(staging.media(anyString(), anyString(), anyString())).thenAnswer(call -> "/MediaNexus-Ingest/" + call.getArgument(0));
        ReflectionTestUtils.setField(ingest, "manualPaths", staging);
        ReflectionTestUtils.setField(ingest, "offlineScheduler", mock(OfflineIngestScheduler.class));
        var safety = mock(ReleaseSubmissionSafety.class);
        when(safety.checkManualSeries(eq(42), eq(MAGNET), any(), any())).thenReturn("MANUAL; reason=已齐集");
        ReflectionTestUtils.setField(ingest, "submissionSafety", safety);
        var request = new SeriesMagnetIngestRequest(MAGNET, "Show", null, 1, 42);
        var release = ReleaseIngestMetadata.manual().selectedRelease(null);
        ingest.createSeriesTask(request, release);
        ingest.createSeriesTaskForOwner(request, release, owner);
        ingest.createAnimeSeasonSeriesTask(request, release);
        ingest.createAnimeSeasonTaskForOwner(request, release, owner);
        var saved = ArgumentCaptor.forClass(SeriesMagnetIngestTask.class);
        verify(series, times(4)).insert(saved.capture());
        var tasks = saved.getAllValues();
        assertThat(tasks).extracting(SeriesMagnetIngestTask::getTempPath).doesNotHaveDuplicates();
        assertThat(tasks).allSatisfy(task -> assertThat(task.getTempPath())
                .isEqualTo("/MediaNexus-Ingest/" + task.getId()).isNotEqualTo(task.getSavePath()));
        assertThat(tasks.get(0).getSavePath()).isEqualTo(tasks.get(1).getSavePath());
        assertThat(tasks.get(2).getSavePath()).isEqualTo(tasks.get(3).getSavePath());
        verify(safety, times(4)).checkManualSeries(eq(42), eq(MAGNET), any(),
                argThat(m -> m.episodeMatches() != null && !m.acceptUnverifiedRisk()));
        verify(safety, never()).checkSeries(any(), any(), any(), any());
    }

    @Test
    void wholeSeasonUsesWebEvidenceAndRechecksActualFilesBeforePublishing() {
        var tables = mock(ReleaseFileTables.class);
        var rename = new MovieSeriesFileRenameService();
        var tags = new ReleaseTitleTagParser();
        var safety = new ReleaseSubmissionSafety(tables, new ReleaseFileAssessment(rename, tags));
        var aliases = mock(SeriesReleaseAliases.class);
        var target = ReleaseTarget.of("Show", null, null, null, 1, null);
        when(aliases.enrich(42, target)).thenReturn(new ReleaseTarget(List.of("Show"), null, 1, null, 2));
        ReflectionTestUtils.setField(safety, "seriesAliases", aliases);
        var release = new ReleaseIngestMetadata("PANSOU", "Show S01 1080p", null, null, null, MAGNET,
                List.of("1080p"), List.of()).selectedRelease(null);
        when(tables.resolve(eq(MAGNET), any())).thenThrow(new GuangyaException(GuangyaException.Reason.UNAVAILABLE, "超时"));
        assertThatThrownBy(() -> safety.checkManualSeries(42, MAGNET, target, release))
                .hasMessageContaining("未取得文件清单");
        long size = 104857600L;
        var entries = List.of(new TorrentFileTable.Entry("Show S01/Show.S01E01.mkv", size),
                new TorrentFileTable.Entry("Show S01/Show.S01E02.mkv", size),
                new TorrentFileTable.Entry("最新域名及域名找回.txt", 619L));
        var table = new TorrentFileTable(PanSouMagnetIdentity.fromUrl(MAGNET).orElseThrow(), "Show S01", entries, size * 2 + 619);
        doReturn(new ReleaseFileTables.Evidence(table, "test")).when(tables).resolve(eq(MAGNET), any());
        String evidence = safety.checkManualSeries(42, MAGNET, target, release);
        var planner = new ManualIngestPlanner(rename, tags, mock(MovieReleaseAliases.class), aliases);
        var receipt = new ManualIngestPlanner.Input("TV", 42, "Show", null, null, 1, "Show S01 1080p",
                ReleaseSubmissionSafety.requireWholeSeason(evidence));
        var files = List.of(new OpenListFileInfo("Show.S01E01.mkv", size, false, "/stage/Show S01"),
                new OpenListFileInfo("Show.S01E02.mkv", size, false, "/stage/Show S01"));
        var choice = new com.medianexus.orchestrator.dto.resources.request.SeriesReleaseOpenListIngestRequest.Selection(
                java.util.Map.of(ManualReleaseFiles.fileKey("Show.S01E01.mkv", size), 1,
                        ManualReleaseFiles.fileKey("Show.S01E02.mkv", size), 2), false, false);
        var selected = safety.checkManualSeries(42, MAGNET, target, release.forSelection(choice, null));
        assertThat(evidence.lines().skip(1).toList()).isEqualTo(selected.lines().skip(1).toList());
        assertThat(evidence).contains("assigned=1", "assigned=2");
        var web = new ManualIngestPlanner.Input("TV", 42, "Show", null, null, 1, "Show S01 1080p", selected);
        var actual = planner.plan("/stage", "/target", files, receipt);
        assertThat(actual.verdict()).isEqualTo("PASS");
        assertThat(actual.plan()).isEqualTo(planner.plan("/stage", "/target", files, web).plan());
        assertThat(planner.plan("/stage", "/target", files.subList(0, 1), receipt).verdict()).isEqualTo("STOP");
    }

    @Test
    void ownerAutomationCannotBorrowManualRiskPermission() {
        var permission = ReleaseIngestMetadata.manual().withUnverifiedRisk(true);
        assertThatThrownBy(() -> ingest.createMovieTaskForOwner(new MovieMagnetIngestRequest(MAGNET, "Arrival", null, 2016, null, true), permission, owner))
                .hasMessageContaining("accept_unverified_risk");
        assertThatThrownBy(() -> ingest.createSeriesTaskForOwner(new SeriesMagnetIngestRequest(MAGNET, "Show", null, 1, null, true), permission, owner))
                .hasMessageContaining("accept_unverified_risk");
        assertThatThrownBy(() -> ingest.createAnimeSeasonTaskForOwner(new SeriesMagnetIngestRequest(MAGNET, "Show", null, 1, null, true), permission, owner))
                .hasMessageContaining("accept_unverified_risk");
        verifyNoInteractions(quota, executor);
    }

    @Test
    void ownerReleaseAutomationDiscardsExplicitPermissionForAllProducts() {
        assertThatThrownBy(() -> selected.ingestSelectedMovieForOwner(confirmedMovieRequest(true), owner))
                .hasMessageContaining("accept_unverified_risk");
        assertThatThrownBy(() -> selected.ingestSelectedAnimeForOwner(seriesRequest("ANIME", true), owner))
                .hasMessageContaining("accept_unverified_risk");
        assertThatThrownBy(() -> selected.ingestSelectedSeriesForOwner(seriesRequest("SERIES", true), owner))
                .hasMessageContaining("accept_unverified_risk");
        verifyNoInteractions(quota, executor);
    }

    @Test
    void confirmedOwnerRequiresExplicitPermissionAndPreservesItForAllProducts() {
        assertThatThrownBy(() -> selected.ingestConfirmedMovieForOwner(confirmedMovieRequest(false), owner))
                .hasMessageContaining("accept_unverified_risk");
        assertThatThrownBy(() -> selected.ingestConfirmedAnimeForOwner(seriesRequest("ANIME", false), owner))
                .hasMessageContaining("accept_unverified_risk");
        assertThatThrownBy(() -> selected.ingestConfirmedSeriesForOwner(seriesRequest("SERIES", false), owner))
                .hasMessageContaining("accept_unverified_risk");
        verifyNoInteractions(quota, executor);

        selected.ingestConfirmedMovieForOwner(confirmedMovieRequest(true), owner);
        selected.ingestConfirmedAnimeForOwner(seriesRequest("ANIME", true), owner);
        selected.ingestConfirmedSeriesForOwner(seriesRequest("SERIES", true), owner);
        verify(movies).insert(any(MovieMagnetIngestTask.class));
        verify(series, times(2)).insert(any(SeriesMagnetIngestTask.class));
        verify(quota, times(3)).consumeDailyContentCreate(eq(owner), any());
        verify(executor, times(3)).submit(any(Runnable.class));
    }

    @Test
    void confirmedOwnerCannotOverrideKnownConflicts() {
        var movie = new MovieReleaseOpenListIngestRequest("Arrival", null, 2016, "Arrival 2017 1080p",
                "Indexer", null, 1, "opaque", List.of("1080p"), List.of(), null, true);
        assertThatThrownBy(() -> selected.ingestConfirmedMovieForOwner(movie, owner))
                .hasMessageContaining("年份");
        String seriesMagnet = "magnet:?xt=urn:btih:1123456789abcdef0123456789abcdef01234567";
        var anime = new SeriesReleaseOpenListIngestRequest("Show", null, 1, "ANIME", "Show S02 1080p",
                "Indexer", null, null, seriesMagnet, List.of("1080p"), List.of(), null, true);
        assertThatThrownBy(() -> selected.ingestConfirmedAnimeForOwner(anime, owner)).hasMessageContaining("季");
        assertThatThrownBy(() -> selected.ingestConfirmedSeriesForOwner(anime, owner)).hasMessageContaining("季");
        verifyNoInteractions(quota, executor);
        verify(movies, never()).insert(any(MovieMagnetIngestTask.class));
        verify(series, never()).insert(any(SeriesMagnetIngestTask.class));
    }

    @Test
    void confirmedOwnerStillRejectsAnActiveDuplicateBeforeInsertion() {
        when(movies.selectOne(any())).thenReturn(movieTask());
        when(series.selectOne(any())).thenReturn(seriesTask());
        assertThatThrownBy(() -> selected.ingestConfirmedMovieForOwner(confirmedMovieRequest(true), owner))
                .hasMessageContaining("相同 magnet");
        assertThatThrownBy(() -> selected.ingestConfirmedAnimeForOwner(seriesRequest("ANIME", true), owner))
                .hasMessageContaining("相同 magnet");
        assertThatThrownBy(() -> selected.ingestConfirmedSeriesForOwner(seriesRequest("SERIES", true), owner))
                .hasMessageContaining("相同 magnet");
        verifyNoInteractions(quota, executor);
    }

    private MovieReleaseOpenListIngestRequest confirmedMovieRequest(boolean accepted) {
        return new MovieReleaseOpenListIngestRequest("Arrival", null, 2016, "Arrival 2016 1080p",
                "Indexer", null, null, "magnet:?xt=urn:btih:2123456789abcdef0123456789abcdef01234567",
                List.of("1080p"), List.of(), null, accepted);
    }


    private SeriesReleaseOpenListIngestRequest seriesRequest(String type, boolean accepted) {
        return new SeriesReleaseOpenListIngestRequest("Show", null, 1, type, "Show S01 1080p", "Indexer",
                null, 1, "opaque", List.of("1080p"), List.of(), null, accepted);
    }
    private MovieMagnetIngestTask movieTask() {
        var task = new MovieMagnetIngestTask(); task.setTitle("Arrival"); task.setYear(2016); task.setSavePath("/movies/Arrival (2016)"); return task;
    }
    private SeriesMagnetIngestTask seriesTask() {
        var task = new SeriesMagnetIngestTask(); task.setTitle("Show"); task.setSeasonNumber(1); task.setSavePath("/series/Show/Season 1"); return task;
    }
    private TaskRetryReference chain() { return new TaskRetryReference("group", "MOVIE", "old"); }
}
