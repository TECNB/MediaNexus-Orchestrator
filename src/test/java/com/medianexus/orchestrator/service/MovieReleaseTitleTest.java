package com.medianexus.orchestrator.service;

import com.medianexus.orchestrator.integration.guangya.TorrentFileTable;
import com.medianexus.orchestrator.integration.pansou.PanSouMagnetIdentity;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class MovieReleaseTitleTest {
    private final ReleaseFileAssessment assessment = new ReleaseFileAssessment(
            new MovieSeriesFileRenameService(), new ReleaseTitleTagParser());

    @Test void keepsPartsAndSubtitlesWhenPossessiveApostropheIsMissing() {
        var target = ReleaseTarget.of("月光宝盒", "A Chinese Odyssey Part One: Pandora's Box", null, 1995, null, null);
        String file = "A.Chinese.Odyssey.Part.One.Pandoras.Box.1995.1080p.mkv";
        assertThat(status(target, "月光宝盒 1995", file)).isEqualTo("RECOMMENDABLE");
        for (String conflict : List.of(file.replace("One", "Two"), file.replace("Box", "Return"), file.replace("1995", "1996")))
            assertThat(status(target, "月光宝盒 1995", conflict)).isNotEqualTo("RECOMMENDABLE");
    }

    @Test void requiresCatalogAliasYearAndCompleteName() {
        var target = ReleaseTarget.of("寄生虫", "Parasite", "Паразиты", 2019, null, null);
        String title = "Паразиты / Parasite (2019) WEB-DL";
        String file = "Паразиты.2019.WEB-DLRip.1080p.avi";
        assertThat(status(target, title, file)).isEqualTo("RECOMMENDABLE");
        assertThat(status(target, title, file.replace("2019", "2020"))).isNotEqualTo("RECOMMENDABLE");
        assertThat(status(target, title, file.replace("2019", "2.2019"))).isNotEqualTo("RECOMMENDABLE");
        assertThat(status(ReleaseTarget.of("寄生虫", "Parasite", null, 2019, null, null), title, file))
                .isNotEqualTo("RECOMMENDABLE");
        assertThat(status(target, "ヴィランの言い分　寄生虫", "ヴィランの言い分　寄生虫.mp4")).isNotEqualTo("RECOMMENDABLE");
        assertThat(status(target, "Parasite 2019", "Parasite.2019.Sp33dy94.mkv")).isEqualTo("RECOMMENDABLE");
        for (String label : List.of("Disc.1", "CD2", "Part.1.of.2", "Commentary", "Making.of"))
            assertThat(status(target, "Parasite 2019", "Parasite.2019." + label + ".mkv")).isNotEqualTo("RECOMMENDABLE");
        assertThat(status(target, "Parasite 2019", "Parasite.2019.SP33.mkv")).isNotEqualTo("RECOMMENDABLE");
    }

    @Test void requiresMatchingEditionAndPreservesSplitOrExtraFiles() {
        var target = ReleaseTarget.of("指环王2", "The Lord of the Rings: The Two Towers", null, 2002, null, null);
        String title = "The Lord of the Rings: The Two Towers (Special Extended Edition) (2002) [720p]";
        String file = "Lord_of_the_Rings_Two_Towers_Special_Extended_Edition_HDTV_720p.mkv";
        assertThat(status(target, title, file)).isEqualTo("RECOMMENDABLE");
        assertThat(status(target, title.replace("Special Extended", "Theatrical"), file)).isNotEqualTo("RECOMMENDABLE");
        for (String conflict : List.of("CD1", "Making_of", "Documentary", "Trailer"))
            assertThat(status(target, title, file.replace("HDTV", conflict))).isNotEqualTo("RECOMMENDABLE");
        assertThat(status(target, title, file.replace("Two_Towers", "Return_of_the_King"))).isNotEqualTo("RECOMMENDABLE");
    }

    private String status(ReleaseTarget target, String title, String name) {
        var table = new TorrentFileTable(new PanSouMagnetIdentity("a".repeat(40)), name,
                List.of(new TorrentFileTable.Entry(name, 500_000_000L)), 500_000_000L);
        var selected = assessment.selected(target, List.of(title), table, Map.of());
        assertThat(assessment.assessManual(target, List.of(title), table).status().equals("RECOMMENDABLE"))
                .as(name).isEqualTo(selected.status().equals("RECOMMENDABLE"));
        return selected.status();
    }
}
