package com.medianexus.orchestrator.service;

import static org.assertj.core.api.Assertions.assertThat;
import com.medianexus.orchestrator.integration.guangya.TorrentFileTable;
import com.medianexus.orchestrator.integration.pansou.PanSouMagnetIdentity;
import java.util.List;
import org.junit.jupiter.api.Test;

class ReleaseFileAssessmentTest {
    private final ReleaseFileAssessment assessment = new ReleaseFileAssessment(new MovieSeriesFileRenameService(), new ReleaseTitleTagParser());
    private final ReleaseTarget target = ReleaseTarget.of("切尔诺贝利", "Chernobyl", null, null, 1, "1080p");

    @Test void seasonConflictShowsFieldAndActualToken() {
        var second = new ReleaseTarget(List.of("Chernobyl"), null, 2, "1080p", 1);
        String video = "Chernobyl.S01E01.mkv";
        var conflict = assessment.seriesPreview(second, List.of(video), table("Chernobyl", video));
        assertThat(conflict.reason()).contains("文件名", "S01", "第 2 季").doesNotContain("发布标题");
        var title = assessment.seriesPreview(second, List.of("Chernobyl S01"), table("Chernobyl", "Chernobyl.S02E01.mkv"));
        assertThat(title.reason()).contains("发布标题", "S01");
    }

    @Test void ignoresOnlyStandalonePromotionalVideosRegardlessOfPaddedSize() {
        String advertisement = "【更多无水印高品质资源请访问 www.Butailing.com】.MKV";
        var safe = sizedTable("Chernobyl S01 1080p", new TorrentFileTable.Entry("Chernobyl.S01E01.mkv", 200000000),
                new TorrentFileTable.Entry(advertisement, 636976));
        assertThat(assessment.assess(target, List.of("Chernobyl S01 1080p"), safe).evidence().status()).isEqualTo("RECOMMENDABLE");
        var variant = sizedTable("Chernobyl S01 1080p", new TorrentFileTable.Entry("Chernobyl.S01E01.mkv", 200000000),
                new TorrentFileTable.Entry(advertisement.replace("无水印", ""), 296080));
        assertThat(assessment.assess(target, List.of("Chernobyl S01 1080p"), variant).evidence().status()).isEqualTo("RECOMMENDABLE");
        var padded = sizedTable("Chernobyl S01 1080p", new TorrentFileTable.Entry("Chernobyl.S01E01.mkv", 200000000),
                new TorrentFileTable.Entry(advertisement, 500L * 1024 * 1024));
        assertThat(assessment.assess(target, List.of("Chernobyl S01 1080p"), padded).evidence().status()).isEqualTo("RECOMMENDABLE");
        for (var extra : List.of(new TorrentFileTable.Entry("unknown.mkv", 636976),
                new TorrentFileTable.Entry("Chernobyl " + advertisement, 500L * 1024 * 1024))) {
            assertThat(assessment.assess(target, List.of("Chernobyl S01 1080p"), sizedTable("Chernobyl S01 1080p",
                    new TorrentFileTable.Entry("Chernobyl.S01E01.mkv", 200000000), extra)).evidence().status()).isEqualTo("NEEDS_PROCESSING");
        }
    }

    @Test
    void recognizesChineseRootWithEpisodeRangeAndRelativeSecondSeasonWithoutBlindOffset() {
        var chinese = ReleaseTarget.of("隐秘的角落", "The Bad Kids", null, null, 1, "1080p");
        assertThat(assessment.assess(chinese, List.of("隐秘的角落01-12全集1080p"),
                table("隐秘的角落01-12全集1080p", "隐秘的角落第1集-蓝光1080P.mp4", "隐秘的角落尝鲜版07.mp4"))
                .evidence().status()).isEqualTo("RECOMMENDABLE");
        var second = ReleaseTarget.of("Show", null, null, null, 2, "1080p");
        assertThat(assessment.assess(second, List.of("Show Season 2 1080p"),
                table("Show Season 2 1080p", "Show - 01 [1080p].mkv", "Show - 02 [1080p].mkv"))
                .evidence().status()).isEqualTo("RECOMMENDABLE");
        assertThat(assessment.assess(second, List.of("Show Season 2 1080p"),
                table("Show Season 2 1080p", "Show - 26 [1080p].mkv", "Show - 27 [1080p].mkv"))
                .evidence().status()).isEqualTo("NEEDS_PROCESSING");
    }
    @Test
    void fileEvidencePromotesSmallPackWithoutTitleCompleteOrCapacityHeuristic() {
        var table = sizedTable("Chernobyl (2019) Season 1 1080p",
                new TorrentFileTable.Entry("Chernobyl.S01E01.1.23.45.mkv", 100),
                new TorrentFileTable.Entry("Chernobyl.S01E02.mkv", 100));
        var evidence = assessment.assess(target, List.of("Chernobyl Season 1 HEVC 1080p 7RIP"), table).evidence();
        assertThat(evidence.status()).isEqualTo("RECOMMENDABLE");
        assertThat(evidence.targetFiles()).isEqualTo(2);
        assertThat(evidence.targetBytes()).isEqualTo(200L);
    }

