package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.medianexus.orchestrator.config.AutoBangumiBridgeConfig.Binding;
import com.medianexus.orchestrator.integration.autobangumi.AutoBangumiClient;
import com.medianexus.orchestrator.integration.bangumi.BangumiClient;
import com.medianexus.orchestrator.integration.tmdb.TmdbClient;
import java.time.LocalDate;
import java.util.*;
import org.junit.jupiter.api.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AnimeSubscriptionMaintenanceTest {
    private final ObjectMapper json=new ObjectMapper();
    private final AutoBangumiClient ab=mock(AutoBangumiClient.class);
    private final AutoBangumiBindingRegistry bindings=mock(AutoBangumiBindingRegistry.class);
    private final AnimeFollowRuleState states=mock(AnimeFollowRuleState.class);
    private final AnimeSeasonInventory inventory=mock(AnimeSeasonInventory.class);
    private final TmdbClient tmdb=mock(TmdbClient.class);
    private final AnimeFollowBackfill backfill=mock(AnimeFollowBackfill.class);
    private final AnimeFollowRssChanges changes=mock(AnimeFollowRssChanges.class);
    private final SeasonDelivery delivery=mock(SeasonDelivery.class);
    private final BangumiClient bgm=mock(BangumiClient.class);
    private final AnimeBroadcastDates dates=new AnimeBroadcastDates(bgm);
    private final AnimeFollowService follow=mock(AnimeFollowService.class);
    private final AnimeSubscriptionMaintenance maintenance=new AnimeSubscriptionMaintenance(ab,bindings,states,
            inventory,tmdb,mock(AnimeRuleReview.class),mock(AnimeDownloadExpiry.class),backfill,delivery,changes,
            follow,dates);
    private final AutoBangumiBindingRegistry.Intent intent=new AutoBangumiBindingRegistry.Intent(
            "ab","feed","Title","G",1,1,"",0,0,"media","Title","Original",11,7L);
    private final Binding binding=new Binding("oracle-ab","5","Title","Original",11,1,0,7L);
    private final ObjectNode rule=json.createObjectNode().put("id",5).put("archived",false).put("deleted",false).put("needs_review",false);
    private final ObjectNode series=json.createObjectNode().put("id",11).put("original_name","Original").put("status","Ended");

    @BeforeEach void setUp() throws Exception {
        when(follow.enabledConflict(any(),any(),anyInt())).thenReturn(null);
        when(ab.rules()).thenReturn(json.createArrayNode().add(rule));
        when(ab.read("rss")).thenReturn(json.readTree("[{\"url\":\"feed\",\"enabled\":true}]"));
        when(bindings.registered(5,rule)).thenReturn(intent);
        when(bindings.resolve("oracle-ab","5")).thenReturn(binding);
        when(bindings.resolvePaused(5)).thenReturn(binding);
        series.putObject("last_episode_to_air").put("season_number",1);
        when(tmdb.getTvDetails(11,"zh-CN")).thenReturn(series);
        when(tmdb.getTvSeasonDetails(11,1,"zh-CN")).thenReturn(json.readTree("""
                {"season_number":1,"episodes":[{"episode_number":1,"air_date":"2020-10-01"}]}
                """));
        when(backfill.automatic(any(),any())).thenReturn(new AnimeFollowBackfill.Batch(UUID.randomUUID(),true,"",List.of()));
        when(states.automaticPause(anyInt(),any(),any())).thenReturn(new AnimeFollowRuleState.State("CONFIRMED",5,""));
        when(inventory.check(11,1)).thenReturn(new AnimeSeasonInventory.Snapshot("VERIFIED",List.of(),"now"));
        when(delivery.check(any())).thenReturn(new SeasonDelivery.Stock("now",null,null,List.of()));
    }
    @AfterEach void close() { maintenance.close(); }

    @Test void pausesOnlyAfterActualDeliveryAndNeverOnHiatus() {
        when(inventory.check(11,1)).thenReturn(new AnimeSeasonInventory.Snapshot("VERIFIED",List.of(1),"now"));
        maintenance.reconcile();
        when(delivery.check(any())).thenReturn(new SeasonDelivery.Stock("now",null,null,
                List.of(new SeasonDelivery.Episode(1,true,true,true,true,"已收录"))));
        series.put("status","On Hiatus");
        maintenance.reconcile();
        verifyNoInteractions(states,backfill);
        series.put("status","Ended");
        maintenance.reconcile();
        verify(states).automaticPause(5,intent,rule);
    }

    @Test void manualPauseIsFinalButAutoPauseAllowsRepairWithoutResuming() {
        rule.put("archived",true).put("deleted",true);
        maintenance.reconcile();
        verifyNoInteractions(backfill,states);
        when(changes.automaticPauses()).thenReturn(Set.of(5));
        maintenance.reconcile();
        verify(backfill).automatic(argThat(job -> job.paused() && binding.equals(job.binding())),eq(Set.of(1)));
        verifyNoInteractions(states);
    }

    @Test void onlyVerifiedGapsTriggerMaintenance() {
        when(inventory.check(11,1)).thenReturn(AnimeSeasonInventory.Snapshot.unknown("AMBIGUOUS"),
                new AnimeSeasonInventory.Snapshot("VERIFIED",List.of(),"now"));
        maintenance.reconcile();
        verifyNoInteractions(backfill,states);
        maintenance.reconcile();
        verify(backfill).automatic(argThat(job -> !job.paused()),eq(Set.of(1)));
        verifyNoInteractions(states);
    }

    @Test void bangumiCannotOverrideConflictingDatesOrDeclareFinale() throws Exception {
        var details=json.readTree("""
                {"season_number":3,"episodes":[{"episode_number":1,"air_date":"2025-10-01"},
                 {"episode_number":2,"air_date":"2025-10-08"},{"episode_number":3,"episode_type":"finale"}]}
                """);
        var rows=json.readTree("""
                [{"ep":1,"airdate":"2025-10-01","type":0,"subject_id":7},
                 {"ep":2,"airdate":"2025-10-08","type":0,"subject_id":7},
                 {"ep":3,"airdate":"2025-10-15","type":0,"subject_id":7}]
                """);
        when(bgm.searchAnime("Original")).thenReturn(json.readTree("[{\"id\":7,\"name\":\"Original 第3期\",\"type\":2}]"));
        when(bgm.regularEpisodes(7)).thenReturn(rows);
        var now=LocalDate.of(2025,10,16);
        var schedule=dates.supplement("Original",3,details,null,now);
        assertThat(schedule.airedEpisodes()).containsExactly(1,2,3);
        assertThat(schedule.ended()).isFalse();
        ((ObjectNode)rows.get(0)).put("airdate","2025-10-05");
        assertThat(dates.supplement("Original",3,details,null,now).airedEpisodes()).containsExactly(1,2);
    }
}
