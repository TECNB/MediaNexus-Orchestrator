package com.medianexus.orchestrator.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.medianexus.orchestrator.integration.openlist.OpenListFileInfo;
import com.medianexus.orchestrator.service.ManualIngestPlanner.Decision;
import com.medianexus.orchestrator.service.ManualIngestPlanner.Input;
import com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.Entry;
import java.util.List;
import org.junit.jupiter.api.Test;

class ManualIngestPlannerTest {
    private static final String STAGE = "/B/MediaNexus-Ingest/task";
    private static final long BYTES = 210_000_000L;
    private final SeriesReleaseAliases aliases = mock(SeriesReleaseAliases.class);
    private final ManualIngestPlanner planner = new ManualIngestPlanner(new MovieSeriesFileRenameService(),
            new ReleaseTitleTagParser(), mock(MovieReleaseAliases.class), aliases);
    private final Input series = new Input("TV", null, "剧名", "Show", null, 1, "Show S01", null);

    @Test void scatteredBareEpisodesAndSubtitlesShareTheVideoBaseAndStableOrdinals() {
        var decision = plan(series, "part2/02.mkv", "a/01.chs.srt", "b/01.mkv", "Extras/推广说明.txt");
        assertThat(decision.verdict()).isEqualTo("PASS");
        assertThat(decision.checks()).extracting(ManualIngestPlanner.Check::key)
                .containsExactly("identity", "episodes", "keep", "extra");
        var entries = decision.plan().publication().entries();
        assertThat(entries).extracting(Entry::ordinal).containsExactly(1, 2, 3, 4);
        assertThat(entries).extracting(Entry::kind).containsExactly("RETAIN", "SUBTITLE", "VIDEO", "VIDEO");
        assertThat(entries).extracting(Entry::episode).containsExactly(null, 1, 1, 2);
        assertThat(entries.get(1).sourcePath()).isEqualTo(STAGE + "/a/01.chs.srt");
        assertThat(entries.get(2).bytes()).isEqualTo(BYTES);
        assertThat(decision.plan().expectedTargetNames()).containsExactlyInAnyOrder(
                "Show - S01E01.mkv", "Show - S01E02.mkv", "Show - S01E01.zh-CN.srt");
    }

    @Test void verifiedAliasAndDirectoryResolveSeasonWithoutOriginalTitleOrQualityInFilenames() {
        var target = ReleaseTarget.of("剧名", null, null, null, 2, null);
        when(aliases.enrich(18, target)).thenReturn(ReleaseTarget.of("剧名", "Example Series", null, null, 2, null));
        var decision = plan(new Input("ANIME", 18, "剧名", null, null, 2, null, null),
                "Example Series/Season 2/03.mkv", "Example Series/Season 2/04.mkv");
        assertThat(decision.verdict()).isEqualTo("PASS");
        assertThat(decision.plan().expectedTargetNames()).containsExactlyInAnyOrder("剧名 - S02E03.mkv", "剧名 - S02E04.mkv");
    }

    @Test void onlyExecutableIdentityAmbiguityCanAskForConfirmation() {
        var unknown = new Input("TV", null, "剧名", null, null, 1, null, null);
        var decision = plan(unknown, "01.mkv");
        assertThat(decision.verdict()).isEqualTo("CONFIRM");
        assertThat(decision.checks().get(0).result()).isEqualTo("WARN");
        assertThat(decision.plan().expectedTargetNames()).containsExactly("剧名 - S01E01.mkv");
        for (String file : List.of("S02/02.mkv", "第2季/E02.mkv", "Other.S01E02.mkv", "Show.S01E02E03.mkv",
                "Show.S01E01.2160p.mkv", "Extras/unknown.mkv", "Extras/notes.txt", "../02.mkv", "02.exe.ass")) {
            var blocked = plan(series, "01.mkv", file);
            assertThat(blocked.verdict()).as(file).isEqualTo("STOP");
            assertThat(blocked.plan().publication().entries()).hasSize(2);
            assertThat(blocked.checks()).extracting(ManualIngestPlanner.Check::result).contains("CONFLICT");
        }
    }