    @Test
    void unknownVideosAndCrossSeasonPackagesCannotBeAutoSubmitted() {
        assertThat(assessment.assess(target, List.of("Chernobyl S01 1080p"),
                table("Chernobyl Season 1 1080p", "Chernobyl.S01E01.mkv", "02.flv")).evidence().status()).isEqualTo("NEEDS_PROCESSING");
        assertThat(assessment.assess(target, List.of("Chernobyl S01-S02 Complete 1080p"),
                table("Chernobyl 1080p", "Season 1/Chernobyl.S01E01.mkv", "Season 2/Chernobyl.S02E01.mkv"))
                .evidence().status()).isEqualTo("NEEDS_PROCESSING");
    }

    @Test
    void explicitIdentityConflictCannotBeWashedByMatchingDirectory() {
        var evidence = assessment.assess(target, List.of("Chernobyl Movie 1080p"),
                table("Chernobyl Season 1 1080p", "Chernobyl.S01E01.mkv")).evidence();
        assertThat(evidence.status()).isEqualTo("UNSUITABLE");
    }

    @Test
    void filesOverrideMissingTitleQualityButNeverAllowLowerQualityFallback() {
        assertThat(assessment.assess(target, List.of("Chernobyl"), table("Chernobyl Season 1", "Chernobyl.S01E01.HD1080P.mp4"))
                .evidence().status()).isEqualTo("RECOMMENDABLE");
        assertThat(assessment.assess(target, List.of("Chernobyl"), table("Chernobyl Season 1", "Chernobyl.S01E01.720p.mp4"))
                .evidence().status()).isEqualTo("UNSUITABLE");
    }

    @Test
    void filmExtrasStaySeparateWithoutInflatingTargetSize() {
        var film = ReleaseTarget.of("死亡诗社", "Dead Poets Society", null, 1989, null, "1080p");
        var evidence = assessment.assess(film, List.of("Dead Poets Society 1989 1080p"),
                table("Dead Poets Society 1989 1080p", "Dead.Poets.Society.1989.mkv", "Extras/Interview.mkv")).evidence();
        assertThat(evidence.status()).isEqualTo("RECOMMENDABLE");
        assertThat(evidence.totalBytes()).isEqualTo(2L * 100 * 1024 * 1024);
        assertThat(evidence.targetBytes()).isEqualTo(100L * 1024 * 1024);
    }

    @Test
    void nonFeatureFilesCannotEstablishMovieIdentity() {
        var film = ReleaseTarget.of("Buddy", null, null, 2026, null, "1080p");
        for (String decoy : new String[]{"Buddy.txt", "Extras/Buddy.2026.1080p.mkv", "Buddy.sample.mkv"}) {
            assertThat(assessment.assess(film, List.of("Buddy 2026 1080p"),
                    table("Download 2026 1080p", decoy, "Other.Movie.mkv")).evidence().status())
                    .as(decoy).isEqualTo("UNVERIFIED");
        }
        var emptyDecoy = new TorrentFileTable(new PanSouMagnetIdentity("a".repeat(40)), "Download 2026 1080p",
                List.of(new TorrentFileTable.Entry("Buddy.2026.1080p.mkv", 0L),
                        new TorrentFileTable.Entry("Other.Movie.mkv", 100L)), 100L);
        assertThat(assessment.assess(film, List.of("Buddy 2026 1080p"), emptyDecoy).evidence().status()).isEqualTo("UNVERIFIED");
        assertThat(assessment.assess(film, List.of("Buddy 2026 1080p"),
                table("Download 2026 1080p", "Buddy.2026.1080p.mkv")).evidence().status()).isEqualTo("RECOMMENDABLE");
        assertThat(assessment.assess(film, List.of("Buddy 2026 1080p"),
                table("Download 2026 1080p", "Buddy.2026.1080p.mkv", "Other.Movie.mkv")).evidence().status()).isEqualTo("NEEDS_PROCESSING");
    }

    @Test
    void movieSeasonDeclarationsInSourceRootOrFeatureCannotBeRecommended() {
        var film = ReleaseTarget.of("Buddy", null, null, 2026, null, "1080p");
        assertThat(assessment.assess(film, List.of("Buddy 2026 S01E01 1080p"),
                table("Buddy 2026 1080p", "Buddy.2026.1080p.mkv")).evidence().status()).isEqualTo("UNSUITABLE");
        assertThat(assessment.assess(film, List.of("Buddy 2026 1080p"),
                table("Buddy 2026 S01E01 1080p", "Buddy.2026.1080p.mkv")).evidence().status()).isEqualTo("UNSUITABLE");
        assertThat(assessment.assess(film, List.of("Buddy 2026 1080p"),
                table("Buddy 2026 1080p", "Buddy.2026.S01E01.1080p.mkv")).evidence().status()).isEqualTo("UNSUITABLE");
        assertThat(assessment.assess(film, List.of("Buddy 2026 1080p"),
                table("Buddy 2026 1080p", "Season 1/Buddy.2026.1080p.mkv")).evidence().status()).isEqualTo("UNSUITABLE");
    }

    @Test void explicitTextualSeasonsAndSourceSeasonConflictsAreNotRecommended() {
        var movie = ReleaseTarget.of("Buddy", null, null, 2026, null, "1080p");
        for (String season : new String[]{"第一季", "2nd Season", "S01E01"}) {
            assertThat(assessment.assess(movie, List.of("Buddy 2026 " + season + " 1080p"),
                    table("Buddy 2026 1080p", "Buddy.2026.1080p.mkv")).evidence().status()).isEqualTo("UNSUITABLE");
        }
        var series = ReleaseTarget.of("Show", null, null, null, 1, "1080p");
        assertThat(assessment.assess(series, List.of("Show 第二季 1080p"),
                table("Show S01 1080p", "Show.S01E01.mkv")).evidence().status()).isEqualTo("UNSUITABLE");
    }

