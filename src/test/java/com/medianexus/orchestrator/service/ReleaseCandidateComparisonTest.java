package com.medianexus.orchestrator.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.medianexus.orchestrator.dto.resources.request.*;
import com.medianexus.orchestrator.dto.resources.response.*;
import com.medianexus.orchestrator.integration.guangya.*;
import com.medianexus.orchestrator.integration.pansou.*;
import com.medianexus.orchestrator.integration.prowlarr.ProwlarrClient;
import com.medianexus.orchestrator.model.User;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ReleaseCandidateComparisonTest {
    private final PanSouClient client = mock(PanSouClient.class);
    private final GuangyaClient guangya = mock(GuangyaClient.class);
    private final AuthService auth = mock(AuthService.class);
    private final ReleaseTitleTagParser tags = new ReleaseTitleTagParser();
    private final SettingsService settings = mock(SettingsService.class);
    private final ProwlarrReleaseSearchCache prowlarr = mock(ProwlarrReleaseSearchCache.class);
    private final ProwlarrClient originalClient = mock(ProwlarrClient.class);
    private final ReleaseFileTables tables = new ReleaseFileTables(guangya, originalClient);
    private final ReleaseCandidateComparison search = new ReleaseCandidateComparison(
            new ReleaseCandidateDiscovery(client, prowlarr, settings, tags, tables), tags, tables,
            new ReleaseFileAssessment(new MovieSeriesFileRenameService(), tags), auth);
    private final SeriesReleaseSearchRequest request = new SeriesReleaseSearchRequest(null, null, null, "Show", "Original", 1, "1080p");

    @BeforeEach void setup() {
        when(settings.usesPanSouForMagnetSearch()).thenReturn(true);
        when(client.searchMagnets(any())).thenReturn(new PanSouSearchResult(List.of()));
        User user = new User(); user.setId(1L); when(auth.requireCurrentUser()).thenReturn(user);
        when(guangya.resolve(anyString(), any())).thenAnswer(call -> table(call.getArgument(0), "Show Season 1 1080p", "Show.S01E01.1080p.mkv"));
        when(originalClient.resolveTorrent(any(), any())).thenThrow(new com.medianexus.orchestrator.integration.prowlarr.ProwlarrClientException(
                com.medianexus.orchestrator.integration.prowlarr.ProwlarrClientException.Reason.MAGNET_RESOLUTION, "无原始文件表"));
    }
    @AfterEach void close() { search.close(); }

    @Test void backgroundSearchUsesWebSourcesAndKeepsTheRequestedAlias() {
        when(client.searchMagnets(any())).thenReturn(new PanSouSearchResult(List.of(entry(1, "Arrival 2016 1080p", null))));
        when(guangya.resolve(eq(magnet(1)), any())).thenReturn(table(magnet(1), "Arrival 2016 1080p", "Arrival.2016.1080p.mkv"));
        var progress = new ArrayList<ProwlarrReleaseIngestService.ReleaseSearchProgress>();
        var result = search.automaticMovie(new MovieReleaseRecommendationRequest(null, null,
                "Arrival", "Original", 2016, "1080p"), "降临", false, progress::add);
        assertThat(result.item().downloadRef()).isEqualTo(magnet(1));
        assertThat(progress).extracting(ProwlarrReleaseIngestService.ReleaseSearchProgress::source)
                .containsExactlyInAnyOrder("PanSou", "PanSou", "Prowlarr", "Prowlarr");
        verify(client).searchMagnets(argThat(command -> "降临".equals(command.keyword())));
    }

    @Test void weComMovieUsesBothSourcesAndReportsPackageWithoutEpisodeCount() {
        search.shareSubmissionEvidence(new ReleaseSubmissionSafety(tables, new ReleaseFileAssessment(new MovieSeriesFileRenameService(), tags)));
        when(client.searchMagnets(any())).thenReturn(new PanSouSearchResult(List.of(entry(1, "Arrival 2016 1080p", null))));
        when(guangya.resolve(eq(magnet(1)), any())).thenReturn(table(magnet(1), "Arrival 2016 1080p", "Arrival.2016.1080p.mkv"));
        var progress = new ArrayList<ProwlarrReleaseIngestService.ReleaseSearchProgress>();
        var result = search.recommendPreferredMovie(new MovieReleaseRecommendationRequest(null, null,
                "Arrival", null, 2016, "2160p"), progress::add);
        assertThat(progress).extracting(ProwlarrReleaseIngestService.ReleaseSearchProgress::source)
                .containsExactlyInAnyOrder("PanSou", "PanSou", "Prowlarr", "Prowlarr");
        assertThat(ReleasePreference.summary(result.item(), false)).contains("总容量", "正片", "1 个文件", "PanSou", "1080p")
                .doesNotContain("集数", "magnet:");
    }

    @Test void moviePrefersTwentyDecimalGbWithoutHidingOrRejectingLargerFeatures() throws Exception {
        search.shareSubmissionEvidence(new ReleaseSubmissionSafety(tables, new ReleaseFileAssessment(new MovieSeriesFileRenameService(), tags)));
        var large = entry(1, "Arrival 2016 2160p", 20_000_000_001L);
        var preferred = entry(2, "Arrival 2016 1080p", 21_000_000_000L);
        when(client.searchMagnets(any())).thenReturn(new PanSouSearchResult(List.of(large, preferred)));
        doAnswer(call -> {
            String link = call.getArgument(0);
            boolean bigger = link.equals(magnet(1));
            long bytes = bigger ? 20_000_000_001L : 20_000_000_000L;
            String title = bigger ? large.note() : preferred.note();
            return new TorrentFileTable(PanSouMagnetIdentity.fromUrl(link).orElseThrow(), title,
                    List.of(new TorrentFileTable.Entry(title + ".mkv", bytes),
                            new TorrentFileTable.Entry("poster.jpg", 1000L)), bytes + 1000);
        }).when(guangya).resolve(anyString(), any());
        var request = new MovieReleaseRecommendationRequest(null, null, "Arrival", null, 2016, "2160p");
        var auto = search.recommendPreferredMovie(request, ignored -> {});
        assertThat(auto.items()).extracting(ProwlarrReleaseItemResponse::downloadRef).containsExactly(magnet(2), magnet(1));
        var web = search.previewMovie(request);
        assertThat(web.items()).extracting(ProwlarrReleaseItemResponse::downloadRef).containsExactly(magnet(1), magnet(2));
        assertThat(web.comparison().recommendedRef()).isEqualTo(magnet(2));
        assertThat(web.item().downloadRef()).isEqualTo(magnet(2));
        when(client.searchMagnets(any())).thenReturn(new PanSouSearchResult(List.of(large)));
        assertThat(search.recommendPreferredMovie(request, ignored -> {}).item().downloadRef()).isEqualTo(magnet(1));
    }

    @Test void weComIdealUsesOnlyEpisodeBytesAndBilingualWinsTies() {
        var item = new ProwlarrReleaseItemResponse("Show CHS", 9000000000L, null, null, null, "source", null,
                null, magnet(1), List.of("1080p"), List.of(), List.of(), null, null);
        for (long bytes : List.of(799999999L, 800000000L, 1300000000L, 1300000001L)) {
            var evidence = new ReleaseFileEvidence("RECOMMENDABLE", "ok", 9000000000L, 2 * bytes, 2, false, false);
            assertThat(ReleasePreference.ideal(item.withEvidence(evidence, item.resolutionTags())))
                    .isEqualTo(bytes >= 800000000L && bytes <= 1300000000L);
        }
        assertThat(ReleasePreference.subtitles("English CHS-ENG")).isGreaterThan(ReleasePreference.subtitles("English CHS"));
        assertThat(ReleasePreference.subtitles("English")).isZero();
    }

    @Test void weComDistinguishesFailedDiscoveryFromEmpty() {
        var target = new ReleaseTarget(List.of("Show"), null, 1, "2160p", 1);
        assertThatThrownBy(() -> search.automaticSearch(target, ignored -> {}))
                .isInstanceOfSatisfying(ProwlarrReleaseIngestService.NoMatchingReleaseException.class,
                        failure -> assertThat(failure.reasonCode()).isEqualTo("NO_RELEASE"));
        when(prowlarr.search(anyString())).thenThrow(new IllegalStateException("offline"));
        assertThatThrownBy(() -> search.automaticSearch(target, ignored -> {}))
                .isInstanceOfSatisfying(ProwlarrReleaseIngestService.NoMatchingReleaseException.class,
                        failure -> assertThat(failure.reasonCode()).isEqualTo("EVIDENCE_UNAVAILABLE"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {18, 16})
    void weComStopsOnVerifiedIdealWhileWebContinuesAndKeepsListOrder(int genre) throws Exception {
        var tmdb = mock(com.medianexus.orchestrator.integration.tmdb.TmdbClient.class);
        when(tmdb.getTvDetails(eq(10), anyString())).thenReturn(new com.fasterxml.jackson.databind.ObjectMapper().readTree("""
                {"id":10,"name":"Show","genres":[{"id":%d}],"seasons":[{"season_number":1,"episode_count":1}]}
                """.formatted(genre)));
        var aliases = new SeriesReleaseAliases(tmdb);
        org.springframework.test.util.ReflectionTestUtils.setField(search, "seriesAliases", aliases);
        search.shareSubmissionEvidence(new ReleaseSubmissionSafety(tables, new ReleaseFileAssessment(new MovieSeriesFileRenameService(), tags)));
        var slow = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        when(prowlarr.search("Show S01")).thenAnswer(call -> {
            started.countDown();
            slow.await(5, TimeUnit.SECONDS);
            return List.of(new com.medianexus.orchestrator.integration.prowlarr.ProwlarrRelease(
                    "Show S01 2160p CHS", 5000000000L, 3, null, null, "index", null, 3, "guid", magnet(2)));
        });
        when(client.searchMagnets(any())).thenAnswer(call -> {
            assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
            return new PanSouSearchResult(List.of(entry(1, "Show S01 1080p CHS-ENG", 1000000000L)));
        });
        doAnswer(call -> {
            String link = call.getArgument(0);
            boolean first = link.equals(magnet(1));
            String quality = first ? "1080p" : "2160p";
            long bytes = first ? 1000000000L : 5000000000L;
            return new TorrentFileTable(PanSouMagnetIdentity.fromUrl(link).orElseThrow(), "Show S01 " + quality,
                    List.of(new TorrentFileTable.Entry("Show.S01E01." + quality + ".mkv", bytes)), bytes);
        }).when(guangya).resolve(anyString(), any());
        try {
            var result = CompletableFuture.supplyAsync(() -> search.recommendPreferredSeries(
                    new SeriesReleaseRecommendationRequest(null, 10, null, "Show", null, 1, "2160p"), ignored -> {}))
                    .get(3, TimeUnit.SECONDS);
            assertThat(result.item().downloadRef()).isEqualTo(magnet(1));
            assertThat(ReleasePreference.summary(result.item(), true)).contains("1 集", "0.93 GiB", "中英双语", "1 个文件");
            var web = search.searchSeries(new SeriesReleaseSearchRequest(null, 10, null, "Show", null, 1, "2160p"));
            assertThat(web.comparison().status()).isEqualTo("RUNNING");
            slow.countDown();
            var completed = await(web.comparison().id());
            assertThat(completed.items()).hasSize(2);
            assertThat(completed.items().get(0).resolutionTags()).contains("2160p");
            assertThat(completed.comparison().recommendedRef()).isEqualTo(magnet(1));
            var automatic = search.automaticSeries(new SeriesReleaseRecommendationRequest(null, 10, null,
                    "Show", null, 1, "2160p"), null, ignored -> {});
            assertThat(automatic.item().downloadRef()).isEqualTo(completed.comparison().recommendedRef());
        } finally { slow.countDown(); }
    }

    @Test void weComAcceptsUnmarkedCompletePackButRejectsMissingEpisode() {
        search.shareSubmissionEvidence(new ReleaseSubmissionSafety(tables, new ReleaseFileAssessment(new MovieSeriesFileRenameService(), tags)));
        when(client.searchMagnets(any())).thenReturn(new PanSouSearchResult(List.of(entry(1, "Show S01 1080p", 104857600L))));
        var result = search.automaticSearch(new ReleaseTarget(List.of("Show"), null, 1, "2160p", 1), ignored -> {});
        assertThat(ReleasePreference.summary(result.item(), true)).contains("未标注中文字幕");
        assertThatThrownBy(() -> search.automaticSearch(new ReleaseTarget(List.of("Show"), null, 1, "2160p", 2), ignored -> {}))
                .isInstanceOf(ProwlarrReleaseIngestService.NoMatchingReleaseException.class);
    }

    @Test void interactiveRangeUsesActualFilesAndIgnoresSpecialsInSeasonCount() throws Exception {
        var tmdb = mock(com.medianexus.orchestrator.integration.tmdb.TmdbClient.class);
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        when(tmdb.getTvDetails(eq(10), anyString())).thenReturn(json.readTree("""
                {"id":10,"name":"Show","seasons":[{"season_number":0},{"season_number":1,"episode_count":2}]}
                """));
        var aliases = new SeriesReleaseAliases(tmdb);
        var safety = new ReleaseSubmissionSafety(tables, new ReleaseFileAssessment(new MovieSeriesFileRenameService(), tags));
        org.springframework.test.util.ReflectionTestUtils.setField(search, "seriesAliases", aliases);
        search.shareSubmissionEvidence(safety);
        when(prowlarr.search("Show S01")).thenReturn(List.of(new com.medianexus.orchestrator.integration.prowlarr.ProwlarrRelease(
                "Show 07-09 全集 1080p", 209715200L, 2, null, null, "Indexer", null, 7, "guid", magnet(2))));
        when(guangya.resolve(eq(magnet(2)), any())).thenReturn(table(magnet(2), "Show 07-09",
                "01.1080p.HD国语中字无水印.mp4", "02.mkv", "更多剧集下载请访问官网.png", "官网推广图.png", "站点二维码.png"));
        var result = search.previewSeries(new SeriesReleaseRecommendationRequest(null, 10, null, "Show", null, 1, "1080p"));
        var evidence = result.items().get(0).evidence();
        assertThat(evidence.status()).as(evidence.reason()).isEqualTo("RECOMMENDABLE");
        assertThat(evidence.targetFiles()).isEqualTo(2);
        assertThat(evidence.inventory().files()).hasSize(5);
        assertThat(result.item()).isNotNull();
    }

    @Test void followSearchRetainsVerifiedFilesWithoutWebSession() throws Exception {
        var tmdb = mock(com.medianexus.orchestrator.integration.tmdb.TmdbClient.class);
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        when(tmdb.getTvDetails(eq(10), anyString())).thenReturn(json.readTree("""
                {"id":10,"name":"Show","original_name":"剧名","seasons":[{"season_number":1,"episode_count":3}]}
                """));
        var aliases = new SeriesReleaseAliases(tmdb);
        var safety = new ReleaseSubmissionSafety(tables, new ReleaseFileAssessment(new MovieSeriesFileRenameService(), tags));
        org.springframework.test.util.ReflectionTestUtils.setField(search, "seriesAliases", aliases);
        org.springframework.test.util.ReflectionTestUtils.setField(safety, "seriesAliases", aliases);
        search.shareSubmissionEvidence(safety);
        when(prowlarr.refreshQueries(any())).thenAnswer(call -> Map.of(((List<?>)call.getArgument(0)).get(0), List.of()));
        when(client.searchMagnets(any())).thenReturn(new PanSouSearchResult(List.of(entry(1, "Show S01 1080p", null))));
        when(guangya.resolve(eq(magnet(1)), any())).thenReturn(table(magnet(1), "Show S01 1080p",
                "Show.S01E01.1080p.中英双字.mp4", "Show.S01E02.1080p.中英双字.mp4"));
        var result = search.followSeason(new SeriesReleaseSearchRequest(null, 10, null, "Show", "剧名", 1, "1080p"), 1L);
        var pick = TvFollow.choose(result.items(), Set.of(2), 3);
        assertThat(pick).isNotNull();
        assertThat(pick.files().values()).containsExactly(2);
        verify(auth, never()).requireCurrentUser();
    }

    @Test void interactivePreviewUsesCatalogCountAndTheSameAdmissionAsSubmission() throws Exception {
        var tmdb = mock(com.medianexus.orchestrator.integration.tmdb.TmdbClient.class);
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        when(tmdb.getTvDetails(eq(10), anyString())).thenReturn(json.readTree("""
                {"id":10,"name":"Show","original_name":"剧名","seasons":[{"season_number":1,"episode_count":2}]}
                """));
        var aliases = new SeriesReleaseAliases(tmdb);
        var safety = new ReleaseSubmissionSafety(tables, new ReleaseFileAssessment(new MovieSeriesFileRenameService(), tags));
        org.springframework.test.util.ReflectionTestUtils.setField(search, "seriesAliases", aliases);
        org.springframework.test.util.ReflectionTestUtils.setField(safety, "seriesAliases", aliases);
        search.shareSubmissionEvidence(safety);
        when(prowlarr.search("Show S01")).thenReturn(List.of(new com.medianexus.orchestrator.integration.prowlarr.ProwlarrRelease(
                "Show S01 1080p", 209715200L, 2, null, null, "Indexer", null, 7, "guid", magnet(2))));
        when(guangya.resolve(eq(magnet(2)), any())).thenReturn(table(magnet(2), "Show S01 1080p", "01.mkv", "video_04.mkv"));
        var result = search.previewSeries(new SeriesReleaseRecommendationRequest(null, 10, null, "剧名", null, 1, "1080p"));
        assertThat(result.item()).isNull();
        var evidence = result.items().get(0).evidence();
        assertThat(evidence.status()).as(evidence.reason()).isEqualTo("NEEDS_PROCESSING");
        assertThat(evidence.inventory().titles()).contains("Show", "剧名");
        var key = evidence.inventory().files().get(1).key();
        var selected = ReleaseIngestMetadata.manual().selectedRelease(java.util.Map.of(key, 2));
        assertThat(safety.checkManualSeries(10, magnet(2), ReleaseTarget.of("剧名", null, null, null, 1, null), selected))
                .contains("assigned=2");
    }

    @Test void verifiedSeriesEnglishNameReachesBoundedSearchAndFinalSubmission() throws Exception {
        var tmdb = mock(com.medianexus.orchestrator.integration.tmdb.TmdbClient.class);
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        when(tmdb.getTvDetails(293610, "zh-CN")).thenReturn(json.readTree("""
                {"id":293610,"name":"Doctor X：白色黑手党时代","original_name":"닥터X: 하얀 마피아의 시대","seasons":[{"season_number":1}]}
                """));
        when(tmdb.getTvDetails(293610, "en-US")).thenReturn(json.readTree("""
                {"id":293610,"name":"Doctor X: Mafia in White","original_name":"닥터X: 하얀 마피아의 시대","seasons":[{"season_number":1}]}
                """));
        var aliases = new SeriesReleaseAliases(tmdb);
        org.springframework.test.util.ReflectionTestUtils.setField(search, "seriesAliases", aliases);
        var safety = new ReleaseSubmissionSafety(tables, new ReleaseFileAssessment(new MovieSeriesFileRenameService(), tags));
        org.springframework.test.util.ReflectionTestUtils.setField(safety, "seriesAliases", aliases);
        search.shareSubmissionEvidence(safety);
        var release = new com.medianexus.orchestrator.integration.prowlarr.ProwlarrRelease(
                "Doctor X Mafia in White S01 1080p", 200000000L, 5, null, null, "Indexer", null, 7, "guid", magnet(2));
        when(prowlarr.search("Doctor X: Mafia in White S01")).thenReturn(List.of(release));
        when(guangya.resolve(eq(magnet(2)), any())).thenReturn(table(magnet(2), "Doctor X Mafia in White S01 1080p",
                "Doctor.X.Mafia.in.White.S01E01.1080p.mkv", "Doctor.X.Mafia.in.White.S01E02.1080p.mkv"));
        var progress = new java.util.concurrent.CopyOnWriteArrayList<ProwlarrReleaseIngestService.ReleaseSearchProgress>();
        var result = search.recommendSeries(new SeriesReleaseRecommendationRequest(null, 293610, null,
                "Doctor X：白色黑手党时代", "닥터X: 하얀 마피아의 시대", 1, "1080p"), progress::add);
        assertThat(result.item().downloadRef()).isEqualTo(magnet(2));
        assertThat(result.comparison().searchQueries()).isLessThanOrEqualTo(4);
        assertThat(progress.stream().filter(p -> p.query().equals("Doctor X: Mafia in White S01")).toList())
                .extracting(ProwlarrReleaseIngestService.ReleaseSearchProgress::status).containsExactly("RUNNING", "SUCCEEDED");
        assertThat(progress.stream().filter(p -> p.query().equals("Doctor X: Mafia in White S01")).toList())
                .allSatisfy(p -> assertThat(p.source()).isEqualTo("补充来源"));
        var target = ReleaseTarget.of("Doctor X：白色黑手党时代", "닥터X: 하얀 마피아의 시대", null, null, 1, "1080p");
        assertThat(safety.checkSeries(293610, magnet(2), target, ReleaseIngestMetadata.manual())).contains("RECOMMENDABLE");
        safety.rememberSourceTitles(magnet(2), List.of("Doctor X Mafia in White S02 1080p"));
        assertThatThrownBy(() -> safety.checkSeries(293610, magnet(2), target, ReleaseIngestMetadata.manual()))
                .hasMessageContaining("季编号");
    }

    @Test void panSouYearDeclarationsSurviveRecommendationAndFinalSubmission() {
        when(client.searchMagnets(any())).thenReturn(new PanSouSearchResult(List.of(new PanSouSearchEntry(
                magnet(1), "", "电影", null, "plugin:dygang", null, false,
                List.of("电影 - 1080p.HD中字.mp4 (2026)")))));
        when(guangya.resolve(eq(magnet(1)), any())).thenReturn(table(magnet(1), "电影.1080p", "电影.1080p.mkv"));
        var safety = new ReleaseSubmissionSafety(tables, new ReleaseFileAssessment(new MovieSeriesFileRenameService(), tags));
        search.shareSubmissionEvidence(safety);
        var result = search.recommendMovie(new MovieReleaseRecommendationRequest(null, null, "电影", null, 2026, "1080p"));
        assertThat(result.item().evidence().status()).isEqualTo("RECOMMENDABLE");
        assertThat(safety.check(magnet(1), ReleaseTarget.of("电影", null, null, 2026, null, null), ReleaseIngestMetadata.manual()))
                .contains("RECOMMENDABLE");
        verifyNoInteractions(prowlarr);
    }

    @Test void movieSearchSupplementsMissingPreferredSourceWithinFourQueries() {
        when(client.searchMagnets(any())).thenReturn(new PanSouSearchResult(List.of()));
        var release = new com.medianexus.orchestrator.integration.prowlarr.ProwlarrRelease(
                "Arrival 2016 1080p", 100L, 5, null, null, "Indexer", null, 7, "guid", magnet(2));
        when(prowlarr.search("Arrival 2016")).thenReturn(List.of(release));
        when(guangya.resolve(eq(magnet(2)), any())).thenAnswer(call -> {
            ResolveBudget budget = call.getArgument(1);
            assertThat(java.time.Duration.between(java.time.Instant.now(), budget.totalDeadline()).toSeconds()).isBetween(40L, 45L);
            return table(magnet(2), "Arrival 2016 1080p", "Arrival.2016.1080p.mkv");
        });
        var result = search.recommendMovie(new MovieReleaseRecommendationRequest(null, null, "降临", "Arrival", 2016, "1080p"));
        assertThat(result.item().downloadRef()).isEqualTo(magnet(2));
        assertThat(result.comparison().searchQueries()).isLessThanOrEqualTo(4);
        verify(prowlarr).search("Arrival 2016");
    }

    @Test void moviePrimaryUsesPlainPanSouTitleButKeepsYearForSupplementAndIdentity() {
        when(client.searchMagnets(any())).thenAnswer(call -> new PanSouSearchResult(
                call.<PanSouSearchCommand>getArgument(0).keyword().equals("狗狗的完美圣诞节")
                        ? List.of(entry(1, "狗狗的完美圣诞节 2026 1080p", null)) : List.of()));
        when(guangya.resolve(eq(magnet(1)), any())).thenReturn(table(magnet(1),
                "狗狗的完美圣诞节 2026 1080p", "狗狗的完美圣诞节.2026.1080p.mkv"));
        var result = search.recommendMovie(new MovieReleaseRecommendationRequest(null, null,
                "狗狗的完美圣诞节", "A Dog's Perfect Christmas", 2026, "1080p"));
        assertThat(result.item().evidence().status()).isEqualTo("RECOMMENDABLE");
        verify(client).searchMagnets(new PanSouSearchCommand("狗狗的完美圣诞节", false));
        verifyNoInteractions(prowlarr);
        assertThat(result.comparison().searchQueries()).isLessThanOrEqualTo(4);
    }

    @Test void verifiedMoviePrimaryDoesNotWaitForUnneededSupplement() {
        when(client.searchMagnets(any())).thenReturn(new PanSouSearchResult(List.of(entry(1, "Arrival 2016 1080p", null))));
        when(guangya.resolve(eq(magnet(1)), any())).thenReturn(table(magnet(1), "Arrival 2016 1080p", "Arrival.2016.1080p.mkv"));
        var result = search.recommendMovie(new MovieReleaseRecommendationRequest(null, null, "Arrival", null, 2016, "1080p"));
        assertThat(result.item().evidence().status()).isEqualTo("RECOMMENDABLE");
        verifyNoInteractions(prowlarr);
    }

    @Test void emptyMoviePrimaryDoesNotSpendResolutionBudgetDuringSupplementSearch() {
        var supplementFinished = new java.util.concurrent.atomic.AtomicReference<java.time.Instant>();
        var release = new com.medianexus.orchestrator.integration.prowlarr.ProwlarrRelease(
                "Arrival 2016 1080p", 100L, 5, null, null, "Indexer", null, 7, "guid", magnet(2));
        when(prowlarr.search(anyString())).thenAnswer(call -> {
            Thread.sleep(150);
            supplementFinished.set(java.time.Instant.now());
            return List.of(release);
        });
        when(guangya.resolve(eq(magnet(2)), any())).thenAnswer(call -> {
            ResolveBudget budget = call.getArgument(1);
            assertThat(budget.resolveDeadline()).isAfter(supplementFinished.get().plusMillis(29950));
            assertThat(java.time.Duration.between(java.time.Instant.now(), budget.totalDeadline()).toSeconds()).isBetween(40L, 45L);
            return table(magnet(2), "Arrival 2016 1080p", "Arrival.2016.1080p.mkv");
        });
        var result = search.recommendMovie(new MovieReleaseRecommendationRequest(null, null, "降临", "Arrival", 2016, "1080p"));
        assertThat(result.item().evidence().status()).isEqualTo("RECOMMENDABLE");
        assertThat(result.comparison().searchQueries()).isLessThanOrEqualTo(4);
    }

    @Test void seriesResolutionBudgetStartsAfterSupplementSearch() {
        when(client.searchMagnets(any())).thenReturn(new PanSouSearchResult(List.of(entry(1, "Show S01 1080p", null))));
        var supplementFinished = new java.util.concurrent.atomic.AtomicReference<java.time.Instant>();
        when(prowlarr.search(anyString())).thenAnswer(call -> {
            Thread.sleep(150);
            supplementFinished.set(java.time.Instant.now());
            return List.of();
        });
        when(guangya.resolve(eq(magnet(1)), any())).thenAnswer(call -> {
            ResolveBudget budget = call.getArgument(1);
            assertThat(java.time.Duration.between(java.time.Instant.now(), budget.totalDeadline()).toSeconds()).isBetween(70L, 75L);
            assertThat(budget.resolveDeadline()).isAfter(supplementFinished.get().plusMillis(29950));
            return table(magnet(1), "Show S01 1080p", "Show.S01E01.1080p.mkv");
        });
        var result = search.recommendSeries(new SeriesReleaseRecommendationRequest(null, null, null, "Show", null, 1, "1080p"));
        assertThat(result.item().evidence().status()).isEqualTo("RECOMMENDABLE");
        assertThat(result.comparison().searchQueries()).isLessThanOrEqualTo(4);
    }

    @Test void cachedPartialSeriesStillSearchesSupplement() {
        when(client.searchMagnets(any())).thenReturn(new PanSouSearchResult(List.of(entry(1, "Show S01 1080p", null))));
        when(guangya.cached(magnet(1))).thenReturn(Optional.of(table(magnet(1), "Show S01 1080p", "Show.S01E01.mkv")));
        var release = new com.medianexus.orchestrator.integration.prowlarr.ProwlarrRelease(
                "Show S01 Complete 1080p", 200000000L, 5, null, null, "Indexer", null, 7, "guid", magnet(2));
        when(prowlarr.search("Show S01")).thenReturn(List.of(release));
        var result = search.recommendSeries(new SeriesReleaseRecommendationRequest(null, null, null, "Show", "Original", 1, "1080p"));
        assertThat(result.items()).extracting(ProwlarrReleaseItemResponse::downloadRef).contains(magnet(2));
    }

    @Test void seriesRetainsNormalizedTitleSearchWithinFourQueries() {
        when(client.searchMagnets(any())).thenAnswer(call -> new PanSouSearchResult(
                call.<PanSouSearchCommand>getArgument(0).keyword().equals("AxB") ? List.of(entry(1, "A×B S01 1080p", null)) : List.of()));
        when(guangya.resolve(eq(magnet(1)), any())).thenReturn(table(magnet(1), "A×B S01 1080p", "A×B.S01E01.mkv"));
        var result = search.recommendSeries(new SeriesReleaseRecommendationRequest(null, null, null, "A×B", null, 1, "1080p"));
        assertThat(result.item().downloadRef()).isEqualTo(magnet(1));
        assertThat(result.comparison().searchQueries()).isLessThanOrEqualTo(4);
    }

    @Test void seriesSupplementIncludesFullPackWhenPreferredSourceOnlyHasPartialEpisodes() {
        when(client.searchMagnets(any())).thenReturn(new PanSouSearchResult(List.of(entry(1, "Show S01 1080p", null))));
        when(guangya.resolve(eq(magnet(1)), any())).thenReturn(table(magnet(1), "Show S01 1080p", "Show.S01E01.1080p.mkv"));
        var release = new com.medianexus.orchestrator.integration.prowlarr.ProwlarrRelease(
                "Show S01 Complete 1080p", 200000000L, 5, null, null, "Indexer", null, 7, "guid", magnet(2));
        when(prowlarr.search("Show S01")).thenReturn(List.of(release));
        when(guangya.resolve(eq(magnet(2)), any())).thenReturn(table(magnet(2), "Show S01 1080p",
                "Show.S01E01.1080p.mkv", "Show.S01E02.1080p.mkv"));
        var result = search.recommendSeries(new SeriesReleaseRecommendationRequest(null, null, null, "Show", "Original", 1, "1080p"));
        assertThat(result.items()).anySatisfy(item -> {
            assertThat(item.downloadRef()).isEqualTo(magnet(2));
            assertThat(item.evidence().targetFiles()).isEqualTo(2);
        });
        assertThat(result.comparison().searchQueries()).isLessThanOrEqualTo(4);
    }

    @Test void disabledSupplementRemainsNormalNoRelease() {
        when(client.searchMagnets(any())).thenReturn(new PanSouSearchResult(List.of()));
        when(prowlarr.search(anyString())).thenThrow(new com.medianexus.orchestrator.integration.prowlarr.ProwlarrClientException(
                com.medianexus.orchestrator.integration.prowlarr.ProwlarrClientException.Reason.CONFIGURATION, "disabled"));
        assertThatThrownBy(() -> search.recommendMovie(new MovieReleaseRecommendationRequest(null, null, "电影", null, 2026, "1080p")))
                .isInstanceOfSatisfying(ProwlarrReleaseIngestService.NoMatchingReleaseException.class,
                        failure -> assertThat(failure.reasonCode()).isEqualTo("NO_RELEASE"));
    }

    @Test void refreshVerifiesUsableMoviePrimaryWithoutUnneededSupplement() {
        when(client.searchMagnets(any())).thenReturn(new PanSouSearchResult(List.of(entry(1, "电影 2026 1080p", null))));
        when(prowlarr.refreshQueries(anyList())).thenAnswer(call -> Map.of(((List<String>)call.getArgument(0)).get(0), List.of()));
        when(guangya.resolve(eq(magnet(1)), any())).thenReturn(table(magnet(1), "电影 2026 1080p", "电影.2026.1080p.mkv"));
        var result = search.refreshRecommendMovie(new MovieReleaseRecommendationRequest(null, null, "电影", null, 2026, "1080p"));
        assertThat(result.item().evidence().status()).isEqualTo("RECOMMENDABLE");
        verify(guangya).resolve(eq(magnet(1)), any());
        verifyNoInteractions(prowlarr);
    }

    @Test void sameHashConflictingSourceYearStillPreventsAutomaticMovieSubmission() {
        when(client.searchMagnets(any())).thenReturn(new PanSouSearchResult(List.of(new PanSouSearchEntry(
                magnet(1), "", "电影", null, "plugin:dygang", null, false,
                List.of("电影 2026 1080p", "电影 2001 1080p")))));
        when(prowlarr.search(anyString())).thenReturn(List.of());
        assertThatThrownBy(() -> search.recommendMovie(new MovieReleaseRecommendationRequest(null, null, "电影", null, 2026, "1080p")))
                .isInstanceOf(ProwlarrReleaseIngestService.NoMatchingReleaseException.class);
        verify(guangya, never()).resolve(eq(magnet(1)), any());
    }

    @Test void waitsForAllDiscoveredCandidatesAndNormalVersionOutranksPreviewBeforeQuality() {
        when(client.searchMagnets(any())).thenReturn(new PanSouSearchResult(List.of(
                entry(1, "Show S01 Complete 1080p 尝鲜版", 999L),
                entry(2, "Show S01 2160p", 500L),
                entry(3, "Show S01 1080p", 100L))));
        when(guangya.resolve(eq(magnet(1)), any())).thenReturn(table(magnet(1), "Show Season 1 1080p", "Show.S01E01.1080p.尝鲜版.mkv"));
        when(guangya.resolve(eq(magnet(2)), any())).thenReturn(table(magnet(2), "Show Season 1 2160p", "Show.S01E01.2160p.mkv"));
        var recommendation = search.recommendSeries(new SeriesReleaseRecommendationRequest(null, null, null, "Show", "Original", 1, "1080p"));
        assertThat(recommendation.items()).extracting(ProwlarrReleaseItemResponse::downloadRef).containsExactly(magnet(3), magnet(2), magnet(1));
        verify(guangya, times(3)).resolve(anyString(), any());
        assertThat(recommendation.comparison().status()).isEqualTo("COMPLETE");
        assertThat(recommendation.comparison().pending()).isZero();
    }

    @Test void thirdSearchPublishesCandidatesWhileEarlierFilesStillResolving() throws Exception {
        var entered = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        when(client.searchMagnets(any())).thenAnswer(call -> {
            String title = call.<PanSouSearchCommand>getArgument(0).keyword().split(" ")[0];
            int id = title.equals("Alpha") ? 1 : title.equals("Beta") ? 2 : 3;
            return new PanSouSearchResult(List.of(entry(id, title + " S01 1080p", null)));
        });
        doAnswer(call -> {
            entered.countDown();
            release.await(5, TimeUnit.SECONDS);
            return table(call.getArgument(0), "Show", "Show.S01E01.mkv");
        }).when(guangya).resolve(anyString(), any());
        try {
            for (String title : List.of("Alpha", "Beta"))
                search.searchSeries(new SeriesReleaseSearchRequest(null, null, null, title, null, 1, "1080p"));
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            String id = search.searchSeries(request).comparison().id();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (search.comparison(id).items().isEmpty() && System.nanoTime() < deadline) Thread.sleep(10);
            assertThat(search.comparison(id).items()).isNotEmpty();
            search.cancel(id);
        } finally { release.countDown(); }
    }

    @Test void searchReturnsBeforeFileResolutionAndPublishesProgressWithoutAutoContinuation() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        when(client.searchMagnets(any())).thenReturn(new PanSouSearchResult(List.of(entry(1, "Show", null))));
        doAnswer(call -> {
            entered.countDown(); release.await(2, TimeUnit.SECONDS);
            return table(magnet(1), "Show Season 1 HD1080P", "Show.S01E01.mkv");
        }).when(guangya).resolve(anyString(), any());
        try {
            var initial = search.searchSeries(request);
            assertThat(initial.comparison().status()).isEqualTo("RUNNING");
            assertThat(entered.await(1, TimeUnit.SECONDS)).isTrue();
            var progress = search.comparison(initial.comparison().id());
            assertThat(progress.items()).hasSize(1);
            assertThat(progress.items().get(0).evidence().targetFiles()).isNull();
            release.countDown();
            assertThat(await(initial.comparison().id()).items().get(0).evidence().status()).isEqualTo("RECOMMENDABLE");
        } finally { release.countDown(); }
    }

    @Test void missingMovieYearDoesNotGenerateNullQuery() throws Exception {
        String id = search.searchMovie(new MovieReleaseSearchRequest(null, null, "Arrival", null, null, null)).comparison().id();
        assertThat(await(id).comparison().searchQueries()).isEqualTo(2);
        verify(client).searchMagnets(new PanSouSearchCommand("Arrival", false));
        verify(prowlarr).search("Arrival");
    }

    @Test void invalidDeclarationDoesNotDiscardHealthySibling() throws Exception {
        var invalid = new PanSouSearchEntry(magnet(1), "", "Show", null, "source", null, false, List.of("x".repeat(4097)));
        when(client.searchMagnets(any())).thenReturn(new PanSouSearchResult(List.of(invalid, entry(2, "Show", null))));
        var result = await(search.searchSeries(request).comparison().id());
        assertThat(result.comparison().recommendedRef()).isEqualTo(magnet(2));
        assertThat(result.items()).extracting(item -> item.evidence().status()).containsExactly("RECOMMENDABLE", "UNSUITABLE");
        verify(guangya, never()).resolve(eq(magnet(1)), any());
    }

    @Test void streamsFourSearchesAndRefillsFourSlotsUntilAllCandidatesFinish() throws Exception {
        var started = new CountDownLatch(4);
        var slowSource = new CountDownLatch(1);
        var slowFile = new CountDownLatch(1);
        var fifth = new CountDownLatch(1);
        var firstFour = new CountDownLatch(4);
        AtomicInteger requests = new AtomicInteger();
        when(client.searchMagnets(any())).thenAnswer(call -> {
            started.countDown();
            if (!started.await(2, TimeUnit.SECONDS)) throw new IllegalStateException();
            return new PanSouSearchResult(java.util.stream.IntStream.rangeClosed(1, 120)
                    .mapToObj(i -> entry(i, "Show S01 1080p", null)).toList());
        });
        when(prowlarr.search(anyString())).thenAnswer(call -> {
            started.countDown();
            slowSource.await(5, TimeUnit.SECONDS);
            return List.of();
        });
        doAnswer(call -> {
            String ref = call.getArgument(0);
            int n = requests.incrementAndGet();
            firstFour.countDown();
            if (!firstFour.await(2, TimeUnit.SECONDS)) throw new IllegalStateException();
            if (n == 5) fifth.countDown();
            if (ref.equals(magnet(1))) slowFile.await(5, TimeUnit.SECONDS);
            String quality = ref.equals(magnet(1)) ? "1080p" : "2160p";
            return table(ref, "Show Season 1 " + quality, "Show.S01E01." + quality + ".mkv");
        }).when(guangya).resolve(anyString(), any());
        try {
            String id = search.searchSeries(request).comparison().id();
            assertThat(fifth.await(3, TimeUnit.SECONDS)).isTrue();
            var first = search.comparison(id);
            assertThat(first.comparison().searching()).isTrue();
            assertThat(first.comparison().recommendedRef()).isNotNull().isNotEqualTo(magnet(1));
            slowFile.countDown();
            slowSource.countDown();
            var result = await(id);
            assertThat(result.comparison().recommendedRef()).isEqualTo(magnet(1));
            assertThat(result.comparison().checked()).isEqualTo(120);
            assertThat(requests.get()).isEqualTo(120);
            verify(client, times(2)).searchMagnets(any());
            verify(prowlarr, times(2)).search(anyString());
        } finally { slowSource.countDown(); slowFile.countDown(); }
    }

    @Test void retryKeepsSuccessAndOnlyResolvesTransientFailures() throws Exception {
        when(client.searchMagnets(any())).thenReturn(new PanSouSearchResult(List.of(entry(1, "Show", null), entry(2, "Show", null))));
        doThrow(new GuangyaException(GuangyaException.Reason.UNAVAILABLE, "暂不可用"))
                .doReturn(table(magnet(2), "Show Season 1 1080p", "Show.S01E01.mkv"))
                .when(guangya).resolve(eq(magnet(2)), any());
        String id = search.searchSeries(request).comparison().id();
        assertThat(await(id).comparison().status()).isEqualTo("BLOCKED");
        search.continueComparison(id);
        assertThat(await(id).comparison().status()).isEqualTo("COMPLETE");
        verify(guangya).resolve(eq(magnet(1)), any());
        verify(guangya, times(2)).resolve(eq(magnet(2)), any());
    }

    @Test void cancelStopsDispatchAndDiscardsLateResults() throws Exception {
        when(client.searchMagnets(any())).thenReturn(new PanSouSearchResult(java.util.stream.IntStream.rangeClosed(1, 30)
                .mapToObj(i -> entry(i, "Show", null)).toList()));
        var entered = new CountDownLatch(4);
        var finish = new CountDownLatch(1);
        doAnswer(call -> {
            entered.countDown();
            finish.await(3, TimeUnit.SECONDS);
            return table(call.getArgument(0), "Show Season 1 1080p", "Show.S01E01.mkv");
        }).when(guangya).resolve(anyString(), any());
        String id = search.searchSeries(request).comparison().id();
        assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
        search.cancel(id);
        finish.countDown();
        assertThatThrownBy(() -> search.comparison(id)).isInstanceOf(ProwlarrReleaseIngestService.NoMatchingReleaseException.class);
        verify(guangya, times(4)).resolve(anyString(), any());
    }

    @Test void upstreamBackoffHalvesConcurrencyAndIgnoresRejectedFiles() {
        try (var pool = new ReleaseResolutionPool()) {
            pool.report(new GuangyaException(GuangyaException.Reason.RESOURCE_REJECTED, "353"));
            assertThat(pool.concurrency()).isEqualTo(4);
            pool.report(new GuangyaException(GuangyaException.Reason.ACCOUNT_BLOCKED, "429"));
            assertThat(pool.concurrency()).isEqualTo(2);
            pool.report(new GuangyaException(GuangyaException.Reason.UNAVAILABLE, "timeout"));
            assertThat(pool.concurrency()).isEqualTo(1);
        }
    }

    @Test void automationNeverReturnsCandidateWhileQueueIsPaused() {
        when(client.searchMagnets(any())).thenReturn(new PanSouSearchResult(List.of(entry(1, "Show", null))));
        doThrow(new GuangyaException(GuangyaException.Reason.BUDGET_EXHAUSTED, "预算暂停")).when(guangya).resolve(anyString(), any());
        assertThatThrownBy(() -> search.recommendSeries(new SeriesReleaseRecommendationRequest(null, null, null, "Show", null, 1, "1080p")))
                .isInstanceOfSatisfying(ProwlarrReleaseIngestService.NoMatchingReleaseException.class, failure -> {
                    assertThat(failure.reasonCode()).isEqualTo("EVIDENCE_BUDGET_EXHAUSTED");
                    assertThat(failure.candidates().get(0).evidence().targetFiles()).isNull();
                });
    }

    @Test void automationCanUseVerifiedReleaseWhenOtherCandidatesReachLimit() {
        when(client.searchMagnets(any())).thenReturn(new PanSouSearchResult(List.of(
                entry(1, "Show S01 1080p", 100L), entry(2, "Show S01 1080p", 200L))));
        when(guangya.resolve(eq(magnet(2)), any())).thenThrow(new GuangyaException(GuangyaException.Reason.BUDGET_EXHAUSTED, "本轮解析次数达到上限"));
        var recommendation = search.recommendSeries(new SeriesReleaseRecommendationRequest(null, null, null, "Show", null, 1, "1080p"));
        assertThat(recommendation.item().downloadRef()).isEqualTo(magnet(1));
        assertThat(recommendation.item().evidence().status()).isEqualTo("RECOMMENDABLE");
        assertThat(recommendation.comparison().status()).isEqualTo("PAUSED");
        assertThat(recommendation.comparison().pending()).isPositive();
    }

    @Test void failedSearchPublishesTerminalProgressAndDoesNotMasqueradeAsResolutionLimit() {
        var progress = new java.util.concurrent.CopyOnWriteArrayList<ProwlarrReleaseIngestService.ReleaseSearchProgress>();
        when(client.searchMagnets(any())).thenAnswer(call -> {
            if (call.<PanSouSearchCommand>getArgument(0).keyword().equals("Original")) throw new IllegalStateException("offline");
            return new PanSouSearchResult(List.of());
        });
        assertThatThrownBy(() -> search.recommendSeries(new SeriesReleaseRecommendationRequest(null, null, null, "Show", "Original", 1, "1080p"), progress::add))
                .isInstanceOfSatisfying(ProwlarrReleaseIngestService.NoMatchingReleaseException.class,
                        failure -> assertThat(failure.reasonCode()).isEqualTo("SEARCH_UNAVAILABLE"));
        assertThat(progress).anySatisfy(item -> {
            assertThat(item.query()).isEqualTo("Original");
            assertThat(item.status()).isEqualTo("FAILED");
        });
        assertThat(progress.stream().filter(item -> item.query().equals("Original")).reduce((a, b) -> b).orElseThrow().status()).isEqualTo("FAILED");
    }

    @Test void missingFileMetadataConfigurationIsExplicitAndHasNoDeadSnapshotInstruction() {
        when(client.searchMagnets(any())).thenReturn(new PanSouSearchResult(List.of(entry(1, "Show", null))));
        doThrow(new GuangyaException(GuangyaException.Reason.NOT_CONFIGURED, "文件清单解析服务尚未配置")).when(guangya).resolve(anyString(), any());
        assertThatThrownBy(() -> search.recommendSeries(new SeriesReleaseRecommendationRequest(null, null, null, "Show", null, 1, "1080p")))
                .isInstanceOfSatisfying(ProwlarrReleaseIngestService.NoMatchingReleaseException.class, failure -> {
                    assertThat(failure.reasonCode()).isEqualTo("EVIDENCE_NOT_CONFIGURED");
                    assertThat(failure.getMessage()).contains("尚未配置").doesNotContain("比较快照=", "继续比较");
                });
    }

    @Test void usableTorrentFallbackSurvivesAnotherCandidateMissingMetadataConfiguration() {
        when(settings.usesPanSouForMagnetSearch()).thenReturn(false);
        var missing = new com.medianexus.orchestrator.integration.prowlarr.ProwlarrRelease("Show S01 1080p", 100L, 5, null, null, "Indexer", null, 7, "missing", magnet(1));
        var usable = new com.medianexus.orchestrator.integration.prowlarr.ProwlarrRelease("Show S01 1080p", 100L, 10, null, null, "Indexer", null, 7, "usable", magnet(2));
        when(prowlarr.search(anyString())).thenReturn(List.of(missing, usable));
        doThrow(new GuangyaException(GuangyaException.Reason.NOT_CONFIGURED, "文件清单解析服务尚未配置")).when(guangya).resolve(anyString(), any());
        doReturn(new com.medianexus.orchestrator.integration.prowlarr.ResolvedTorrent(magnet(1), Optional.empty())).when(originalClient).resolveTorrent(eq(missing), any());
        doReturn(new com.medianexus.orchestrator.integration.prowlarr.ResolvedTorrent(magnet(2), Optional.of(table(magnet(2), "Show S01 1080p", "Show.S01E01.mkv")))).when(originalClient).resolveTorrent(eq(usable), any());
        var result = search.recommendSeries(new SeriesReleaseRecommendationRequest(null, null, null, "Show", null, 1, "1080p"));
        assertThat(result.item().downloadRef()).isEqualTo(magnet(2));
        assertThat(result.item().seeders()).isPositive();
    }

    @Test void verifiedMovieSurvivesEarlierFailedCandidateAndPassesCommonSubmissionSafety() {
        when(client.searchMagnets(any())).thenReturn(new PanSouSearchResult(List.of(
                entry(1, "Arrival 2016 1080p", 100L), entry(2, "Arrival 2016 1080p", 200L))));
        doThrow(new GuangyaException(GuangyaException.Reason.BUDGET_EXHAUSTED, "本轮文件核验达到上限")).when(guangya).resolve(eq(magnet(1)), any());
        doReturn(table(magnet(2), "Arrival 2016 1080p", "Arrival.2016.1080p.mkv")).when(guangya).resolve(eq(magnet(2)), any());
        var safety = new ReleaseSubmissionSafety(tables, new ReleaseFileAssessment(new MovieSeriesFileRenameService(), tags));
        search.shareSubmissionEvidence(safety);
        var result = search.recommendMovie(new MovieReleaseRecommendationRequest(null, null, "Arrival", null, 2016, "1080p"));
        assertThat(result.item().downloadRef()).isEqualTo(magnet(2));
        assertThat(result.comparison().status()).isEqualTo("PAUSED");
        assertThat(safety.check(magnet(2), ReleaseTarget.of("Arrival", null, null, 2016, null, "1080p"), ReleaseIngestMetadata.manual()))
                .contains("RECOMMENDABLE");
    }

    @Test void mergesHashesPreservesConflictingSourcesAndCannotWashKnownMovieIdentity() throws Exception {
        when(client.searchMagnets(any())).thenReturn(new PanSouSearchResult(List.of(
                entry(1, "Show 1080p", 100L), entry(1, "Show Movie 1080p", 500L))));
        var initial = search.searchSeries(request);
        var complete = await(initial.comparison().id());
        assertThat(complete.items()).singleElement().satisfies(item -> {
            assertThat(item.evidence().status()).isEqualTo("UNSUITABLE");
            assertThat(item.matchSource()).contains("Show Movie", "体积冲突");
            assertThat(item.size()).isNull();
        });
        verifyNoInteractions(guangya);
    }

    @Test void titlePollutionCanBeSupplementedButNotAcceptedWithoutMatchingFileIdentity() throws Exception {
        when(client.searchMagnets(any())).thenReturn(new PanSouSearchResult(List.of(entry(1, "63-gatsu no Lion 2nd Season 1080p", null))));
        doReturn(table(magnet(1), "3-gatsu no Lion 2nd Season 1080p", "3-gatsu no Lion.S02E01.mkv")).when(guangya).resolve(anyString(), any());
        var initial = search.searchSeries(new SeriesReleaseSearchRequest(null, null, null, "三月的狮子", "3-gatsu no Lion", 2, "1080p"));
        assertThat(await(initial.comparison().id()).items()).singleElement().satisfies(item -> assertThat(item.evidence().status()).isEqualTo("RECOMMENDABLE"));
    }

    @Test void rejectedOnlyCandidateTriggersBoundedAliasSupplementAndUnknownIsNotZero() throws Exception {
        Set<String> queries = ConcurrentHashMap.newKeySet();
        when(client.searchMagnets(any())).thenAnswer(call -> {
            var command = call.<PanSouSearchCommand>getArgument(0); queries.add(command.keyword());
            return new PanSouSearchResult(command.keyword().equals("发行名") ? List.of(entry(2, "发行名 1080p", 100L)) : List.of(entry(1, "Show Movie 1080p", null)));
        });
        when(guangya.resolve(eq(magnet(2)), any())).thenReturn(table(magnet(2), "发行名 Season 1 1080p", "发行名.S01E01.mkv"));
        var initial = search.searchSeries(new SeriesReleaseSearchRequest(null, null, null, "Show", "Original", 1, "1080p", "发行名"));
        var complete = await(initial.comparison().id());
        assertThat(complete.comparison().recommendedRef()).isEqualTo(magnet(2));
        assertThat(queries).contains("发行名").hasSizeLessThanOrEqualTo(4);
    }

    @Test void snapshotIsIsolatedByUser() {
        when(client.searchMagnets(any())).thenReturn(new PanSouSearchResult(List.of()));
        var initial = search.searchSeries(request);
        User other = new User(); other.setId(2L); when(auth.requireCurrentUser()).thenReturn(other);
        assertThatThrownBy(() -> search.comparison(initial.comparison().id())).isInstanceOf(ProwlarrReleaseIngestService.NoMatchingReleaseException.class);
    }

    @Test void explicitContinueRetriesOnlyFailedSearchAndCanRecover() throws Exception {
        AtomicInteger failures = new AtomicInteger();
        when(client.searchMagnets(any())).thenAnswer(call -> {
            String query = call.<PanSouSearchCommand>getArgument(0).keyword();
            if (query.equals("Original") && failures.getAndIncrement() == 0) throw new IllegalStateException("temporary search outage");
            return new PanSouSearchResult(List.of(entry(1, "Show 1080p", 100L)));
        });
        var initial = search.searchSeries(request);
        assertThat(await(initial.comparison().id()).comparison().status()).isEqualTo("BLOCKED");
        search.continueComparison(initial.comparison().id());
        assertThat(await(initial.comparison().id()).comparison().status()).isEqualTo("COMPLETE");
        verify(client, times(1)).searchMagnets(new PanSouSearchCommand("Show", false));
        verify(client, times(2)).searchMagnets(new PanSouSearchCommand("Original", false));
    }

    @Test void manualRefreshPreservesPausedSnapshotAndUnsafeEvidenceReachesRawSubmission() throws Exception {
        var safety = new ReleaseSubmissionSafety(tables, new ReleaseFileAssessment(new MovieSeriesFileRenameService(), tags));
        search.shareSubmissionEvidence(safety);
        when(client.searchMagnets(any())).thenReturn(new PanSouSearchResult(List.of(entry(1, "Show 1080p", 100L))));
        doThrow(new GuangyaException(GuangyaException.Reason.INVALID_RESPONSE, "unsafe path")).when(guangya).resolve(anyString(), any());
        var refreshed = search.refreshRecommendSeries(new SeriesReleaseRecommendationRequest(null, null, null, "Show", null, 1, "1080p"));
        assertThat(refreshed.item()).isNull();
        assertThat(refreshed.items()).hasSize(1);
        doThrow(new GuangyaException(GuangyaException.Reason.UNAVAILABLE, "offline")).when(guangya).resolve(anyString(), any());
        assertThatThrownBy(() -> safety.check(magnet(1), ReleaseTarget.of("Show", null, null, null, 1, null),
                ReleaseIngestMetadata.manual().withUnverifiedRisk(true))).hasMessageContaining("安全校验失败");
        doThrow(new GuangyaException(GuangyaException.Reason.BUDGET_EXHAUSTED, "pause")).when(guangya).resolve(anyString(), any());
        when(client.searchMagnets(any())).thenReturn(new PanSouSearchResult(List.of(entry(2, "Show 1080p", 100L))));
        var paused = search.refreshRecommendSeries(new SeriesReleaseRecommendationRequest(null, null, null, "Show", null, 1, "1080p"));
        assertThat(paused.comparison().status()).isEqualTo("PAUSED");
        assertThat(paused.items()).hasSize(1);
    }

    @Test void prowlarrDirectMagnetsAndMissingTitleQualityUseTheSameFileAssessment() throws Exception {
        when(settings.usesPanSouForMagnetSearch()).thenReturn(false);
        var first = new com.medianexus.orchestrator.integration.prowlarr.ProwlarrRelease("Show S01", 999L, 20, 1, 10,
                "Indexer", null, 7, "guid1", magnet(1));
        var second = new com.medianexus.orchestrator.integration.prowlarr.ProwlarrRelease("Show S01 1080p", 100L, 5, 1, 10,
                "Indexer", null, 7, "guid2", magnet(2));
        when(prowlarr.search(anyString())).thenReturn(List.of(first, second));
        when(guangya.resolve(eq(magnet(1)), any())).thenThrow(new GuangyaException(GuangyaException.Reason.RESOURCE_REJECTED, "文件违规（353）"));
        var initial = search.searchSeries(request);
        var complete = await(initial.comparison().id());
        assertThat(complete.comparison().status()).isEqualTo("COMPLETE");
        assertThat(complete.comparison().recommendedRef()).isEqualTo(magnet(2));
        assertThat(complete.items()).hasSize(2);
        assertThat(complete.items().get(0).indexerId()).isEqualTo(7);
        assertThat(complete.items().get(0).seeders()).isEqualTo(5);
        assertThat(complete.items().get(1).evidence().reason()).contains("353");
        verify(client, atLeastOnce()).searchMagnets(any());
    }

    @Test void originalFileTableFallbackCanWinComparisonBeforeSubmission() throws Exception {
        when(settings.usesPanSouForMagnetSearch()).thenReturn(false);
        var release = new com.medianexus.orchestrator.integration.prowlarr.ProwlarrRelease("Show", 999L, 20, 1, 10,
                "Indexer", null, 7, "guid", "opaque");
        when(prowlarr.search(anyString())).thenReturn(List.of(release));
        var resolved = table(magnet(1), "Show S01 1080p", "Show.S01E01.1080p.mkv");
        var originalClient = mock(ProwlarrClient.class);
        when(originalClient.resolveTorrent(eq(release), any())).thenReturn(
                new com.medianexus.orchestrator.integration.prowlarr.ResolvedTorrent(magnet(1), Optional.of(resolved)));
        var shared = new ReleaseFileTables(guangya, originalClient);
        try (var comparison = new ReleaseCandidateComparison(new ReleaseCandidateDiscovery(client, prowlarr, settings, tags, shared),
                tags, shared, new ReleaseFileAssessment(new MovieSeriesFileRenameService(), tags), auth)) {
            var result = comparison.previewSeries(new SeriesReleaseRecommendationRequest(null, null, null, "Show", null, 1, "1080p"));
            assertThat(result.comparison().status()).isEqualTo("COMPLETE");
            assertThat(result.item().downloadRef()).isEqualTo("opaque");
            assertThat(result.item().evidence().reason()).contains("原始 torrent");
            assertThat(shared.knownMagnet(7, "opaque")).contains(magnet(1));
            verifyNoInteractions(guangya);
        }
    }

    @Test void differentReferencesResolvingToOneHashMergeWithoutLosingSourceEvidence() {
        when(settings.usesPanSouForMagnetSearch()).thenReturn(false);
        var first = new com.medianexus.orchestrator.integration.prowlarr.ProwlarrRelease("Show S01 1080p", 100L, 5, null, null,
                "A", null, 1, "guid-a", "opaque-a");
        var second = new com.medianexus.orchestrator.integration.prowlarr.ProwlarrRelease("Show S01 1080p 尝鲜版", 100L, 5, null, null,
                "B", null, 2, "guid-b", "opaque-b");
        when(prowlarr.search(anyString())).thenReturn(List.of(first, second));
        doReturn(new com.medianexus.orchestrator.integration.prowlarr.ResolvedTorrent(
                magnet(1), Optional.of(table(magnet(1), "Show S01 1080p", "Show.S01E01.1080p.mkv"))))
                .when(originalClient).resolveTorrent(any(), any());
        var result = search.previewSeries(new SeriesReleaseRecommendationRequest(null, null, null, "Show", null, 1, "1080p"));
        assertThat(result.comparison().status()).isEqualTo("COMPLETE");
        assertThat(result.items()).singleElement().satisfies(item -> {
            assertThat(item.evidence().status()).isEqualTo("RECOMMENDABLE");
            assertThat(item.evidence().preview()).isTrue();
        });
    }

    @Test void zeroSeedersRemainVisibleButNeverAutomaticallySelected() {
        when(settings.usesPanSouForMagnetSearch()).thenReturn(false);
        var release = new com.medianexus.orchestrator.integration.prowlarr.ProwlarrRelease("Show S01 1080p", 100L, 0, null, null,
                "Indexer", null, 7, "guid", magnet(1));
        when(prowlarr.search(anyString())).thenReturn(List.of(release));
        var request = new SeriesReleaseRecommendationRequest(null, null, null, "Show", null, 1, "1080p");
        assertThat(search.previewSeries(request).items()).hasSize(1);
        assertThatThrownBy(() -> search.recommendSeries(request)).isInstanceOf(ProwlarrReleaseIngestService.NoMatchingReleaseException.class);
    }

    @Test void sameHashUsesThePositiveSeederPublicationAndItsBackupReference() {
        when(settings.usesPanSouForMagnetSearch()).thenReturn(false);
        var first = new com.medianexus.orchestrator.integration.prowlarr.ProwlarrRelease("Show S01 1080p", 100L, 0, null, null,
                "A", null, 1, "guid-a", magnet(1));
        var second = new com.medianexus.orchestrator.integration.prowlarr.ProwlarrRelease("Show S01 1080p", 100L, 9, null, null,
                "B", null, 2, "guid-b", magnet(1), null, "backup");
        when(prowlarr.search(anyString())).thenReturn(List.of(first, second));
        var result = search.recommendSeries(new SeriesReleaseRecommendationRequest(null, null, null, "Show", null, 1, "1080p"));
        assertThat(result.items()).singleElement().satisfies(item -> {
            assertThat(item.indexerId()).isEqualTo(2);
            assertThat(item.seeders()).isEqualTo(9);
        });
    }

    private ProwlarrReleaseSearchResponse await(String id) throws InterruptedException {
        long end = System.nanoTime() + Duration.ofSeconds(3).toNanos();
        ProwlarrReleaseSearchResponse view;
        do { view = search.comparison(id); if (!view.comparison().status().equals("RUNNING")) return view; Thread.sleep(10); } while (System.nanoTime() < end);
        throw new AssertionError("比较未进入终态");
    }
    private static String magnet(int number) { return "magnet:?xt=urn:btih:%040x".formatted(number); }
    private PanSouSearchEntry entry(int number, String title, Long size) { return new PanSouSearchEntry(magnet(number), "", title, null, "source", size); }
    private TorrentFileTable table(String magnet, String root, String... files) {
        return new TorrentFileTable(PanSouMagnetIdentity.fromUrl(magnet).orElseThrow(), root,
                Arrays.stream(files).map(file -> new TorrentFileTable.Entry(root + "/" + file, 104_857_600L)).toList(), files.length * 104_857_600L);
    }
}