    @Test void ordinaryAttachmentsStayInStagingAndDependenciesStopPublication() {
        for (String extra : List.of("group.TOP.txt", "cover.jpg", "proof/notes.doc", "poster.png", "readme.nfo")) {
            var decision = plan(series, "Show.S01E01.mkv", extra);
            assertThat(decision.verdict()).as(extra).isEqualTo("PASS");
            assertThat(decision.plan().publication().entries()).extracting(Entry::kind).containsExactlyInAnyOrder("VIDEO", "RETAIN");
            assertThat(decision.plan().expectedTargetNames()).containsExactly("Show - S01E01.mkv");
        }
        for (String extra : List.of("font.ttf", "sound.ac3", "unknown.url", "video.exe.txt", "file.zip", "../a.png",
                "setup.cmd.mkv", "Extras/interview.mp4", "other.mkv", "notes.pdf", "file.lnk", "ad.html")) {
            assertThat(plan(series, "Show.S01E01.mkv", extra).verdict()).as(extra).isEqualTo("STOP");
        }
    }

    @Test void unknownExtrasAndCollidingSubtitleTargetsAreNeverDiscarded() {
        var decision = plan(series, "01.mkv", "Extras/广告.url", "Extras/unknown.mp4", "01.chs.srt", "01.简体.srt");
        assertThat(decision.verdict()).isEqualTo("STOP");
        assertThat(decision.plan().publication().entries()).filteredOn(e -> e.sourcePath().contains("Extras"))
                .extracting(Entry::kind).containsExactlyInAnyOrder("RETAIN", "UNKNOWN");
        assertThat(decision.plan().publication().entries()).filteredOn(e -> e.sourcePath().endsWith(".srt"))
                .extracting(Entry::kind).containsExactly("RETAIN", "RETAIN");
    }

    @Test void duplicateEpisodeOnlyBlocksItsOwnSubtitleMapping() {
        var result = plan(series, "01.mkv", "01.mp4", "01.chs.srt", "02.mkv", "02.chs.srt");
        assertThat(result.verdict()).isEqualTo("STOP");
        assertThat(result.plan().publication().entries()).filteredOn(e -> e.sourcePath().endsWith(".srt"))
                .extracting(Entry::kind).containsExactly("RETAIN", "SUBTITLE");
    }

    @Test void frozenLegacySeasonRequiresOnlyItsActualEpisodes() {
        var target = new ReleaseTarget(List.of("照明商店", "Light Shop"), null, 1, null, 8, true);
        when(aliases.enrich(org.mockito.ArgumentMatchers.eq(42), org.mockito.ArgumentMatchers.any())).thenReturn(target);
        var names = java.util.stream.IntStream.rangeClosed(1, 8)
                .mapToObj(i -> "照明商店.Light.Shop.2024.EP%02d.HD1080P.X264.AAC.Korean.CHS.XLYS.mp4".formatted(i)).toList();
        String evidence = "ISOLATED; reason=已齐集; root=照明商店; sourceTitles=[照明商店]; file_table_source=test"
                + "\noriginal_file=最新域名及域名找回.txt; bytes=619; preview=false; camera=false"
                + names.stream().map(n -> "\noriginal_file=" + n + "; bytes=" + BYTES + "; preview=false; camera=false")
                    .collect(java.util.stream.Collectors.joining());
        var request = new Input("TV", 42, "照明商店", "조명가게", null, 1, "照明商店", evidence);
        var result = plan(request, names.toArray(String[]::new));
        assertThat(result.verdict()).as(result.checks().toString()).isEqualTo("PASS");
        assertThat(result.plan().expectedTargetNames()).hasSize(8);
        assertThat(plan(request, names.subList(0, 7).toArray(String[]::new)).verdict()).isEqualTo("STOP");
        var unsafe = new java.util.ArrayList<>(names);
        unsafe.add("setup.exe.txt");
        assertThat(plan(request, unsafe.toArray(String[]::new)).verdict()).isEqualTo("STOP");
    }

    @Test void submissionRootResolvesIdentityOnlyForMatchingFilesAndBytes() {
        String evidence = "MANUAL; reason=受理; preview=false; camera=false; root=Show S01; sourceTitles=[]; file_table_source=缓存"
                + "\noriginal_file=Show S01/01.mkv; bytes=" + BYTES + "; preview=false; camera=false";
        var request = new Input("TV", null, "Show", null, null, 1, null, evidence);
        assertThat(plan(request, "01.mkv").verdict()).isEqualTo("PASS");
        assertThat(plan(request, "02.mkv").verdict()).isEqualTo("STOP");
        assertThat(plan(request, "01.mkv", "02.mkv").verdict()).isEqualTo("STOP");
        var mismatch = planner.plan(STAGE, "/B/target", List.of(new OpenListFileInfo("01.mkv", BYTES - 1, false, STAGE)), request);
        assertThat(mismatch.verdict()).isEqualTo("STOP");
    }