    @Test void resolutionDimensionsCannotProveMovieReleaseYear() {
        var film = ReleaseTarget.of("The Golem", null, null, 1920, null, "1080p");
        assertThat(assessment.assess(film, List.of("The Golem 1920x1080"),
                table("The Golem 1920x1080", "The.Golem.1080p.mkv")).evidence().status()).isEqualTo("UNVERIFIED");
        assertThat(assessment.assess(film, List.of("The Golem 1920 1920x1080"),
                table("The Golem 1920 1920x1080", "The.Golem.1080p.mkv")).evidence().status()).isEqualTo("RECOMMENDABLE");
    }

    @Test void movieSmallVideoSidecarsDoNotInflateFeatureCountOrBytes() {
        var film = ReleaseTarget.of("疯狂舞蹈办公室", "Mad Dance Office", null, 2026, null, "1080p");
        // 未知视频不能仅凭体积认作广告。
        var table = sizedTable("Mad Dance Office 2026 1080p",
                new TorrentFileTable.Entry("Mad.Dance.Office.2026.1080p.mkv", 7844369377L),
                new TorrentFileTable.Entry("unknown.MP4", 296080),
                new TorrentFileTable.Entry("unknown.MKV", 636976));
        var evidence = assessment.assess(film, List.of("Mad Dance Office 2026 1080p"), table).evidence();
        assertThat(evidence.status()).isEqualTo("NEEDS_PROCESSING");
        assertThat(evidence.targetFiles()).isEqualTo(1);
        assertThat(evidence.targetBytes()).isEqualTo(7844369377L);
        assertThat(evidence.totalBytes()).isEqualTo(7845302433L);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "104857599, NEEDS_PROCESSING, 1", "104857600, NEEDS_PROCESSING, 2", "104857601, NEEDS_PROCESSING, 2",
            "2147483648, NEEDS_PROCESSING, 2"
    })
    void movieSizeBoundaryNeverHidesUnknownLargeVideo(long sidecarBytes, String status, int count) {
        var film = ReleaseTarget.of("Buddy", null, null, 2026, null, "1080p");
        var evidence = assessment.assess(film, List.of("Buddy 2026 1080p"), sizedTable("Buddy 2026 1080p",
                new TorrentFileTable.Entry("Buddy.2026.1080p.mkv", 2000000000L),
                new TorrentFileTable.Entry("unknown.mkv", sidecarBytes))).evidence();
        assertThat(evidence.status()).isEqualTo(status);
        assertThat(evidence.targetFiles()).isEqualTo(count);
        assertThat(evidence.targetBytes()).isEqualTo(2000000000L + (count == 2 ? sidecarBytes : 0));
    }

    @Test void smallMovieCannotEstablishIdentityOrBecomeAFeature() {
        var film = ReleaseTarget.of("Buddy", null, null, 2026, null, "1080p");
        assertThat(assessment.assess(film, List.of("Buddy 2026 1080p"), sizedTable("Download 2026 1080p",
                new TorrentFileTable.Entry("Buddy.2026.1080p.mkv", 636976),
                new TorrentFileTable.Entry("unknown.mkv", 2000000000L))).evidence().status()).isEqualTo("UNVERIFIED");
        assertThat(assessment.assess(film, List.of("Buddy 2026 1080p"), sizedTable("Buddy 2026 1080p",
                new TorrentFileTable.Entry("Buddy.2026.1080p.mkv", 104857599))).evidence().status()).isEqualTo("UNSUITABLE");
        assertThat(assessment.assess(film, List.of("Buddy 2026 1080p"), sizedTable("Buddy 2026 1080p",
                new TorrentFileTable.Entry("Buddy.2026.1080p.mkv", 104857600))).evidence().status()).isEqualTo("RECOMMENDABLE");
    }

    @Test void twoRealMovieVersionsStillRequireProcessing() {
        var film = ReleaseTarget.of("Buddy", null, null, 2026, null, "1080p");
        var evidence = assessment.assess(film, List.of("Buddy 2026 1080p"), sizedTable("Buddy 2026 1080p",
                new TorrentFileTable.Entry("Buddy.2026.1080p.WEB-DL.mkv", 2000000000L),
                new TorrentFileTable.Entry("Buddy.2026.1080p.BluRay.mkv", 3000000000L))).evidence();
        assertThat(evidence.status()).isEqualTo("NEEDS_PROCESSING");
        assertThat(evidence.targetFiles()).isEqualTo(2);
        assertThat(evidence.targetBytes()).isEqualTo(5000000000L);
    }

    @Test void ghostReconRealFileTableMatchesChinesePunctuationVariant() {
        var film = ReleaseTarget.of("幽灵行动：阿尔法", "Ghost Recon: Alpha", null, 2012, null, null);
        var table = new TorrentFileTable(new PanSouMagnetIdentity("a46a79062cf5d12b5e63bf07c81e7da6d4e3f1da"),
                "幽灵行动阿尔法.2012.BD1080P.AAC.H264.CHS.BTSJ6", List.of(
                new TorrentFileTable.Entry("幽灵行动阿尔法.2012.BD1080P.AAC.H264.CHS.BT世界网.[www.btsj6.com].mp4", 1102446290L),
                new TorrentFileTable.Entry("最新网址找回：www.btsj123.com 收藏不迷路.txt", 71)), 1102446361L);
        var evidence = assessment.assess(film, List.of(), table).evidence();
        assertThat(evidence.status()).as(evidence.reason()).isEqualTo("RECOMMENDABLE");
        assertThat(evidence.targetFiles()).isEqualTo(1);
        assertThat(evidence.targetBytes()).isEqualTo(1102446290L);
        assertThat(assessment.assess(ReleaseTarget.of("幽灵行动：阿尔法", "Ghost Recon: Alpha", null, 2013, null, null),
                List.of(), table).evidence().status()).isEqualTo("UNSUITABLE");
    }

    private TorrentFileTable sizedTable(String root, TorrentFileTable.Entry... files) {
        return new TorrentFileTable(new PanSouMagnetIdentity("a".repeat(40)), root,
                List.of(files), java.util.Arrays.stream(files).mapToLong(TorrentFileTable.Entry::sizeBytes).sum());
    }

    private TorrentFileTable table(String root, String... paths) {
        return new TorrentFileTable(new PanSouMagnetIdentity("a".repeat(40)), root,
                java.util.Arrays.stream(paths).map(path -> new TorrentFileTable.Entry(root + "/" + path, 100L * 1024 * 1024)).toList(), paths.length * 100L * 1024 * 1024);
    }

    @Test void ordinalSeasonAndIndexedReleaseDoNotCreateFalseConflicts() {
        var target = new ReleaseTarget(List.of("March Comes In Like a Lion"), null, 2, null, 2);
        String root = "March Comes In Like a Lion 2nd Season";
        var result = assessment.seriesPreview(target, List.of(root), table(root,
                root + " - 01 [BD 1080p].mkv", root + " - 02 [BD 1080p].mkv"));
        assertThat(result.status()).as(result.reason()).isEqualTo("RECOMMENDABLE");
        String dotted = "March.Comes.in.Like.a.Lion.S02";
        var ye = assessment.seriesPreview(target, List.of("6" + dotted), table(dotted, dotted+"E01.mkv", dotted+"E02.mkv"));
        assertThat(ye.status()).as(ye.reason()).isEqualTo("RECOMMENDABLE");
    }

    @Test void catalogOffsetRequiresCompleteContinuousSecondSeasonAndKnownExtras() throws Exception {
        var tmdb = org.mockito.Mockito.mock(com.medianexus.orchestrator.integration.tmdb.TmdbClient.class);
        var details = new com.fasterxml.jackson.databind.ObjectMapper().readTree("""
            {"id":42,"name":"3-gatsu no Lion","seasons":[{"season_number":1,"episode_count":22},{"season_number":2,"episode_count":22}]}
            """);
        org.mockito.Mockito.when(tmdb.getTvDetails(org.mockito.Mockito.eq(42), org.mockito.Mockito.anyString())).thenReturn(details);
        var second = new SeriesReleaseAliases(tmdb).enrich(42, ReleaseTarget.of("3-gatsu no Lion", null, null, null, 2, null));
        String root = "[sam] 3-gatsu no Lion 2nd Season";
        var paths = new java.util.ArrayList<String>();
        for (int i = 23; i <= 44; i++) paths.add("[sam] 3-gatsu no Lion - " + i + " [BD 1080p FLAC].mkv");
        paths.add("Extras/[sam] 3-gatsu no Lion - NCED 04 [BD 1080p FLAC].mkv");
        var pack = table(root, paths.toArray(String[]::new));
        var e = assessment.seriesPreview(second, List.of(root), pack);
        assertThat(e.status()).as(e.reason()).isEqualTo("RECOMMENDABLE");
        var selected = new java.util.HashMap<String,Integer>();
        for (var f : e.inventory().files()) if (f.key()!=null) selected.put(f.key(), f.episode());
        assertThat(selected.values()).containsExactlyInAnyOrderElementsOf(java.util.stream.IntStream.rangeClosed(1,22).boxed().toList());
        var choice = new com.medianexus.orchestrator.dto.resources.request.SeriesReleaseOpenListIngestRequest.Selection(selected,false,false);
        assertThat(assessment.selectedSeries(second, List.of(root), pack, choice).status()).isEqualTo("RECOMMENDABLE");
        paths.remove(0);
        assertThat(assessment.seriesPreview(second, List.of(root), table(root, paths.toArray(String[]::new))).status()).isNotEqualTo("RECOMMENDABLE");
    }

    @Test void completeFirstSeasonWithBonusRemainsAnExplicitAdminChoiceForSeasonTwo() {
        var second = new ReleaseTarget(List.of("3-gatsu no Lion"), null, 2, null, 2);
        String root = "[sam] 3-gatsu no Lion Season 1 + Special";
        var pack = table(root, "[sam] 3-gatsu no Lion - 01 [BD].mkv", "[sam] 3-gatsu no Lion - 02 [BD].mkv",
                "[sam] 3-gatsu no Lion - 01.5 [BD].mkv", "Extras/[sam] 3-gatsu no Lion - NCOP 01 [BD].mkv");
        var result = assessment.seriesPreview(second, List.of(root), pack);
        assertThat(result.status()).as(result.reason()).isEqualTo("NEEDS_PROCESSING");
        assertThat(result.inventory().identityConflict()).isTrue();
        assertThat(result.inventory().files()).extracting(f -> f.kind()).containsExactly("VIDEO","VIDEO","RETAIN","RETAIN");
    }

    @Test void secondaryIndexerDroppingAnArticleRequiresIndependentExactEvidence() {
        var target = new ReleaseTarget(List.of("March Comes In Like a Lion"), null, 2, null, 1);
        String shortTitle = "March Comes in Like Lion S02 1080p NF WEBRip DDP5 x264 YE";
        String exact = "March.Comes.in.Like.a.Lion.S02";
        var pack = table(exact, exact + "E01.1080p.mkv");
        assertThat(assessment.seriesPreview(target, List.of(shortTitle, "6"+exact, exact), pack).status())
                .isEqualTo("RECOMMENDABLE");
        assertThat(assessment.seriesPreview(target, List.of(shortTitle), table("S02", "01.mkv")).status())
                .isNotEqualTo("RECOMMENDABLE");
        assertThat(assessment.seriesPreview(target, List.of(shortTitle.replace("Lion", "Tiger")), pack).status())
                .isNotEqualTo("RECOMMENDABLE");
    }

    @Test void blocksSeriesSupplementsEvenWithAnEpisodeMarker() {
        for (String name : List.of("剧情元素.Elements.of.Chernobyl.S01E05.End.720p.mp4", "Chernobyl.10th.Anniversary.S01E01.2029.mkv")) {
            var show = new ReleaseTarget(List.of("Chernobyl"), null, 1, null, 5);
            var pack = table("Chernobyl S01", name);
            var evidence = assessment.seriesPreview(show, List.of("Chernobyl S01"), pack);
            assertThat(evidence.status()).as(evidence.reason()).isEqualTo("UNSUITABLE");
            assertThat(assessment.assess(show, List.of("Chernobyl S01 1080p"), pack).evidence().status()).isNotEqualTo("RECOMMENDABLE");
        }
        var drama = new ReleaseTarget(List.of("Chernobyl"), null, 1, null, 5);
        assertThat(assessment.seriesPreview(drama, List.of("Chernobyl S01"),
                table("Chernobyl S01", "Chernobyl.S01E05.End.1080p.mp4")).status()).isEqualTo("NEEDS_PROCESSING");
        var reply = new ReleaseTarget(List.of("Reply 1988"), null, 1, null, 20);
        for (String name : List.of("1988.10th.Anniversary.S01E01.2025.mkv", "Reply.1988.S01E01.mkv")) {
            var result = assessment.seriesPreview(reply, List.of("Reply 1988 S01"), table("Reply 1988 S01", name));
            assertThat(result.status()).as(result.reason()).isEqualTo(name.startsWith("1988") ? "UNSUITABLE" : "NEEDS_PROCESSING");
        }
    }

    @Test void completeSeasonResolvesClockTitlesAndSpacedNumbers() {
        var show = new ReleaseTarget(List.of("Chernobyl"), null, 1, null, 2);
        String root = "Chernobyl S01";
        for (var pack : List.of(table(root, "Chernobyl - S01E01 - 1.23.45.mkv", "Chernobyl - S01E02 - Open Wide.mkv"),
                table(root, "Chernobyl S01 01.mkv", "Chernobyl S01 02.mkv", "notes.txt"))) {
            var result = assessment.seriesPreview(show, List.of(root), pack);
            assertThat(result.status()).as(result.toString()).isEqualTo("RECOMMENDABLE");
            var selection = result.inventory().files().stream().filter(f -> f.key() != null)
                    .collect(java.util.stream.Collectors.toMap(f -> f.key(), f -> f.episode()));
            assertThat(assessment.selectedSeries(show, List.of(root), pack,
                    new com.medianexus.orchestrator.dto.resources.request.SeriesReleaseOpenListIngestRequest.Selection(selection, false, false))
                    .status()).isEqualTo("RECOMMENDABLE");
        }
        var duplicate = table(root, "Chernobyl S01 01.mkv", "other/Chernobyl S01 01.mkv");
        assertThat(assessment.seriesPreview(show, List.of(root), duplicate).status()).isNotEqualTo("RECOMMENDABLE");
        for (String bad : List.of("Chernobyl.S01E04.2019.S01E01.mkv", "Chernobyl - S01E01 - 1.23.45.mkv",
                "Chernobyl S01 01.mkv", "Chernobyl S02 01.mkv")) {
            assertThat(assessment.seriesPreview(show, List.of(root), table(root, bad)).status()).isNotEqualTo("RECOMMENDABLE");
        }
    }

    @Test void otherSeasonsNeverCountAsTargetEpisodes() {
        var show = new ReleaseTarget(List.of("Dark"), null, 1, null, 2);
        var result = assessment.seriesPreview(show, List.of("Dark S01"), table("Dark", "Season 1/Dark.S01E01.mkv",
                "Season 2/Dark.S02E01.mkv", "Season 2/Dark.S02E02.mkv"));
        assertThat(result.status()).isEqualTo("UNSUITABLE");
        assertThat(result.inventory().files()).filteredOn(f -> "VIDEO".equals(f.kind())).extracting(f -> f.episode()).containsExactly(1);
    }

    @Test void onlyPairedMovieSamplesAreRetainedAndSplitFilesRemainBlocked() {
        var movie = new ReleaseTarget(List.of("Silenced"), 2011, null, null);
        String root = "Silenced 2011 1080p";
        for (String suffix : List.of(".sample", " (Sample)", "-Sample")) {
            var pack = table(root, "Silenced.2011.mkv", "Sample/Silenced.2011" + suffix + ".mkv");
            var evidence = assessment.selected(movie, List.of(root), pack, java.util.Map.of());
            assertThat(evidence.status()).as(evidence.reason()).isEqualTo("RECOMMENDABLE");
            assertThat(evidence.inventory().files()).extracting(f -> f.kind()).containsExactly("VIDEO", "RETAIN");
            assertThat(assessment.assess(movie, List.of(root), pack).isolationRequired()).isTrue();
        }
        for (String bad : List.of("TLoR_(part_1).mkv", "Silenced.2011.DISC2.mkv", "Silenced.2011.Sample.mkv"))
            assertThat(assessment.selected(movie, List.of(root), table(root, bad), java.util.Map.of()).status()).as(bad).isEqualTo("UNSUITABLE");
        var sequel = new ReleaseTarget(List.of("Film Part 1"), 2011, null, null);
        assertThat(MovieReleaseTitle.ambiguousPart(sequel, "Film_(part_1).mkv")).isFalse();
    }

    @Test void extendedSeriesNamesCannotUseTheShorterShowsEpisodes() {
        var show = new ReleaseTarget(List.of("办公室", "The Office", "The Office US"), null, 1, null, 6);
        String root = "The Office US S01 COMPLETE 1080p";
        String[] episodes = java.util.stream.IntStream.rangeClosed(1, 6)
                .mapToObj(i -> "The.Office.US.S01E0" + i + ".1080p.mkv").toArray(String[]::new);
        assertThat(assessment.seriesPreview(show, List.of(root), table(root, episodes)).status()).isEqualTo("RECOMMENDABLE");
        for (String suffix : List.of("Movers", "UK", "New Adventures")) {
            String other = root.replace("US", suffix);
            String video = episodes[0].replace("US", suffix);
            for (var pack : List.of(table(other, episodes), table(root, video))) {
                var preview = assessment.seriesPreview(show, List.of(root), pack);
                assertThat(preview.status()).isEqualTo("UNSUITABLE");
                assertThat(preview.reason()).contains("扩展片名");
                assertThat(assessment.selectedSeries(show, List.of(root), pack,
                        new com.medianexus.orchestrator.dto.resources.request.SeriesReleaseOpenListIngestRequest.Selection(
                                java.util.Map.of(preview.inventory().files().get(0).key(), 1), true, true)).status()).isEqualTo("UNSUITABLE");
                assertThat(assessment.assess(show, List.of(root), pack).evidence().status()).isNotEqualTo("RECOMMENDABLE");
            }
            assertThat(assessment.seriesPreview(show, List.of(other), table(root, episodes)).status()).isEqualTo("UNSUITABLE");
        }
        String joined = "办公室The.Office.US.S01E05.双语字幕.1080p.BluRay.x264-UnIon字幕组.mp4";
        var single = assessment.seriesPreview(show, List.of(joined), table(joined, joined));
        assertThat(single.inventory().identityConflict()).isFalse();
        assertThat(single.status()).isEqualTo("NEEDS_PROCESSING");
        assertThat(assessment.selectedSeries(show, List.of(joined), table(joined, joined),
                new com.medianexus.orchestrator.dto.resources.request.SeriesReleaseOpenListIngestRequest.Selection(
                        java.util.Map.of(single.inventory().files().get(0).key(), 5), false, false)).status()).isEqualTo("RECOMMENDABLE");
    }

    @Test void pairedMakingOfStaysInStaging() {
        var movie = ReleaseTarget.of("Farewell My Concubine", null, null, 1993, null, null);
        String root = "Farewell My Concubine (1993) (1080p BluRay x265 10bit Tigole)";
        String extra = "Featurettes/Making of Farewell My Concubine (1993).mkv";
        var pack = table(root, root + ".mkv", extra);
        var result = assessment.assess(movie, List.of(root), pack);
        assertThat(result.evidence().status()).isEqualTo("RECOMMENDABLE");
        assertThat(result.evidence().targetFiles()).isEqualTo(1);
        assertThat(result.isolationRequired()).isTrue();
        for (String bad : List.of(extra.replace("1993", "1994"), extra.replace("Making of ", ""), "Featurettes/CD2.mkv"))
            assertThat(assessment.assess(movie, List.of(root), table(root, root + ".mkv", bad)).evidence().status())
                    .as(bad).isNotEqualTo("RECOMMENDABLE");
    }
    @Test void standaloneTitlesCannotBeConfirmedAsMissingSeasons() {
        var show = new ReleaseTarget(List.of("冰血暴", "Fargo", "Peaky Blinders", "浴血黑帮"), null, 1, null, 6, false, 0, 2014);
        for (String title : List.of("冰血暴-Fargo.1996.REMASTERED.1080p.BluRay", "浴血黑帮：不朽传奇",
                "Острые козырьки: Бессмертный человек / Peaky Blinders: The Immortal Man (2026) WEB-DL")) {
            var pack = table("Fargo", "Fargo.mkv");
            var preview = assessment.seriesPreview(show, List.of(title), pack);
            assertThat(preview.status()).as(title).isEqualTo("UNSUITABLE");
            assertThat(preview.inventory().confirmSeason()).isFalse();
            assertThat(assessment.selectedSeries(show, List.of(title), pack,
                    new com.medianexus.orchestrator.dto.resources.request.SeriesReleaseOpenListIngestRequest.Selection(
                            java.util.Map.of(ManualReleaseFiles.fileKey("Fargo.mkv", 104857600), 1), true, true)).status())
                    .isEqualTo("UNSUITABLE");
            assertThat(assessment.assess(show, List.of(title), pack).evidence().status()).isNotEqualTo("RECOMMENDABLE");
        }
        for (String title : List.of("Fargo", "Fargo.2017.REMASTERED", "Fargo.1996", "Fargo: Season 1"))
            assertThat(show.conflictingStandaloneTitle(title)).as(title).isFalse();
        assertThat(assessment.seriesPreview(show, List.of("Fargo"), table("Fargo", "Fargo.mkv"))
                .inventory().confirmSeason()).isTrue();
        var full = new ReleaseTarget(List.of("Show", "Show: Another Story"), null, 1, null, 6);
        assertThat(full.conflictingStandaloneTitle("Show: Another Story (2020)")).isFalse();
    }
    @Test void movieSampleFolderPreservesCaseVariantsAndPrefixes() {
        for (String name : List.of("The.Lord.of.the.Rings.The.Return.Of.The.King.2003.EXTENDED.2160p.UHD.BluRay.x265-BOREDOR.mkv",
                "The.Godfather.Part.II.1974.2160p.WEB.H265-PETRiFiED.mkv")) {
            var movie = name.contains("2003") ? new ReleaseTarget(List.of("The Lord of the Rings: The Return of the King"), 2003, null, null)
                    : new ReleaseTarget(List.of("The Godfather Part II"), 1974, null, null);
            for (String sample : List.of("sample-" + name, name.replace(".mkv", ".sample.mkv"))) {
                var pack = table(name, "Sample/" + sample.toLowerCase(java.util.Locale.ROOT), name);
                var result = assessment.selected(movie, List.of(name), pack, java.util.Map.of());
                assertThat(result.status()).as(result.reason()).isEqualTo("RECOMMENDABLE");
                assertThat(result.inventory().files()).extracting(f -> f.kind()).containsExactly("RETAIN", "VIDEO");
                assertThat(assessment.assess(movie, List.of(name), pack).isolationRequired()).isTrue();
            }
            for (String bad : List.of("sample-" + name, "Sample/sample-007-" + name, "Extras/sample-" + name))
                assertThat(assessment.selected(movie, List.of(name), table(name, name, bad), java.util.Map.of()).status())
                        .as(bad).isNotEqualTo("RECOMMENDABLE");
        }
    }
    @Test void featurettesNeverSupplyOrCompeteForEpisodes() {
        var show = new ReleaseTarget(List.of("True Detective"), null, 1, null, 1);
        String root = "True Detective S01 1080p";
        String main = "True Detective S01E01 The Long Bright Dark.mkv";
        for (String extra : List.of("Featurettes/Anatomy of an Episode - S01E01 The Long Bright Dark.mkv",
                "Featurettes/Trailers/S01E01 - The Long Bright Dark - Recap.mkv",
                "Featurettes/Featurettes/S01E01 - The Long Bright Dark - Inside the Episode.mkv",
                "Featurettes/Deleted Scenes/S01E01 - The Long Bright Dark - Deleted Scene.mkv",
                "Featurettes/Trailers/S01E01 - The Long Bright Dark - Preview.mkv")) {
            var pack = table(root, main, extra);
            var result = assessment.seriesPreview(show, List.of(root), pack);
            assertThat(result.status()).as(result.reason()).isEqualTo("RECOMMENDABLE");
            assertThat(result.inventory().files()).extracting(f -> f.kind()).containsExactly("VIDEO", "RETAIN");
            assertThat(assessment.seriesPreview(show, List.of(root), table(root, extra)).status()).isEqualTo("UNSUITABLE");
            var automatic = assessment.assess(show, List.of(root), pack);
            assertThat(automatic.evidence().status()).isEqualTo("RECOMMENDABLE");
            assertThat(automatic.isolationRequired()).isTrue();
        }
        var nestedOnly = table(root, "Featurettes/True Detective S01E01.mkv");
        assertThat(assessment.seriesPreview(show, List.of(root), nestedOnly).status()).isNotEqualTo("RECOMMENDABLE");
        assertThat(assessment.assess(show, List.of(root), nestedOnly).evidence().status()).isNotEqualTo("RECOMMENDABLE");
        for (String other : List.of("Featurettes/True Detective S01E01.mkv", "Featurettes/../S01E01 - Title - Recap.mkv",
                "S01E01 - Title - Recap.mkv", "Featurettes/Trailers/S01E01 - Title - Recap.exe.mkv"))
            assertThat(assessment.seriesPreview(show, List.of(root), table(root, main, other)).status())
                    .as(other).isNotEqualTo("RECOMMENDABLE");
    }

    @Test void compactFirstSeasonNeedsIndependentEvidence() {
        var show = new ReleaseTarget(List.of("Fargo"), null, 1, null, 10);
        for (String number : List.of("05", "09", "10")) {
            String title = "Fargo S01E" + number + " HDTV x264-LOL[ettv].torrent";
            String name = "fargo.1" + number + ".hdtv-lol.mp4";
            var pack = table("Fargo", name);
            var result = assessment.seriesPreview(show, List.of(title), pack);
            assertThat(result.inventory().files().get(0).episode()).as(result.reason()).isEqualTo(Integer.valueOf(number));
            assertThat(result.status()).isEqualTo("NEEDS_PROCESSING");
            for (String bad : List.of("Fargo S01", "Fargo S01E02 HDTV x264-LOL", title.replace("S01", "S02"),
                    title.replace(" HDTV", "-E11 HDTV")))
                assertThat(assessment.seriesPreview(show, List.of(bad), pack).inventory().files().get(0).episode()).as(bad).isNull();
        }
        var detective = new ReleaseTarget(List.of("True Detective"), null, 1, null, 2);
        String root = "True Detective Season 1 S01 (1080p BD x264 AAC 5.1) [TK]";
        String first = "True Detective - 101 - The Long Bright Dark.mkv";
        String second = "True Detective - 102 - Seeing Things.mkv";
        var pack = table(root, first, second);
        var result = assessment.seriesPreview(detective, List.of(root), pack);
        assertThat(result.status()).as(result.reason()).isEqualTo("RECOMMENDABLE");
        assertThat(result.inventory().files()).extracting(f -> f.episode()).containsExactly(1, 2);
        assertThat(assessment.assess(detective, List.of(root), pack).isolationRequired()).isTrue();
        for (String bad : List.of("Other Show - 102 - Title.mkv", second.replace("102", "101"), second.replace("102", "103"),
                second.replace("102", "202"), second.replace("Seeing Things", "Episode 3")))
            assertThat(assessment.seriesPreview(detective, List.of(root), table(root, first, bad)).inventory().files()
                    .get(0).episode()).as(bad).isNull();
    }
    @Test void primaryLevelSeparatesBonusVideosAndNumberedAlbumWithoutGuessingTrackDependencies() {
        for (String title : List.of("True Detective", "Game of Thrones", "My Mister")) {
            String root = title + " S01 1080p";
            int count = title.equals("True Detective") ? 8 : title.equals("Game of Thrones") ? 10 : 16;
            var show = new ReleaseTarget(List.of(title), null, 1, null, count);
            var paths = new java.util.ArrayList<String>();
            for (int i = 1; i <= count; i++)
                paths.add(title + (title.equals("My Mister") ? " E" : " S01E") + "%02d.mkv".formatted(i));
            paths.addAll(switch (title) {
                case "True Detective" -> List.of("Featurettes/Behind The Scenes/Making True Detective.mkv",
                        "Featurettes/Featurettes/Up Close with Matthew McConaughey and Woody Harrelson - 02 - The Fight Scene.mkv",
                        "Featurettes/Trailers/S01E01 - The Long Bright Dark - Preview.mkv");
                case "Game of Thrones" -> List.of("Featurettes/Character Profiles.mkv", "Featurettes/Making Game of Thrones.mkv",
                        "Featurettes/Anatomy of an Episode - S01E06 A Golden Crown.mkv");
                default -> List.of("Original Sound Track/CD1/03. Dear Moon.mp3", "Original Sound Track/CD2/06. Suspicion.mp3");
            });
            var pack = table(root, paths.toArray(String[]::new));
            var preview = assessment.seriesPreview(show, List.of(root), pack);
            assertThat(preview.status()).as(title + preview.reason()).isEqualTo("RECOMMENDABLE");
            assertThat(preview.inventory().files().subList(count, paths.size())).allMatch(f -> f.kind().equals("RETAIN"));
            var result = assessment.assess(show, List.of(root), pack);
            assertThat(result.evidence().status()).as(title + result.evidence().reason()).isEqualTo("RECOMMENDABLE");
            assertThat(result.evidence().targetFiles()).isEqualTo(count);
            assertThat(result.isolationRequired()).isTrue();
            paths.remove(0);
            assertThat(assessment.assess(show, List.of(root), table(root, paths.toArray(String[]::new))).evidence().status())
                    .isNotEqualTo("RECOMMENDABLE");
        }
    }

    @Test void isolatedVideosCannotHideOtherVersionsOrDependencies() {
        String root = "The Godfather (1972) RM4K (1080p BluRay x265 10bit Tigole)";
        var film = ReleaseTarget.of("The Godfather", null, null, 1972, null, null);
        String behind = "Featurettes/Behind the Scenes - A Look Inside (1990).mkv";
        var pack = table(root, root + ".mkv", behind, "Featurettes/The Masterpiece That Almost Wasn't.mkv",
                "Featurettes/Full Circle - Preserving The Godfather (2022).mkv", "Featurettes/The Godfather - Home Movies.mkv");
        var result = assessment.assess(film, List.of(root), pack);
        assertThat(result.evidence().status()).as(result.evidence().reason()).isEqualTo("RECOMMENDABLE");
        assertThat(result.evidence().targetFiles()).isEqualTo(1);
        assertThat(result.isolationRequired()).isTrue();
        for (String other : List.of("Featurettes/The Godfather (1972).mkv", "Featurettes/DVD/DISC2.mkv",
                "Featurettes/Film.exe.mkv", "Featurettes/notes.exe.srt", "Featurettes/Audio.ac3", "fonts/film.ttf",
                "Featurettes/Alternate.1080p.mkv", "Featurettes/The Godfather Part II.mkv", "unknown.mkv", "OST/01. audio.mp3")) {
            var bad = table(root, root + ".mkv", behind, other);
            assertThat(assessment.assess(film, List.of(root), bad).evidence().status()).as(other).isNotEqualTo("RECOMMENDABLE");
        }
    }
}
