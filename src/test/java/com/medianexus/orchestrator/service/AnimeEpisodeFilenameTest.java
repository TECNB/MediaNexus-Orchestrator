package com.medianexus.orchestrator.service;

import static org.assertj.core.api.Assertions.*;
import com.medianexus.orchestrator.config.OpenListProperties;
import org.junit.jupiter.api.Test;

class AnimeEpisodeFilenameTest {
    private AnimeEpisodeRenameService service() {
        var config = new OpenListProperties();
        config.setAnimeRenameTemplate("{title} S{seasonFormat}E{episodeFormat}");
        config.setAnimeExcludePatterns("特别篇,\\d-\\d,总集");
        return new AnimeEpisodeRenameService(config);
    }

    @Test void completedSceneFilenameUsesEpisodeInsteadOfTitleFractionOrAudioVersion() {
        var service = service();
        String actual = "Ranma.1-2.2024.S03E10.The.Soap.of.Happiness.1080p.NF.WEB-DL.DUAL.AAC2.0.H.264.MSubs-ToonsHub.mkv";
        assertThat(service.regularEpisode(actual)).contains(10);
        assertThat(service.renameRegularEpisode(actual, "乱马½", 3, 0))
                .contains(new AnimeEpisodeRenameService.RenameResult(10, "乱马½ S03E10.mkv"));
        assertThat(service.renameRegularEpisode("Some.Show.S02E13.1080p.DDP5.1.H.265-GRP.mkv", "作品", 2, -12))
                .contains(new AnimeEpisodeRenameService.RenameResult(1, "作品 S02E01.mkv"));
    }

    @Test void mediaMetadataNeverHidesHalfEpisodesRangesOrCompetingEpisodeMarkers() {
        for (String name : new String[]{
                "Show.S03E10.5.1080p.AAC2.0.mkv", "Show.S03E10-E11.1080p.AAC2.0.mkv",
                "Show.S03E10+E11.mkv", "Show.S03E10.S03E11.mkv", "Show [10-11].mkv",
                "Show - 10.5 [1080p].mkv", "Show OVA S03E10.mkv"}) {
            assertThat(service().renameRegularEpisode(name, "作品", 3, 0)).as(name).isEmpty();
        }
    }
}