    @Test void movieKeepsKnownCatalogYearWithoutGuessingQualityOrChoosingBetweenVersions() {
        var movie = new Input("MOVIE", null, "降临", "Arrival", 2016, null, null, null);
        var decision = plan(movie, "Arrival.mkv", "Arrival.chs.srt");
        assertThat(decision.verdict()).isEqualTo("PASS");
        assertThat(decision.plan().expectedTargetNames()).containsExactlyInAnyOrder("Arrival (2016).mkv", "Arrival (2016).zh-CN.srt");
        for (String name : List.of("Arrival.2017.mkv", "Arrival.S01E01.mkv", "Arrival.CAM.mkv"))
            assertThat(plan(movie, name).verdict()).as(name).isEqualTo("STOP");
        assertThat(plan(movie, "Arrival.720p.mkv", "Arrival.2160p.mp4").verdict()).isEqualTo("STOP");
    }

    @Test void adultNumberPreservesEditionAndOtherKeepsSourceName() {
        var adult = new Input("ADULT", null, "ABC-123-LTX", null, null, null, null, null);
        var decision = plan(adult, "abc-123-ltx.mp4");
        assertThat(decision.verdict()).isEqualTo("PASS");
        assertThat(decision.plan().expectedTargetNames()).containsExactly("ABC-123-LTX.mp4");
        assertThat(plan(adult, "ABC-124.mp4").verdict()).isEqualTo("STOP");
        var other = new Input("ADULT", null, "OTHER", null, null, null, null, null);
        assertThat(plan(other, "original.mp4").plan().expectedTargetNames()).containsExactly("original.mp4");
    }

