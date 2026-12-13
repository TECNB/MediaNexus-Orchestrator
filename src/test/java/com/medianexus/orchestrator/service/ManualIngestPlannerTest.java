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
        assertThat(entries).extracting(Entry::kind).containsExactly("DISCARD", "SUBTITLE", "VIDEO", "VIDEO");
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
                "Show.S01E01.2160p.mkv", "Extras/unknown.mkv", "Extras/notes.txt", "../02.mkv", "02.chs.ass")) {
            var blocked = plan(series, "01.mkv", file);
            assertThat(blocked.verdict()).as(file).isEqualTo("STOP");
            assertThat(blocked.plan().publication().entries()).hasSize(2);
            assertThat(blocked.checks()).extracting(ManualIngestPlanner.Check::result).contains("CONFLICT");
        }
    }

    @Test void releaseSiteRequiresMatchingDirectoryAndEverySiblingVideo() {
        String folder = STAGE + "/Show.S01-Group";
        var video = new OpenListFileInfo("Show.S01E01-GROUP.mkv", BYTES, false, folder);
        var site = new OpenListFileInfo("group.TOP.txt", 4203L, false, folder);
        var pass = planner.plan(STAGE, "/B/target", List.of(site, video), series);
        assertThat(pass.verdict()).isEqualTo("PASS");
        assertThat(pass.plan().publication().entries()).extracting(Entry::kind).containsExactlyInAnyOrder("VIDEO", "DISCARD");
        for (var files : List.of(List.of(site, video, new OpenListFileInfo("Show.S01E02-Other.mkv", BYTES, false, folder)),
                List.of(video, new OpenListFileInfo("other.top.txt", 4203L, false, folder)),
                List.of(video, new OpenListFileInfo(site.name(), BYTES, false, folder)),
                List.of(video, new OpenListFileInfo(site.name(), 4203L, false, STAGE)))) {
            assertThat(planner.plan(STAGE, "/B/target", files, series).verdict()).isEqualTo("STOP");
        }
    }

    @Test void unknownExtrasAndCollidingSubtitleTargetsAreNeverDiscarded() {
        var decision = plan(series, "01.mkv", "Extras/广告.url", "Extras/unknown.mp4", "01.chs.srt", "01.简体.srt");
        assertThat(decision.verdict()).isEqualTo("STOP");
        assertThat(decision.plan().publication().entries()).filteredOn(e -> e.sourcePath().contains("Extras"))
                .extracting(Entry::kind).containsExactlyInAnyOrder("UNKNOWN", "DISCARD");
        assertThat(decision.checks().get(2).reason()).contains("重复");
    }

    @Test void duplicateEpisodeOnlyBlocksItsOwnSubtitleMapping() {
        var result = plan(series, "01.mkv", "01.mp4", "01.chs.srt", "02.mkv", "02.chs.srt");
        assertThat(result.verdict()).isEqualTo("STOP");
        assertThat(result.plan().publication().entries()).filteredOn(e -> e.sourcePath().endsWith(".srt"))
                .extracting(Entry::kind).containsExactly("UNKNOWN", "SUBTITLE");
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

    private Decision plan(Input input, String... names) {
        var files = java.util.Arrays.stream(names).map(path -> {
            int slash = path.lastIndexOf('/');
            return new OpenListFileInfo(path.substring(slash + 1), BYTES, false,
                    slash < 0 ? STAGE : STAGE + "/" + path.substring(0, slash));
        }).toList();
        return planner.plan(STAGE, "/B/target", files, input);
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
        assertThat(plan(request, a, c).verdict()).isEqualTo("STOP");
    }
}
