package com.medianexus.orchestrator.service;

import static org.assertj.core.api.Assertions.assertThat;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AnimeRuleReviewTest {
    private final LocalDate start=LocalDate.of(2026,10,1);
    private final AnimeSeasonSchedule season=new AnimeSeasonSchedule(List.of(1,2,3),List.of(1,2,3),List.of(),
            Map.of(1,"2026-10-01",2,"2026-10-08",3,"2026-10-15"),null,true,true,false);

    @Test void requiresDatedFirstEpisodeAndConsistentMapping() {
        assertThat(AnimeRuleReview.inferOffset(season,Map.of(13,start,14,start.plusDays(8),15,start.plusDays(15)),12)).isEqualTo(-12);
        assertThat(AnimeRuleReview.inferOffset(season,Map.of(1,start,2,start.plusDays(7),3,start.plusDays(14)),0)).isZero();
        assertThat(AnimeRuleReview.inferOffset(season,Map.of(8,start,9,start.plusDays(7),10,start.plusDays(14)),0)).isNull();
        assertThat(AnimeRuleReview.inferOffset(season,Map.of(13,start,14,start.plusDays(6),15,start.plusDays(15)),12)).isNull();
    }

    @Test void combinedCatalogProjectsOnlyTheConfirmedWindowWithoutDeclaringCompletion() {
        var all=java.util.stream.IntStream.rangeClosed(1,72).boxed().toList();
        var dates=new java.util.HashMap<Integer,String>();
        all.forEach(n -> dates.put(n,start.plusWeeks(n-49).toString()));
        var full=new AnimeSeasonSchedule(all,all,List.of(),dates,null,true,true,false);
        var local=AnimeRuleReview.project(full,48,12,start.plusWeeks(12));
        assertThat(local.airedEpisodes()).containsExactlyElementsOf(all.subList(0,12));
        assertThat(local.dates().get(12)).isEqualTo(dates.get(60));
        assertThat(local.ended()).isFalse();
        assertThat(AnimeRuleReview.corroborated(local,Map.of(1,start,2,start.plusWeeks(1),3,start.plusWeeks(2)))).isTrue();
        assertThat(AnimeRuleReview.corroborated(local,Map.of(1,start,2,start,3,start))).isFalse();
        assertThat(AnimeRuleReview.project(full,62,12,start)).isNull();
    }

    @Test void unrelatedReviewsCannotBeCleared() {
        var rule=new ObjectMapper().createObjectNode().put("suggested_season_offset",-1)
                .put("suggested_episode_offset",12).put("needs_review_reason","RSS显示S2，但TMDB只有1季（检测到第2部分从第13集开始，建议集数偏移+12）");
        assertThat(AnimeRuleReview.seasonWarning(rule,2,12)).isTrue();
        assertThat(AnimeRuleReview.seasonWarning(rule,2,10)).isFalse();
        rule.put("needs_review_reason","Imported disabled");
        assertThat(AnimeRuleReview.seasonWarning(rule,2,12)).isFalse();
    }

    @Test void dateOnlyWaitsTwoFullDaysAndSkipsUndatedEpisodes() {
        assertThat(AnimeFollowBackfill.crossGroupReady("2026-10-01",start.plusDays(2))).isFalse();
        assertThat(AnimeFollowBackfill.crossGroupReady("2026-10-01",start.plusDays(3))).isTrue();
        assertThat(AnimeFollowBackfill.crossGroupReady(null,start.plusDays(10))).isFalse();
    }

    @Test void projectFromCombinedMapsContinuousSeasonEpisodesForDashboardAndManualBackfill() {
        var all=java.util.stream.IntStream.rangeClosed(1,61).boxed().toList();
        var dates=new java.util.HashMap<Integer,String>();
        for (int n=49; n<=61; n++) dates.put(n,start.plusWeeks(n-49).toString());
        var full=new AnimeSeasonSchedule(all,List.of(),List.of(),dates,null,false,true,false);
        // Episode 60 airs at start + 11 weeks; today = start + 11 weeks + 1 day => 1..12 aired, 13 upcoming
        var projected=AnimeRuleReview.projectFromCombined(full,48,null,start.plusWeeks(11).plusDays(1));
        assertThat(projected).isNotNull();
        assertThat(projected.expectedEpisodes()).containsExactly(1,2,3,4,5,6,7,8,9,10,11,12,13);
        assertThat(projected.airedEpisodes()).containsExactly(1,2,3,4,5,6,7,8,9,10,11,12);
        assertThat(projected.upcomingEpisodes()).containsExactly(13);
        assertThat(projected.dates().get(12)).isEqualTo(dates.get(60));
        assertThat(projected.nextAirDate()).isEqualTo(start.plusWeeks(12));
    }
}
