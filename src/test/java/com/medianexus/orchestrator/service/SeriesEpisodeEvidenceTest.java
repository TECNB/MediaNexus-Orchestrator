package com.medianexus.orchestrator.service;

import com.medianexus.orchestrator.dto.resources.request.SeriesReleaseOpenListIngestRequest.Selection;
import com.medianexus.orchestrator.dto.resources.response.ReleaseFileEvidence;
import com.medianexus.orchestrator.integration.guangya.TorrentFileTable;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SeriesEpisodeEvidenceTest {
    private final ReleaseFileAssessment check = new ReleaseFileAssessment(new MovieSeriesFileRenameService(), new ReleaseTitleTagParser());
    private final ReleaseTarget target = new ReleaseTarget(List.of("春日", "Spring Days"), null, 1, null, 2, false, 0, 2014);
    private final String title = "Spring Days S01 2014 1080p";

    private TorrentFileTable table(String... paths) {
        var files = Arrays.stream(paths).map(path -> new TorrentFileTable.Entry(path, 500000000L)).toList();
        return new TorrentFileTable(null, title, files, files.size() * 500000000L);
    }

    private ReleaseFileEvidence preview(String... paths) {
        return check.seriesPreview(target, List.of(title), table(paths));
    }

    @Test void alternativeSeasonMarkerNeedsCompleteConsistentEdition() {
        String first = "Spring.Days.2014.SE01E01.1080p.mkv";
        String last = "Spring.Days.2014.SE01E02.1080p.mkv";
        assertThat(preview(first, last).status()).isEqualTo("RECOMMENDABLE");
        var auto = check.assess(target, List.of(title), table(first, last));
        assertThat(auto.evidence().status()).isEqualTo("RECOMMENDABLE");
        assertThat(auto.isolationRequired()).isTrue();
        assertThat(check.seriesPreview(target, List.of("Spring Days S01 2013"), table(first, last)).status())
                .isEqualTo("UNSUITABLE");
        assertThat(preview(first).status()).isEqualTo("UNSUITABLE");
        for (String other : List.of(first, last.replace("1080p","720p"), last.replace("SE01","SE02"),
                last.replace("E02.", "E02E03."), last.replace("E02.", "E02-03."), last.replace("E02.", "E03.")))
            assertThat(preview(first, other).status()).as(other).isEqualTo("UNSUITABLE");
    }

    @Test void numberedTitlesRequireCompleteCoverageAndNeverConsumeAnExplicitRange() {
        String first = "Spring Days - S01E01 - ";
        String last = "Spring Days - S01E02 - Last (1080p).mkv";
        String numbered = first + "100 Red Balloons (1080p).mkv";
        assertThat(preview(numbered, last).status()).isEqualTo("RECOMMENDABLE");
        assertThat(preview("Spring.Days.S01E01.100.red.balloons.BluRay.1080p.mkv", last, "notes.txt").status())
                .isEqualTo("RECOMMENDABLE");
        assertThat(preview(numbered).status()).isEqualTo("UNSUITABLE");
        for (String suffix : List.of("02", "E02", "02 Red Balloons", "100", "100 Red Balloons E02"))
            assertThat(preview(first + suffix + " (1080p).mkv", last).status()).as(suffix).isEqualTo("UNSUITABLE");
    }

    @Test void yearRequiresCatalogAgreementAndOriginalMappingSurvivesSubmission() {
        String first = "Spring.Days.S01E01.2014.Repack.1080p.mkv";
        String last = first.replace("E01", "E02");
        assertThat(preview(first, last).status()).isEqualTo("RECOMMENDABLE");
        var auto = check.assess(target, List.of(title), table(first, last));
        assertThat(auto.evidence().status()).isEqualTo("RECOMMENDABLE");
        assertThat(auto.isolationRequired()).isTrue();
        for (String token : List.of("5", "2015", "2014.E02"))
            assertThat(preview(first.replace("2014", token), last).status()).as(token).isEqualTo("UNSUITABLE");
        var unknown = new ReleaseTarget(target.titles(), null, 1, null, 2);
        assertThat(check.seriesPreview(unknown, List.of(title), table(first, last)).status()).isEqualTo("UNSUITABLE");
    }

    @Test void joinedAliasesOnlyFreeTheCorrespondingEpisode() {
        String name = "春日Spring.Days.S01E02.1080p.mkv";
        var single = table(name);
        var preview = check.seriesPreview(target, List.of(name), single);
        assertThat(check.assess(target, List.of(name), single).evidence().status()).isEqualTo("NEEDS_PROCESSING");
        assertThat(preview.inventory().identityConflict()).isFalse();
        assertThat(preview.status()).isEqualTo("NEEDS_PROCESSING");
        assertThat(check.seriesPreview(target, List.of(name.replace("E02", "E01")), single).status())
                .isEqualTo("UNSUITABLE");
        String key = preview.inventory().files().get(0).key();
        for (int number : List.of(1, 2)) {
            var selected = check.selectedSeries(target, List.of(name), single, new Selection(Map.of(key, number), false, false));
            assertThat(selected.status()).isEqualTo(number == 2 ? "RECOMMENDABLE" : "UNSUITABLE");
        }
        for (String other : List.of(name.replace("Days","Nights"), name.replace("春日","夏日"),
                name.replace("S01","S02"), name.replace("1080p","Directors.Cut")))
            assertThat(preview(other).inventory().identityConflict()).as(other).isTrue();
    }

    @Test void commentaryNeedsPositiveMainAudioEvidence() {
        for (String label : List.of("评论音轨", "仅评论音轨", "Director Commentary", "导演解说")) {
            String name = "Spring Days S01E01 " + label + ".mkv";
            assertThat(preview(name).status()).isEqualTo("UNSUITABLE");
            assertThat(check.assess(target, List.of(title), table(name)).evidence().status()).isNotEqualTo("RECOMMENDABLE");
        }
        for (String label : List.of("原声+评论音轨", "Original Audio + Commentary", "中英双音轨"))
            assertThat(preview("Spring Days S01E01 " + label + ".mkv").reason()).isEqualTo("缺 1 集");
    }

    @Test void pairedSubtitleUsesVerifiedNumberedTitle() {
        String stem = "Spring.Days.S01E02.15.Million.Merits.1080p.Web-DL.ReEnc-DeeJayAhmed";
        var paired = preview("Spring.Days.S01E01.mkv", stem + ".srt", stem + ".mkv");
        assertThat(paired.status()).isEqualTo("RECOMMENDABLE");
        assertThat(paired.inventory().files().get(1).episode()).isEqualTo(2);
        assertThat(preview("Spring.Days.S01E01.mkv", "Subs/" + stem + ".srt", stem + ".mkv").status())
                .isNotEqualTo("RECOMMENDABLE");
    }

    @Test void datesAndClockTitlesPreserveExplicitEpisodeChecks() {
        String dated = "[tvN] Spring Days.E01.140321.HDTV.x264.AAC.1080p-Once.mkv";
        String last = "Spring Days.S01E02.mkv";
        assertThat(preview(dated, last).status()).isEqualTo("RECOMMENDABLE");
        for (String invalid : List.of("140231", "150321", "14", "140321.E02"))
            assertThat(preview(dated.replace("140321", invalid), last).status()).as(invalid).isNotEqualTo("RECOMMENDABLE");
        for (String tag : List.of("(2160p DV HDR x265) [Accid]", "(1080p AMZN WEB-DL x265 RZeroX)"))
            assertThat(preview("Spring Days - S01E01 - 1.23.45 " + tag + ".mkv", last).status()).isEqualTo("RECOMMENDABLE");
    }

    @Test void standaloneCommentaryCannotFillAMissingEpisode() {
        var korean = new ReleaseTarget(List.of("나의 아저씨"), null, 1, null, 2, false, 0, 2018);
        String first = "[tvN] 나의 아저씨.E01.180321.HDTV.x264.AAC.1080p-Once.mkv";
        String commentary = "[tvN] 나의 아저씨 코멘터리.180502.HDTV.x264.AAC.1080p-Once.mkv";
        var files = table(first, commentary);
        String root = "나의 아저씨 S01";
        var preview = check.seriesPreview(korean, List.of(root), new TorrentFileTable(null, root, files.files(), files.totalBytes()));
        assertThat(preview.status()).isEqualTo("NEEDS_PROCESSING");
        assertThat(preview.inventory().files()).extracting(f -> f.kind()).containsExactly("VIDEO", "RETAIN");
    }
}
