package com.medianexus.orchestrator.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.dto.magnet.request.MovieMagnetIngestRequest;
import com.medianexus.orchestrator.dto.magnet.request.SeriesMagnetIngestRequest;
import com.medianexus.orchestrator.dto.resources.request.MovieReleaseOpenListIngestRequest;
import com.medianexus.orchestrator.dto.resources.request.SeriesReleaseOpenListIngestRequest;
import com.medianexus.orchestrator.dto.taskcenter.request.OpenListManualMagnetRetryRequest;
import com.medianexus.orchestrator.dto.taskcenter.request.OpenListReleaseRetryRequest;
import com.medianexus.orchestrator.integration.guangya.GuangyaClient;
import com.medianexus.orchestrator.integration.guangya.GuangyaException;
import com.medianexus.orchestrator.integration.guangya.TorrentFileTable;
import com.medianexus.orchestrator.integration.pansou.PanSouMagnetIdentity;
import java.util.List;
import java.util.Map;
import com.medianexus.orchestrator.integration.openlist.OpenListFileInfo;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ReleaseSubmissionSafetyTest {
    private static final String MAGNET = "magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567";
    private final GuangyaClient client = mock(GuangyaClient.class);
    private final ReleaseTarget movie = ReleaseTarget.of("Arrival", null, null, 2016, null, null);
    private final ReleaseTarget series = ReleaseTarget.of("Show", null, null, null, 1, null);
    private ReleaseSubmissionSafety safety;

    @BeforeEach
    void setUp() {
        safety = new ReleaseSubmissionSafety(new ReleaseFileTables(client, mock(com.medianexus.orchestrator.integration.prowlarr.ProwlarrClient.class)),
                new ReleaseFileAssessment(new MovieSeriesFileRenameService(), new ReleaseTitleTagParser()));
        when(client.cached(anyString())).thenReturn(Optional.empty());
        doThrow(new GuangyaException(GuangyaException.Reason.NOT_CONFIGURED, "未配置"))
                .when(client).resolve(anyString(), any());
    }

    private static final String HASH = "0123456789abcdef0123456789abcdef01234567";

    private String originalMovieEvidence() {
        return "RECOMMENDABLE; reason=原提交已核实; preview=false; camera=false; root=Arrival 2016 1080p; sourceTitles=[Arrival 2016 1080p]; file_table_source=光鸭文件表"
                + "\noriginal_file=Arrival.2016.1080p.mkv; bytes=2000000000; preview=false; camera=false";
    }

    @Test void organizationUsesReassessedOriginalTableWhenLiveSourceUnavailableWithoutDownloading() {
        doThrow(new GuangyaException(GuangyaException.Reason.UNAVAILABLE, "temporary" )).when(client).resolve(anyString(), any());
        String record = safety.checkMovieOrganizationRecovery(null, MAGNET, HASH, movie, ReleaseIngestMetadata.manual(), originalMovieEvidence());
        assertThat(record).contains("RECOMMENDABLE", "原任务持久文件表", "live=UNAVAILABLE", "bytes=2000000000");
        verify(client, times(1)).resolve(anyString(), any());
        // Normal admission still refuses missing current evidence, with no risk override introduced.
        assertThatThrownBy(() -> safety.check(MAGNET, movie, ReleaseIngestMetadata.manual())).hasMessageContaining("accept_unverified_risk");
    }

    @Test void recoveryCombinesOriginalYearDeclarationWithFreshUndatedTable() {
        cacheTable("Arrival 1080p", "Arrival 1080p.mkv");
        String record = safety.checkMovieOrganizationRecovery(null, MAGNET, HASH, movie,
                ReleaseIngestMetadata.manual(), originalMovieEvidence());
        assertThat(record).startsWith("RECOMMENDABLE;").contains("Arrival 2016 1080p");
    }

    @Test void freshConflictingOrInvalidTableNeverFallsBackToAcceptedHistoricalTable() {
        cacheTable("Arrival 2017 1080p", "Arrival 2017 1080p.mkv");
        assertThatThrownBy(() -> safety.checkMovieOrganizationRecovery(null, MAGNET, HASH, movie, ReleaseIngestMetadata.manual(), originalMovieEvidence()))
                .hasMessageContaining("年份");
        setUp();
        doThrow(new GuangyaException(GuangyaException.Reason.INVALID_RESPONSE, "invalid")).when(client).resolve(anyString(), any());
        assertThatThrownBy(() -> safety.checkMovieOrganizationRecovery(null, MAGNET, HASH, movie, ReleaseIngestMetadata.manual(), originalMovieEvidence()))
                .hasMessageContaining("RECOVERY_LIVE_INVALID_RESPONSE");
        doThrow(new GuangyaException(GuangyaException.Reason.UNAVAILABLE, "temporary")).when(client).resolve(anyString(), any());
        assertThatThrownBy(() -> safety.checkMovieOrganizationRecovery(null, MAGNET, HASH, movie, ReleaseIngestMetadata.manual(), originalMovieEvidence()))
                .hasMessageContaining("INVALID_RESPONSE");
    }

    @Test void historicalTableMustBeRecommendableCompleteAndBoundToStoredTaskHash() {
        for (String record : List.of("UNVERIFIED; root=Arrival", "RECOMMENDABLE; root=Arrival", originalMovieEvidence().replace("bytes=2000000000", "bytes=-1"),
                originalMovieEvidence().replace("Arrival.2016.1080p.mkv", "../Arrival.2016.1080p.mkv"))) {
            setUp();
            assertThatThrownBy(() -> safety.checkMovieOrganizationRecovery(null, MAGNET, HASH, movie, ReleaseIngestMetadata.manual(), record))
                    .hasMessageContaining("RECOVERY_ORIGINAL");
        }
        assertThatThrownBy(() -> safety.checkMovieOrganizationRecovery(null, MAGNET, "f".repeat(40), movie, ReleaseIngestMetadata.manual(), originalMovieEvidence()))
                .hasMessageContaining("HASH_MISMATCH");
        setUp();
        assertThatThrownBy(() -> safety.checkMovieOrganizationRecovery(null, MAGNET, HASH, movie, ReleaseIngestMetadata.manual(),
                originalMovieEvidence().replace("Arrival 2016", "Arrival 2017"))).hasMessageContaining("年份");
    }

    @Test void historicalAcceptanceCannotWashCachedCameraOrFreshUnverifiedIdentity() {
        safety.rememberInvalidFileTable(MAGNET);
        assertThatThrownBy(() -> safety.checkMovieOrganizationRecovery(null, MAGNET, HASH, movie, ReleaseIngestMetadata.manual(), originalMovieEvidence()))
                .hasMessageContaining("文件表安全校验失败");
        setUp();
        cacheTable("Arrival 2016 CAM 1080p", "Arrival.2016.CAM.1080p.mkv");
        assertThatThrownBy(() -> safety.checkMovieOrganizationRecovery(null, MAGNET, HASH, movie, ReleaseIngestMetadata.manual(), originalMovieEvidence()))
                .hasMessageContaining("枪版");
        setUp();
        cacheTable("Unrelated 2016 1080p", "Unrelated.2016.1080p.mkv");
        assertThatThrownBy(() -> safety.checkMovieOrganizationRecovery(null, MAGNET, HASH, movie, ReleaseIngestMetadata.manual(), originalMovieEvidence()))
                .hasMessageContaining("未核验");
    }

    @Test void organizationSeriesReassessesAllOriginalEpisodeFiles() {
        StringBuilder record = new StringBuilder("RECOMMENDABLE; reason=已核实; preview=false; camera=false; root=Show S01 1080p; sourceTitles=[Show S01 1080p]; file_table_source=光鸭文件表");
        for (int episode = 1; episode <= 30; episode++) record.append("\noriginal_file=%02d.1080p.mkv; bytes=%d; preview=false; camera=false".formatted(episode, 200000000L + episode));
        assertThat(safety.checkSeriesOrganizationRecovery(null, MAGNET, HASH, series, ReleaseIngestMetadata.manual(), record.toString()))
                .contains("RECOMMENDABLE", "original_file=30.1080p.mkv");
        setUp();
        assertThatThrownBy(() -> safety.checkSeriesOrganizationRecovery(null, MAGNET, HASH, series, ReleaseIngestMetadata.manual(),
                record.toString().replace("30.1080p.mkv", "S02E30.1080p.mkv"))).hasMessageContaining("不能安全执行");
    }

    @Test void safeRecoveryDiagnosticContainsReasonButNeverSignedUrlsOrTokens() {
        var rejection = new com.medianexus.orchestrator.common.exception.BusinessException(com.medianexus.orchestrator.common.exception.ErrorCode.BAD_REQUEST,
                "SOURCE_UNAVAILABLE https://dl.mypikpak.net/f?sign=TOPSECRET magnet:?xt=SECRET token=HIDDEN", org.springframework.http.HttpStatus.BAD_REQUEST);
        String safe = ReleaseSubmissionSafety.organizationRejectionReason(rejection);
        assertThat(safe).contains("SAFETY_REJECTED", "SOURCE_UNAVAILABLE").doesNotContain("https://", "magnet:", "TOPSECRET", "HIDDEN", "xt=SECRET");
        assertThat(safe.length()).isLessThan(280);
    }

    @Test
    void unknownRequiresExplicitPermissionAndNeverFabricatesFiles() {
        assertThatThrownBy(() -> safety.check(MAGNET, movie, ReleaseIngestMetadata.manual()))
                .hasMessageContaining("accept_unverified_risk");
        assertThat(safety.check(MAGNET, movie, ReleaseIngestMetadata.manual().withUnverifiedRisk(true)))
                .contains("UNVERIFIED").contains("显式接受");
    }

    @Test void manualSubmissionAcceptsDatedOrUndatedIdentityWithoutRelaxingAutomaticAdmission() {
        var title = metadata("Arrival", false);
        assertThat(safety.checkManualMovie(null, MAGNET, movie, title)).contains("sourceTitles=[Arrival]");
        assertThatThrownBy(() -> safety.checkMovie(null, MAGNET, movie, title)).hasMessageContaining("accept_unverified_risk");
        cacheTable("Arrival", "Arrival.mkv");
        assertThat(safety.checkManualMovie(null, MAGNET, movie, title)).contains("original_file=Arrival.mkv");
        assertThatThrownBy(() -> safety.checkMovie(null, MAGNET, movie, title)).hasMessageContaining("accept_unverified_risk");
    }

    @Test void manualBareEpisodesUseSourceEvidenceAndRemainStrictAboutDuplicateAndCrossSeasonFiles() {
        cacheTable("Show S01", "01.mkv", "02.mkv", "01.chs.srt");
        var release = ReleaseIngestMetadata.manual();
        String evidence = safety.checkManualSeries(null, MAGNET, series, release);
        assertThat(evidence).contains("root=Show S01", "original_file=01.mkv", "original_file=02.mkv");
        assertThatThrownBy(() -> safety.checkSeries(null, MAGNET, series, release)).hasMessageContaining("不能执行");
        assertThat(safety.checkManualSeries(null, MAGNET, series, release)).contains("original_file=01.mkv");
        for (String conflict : List.of("S02E02.mkv", "S01E01.mkv", "Show CAM E02.mkv")) {
            setUp();
            cacheTable("Show S01", "01.mkv", conflict);
            assertThatThrownBy(() -> safety.checkManualSeries(null, MAGNET, series, release.withUnverifiedRisk(true)))
                    .hasMessageContaining("提交安全检查拒绝");
        }
    }

    @Test void numberOnlyDisplayNameNeedsTableOrRiskConsentAndDoesNotOverrideTheAutomaticGuard() {
        var release = metadata("01.mkv", false);
        assertThatThrownBy(() -> safety.checkManualSeries(null, MAGNET, series, release)).hasMessageContaining("accept_unverified_risk");
        cacheTable("Show S01", "01.mkv");
        assertThat(safety.checkManualSeries(null, MAGNET, series, release)).contains("original_file=01.mkv");
        assertThatThrownBy(() -> safety.checkSeries(null, MAGNET, series, release)).hasMessageContaining("身份冲突");
    }

    @Test void manualMissingIdentityStillNeedsConsentAndInvalidTablesRemainFatal() {
        var release = ReleaseIngestMetadata.manual();
        assertThatThrownBy(() -> safety.checkManualMovie(null, MAGNET, movie, release)).hasMessageContaining("accept_unverified_risk");
        assertThat(safety.checkManualMovie(null, MAGNET, movie, release.withUnverifiedRisk(true))).contains("显式接受");
        safety.rememberInvalidFileTable(MAGNET);
        assertThatThrownBy(() -> safety.checkManualMovie(null, MAGNET, movie, metadata("Arrival", true)))
                .hasMessageContaining("文件表安全校验失败");
    }

    @Test void textualSeasonDeclarationsCannotPassMovieSubmission() {
        for (String season : List.of("第一季", "2nd Season")) {
            assertThatThrownBy(() -> safety.check(MAGNET, movie,
                    new ReleaseIngestMetadata("MANUAL_MAGNET", "Arrival 2016 " + season + " 1080p", null, null, null, null, List.of(), List.of(), true)))
                    .hasMessageContaining("季度");
        }
    }

    @Test
    void invalidMagnetAndInvalidResponseCannotBeAcknowledgedOrForgotten() {
        var accepted = ReleaseIngestMetadata.manual().withUnverifiedRisk(true);
        assertThatThrownBy(() -> safety.check("magnet:?xt=urn:btih:bad", movie, accepted))
                .hasMessageContaining("BTIH");
        doThrow(new GuangyaException(GuangyaException.Reason.INVALID_RESPONSE, "非法相对文件路径"))
                .when(client).resolve(anyString(), any());
        assertThatThrownBy(() -> safety.check(MAGNET, movie, accepted)).hasMessageContaining("非法相对文件路径");
        doThrow(new GuangyaException(GuangyaException.Reason.UNAVAILABLE, "超时"))
                .when(client).resolve(anyString(), any());
        assertThatThrownBy(() -> safety.check(MAGNET, movie, accepted)).hasMessageContaining("非法相对文件路径");
    }

    @Test
    void knownReleaseConflictsAndCameraAreCheckedEvenWithoutResolver() {
        for (String title : List.of("Arrival 2017 1080p", "Arrival 2016 CAM 1080p")) {
            setUp();
            assertThatThrownBy(() -> safety.check(MAGNET, movie, metadata(title, true)))
                    .hasMessageNotContaining("accept_unverified_risk");
        }
        setUp();
        assertThatThrownBy(() -> safety.check(MAGNET, series, metadata("Show S02 1080p", true)))
                .hasMessageContaining("季");
    }

    @Test
    void sourceConflictSurvivesSameHashRawMagnetSubmission() {
        assertThatThrownBy(() -> safety.check(MAGNET, movie, metadata("Arrival 2017 1080p", true)))
                .hasMessageContaining("年份");
        assertThatThrownBy(() -> safety.check(MAGNET, movie, ReleaseIngestMetadata.manual().withUnverifiedRisk(true)))
                .hasMessageContaining("年份");
    }

    @Test
    void unsafeExecutionIsNotAnUnverifiedRisk() {
        cacheTable("Show S01 1080p", "Show S01E01 1080p.mkv", "unknown.mp4");
        assertThatThrownBy(() -> safety.check(MAGNET, series, ReleaseIngestMetadata.manual().withUnverifiedRisk(true)))
                .hasMessageContaining("不能安全执行");
    }

    @Test
    void resolvedMovieAndMixedPreviewSeasonKeepOriginalNamesAndVersionEvidence() {
        cacheTable("Arrival 2016 1080p", "Arrival 2016 1080p.mkv");
        assertThat(safety.check(MAGNET, movie, ReleaseIngestMetadata.manual()))
                .contains("RECOMMENDABLE", "Arrival 2016 1080p.mkv");
        cacheTable("Show S01 1080p", "Show S01E01 1080p.mkv", "Show S01E02 尝鲜版 1080p.ts");
        assertThat(safety.check(MAGNET, series, ReleaseIngestMetadata.manual()))
                .contains("RECOMMENDABLE", "preview=true", "Show S01E02 尝鲜版 1080p.ts");
    }

    @Test void unknownVideosOfAnySizeCannotBeAcknowledged() {
        var entries = List.of(new TorrentFileTable.Entry("Arrival.2016.1080p.mkv", 2000000000L),
                new TorrentFileTable.Entry("unknown.MP4", 296080),
                new TorrentFileTable.Entry("unknown.MKV", 636976));
        when(client.cached(MAGNET)).thenReturn(Optional.of(new TorrentFileTable(
                PanSouMagnetIdentity.fromUrl(MAGNET).orElseThrow(), "Arrival 2016 1080p", entries, 2000933056L)));
        assertThatThrownBy(() -> safety.check(MAGNET, movie, ReleaseIngestMetadata.manual())).hasMessageContaining("未判明");
        assertThatThrownBy(() -> safety.check(MAGNET, movie, ReleaseIngestMetadata.manual().withUnverifiedRisk(true)))
                .hasMessageContaining("未判明");
    }

    @Test
    void magnetDisplayNameAlsoCarriesNonBypassableEvidence() {
        assertThatThrownBy(() -> safety.check(MAGNET + "&dn=Arrival.2016.CAM", movie,
                ReleaseIngestMetadata.manual().withUnverifiedRisk(true))).hasMessageContaining("枪版");
    }

    @Test
    void comparisonSafetyFailuresAndSourceTitlesAreSharedWithRawSubmission() {
        safety.rememberInvalidFileTable(MAGNET);
        assertThatThrownBy(() -> safety.check(MAGNET, movie, ReleaseIngestMetadata.manual().withUnverifiedRisk(true)))
                .hasMessageContaining("文件表安全校验失败");
        setUp();
        safety.rememberSourceTitles(MAGNET, List.of("Arrival 2017 1080p"));
        assertThatThrownBy(() -> safety.check(MAGNET, movie, ReleaseIngestMetadata.manual().withUnverifiedRisk(true)))
                .hasMessageContaining("年份");
    }


    @Test
    void requestJsonDefaultsAndExplicitPermissionsAndLegacyConstructors() throws Exception {
        ObjectMapper json = new ObjectMapper();
        for (Class<?> type : List.of(MovieMagnetIngestRequest.class, SeriesMagnetIngestRequest.class,
                MovieReleaseOpenListIngestRequest.class, SeriesReleaseOpenListIngestRequest.class,
                OpenListManualMagnetRetryRequest.class, OpenListReleaseRetryRequest.class)) {
            Object absent = json.readValue("{}", type);
            Object explicit = json.readValue("{\"accept_unverified_risk\":true}", type);
            assertThat(type.getMethod("acceptUnverifiedRisk").invoke(absent)).isEqualTo(false);
            assertThat(type.getMethod("acceptUnverifiedRisk").invoke(explicit)).isEqualTo(true);
        }
        assertThat(new MovieMagnetIngestRequest(MAGNET, "Arrival", null, 2016, null).acceptUnverifiedRisk()).isFalse();
        assertThat(new OpenListManualMagnetRetryRequest(MAGNET).acceptUnverifiedRisk()).isFalse();
    }

    @Test void isolationIsRequiredForAutomationAndReceiptMustMatchSubmission() {
        cacheTable("Arrival 2016 1080p", "Arrival.2016.1080p.mkv", "notes.txt");
        var record = safety.checkMovie(null, MAGNET, movie, ReleaseIngestMetadata.manual());
        assertThat(record).startsWith("ISOLATED;");
        assertThatThrownBy(() -> ReleaseSubmissionSafety.requireDirectDelivery(record)).hasMessageContaining("独立暂存区");
        var planner = new ManualIngestPlanner(new MovieSeriesFileRenameService(), new ReleaseTitleTagParser(), null, null);
        var input = new ManualIngestPlanner.Input("MOVIE", null, "Arrival", null, 2016, null, null, record);
        var video = new OpenListFileInfo("Arrival.2016.1080p.mkv", 104857600L, false, "/stage");
        var notes = new OpenListFileInfo("notes.txt", 104857600L, false, "/stage");
        var plan = planner.plan("/stage", "/library", List.of(video, notes), input);
        assertThat(plan.verdict()).isEqualTo("PASS");
        assertThat(plan.plan().expectedTargetNames()).hasSize(1);
        assertThat(planner.plan("/stage", "/library", List.of(video), input).verdict()).isEqualTo("STOP");
    }

    @Test void selectedMovieRequiresAFeatureWithoutSeasonChecks() {
        var selected = metadata("Arrival 2016", false).selectedRelease(null);
        cacheTable("Arrival 2016", "Arrival.2016.1080p.mkv");
        var result = safety.preview(MAGNET, movie, client.cached(MAGNET).orElseThrow());
        assertThat(result.inventory().expected()).isNull();
        assertThat(result.status()).isEqualTo("RECOMMENDABLE");
        assertThat(safety.checkManualMovie(null, MAGNET, movie, selected)).contains("正片已核验");
        cacheTable("Arrival 2016", "Arrival.S01E01.mkv");
        assertThatThrownBy(() -> safety.checkManualMovie(null, MAGNET, movie, selected)).hasMessageContaining("季度");
    }

    @Test void selectedRealSeasonExcludesOnlyStandaloneSitePromotions() {
        String title = "【高清剧集网发布 www.DDHDTV.com】异人之下[全27集][国语配音+中文字幕].I.Am.Nobody.S01.2023.2160p.WEB-DL.H265.AAC-SeeWEB";
        var target = new ReleaseTarget(List.of("异人之下", "I Am Nobody"), null, 1, "2160p", 27);
        var files = new java.util.ArrayList<TorrentFileTable.Entry>();
        for (String prefix : List.of("电视", "高清"))
            files.add(new TorrentFileTable.Entry("【更多" + prefix + "剧集下载请访问 www.DDHDTV.com】【更多剧集打包下载请访问 www.DDHDTV.com】.MKV", 636976));
        for (int i = 1; i <= 27; i++)
            files.add(new TorrentFileTable.Entry("异人之下.I.Am.Nobody.S01E%02d.2023.2160p.WEB-DL.H265.AAC-SeeWEB.mp4".formatted(i), 1120481410));
        var table = new TorrentFileTable(PanSouMagnetIdentity.fromUrl(MAGNET).orElseThrow(), title, files,
                files.stream().mapToLong(TorrentFileTable.Entry::sizeBytes).sum());
        when(client.cached(MAGNET)).thenReturn(Optional.of(table));
        safety.rememberSourceTitles(MAGNET, List.of(title));
        var preview = safety.preview(MAGNET, target, table);
        assertThat(preview.status()).as(preview.reason()).isEqualTo("RECOMMENDABLE");
        assertThat(preview.targetFiles()).isEqualTo(27);
        assertThat(safety.checkManualSeries(null, MAGNET, target, metadata(title, false).selectedRelease(null))).contains("已齐集");
    }

    @Test void selectedTitleKeepsCommaSeparatedCreditsTogether() {
        var target = new ReleaseTarget(List.of("Adolescence"), null, 1, null, 1);
        cacheTable("Adolescence S01", "Adolescence.S01E01.mkv");
        String title = "Adolescence S01 1080p HDrezka, TVShows, LostFilm";
        safety.rememberSourceTitles(MAGNET, List.of(title));
        var record = safety.checkManualSeries(null, MAGNET, target, metadata(title, false).selectedRelease(null)
                .withReplacementVersion("add:" + "a".repeat(64)));
        assertThat(ReleaseSubmissionSafety.replacementVersion(record)).isEqualTo("add:" + "a".repeat(64));
        assertThat(ReleaseSubmissionSafety.replacementVersion("MANUAL; reason=" + record)).isNull();
        var aliases = mock(SeriesReleaseAliases.class);
        when(aliases.enrich(eq(42), any())).thenReturn(target);
        var planner = new ManualIngestPlanner(new MovieSeriesFileRenameService(), new ReleaseTitleTagParser(), null, aliases);
        var input = new ManualIngestPlanner.Input("TV", 42, "Adolescence", null, null, 1, title, record);
        var decision = planner.plan("/stage", "/library", List.of(
                new OpenListFileInfo("Adolescence.S01E01.mkv", 104857600L, false, "/stage")), input);
        assertThat(decision.checks().get(0).result()).as(decision.checks().get(0).reason()).isEqualTo("PASS");
    }

    @Test void selectedMappingSurvivesStagingAndRejectsStaleOrDuplicateChoices() {
        var target = new ReleaseTarget(List.of("Show"), null, 1, null, 2);
        cacheTable("Show S01", "01.mkv", "video_04.mkv");
        var preview = safety.preview(MAGNET, target, client.cached(MAGNET).orElseThrow());
        assertThat(preview.status()).as(preview.reason()).isEqualTo("NEEDS_PROCESSING");
        String key = preview.inventory().files().get(1).key();
        var release = metadata("Show S01", false);
        for (var choices : List.of(Map.of(key, 1), Map.of(key, 3), Map.of("stale", 2), Map.of(key, 2, "other", 1))) {
            assertThatThrownBy(() -> safety.checkManualSeries(null, MAGNET, target, release.selectedRelease(choices)))
                    .hasMessageContaining("拒绝");
        }
        var record = safety.checkManualSeries(null, MAGNET, target, release.selectedRelease(Map.of(key, 2)));
        var planner = new ManualIngestPlanner(new MovieSeriesFileRenameService(), new ReleaseTitleTagParser(), null, null);
        for (String category : List.of("TV", "ANIME")) {
            var input = new ManualIngestPlanner.Input(category, null, "Show", null, null, 1, "Show S01", record);
            var files = List.of(new OpenListFileInfo("video_04.mkv", 104857600L, false, "/stage/dir"),
                    new OpenListFileInfo("01.mkv", 104857600L, false, "/stage"));
            var decision = planner.plan("/stage", "/library", files, input);
            assertThat(decision.verdict()).isEqualTo("PASS");
            assertThat(decision.plan().expectedTargetNames()).contains("Show - S01E02.mkv");
            assertThat(planner.plan("/stage", "/library", files.subList(1, 2), input).verdict()).isEqualTo("STOP");
        }
    }

    @Test void singleSeasonWithoutSeasonTagUsesSameRuleFromPreviewToReceipt() {
        String title = "照明商店.Light.Shop.2024.EP01-08.HD1080P.X264.AAC.Korean.CHS";
        var names = java.util.stream.IntStream.rangeClosed(1, 8)
                .mapToObj(i -> "Light.Shop.2024.EP%02d.1080p.mkv".formatted(i)).toArray(String[]::new);
        cacheTable(title, names);
        var target = new ReleaseTarget(List.of("照明商店", "Light Shop"), null, 1, null, 8, true);
        var table = client.cached(MAGNET).orElseThrow();
        var release = metadata(title, false).selectedRelease(null);
        assertThat(safety.preview(MAGNET, target, table).status()).isEqualTo("RECOMMENDABLE");
        var evidence = safety.checkManualSeries(null, MAGNET, target, release);
        var aliases = mock(SeriesReleaseAliases.class);
        when(aliases.enrich(any(), any())).thenReturn(target);
        var planner = new ManualIngestPlanner(new MovieSeriesFileRenameService(), new ReleaseTitleTagParser(),
                mock(MovieReleaseAliases.class), aliases);
        var input = new ManualIngestPlanner.Input("TV", 42, "照明商店", "Light Shop", null, 1, title,
                ReleaseSubmissionSafety.requireWholeSeason(evidence));
        var files = table.files().stream().map(file -> new OpenListFileInfo(file.path(), file.sizeBytes(), false, "/stage")).toList();
        var result = planner.plan("/stage", "/library", files, input);
        assertThat(result.verdict()).as(result.checks().toString()).isEqualTo("PASS");
        assertThat(result.plan().expectedTargetNames()).hasSize(8);
        assertThat(planner.plan("/stage", "/library", files.subList(0, 7), input).verdict()).isEqualTo("STOP");
        var ambiguous = new ReleaseTarget(target.titles(), null, 1, null, 8, false);
        assertThat(safety.preview(MAGNET, ambiguous, table).inventory().confirmSeason()).isTrue();
        assertThatThrownBy(() -> safety.checkManualSeries(null, MAGNET, ambiguous, release)).hasMessageContaining("季度");
        cacheTable(title, java.util.Arrays.copyOf(names, 7));
        assertThatThrownBy(() -> safety.checkManualSeries(null, MAGNET, target, release)).hasMessageContaining("缺");
        cacheTable("Light Shop S02", names);
        assertThatThrownBy(() -> safety.checkManualSeries(null, MAGNET, target, release)).hasMessageContaining("S02").hasMessageContaining("目标第 1 季冲突");
    }

    @Test void selectedSeasonNeverTreatsMissingOrUnknownAsComplete() {
        var target = new ReleaseTarget(List.of("Show"), null, 1, null, 10);
        var release = metadata("Show", true).selectedRelease(null);
        assertThatThrownBy(() -> safety.checkSeries(null, MAGNET, target, release)).hasMessageContaining("文件清单");
        assertThatThrownBy(() -> safety.checkManualSeries(null, MAGNET, target, release)).hasMessageContaining("文件清单");
        cacheTable("Show", "01.mkv");
        assertThatThrownBy(() -> safety.checkManualSeries(null, MAGNET, target, release)).hasMessageContaining("季度");
        cacheTable("Show S01", "01.mkv", "02.mkv", "03.mkv", "04.mkv", "05.mkv", "06.mkv", "07.mkv", "08.mkv", "09.mkv");
        assertThatThrownBy(() -> safety.checkManualSeries(null, MAGNET, target, release)).hasMessageContaining("缺第 10 集");
    }

    @Test void siteDocumentsAndImagesAllowManualVersionsButNeverUnknownAttachments() {
        var target = new ReleaseTarget(List.of("Show"), null, 1, null, 1, true);
        String doc = "【更多高品质资源请访问 www.example.org】【更多高品质资源请访问 www.example.org】.doc";
        String png = "更多电视剧集下载请访问 高清剧集网官网（www.example.org）.png";
        cacheTable("Show", "01.mp4", "01.mkv", doc, png);
        var preview = safety.preview(MAGNET, target, client.cached(MAGNET).orElseThrow());
        assertThat(preview.status()).as(preview.reason()).isEqualTo("NEEDS_PROCESSING");
        assertThat(preview.inventory().files()).extracting("kind").containsExactly("VIDEO", "VIDEO", "RETAIN", "RETAIN");
        String key = preview.inventory().files().get(1).key();
        var release = metadata("Show", false).forSelection(
                new SeriesReleaseOpenListIngestRequest.Selection(Map.of(key, 1), false, false), null);
        assertThat(safety.checkManualSeries(null, MAGNET, target, release)).contains("assigned=1");
        cacheTable("Show", "01.mkv", "Show." + png + ".zip");
        assertThatThrownBy(() -> safety.checkManualSeries(null, MAGNET, target, release)).hasMessageContaining("伪装");
    }

    @Test void mergedFilesAndSpecialsAreNeverSelectableAsRegularEpisodes() {
        var target = new ReleaseTarget(List.of("Show"), null, 1, null, 12, true);
        for (String name : List.of("Show.07-09.1080p.mkv", "Show.S00E01.mkv", "Show.S01E01-E03.mkv")) {
            cacheTable("Show", name);
            var evidence = safety.preview(MAGNET, target, client.cached(MAGNET).orElseThrow());
            assertThat(evidence.inventory().files()).hasSize(1);
            assertThat(evidence.status()).as(name).isEqualTo("UNSUITABLE");
        }
    }

    @Test void interactiveSelectionKeepsOnlyChosenFilesAndChecksIdentityAndSafety() {
        var target = new ReleaseTarget(List.of("Show"), null, 1, null, 12, true);
        cacheTable("Show 07-09", "07.mkv", "07.mp4", "08.mkv", "09.mkv", "广告.pdf");
        var table = client.cached(MAGNET).orElseThrow();
        var preview = safety.preview(MAGNET, target, table);
        assertThat(preview.status()).as(preview.reason()).isEqualTo("NEEDS_PROCESSING");
        assertThat(preview.inventory().confirmSeason()).isFalse();
        var files = preview.inventory().files();
        var matches = Map.of(files.get(1).key(), 7, files.get(2).key(), 8);
        var release = metadata("Show 07-09", false).forSelection(
                new SeriesReleaseOpenListIngestRequest.Selection(matches, false, false), null);
        var evidence = safety.checkManualSeries(null, MAGNET, target, release.withReplacementVersion("b".repeat(64)));
        assertThat(ReleaseSubmissionSafety.replacementVersion(evidence)).isNull();
        var planner = new ManualIngestPlanner(new MovieSeriesFileRenameService(), new ReleaseTitleTagParser(), null, null);
        var input = new ManualIngestPlanner.Input("TV", null, "Show", null, null, 1, "Show 07-09", evidence);
        var received = files.stream().map(file -> new OpenListFileInfo(file.path(), file.bytes(), false, "/stage")).toList();
        var decision = planner.plan("/stage", "/library", received, input);
        assertThat(decision.verdict()).as(decision.checks().toString()).isEqualTo("PASS");
        assertThat(decision.plan().expectedTargetNames()).containsExactlyInAnyOrder("Show - S01E07.mp4", "Show - S01E08.mkv");
        var withoutUnselected = planner.plan("/stage", "/library", received.subList(1, 5), input);
        assertThat(withoutUnselected.verdict()).isEqualTo("PASS");
        assertThat(withoutUnselected.plan().expectedTargetNames()).isEqualTo(decision.plan().expectedTargetNames());
        var multiple = new ReleaseTarget(List.of("Show"), null, 1, null, 12);
        assertThatThrownBy(() -> safety.checkManualSeries(null, MAGNET, multiple, release)).hasMessageContaining("季度");
        var confirmed = release.forSelection(new SeriesReleaseOpenListIngestRequest.Selection(matches, true, false), null);
        assertThat(safety.checkManualSeries(null, MAGNET, multiple, confirmed)).contains("assigned=7");
        cacheTable("Show S02", "07.mkv", "07.mp4", "08.mkv");
        assertThatThrownBy(() -> safety.checkManualSeries(null, MAGNET, multiple, confirmed)).hasMessageContaining("冲突");
        var admin = release.forSelection(new SeriesReleaseOpenListIngestRequest.Selection(matches, true, true), null);
        assertThat(safety.checkManualSeries(null, MAGNET, multiple, admin)).startsWith("SELECTED_ADMIN");
        cacheTable("Show S02", "07.mkv", "07.mp4", "08.mkv", "unknown.pdf");
        assertThatThrownBy(() -> safety.checkManualSeries(null, MAGNET, multiple, admin)).hasMessageContaining("未判明");
    }

    private ReleaseIngestMetadata metadata(String title, boolean accepted) {
        return new ReleaseIngestMetadata("PROWLARR", title, null, null, 1, "opaque", List.of("1080p"), List.of())
                .withUnverifiedRisk(accepted);
    }

    private void cacheTable(String root, String... names) {
        var entries = java.util.Arrays.stream(names).map(name -> new TorrentFileTable.Entry(name, 100L * 1024 * 1024)).toList();
        when(client.cached(MAGNET)).thenReturn(Optional.of(new TorrentFileTable(
                PanSouMagnetIdentity.fromUrl(MAGNET).orElseThrow(), root, entries, entries.size() * 100L * 1024 * 1024)));
    }

    @Test void isolatedSeasonPreservesBonusTreeAndRejectsPartialReceipt() {
        var show = new ReleaseTarget(List.of("True Detective"), null, 1, null, 2);
        String first = "True Detective S01E01.mkv", second = "True Detective S01E02.mkv";
        String extra = "Making True Detective.mkv";
        cacheTable("True Detective S01 1080p", first, second, "Featurettes/" + extra, "poster.jpg");
        var record = safety.checkSeries(null, MAGNET, show, ReleaseIngestMetadata.manual());
        assertThat(record).startsWith("ISOLATED;");
        var aliases = mock(SeriesReleaseAliases.class);
        when(aliases.enrich(eq(18), any())).thenReturn(show);
        var planner = new ManualIngestPlanner(new MovieSeriesFileRenameService(), new ReleaseTitleTagParser(), null, aliases);
        var input = new ManualIngestPlanner.Input("TV", 18, "True Detective", null, null, 1, null, record);
        var files = List.of(new OpenListFileInfo(extra, 104857600L, false, "/stage/Featurettes"),
                new OpenListFileInfo("poster.jpg", 104857600L, false, "/stage"),
                new OpenListFileInfo(first, 104857600L, false, "/stage"),
                new OpenListFileInfo(second, 104857600L, false, "/stage"));
        var plan = planner.plan("/stage", "/library", files, input).forNewSeason();
        assertThat(plan.verdict()).as(plan.checks().toString()).isEqualTo("PASS");
        assertThat(plan.plan().expectedTargetNames()).hasSize(2);
        assertThat(plan.plan().publication().entries()).extracting(e -> e.kind())
                .containsExactlyInAnyOrder("VIDEO", "VIDEO", "RETAIN", "RETAIN");
        assertThat(planner.plan("/stage", "/library", files.subList(0, 3), input).verdict()).isEqualTo("STOP");
    }

    @Test void optionalSeasonSubtitlesRequireIsolationAndNeverPolluteTheLibrary() {
        var target = new ReleaseTarget(List.of("Severance"), null, 1, null, 9);
        String title = "Severance S01 1080p";
        var paths = new java.util.ArrayList<String>();
        for (int ep = 1; ep <= 9; ep++) {
            String stem = "Severance.S01E%02d.1080p.WEBRip.x265-RARBG".formatted(ep);
            paths.add(stem + ".mp4");
            for (int track = 1; track <= 42; track++)
                paths.add("Subs/" + stem + "/%02d_tam.srt".formatted(track));
        }
        cacheTable(title, paths.toArray(String[]::new));
        var preview = safety.preview(MAGNET, target, client.cached(MAGNET).orElseThrow());
        assertThat(preview.status()).as(preview.reason()).isEqualTo("RECOMMENDABLE");
        assertThat(preview.inventory().files()).filteredOn(f -> "RETAIN".equals(f.kind())).hasSize(378);
        var record = safety.checkSeries(null, MAGNET, target, ReleaseIngestMetadata.manual());
        assertThat(record).startsWith("ISOLATED;");
        assertThatThrownBy(() -> ReleaseSubmissionSafety.requireDirectDelivery(record)).hasMessageContaining("独立暂存区");
        var aliases = mock(SeriesReleaseAliases.class);
        when(aliases.enrich(eq(18), any())).thenReturn(target);
        var planner = new ManualIngestPlanner(new MovieSeriesFileRenameService(), new ReleaseTitleTagParser(), null, aliases);
        var input = new ManualIngestPlanner.Input("TV", 18, "Severance", null, null, 1, title, record);
        var files = paths.stream().map(path -> new OpenListFileInfo(path.substring(path.lastIndexOf('/') + 1),
                104857600L, false, path.contains("/") ? "/stage/" + path.substring(0, path.lastIndexOf('/')) : "/stage")).toList();
        var result = planner.plan("/stage", "/library", files, input).forNewSeason();
        assertThat(result.verdict()).as(result.checks().toString()).isEqualTo("PASS");
        assertThat(result.plan().expectedTargetNames()).hasSize(9).allMatch(name -> name.endsWith(".mp4"));
        assertThat(result.plan().publication().entries()).filteredOn(e -> "RETAIN".equals(e.kind())).hasSize(378);
        assertThat(planner.plan("/stage", "/library", files.subList(0, files.size() - 1), input).verdict()).isEqualTo("PASS");
        assertThat(planner.plan("/stage", "/library", files.subList(1, files.size()), input).verdict()).isEqualTo("STOP");
    }
}