    @Test void continuousAnimePackUsesVerifiedFilesAndRechecksCatalog() {
        var requested = ReleaseTarget.of("间谍过家家", null, null, null, 3, null);
        var target = new ReleaseTarget(List.of("间谍过家家", "SPY x FAMILY"), null, 3, null, 13, false, 37);
        when(aliases.enrich(18, requested)).thenReturn(target);
        var safety = new ReleaseSubmissionSafety(mock(ReleaseFileTables.class),
                new ReleaseFileAssessment(new MovieSeriesFileRenameService(), new ReleaseTitleTagParser()));
        org.springframework.test.util.ReflectionTestUtils.setField(safety, "seriesAliases", aliases);
        var id = new com.medianexus.orchestrator.integration.pansou.PanSouMagnetIdentity("a".repeat(40));
        String magnet = "magnet:?xt=urn:btih:" + id.btih();
        for (boolean green : List.of(true, false)) {
            String template = green ? "[Studio GreenTea] Spy x Family [%s][WebRip][HEVC-10bit 1080p AAC ASSx2]"
                    : "[云光字幕组] 间谍过家家第三季Spy x Family Season 3 [%s][简体双语][1080p]招募翻译";
            var names = new java.util.ArrayList<String>();
            for (int i = 38; i <= 50; i++) names.add(template.formatted(i) + (green ? ".mkv" : ".mp4"));
            if (green) {
                names.add("[Studio GreenTea] Spy x Family Season 3 [Fonts].zip");
                names.add("[Studio GreenTea] Spy x Family Season 3 [Subtitles].zip");
                names.add(template.formatted(38) + ".chs.ass");
            }
            var table = new com.medianexus.orchestrator.integration.guangya.TorrentFileTable(id,
                    template.formatted(green ? "38-50" : "合集"), names.stream().map(name ->
                    new com.medianexus.orchestrator.integration.guangya.TorrentFileTable.Entry(name, BYTES)).toList(), names.size() * BYTES);
            var pack = AnimeSeasonPack.verify(table, "ref", 18, 3, 13, 37, 0, "1080p");
            assertThat(pack.firstEpisode()).isEqualTo(38);
            var verified = new AnimeSeasonPack.Verified(pack, table, "间谍过家家");
            var evidence = safety.checkAnimePack(18, magnet, requested, verified);
            var input = new Input("ANIME", 18, "间谍过家家", null, null, 3, null, evidence);
            var result = plan(input, names.toArray(String[]::new));
            assertThat(result.verdict()).as(result.checks().toString()).isEqualTo("PASS");
            var suffix = green ? " 1080p WEBRip HEVC.mkv" : " 1080p.mp4";
            assertThat(result.plan().expectedTargetNames()).contains("间谍过家家 - S03E01" + suffix, "间谍过家家 - S03E13" + suffix);
            if (green) assertThat(result.plan().expectedTargetNames()).contains("间谍过家家 - S03E01 1080p WEBRip HEVC.zh-CN.ass").hasSize(14);
            assertThat(plan(input, names.subList(1, names.size()).toArray(String[]::new)).verdict()).isEqualTo("STOP");
            var duplicate = new java.util.ArrayList<>(names);
            duplicate.add("duplicate/" + names.get(0));
            assertThat(plan(input, duplicate.toArray(String[]::new)).verdict()).isEqualTo("STOP");
            when(aliases.enrich(18, requested)).thenReturn(new ReleaseTarget(target.titles(), null, 3, null, 13, false, 36));
            assertThat(plan(input, names.toArray(String[]::new)).verdict()).isEqualTo("STOP");
            when(aliases.enrich(18, requested)).thenReturn(target);
            var changed = new Input("ANIME", 18, "间谍过家家", null, null, 3, null,
                    evidence.replaceFirst("bytes=" + BYTES, "bytes=1"));
            assertThat(plan(changed, names.toArray(String[]::new)).verdict()).isEqualTo("STOP");
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> safety.checkAnimePack(18, magnet + "b", requested, verified))
                    .hasMessageContaining("无法核实");
        }
    }

    private Decision plan(Input input, String... names) {
        var files = java.util.Arrays.stream(names).map(path -> {
            int slash = path.lastIndexOf('/');
            return new OpenListFileInfo(path.substring(slash + 1), BYTES, false,
                    slash < 0 ? STAGE : STAGE + "/" + path.substring(0, slash));
        }).toList();
        return planner.plan(STAGE, "/B/target", files, input);
    }

    @Test void cleanupRequiresFullSeasonAndKeepsMatchedSubtitleAndLegacyPlan() throws Exception {
        var target = ReleaseTarget.of("剧名", "Show", null, null, 1, null);
        when(aliases.enrich(42, target)).thenReturn(new ReleaseTarget(target.titles(), null, 1, null, 2, false, 0));
        var input = new Input("TV", 42, "剧名", "Show", null, 1, "Show S01", null);
        var decision = plan(input, "01.mkv", "02.mkv", "01.chs.srt", "广告.url", "官网推广图.png",
                "使用说明.txt", "trailer.mp4", "NCOP01.mkv", "Extras/Show NCED 02.mkv");
        assertThat(decision.verdict()).as(decision.checks().toString()).isEqualTo("PASS");
        assertThat(decision.plan().publication().entries()).extracting(Entry::kind).doesNotContain("DISCARD");
        assertThat(decision.forNewSeason().plan().publication().entries()).extracting(Entry::kind)
                .containsExactlyInAnyOrder("VIDEO", "VIDEO", "SUBTITLE", "DISCARD", "DISCARD", "DISCARD",
                        "DISCARD", "DISCARD", "DISCARD");
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        com.fasterxml.jackson.databind.node.ObjectNode old = json.valueToTree(decision);
        old.remove("seasonExtras");
        var legacy = json.treeToValue(old, Decision.class);
        assertThat(legacy.forNewSeason()).isSameAs(legacy);
        for (var other : List.of(plan(input, "01.mkv", "广告.url"),
                plan(input, "01.mkv", "02.mkv", "proof.doc", "广告.url"),
                plan(input, "01.mkv", "02.mkv", "unknown.mp4", "广告.url")))
            assertThat(other.forNewSeason().plan().publication().entries()).extracting(Entry::kind).doesNotContain("DISCARD");
    }

    @Test void unselectedAlternativeIsNotAnAttachmentEvenWhenEveryEpisodeIsCovered() {
        var target = ReleaseTarget.of("剧名", "Show", null, null, 1, null);
        when(aliases.enrich(42, target)).thenReturn(new ReleaseTarget(target.titles(), null, 1, null, 1, true, 0));
        String suffix = "; bytes=" + BYTES + "; preview=false; camera=false";
        String evidence = "SELECTED_SERIES; reason=已齐集; root=Show S01; sourceTitles=[Show S01]; file_table_source=缓存"
                + "\noriginal_file=01.mkv" + suffix + "; assigned=1"
                + "\noriginal_file=01.mp4" + suffix + "\noriginal_file=广告.png" + suffix;
        var input = new Input("TV", 42, "剧名", "Show", null, 1, "Show S01", evidence);
        var decision = plan(input, "01.mkv", "01.mp4", "广告.png");
        assertThat(decision.verdict()).isEqualTo("PASS");
        assertThat(decision.forNewSeason().plan().publication().entries()).extracting(Entry::kind)
                .containsExactly("VIDEO", "RETAIN", "DISCARD");
    }

    @Test void selectedAbsolutePackKeepsLocalEpisodeNumbersOnReceipt() {
        var input = ReleaseTarget.of("3-gatsu no Lion", null, null, null, 2, null);
        when(aliases.enrich(42, input)).thenReturn(new ReleaseTarget(input.titles(), null, 2, null, 2, false, 22));
        String root = "[sam] 3-gatsu no Lion 2nd Season";
        String a = "[sam] 3-gatsu no Lion - 23 [BD].mkv";
        String b = "[sam] 3-gatsu no Lion - 24 [BD].mkv";
        String c = "Extras/[sam] 3-gatsu no Lion - NCOP 03 [BD].mkv";
        String header = "SELECTED_SERIES; reason=已齐集; root=" + root + "; sourceTitles=[" + root + "]; file_table_source=缓存";
        String suffix = "; bytes=" + BYTES + "; preview=false; camera=false";
        var evidence = header + "\noriginal_file=" + a + suffix + "; assigned=1\noriginal_file=" + b + suffix
                + "; assigned=2\noriginal_file=" + c + suffix;
        var request = new Input("ANIME", 42, "3-gatsu no Lion", null, null, 2, root, evidence);
        var result = plan(request, a, b, c);
        assertThat(result.verdict()).as(result.checks().toString()).isEqualTo("PASS");
        assertThat(result.plan().expectedTargetNames()).containsExactlyInAnyOrder(
                "3-gatsu no Lion - S02E01.mkv", "3-gatsu no Lion - S02E02.mkv");
        var partial = plan(request, a, c);
        assertThat(partial.verdict()).isEqualTo("PASS");
        assertThat(partial.checks()).anyMatch(check -> check.result().equals("WARN") && check.reason().contains("[2]"));
    }

    @Test void selectedSeasonIgnoresMissingTextAndCleansActualSidecars() {
        String suffix = "; bytes=" + BYTES + "; preview=false; camera=false";
        String evidence = "SELECTED_SERIES; root=Show S01; sourceTitles=[Show S01]; file_table_source=缓存"
                + "\noriginal_file=01.mkv" + suffix + "; assigned=1"
                + "\noriginal_file=_CheerfulTomato.txt" + suffix + "\noriginal_file=bilgi.txt" + suffix;
        var request = new Input("TV", null, "Show", null, null, 1, "Show S01", evidence);
        var result = plan(request, "01.mkv", "bilgi.txt", "screenshot_1_1080p.jpg", "site.url");
        assertThat(result.checks()).allMatch(c -> c.result().equals("PASS"));
        assertThat(result.plan().publication().entries()).extracting(Entry::kind)
                .containsExactly("VIDEO", "DISCARD", "DISCARD", "DISCARD");
        assertThat(plan(request, "01.mkv", "video.exe.txt").verdict()).isEqualTo("STOP");
        assertThat(plan(request, "bilgi.txt").verdict()).isEqualTo("STOP");
    }

    @Test void selectedSeasonHonorsAssignmentDespiteSizeAndIdentityChanges() {
        String evidence = "SELECTED_SERIES; root=Show S01; sourceTitles=[Show S01]; file_table_source=缓存"
                + "\noriginal_file=Show.S01E05.mkv; bytes=111; preview=false; camera=false; assigned=1"
                + "\noriginal_file=01.srt; bytes=22; preview=false; camera=false";
        var request = new Input("TV", null, "Show", null, null, 1, "Other S02", evidence);
        var result = plan(request, "Show.S01E05.mkv");
        assertThat(result.verdict()).isEqualTo("PASS");
        assertThat(result.plan().expectedTargetNames()).containsExactly("Show - S01E01.mkv");
        assertThat(result.checks()).filteredOn(c -> c.result().equals("WARN")).extracting(check -> check.key())
                .contains("identity", "episodes", "extra");
        assertThat(plan(request, "a/Show.S01E05.mkv", "b/Show.S01E05.mkv").verdict()).isEqualTo("STOP");
    }

    @Test void movieDeliveryKeepsPairedMakingOfOutOfPublication() {
        String main = "Farewell My Concubine (1993) (1080p BluRay x265 10bit Tigole).mkv";
        var input = new Input("MOVIE", null, "Farewell My Concubine", null, 1993, null, main, null);
        var decision = plan(input, main, "Featurettes/Making of Farewell My Concubine (1993).mkv");
        assertThat(decision.verdict()).isEqualTo("PASS");
        assertThat(decision.plan().publication().entries()).extracting(Entry::kind).containsExactly("VIDEO", "RETAIN");
        assertThat(decision.plan().expectedTargetNames()).hasSize(1);
    }
    @Test void episodeExtrasAndMovieSamplesStayInStaging() {
        String extra = "Featurettes/Trailers/S01E01 - The Story - Recap.mkv";
        var episodes = plan(series, "Show.S01E01.mkv", extra);
        assertThat(episodes.verdict()).isEqualTo("PASS");
        assertThat(episodes.plan().publication().entries()).extracting(Entry::kind).containsExactly("VIDEO", "RETAIN");
        var bonus = plan(series, "Show.S01E01.mkv", extra, "Featurettes/S01E01.en.srt");
        assertThat(bonus.verdict()).isEqualTo("PASS");
        assertThat(bonus.plan().expectedTargetNames()).containsExactly("Show - S01E01.mkv");
        var movie = new Input("MOVIE", null, "Film", null, 2003, null, "Film 2003", null);
        var decision = plan(movie, "Film.2003.mkv", "Sample/sample-film.2003.mkv");
        assertThat(decision.verdict()).as(decision.checks().toString()).isEqualTo("PASS");
        assertThat(decision.plan().publication().entries()).extracting(Entry::kind).containsExactly("VIDEO", "RETAIN");
    }

    @Test void compactSeasonRechecksTheReceivedCoverage() {
        var target = ReleaseTarget.of("True Detective", null, null, null, 1, null);
        when(aliases.enrich(18, target)).thenReturn(new ReleaseTarget(target.titles(), null, 1, null, 8));
        var input = new Input("TV", 18, "True Detective", null, null, 1, "True Detective Season 1 S01 (1080p BD x264 AAC 5.1) [TK]", null);
        String[] names = {"The Long Bright Dark", "Seeing Things", "The Locked Room", "Who Goes There",
                "The Secret Fate of All Life", "Haunted Houses", "After You've Gone", "Form and Void"};
        for (int i = 0; i < names.length; i++) names[i] = "True Detective - 10" + (i + 1) + " - " + names[i] + ".mkv";
        var result = plan(input, names);
        assertThat(result.verdict()).as(result.checks().toString()).isEqualTo("PASS");
        assertThat(result.plan().publication().entries()).extracting(Entry::episode).containsExactly(1, 2, 3, 4, 5, 6, 7, 8);
        assertThat(plan(input, java.util.Arrays.copyOf(names, 7)).verdict()).isEqualTo("STOP");
    }

    @Test void optionalSubtitlesKeepOnlyUnambiguousNonCollidingTracks() {
        var plan = plan(series, "Show.S01E01.mkv", "Show.S01E02.mkv", "01.chs.srt", "01.简体.srt",
                "02.chs.ass", "Subs/37_tam.srt", "Other.S01E02.srt", "Show.S02E01.srt", "03.chs.ass");
        assertThat(plan.verdict()).as(plan.checks().toString()).isEqualTo("PASS");
        assertThat(plan.plan().expectedTargetNames()).containsExactlyInAnyOrder(
                "Show - S01E01.mkv", "Show - S01E02.mkv", "Show - S01E02.zh-CN.ass");
        assertThat(plan.plan().publication().entries()).filteredOn(e -> e.kind().equals("RETAIN")).hasSize(6)
                .allMatch(e -> e.targetName() == null);
        assertThat(plan(series, "Show.S01E01.mkv", "Subs/37_tam.srt", "dub.ac3").verdict()).isEqualTo("STOP");
        assertThat(plan(series, "Show.S01E01.mkv", "../37_tam.srt").verdict()).isEqualTo("STOP");
    }

    @Test void optionalMovieSubtitleCannotEstablishIdentityOrBorrowAnotherTitle() {
        var movie = new Input("MOVIE", null, "Arrival", null, 2016, null, "Arrival 2016", null);
        var result = plan(movie, "Arrival.2016.mkv", "Other.2015.srt", "Subs/37_tam.srt", "Arrival.chs.srt");
        assertThat(result.verdict()).isEqualTo("PASS");
        assertThat(result.plan().expectedTargetNames()).containsExactlyInAnyOrder("Arrival (2016).mkv", "Arrival (2016).zh-CN.srt");
        assertThat(plan(movie, "Other.2015.mkv", "Arrival.2016.srt").verdict()).isEqualTo("STOP");
    }
}
