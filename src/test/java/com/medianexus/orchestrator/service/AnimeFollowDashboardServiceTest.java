package com.medianexus.orchestrator.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.config.TmdbProperties;
import com.medianexus.orchestrator.integration.autobangumi.AutoBangumiClient;
import com.medianexus.orchestrator.integration.tmdb.TmdbClient;
import com.medianexus.orchestrator.mapper.AnimeFollowReadMapper;
import com.medianexus.orchestrator.mapper.AnimeFollowReadMapper.EpisodeRow;
import java.time.*;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class AnimeFollowDashboardServiceTest {
    private final ObjectMapper json = new ObjectMapper();
    private final AutoBangumiClient ab = mock(AutoBangumiClient.class);
    private final AuthService auth = mock(AuthService.class);
    private final TmdbClient tmdb = mock(TmdbClient.class);
    private final TmdbProperties tmdbProperties = mock(TmdbProperties.class);
    private final AnimeFollowReadMapper reads = mock(AnimeFollowReadMapper.class);
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-08T02:05:00Z"), ZoneId.of("Asia/Shanghai"));
    private final AnimeSeasonInventory inventory = mock(AnimeSeasonInventory.class);
    private final AnimeFollowDashboardService service = new AnimeFollowDashboardService(ab, auth, reads, tmdb, tmdbProperties, json, inventory, clock);

    @BeforeEach void setup() throws Exception {
        when(inventory.check(42, 2)).thenReturn(new AnimeSeasonInventory.Snapshot("VERIFIED", List.of(), "2026-12-08T10:05:00+08:00"));
        when(ab.rules()).thenReturn(json.readTree("""
                [{"id":109,"title_raw":"Old Show","official_title":"Old Show","season":1,
                  "deleted":true,"archived":true,"needs_review":true,"downloader_id":"migration-disabled"},
                 {"id":110,"title_raw":"New Show","official_title":"New Show","season":2,
                  "rss_link":"https://rss.example/new.xml","air_weekday":6}]
                """));
        when(ab.read("rss")).thenReturn(json.readTree("[{\"url\":\"https://rss.example/new.xml\",\"enabled\":true}]"));
        when(ab.read("plugins/medianexus-bridge/legacy")).thenReturn(json.readTree("""
                [{"rule_id":109,"originally_enabled":true,"download_new":false,"current_episode":8,"total_episodes":12,"season":1,
                  "poster":"/old-poster.jpg","tmdb_poster_path":"/old-tmdb.jpg"},
                 {"rule_id":110,"download_new":true,"current_episode":7,"total_episodes":12,"season":2,
                  "poster":"https://legacy.example/poster.jpg"}]
                """));
        when(tmdbProperties.snapshot()).thenReturn(tmdbProperties);
        when(tmdbProperties.getImageBaseUrl()).thenReturn("https://images.example/t/w500/");
        when(reads.bindings()).thenReturn(List.of(new AnimeFollowReadMapper.BindingRow(110,"""
                {"rssUrl":"https://rss.example/new.xml","tmdbId":42,"season":2,"sourceSeason":2,"episodeOffset":0}
                """, null)));
        when(reads.episodes()).thenReturn(List.of(episode("receipt-1","task-1",1,"SUCCEEDED","2026-12-01T10:05:00"),
                new EpisodeRow("110","receipt-2",2,LocalDateTime.parse("2026-12-08T09:00:00"),"task-2","ORGANIZING","strm_delivery",
                        "Show - 02","old error",LocalDateTime.parse("2026-12-08T09:00:00"),LocalDateTime.parse("2026-12-08T09:30:00"),"AUTO",null,null,false,null,null,null,null)));
        when(tmdb.getTvSeasonDetails(42,2,"zh-CN")).thenReturn(json.readTree("""
                {"season_number":2,"poster_path":"/season.jpg","episodes":[{"episode_number":1,"air_date":"2026-12-01"},
                {"episode_number":2,"air_date":"2026-12-08"},{"episode_number":3,"air_date":null}]}
                """));
    }

    @Test void overviewPreservesPausedRulesAndSeparatesReceiptFromDeliveryWithoutInventingAirTime() {
        var result = service.overview();
        assertThat(result.subscriptions()).hasSize(2);
        var old = result.subscriptions().get(0);
        assertThat(old.originallyEnabled()).isTrue();
        assertThat(old.currentEnabled()).isFalse();
        assertThat(old.status()).isEqualTo("PAUSED");
        assertThat(old.deliveredCount()).isNull();
        assertThat(old.totalEpisodes()).isEqualTo(12);
        assertThat(old.sourceEpisode()).isNull();
        assertThat(old.sourceCollectedCount()).isEqualTo(8);
        assertThat(old.migrationCover()).isEqualTo("https://images.example/t/w500/old-tmdb.jpg");
        assertThat(old.coverFallback()).isNull();
        var current = result.subscriptions().get(1);
        assertThat(current.bindingStatus()).isEqualTo("BOUND");
        assertThat(current.totalEpisodes()).isEqualTo(3);
        assertThat(current.deliveredCount()).isEqualTo(1);
        assertThat(current.deliveredEpisode()).isEqualTo(1);
        assertThat(current.receivedEpisode()).isEqualTo(2);
        assertThat(current.lastReceivedAt()).isEqualTo("2026-12-08T09:00:00+08:00");
        assertThat(current.catalogAiredEpisode()).isEqualTo(1);
        assertThat(current.cover()).isNull();
        assertThat(current.migrationCover()).isEqualTo("https://legacy.example/poster.jpg");
        assertThat(current.coverFallback()).isEqualTo("https://images.example/t/w500/season.jpg");
        assertThat(current.history().get(0).errorMessage()).isNull();
        assertThat(current.deliveredEpisode()).isEqualTo(1);
        assertThat(current.receivedEpisode()).isEqualTo(2);
        assertThat(current.lastReceivedAt()).isEqualTo("2026-12-08T09:00:00+08:00");
        assertThat(current.lastAirDate()).isEqualTo("2026-12-08");
        assertThat(current.lastAiredAt()).isNull();
        assertThat(current.delayMinutes()).isNull();
        assertThat(current.airWeekday()).isEqualTo(7);
        assertThat(current.history()).hasSize(2);
        assertThat(result.averageDelayMinutes()).isNull();
        verify(ab, never()).subscribe(any(), any());
        verify(auth).requireAdminUser();
    }

    @Test void sevenDaysIsInclusiveButFirstReceivePausedAndFinishedSubscriptionsAreNotStale() throws Exception {
        when(reads.episodes()).thenReturn(List.of(episode("receipt-1","task-1",1,"SUCCEEDED","2026-12-01T10:05:00")));
        assertThat(service.overview().subscriptions().get(1).suspectedStale()).isTrue();
        when(reads.episodes()).thenReturn(List.of(episode("receipt-1","task-1",1,"SUCCEEDED","2026-12-01T10:05:01")));
        assertThat(service.overview().subscriptions().get(1).suspectedStale()).isFalse();
        when(reads.episodes()).thenReturn(List.of());
        assertThat(service.overview().subscriptions().get(1).status()).isEqualTo("WAITING_FIRST");
        when(reads.episodes()).thenReturn(List.of(episode("receipt-1","task-1",1,"SUCCEEDED","2026-12-01T10:05:00")));
        when(ab.read("rss")).thenReturn(json.readTree("[{\"url\":\"https://rss.example/new.xml\",\"enabled\":false}]"));
        assertThat(service.overview().subscriptions().get(1).suspectedStale()).isFalse();
        when(ab.read("rss")).thenReturn(json.readTree("[{\"url\":\"https://rss.example/new.xml\",\"enabled\":true}]"));
        when(reads.episodes()).thenReturn(List.of(episode("r1","t1",1,"SUCCEEDED","2026-12-01T10:05:00"),
                episode("r2","t2",2,"SUCCEEDED","2026-12-01T10:05:00"), episode("r3","t3",3,"SUCCEEDED","2026-12-01T10:05:00")));
        assertThat(service.overview().subscriptions().get(1).status()).isEqualTo("STALE");
    }

    @Test void retryUsesLatestAttemptButRetainsFirstReceiptTimeAndUpstreamFailureDoesNotBecomeEmpty() {
        var original = episode("r1","t1",1,"FAILED","2026-12-01T10:05:00");
        var retry = new EpisodeRow("110","r1",1,original.firstReceivedAt(),"retry","SUCCEEDED","succeeded",
                "Show - 01",null,LocalDateTime.parse("2026-12-02T10:00:00"),LocalDateTime.parse("2026-12-02T11:00:00"),"AUTO",null,null,false,null,null,null,null);
        when(reads.episodes()).thenReturn(List.of(original,retry));
        var current = service.overview().subscriptions().get(1);
        assertThat(current.history()).hasSize(2);
        assertThat(current.history().get(0).taskId()).isEqualTo("retry");
        assertThat(current.history().get(0).currentAttempt()).isTrue();
        assertThat(current.history().get(1).currentAttempt()).isFalse();
        assertThat(current.history().get(1).detailPath()).isEqualTo("/tasks/anime/t1");
        assertThat(current.history().get(1).status()).isEqualTo("FAILED");
        assertThat(current.deliveredCount()).isEqualTo(1);
        assertThat(current.lastReceivedAt()).isEqualTo("2026-12-01T10:05:00+08:00");
        when(ab.rules()).thenThrow(new AutoBangumiClient.ApiFailure("HTTP_503"));
        assertThatThrownBy(service::overview).isInstanceOf(AutoBangumiClient.ApiFailure.class);
    }

    @Test void missingSeasonAndMigrationTotalsRemainUnknownWithoutThrowing() throws Exception {
        when(ab.rules()).thenReturn(json.readTree("""
                [{"id":110,"title_raw":"New Show","official_title":"New Show","season":2,
                  "rss_link":"https://rss.example/new.xml","air_weekday":6}]
                """));
        when(ab.read("plugins/medianexus-bridge/legacy")).thenReturn(json.readTree("[]"));
        when(reads.bindings()).thenReturn(List.of(new AnimeFollowReadMapper.BindingRow(110,"""
                {"rssUrl":"https://rss.example/new.xml","tmdbId":42,"season":2,"sourceSeason":2,"episodeOffset":0}
                """, null)));
        when(reads.episodes()).thenReturn(List.of());
        when(tmdb.getTvSeasonDetails(42,2,"zh-CN")).thenReturn(json.readTree("""
                {"season_number":2,"episodes":[]}
                """));

        var result = service.overview().subscriptions().get(0);

        assertThat(result.totalEpisodes()).isNull();
        assertThat(result.deliveredCount()).isNull();
    }

    @Test void missingSeasonPosterFallsBackToTheSameBoundSeriesPoster() throws Exception {
        when(tmdb.getTvSeasonDetails(42,2,"zh-CN")).thenReturn(json.readTree("""
                {"season_number":2,"episodes":[{"episode_number":1,"air_date":"2026-12-01"}]}
                """));
        when(tmdb.getTvDetails(42,"zh-CN")).thenReturn(json.readTree("""
                {"id":42,"poster_path":"/series.jpg"}
                """));

        var subscription=service.overview().subscriptions().get(1);

        assertThat(subscription.coverFallback()).isEqualTo("https://images.example/t/w500/series.jpg");
    }

    @Test void relativePosterCannotBreakTheWholeDashboard() throws Exception {
        var rules=ab.rules().deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode)rules.get(1)).put("poster_link","/images/poster.jpg");
        when(ab.rules()).thenReturn(rules);
        assertThat(service.overview().subscriptions().get(1).cover()).isNull();
    }

    @Test void oneCardPerSeasonKeepsTaskCountsSeparateFromEmbyAndUsesTheLastReceiptPair() throws Exception {
        when(ab.rules()).thenReturn(json.readTree("""
                [{"id":111,"season":2,"archived":true,"rss_link":"other"},
                 {"id":110,"season":2,"official_title":"青之芦苇","rss_link":"https://rss.example/new.xml"}]
                """));
        var firstBinding = reads.bindings().get(0);
        when(reads.bindings()).thenReturn(List.of(firstBinding,
                new AnimeFollowReadMapper.BindingRow(111, "{\"rssUrl\":\"other\",\"tmdbId\":42,\"season\":2}", null)));
        when(reads.episodes()).thenReturn(List.of(episode("r10","t10",10,"SUCCEEDED","2026-12-01T10:05:00"),
                episode("r1","t1",1,"FAILED","2026-12-08T10:05:00")));
        when(inventory.check(42,2)).thenReturn(new AnimeSeasonInventory.Snapshot("VERIFIED",
                List.of(1,2,3,4,5,6,7,8,9,11), "2026-12-08T10:05:00+08:00"));
        var catalog = json.createObjectNode().put("season_number", 2);
        var entries = catalog.putArray("episodes");
        for (int i=1; i<=24; i++) entries.addObject().put("episode_number",i)
                .put("air_date", i<=12 ? "2026-12-01" : "2026-12-09");
        when(tmdb.getTvSeasonDetails(42,2,"zh-CN")).thenReturn(catalog);
        var overview = service.overview();
        assertThat(overview.subscriptions()).hasSize(1);
        var item = overview.subscriptions().get(0);
        assertThat(item.ruleId()).isEqualTo(110);
        assertThat(item.sources()).hasSize(2);
        assertThat(item.deliveredCount()).isEqualTo(1);
        assertThat(item.inventory().episodes()).hasSize(10);
        assertThat(item.totalEpisodes()).isEqualTo(24);
        assertThat(item.totalBasis()).isEqualTo("CATALOG");
        assertThat(item.missingEpisodes()).containsExactly(10);
        assertThat(item.possibleMissingEpisodes()).containsExactly(12);
        assertThat(item.receivedEpisode()).isEqualTo(1);
        assertThat(item.lastReceivedAt()).isEqualTo("2026-12-08T10:05:00+08:00");
        assertThat(item.lastProgressAt()).isEqualTo("2026-12-01T10:05:00+08:00");
        assertThat(item.airWeekday()).isEqualTo(3);
        assertThat(item.weekdayBasis()).isEqualTo("SCHEDULE");
        assertThat(item.suspectedStale()).isFalse();
        verify(inventory).check(42,2);
    }

    @Test void confirmedEndRequiresVerifiedCoverageAndPausedStillWins() throws Exception {
        when(tmdb.getTvDetails(42,"zh-CN")).thenReturn(json.readTree("""
                {"id":42,"status":"Ended","last_episode_to_air":{"season_number":2,"episode_number":3}}
                """));
        when(tmdb.getTvSeasonDetails(42,2,"zh-CN")).thenReturn(json.readTree("""
                {"season_number":2,"episodes":[{"episode_number":1},{"episode_number":2},{"episode_number":3}]}
                """));
        when(inventory.check(42,2)).thenReturn(new AnimeSeasonInventory.Snapshot("VERIFIED",List.of(1,3),"2026-12-08T10:05:00+08:00"),
                new AnimeSeasonInventory.Snapshot("VERIFIED",List.of(1,2,3),"2026-12-08T10:05:00+08:00"),
                AnimeSeasonInventory.Snapshot.unknown("UNAVAILABLE"));
        var incomplete = service.overview().subscriptions().get(1);
        assertThat(incomplete.category()).isEqualTo("NEEDS_FILL");
        assertThat(incomplete.missingEpisodes()).containsExactly(2);
        assertThat(service.overview().subscriptions().get(1).category()).isEqualTo("COMPLETE");
        var unknown = service.overview().subscriptions().get(1);
        assertThat(unknown.category()).isEqualTo("UNVERIFIED");
        assertThat(unknown.inventory().episodes()).isNull();
        when(ab.read("rss")).thenReturn(json.readTree("[]"));
        assertThat(service.overview().subscriptions().get(1).category()).isEqualTo("PAUSED");
    }

    @Test void olderEpisodeDoesNotResetProgressAndFirstWaitStartsAtKnownBinding() {
        when(reads.episodes()).thenReturn(List.of(episode("a","a",2,"FAILED","2026-12-01T10:05:00"),
                episode("b","b",1,"FAILED","2026-12-08T10:05:00")));
        assertThat(service.overview().subscriptions().get(1).suspectedStale()).isTrue();
        String intent = reads.bindings().get(0).intentJson();
        when(reads.bindings()).thenReturn(List.of(new AnimeFollowReadMapper.BindingRow(110,intent,
                LocalDateTime.parse("2026-11-28T10:05:00"))));
        when(reads.episodes()).thenReturn(List.of());
        assertThat(service.overview().subscriptions().get(1).waitingSince()).isEqualTo("2026-11-28T10:05:00+08:00");
    }

    private EpisodeRow episode(String receipt,String task,int ep,String status,String received) {
        var time=LocalDateTime.parse(received);
        return new EpisodeRow("110",receipt,ep,time,task,status,status.toLowerCase(),"Show - "+ep,null,time,
                "SUCCEEDED".equals(status)?time.plusMinutes(30):null,"AUTO",null,null,false,null,null,null,null);
    }
    @Test void onlyAttributesVerifiedVideosToCompletedManualPublications() throws Exception {
        when(inventory.check(42, 2)).thenReturn(new AnimeSeasonInventory.Snapshot("VERIFIED", List.of(1, 2), "2026-12-08T10:05:00+08:00"));
        when(reads.publications()).thenReturn(List.of(
                new AnimeFollowReadMapper.Publication(42, 1, "other-season", "[1]"),
                new AnimeFollowReadMapper.Publication(42, 2, "manual", "[2,3]")));
        var card = service.overview().subscriptions().get(1);
        assertThat(card.librarySources()).containsExactly(new AnimeLibrarySource(2, "MANUAL", "manual"));
        assertThat(card.deliveredCount()).isEqualTo(1);
        when(tmdb.getTvDetails(42,"zh-CN")).thenReturn(json.readTree("""
                {"id":42,"status":"Ended","last_episode_to_air":{"season_number":2}}
                """));
        when(tmdb.getTvSeasonDetails(42,2,"zh-CN")).thenReturn(json.readTree("""
                {"season_number":2,"episodes":[{"episode_number":1},{"episode_number":2}]}
                """));
        when(reads.publications()).thenReturn(List.of(new AnimeFollowReadMapper.Publication(42,2,"whole","[1,2]")));
        assertThat(service.overview().subscriptions().get(1).librarySources()).containsExactly(
                new AnimeLibrarySource(1,"SEASON","whole"), new AnimeLibrarySource(2,"SEASON","whole"));
    }

    @Test void subscriptionSiteAndExplicitHistoricalGroupDoNotExposeFeedParameters() throws Exception {
        var rule = (com.fasterxml.jackson.databind.node.ObjectNode) ab.rules().get(1);
        rule.put("rss_link", "https://rss.example/feed?token=hidden");
        when(reads.episodes()).thenReturn(List.of(new EpisodeRow("110","receipt",2,LocalDateTime.now(),
                "task","SUCCEEDED","done","[青空字幕组] Show - 02",null,LocalDateTime.now(),null,"AUTO",null,null,false,null,null,null,null)));
        var card = service.overview().subscriptions().get(1);
        assertThat(card.sources().get(0).site()).isEqualTo("rss.example");
        assertThat(card.history().get(0).sourceGroup()).isEqualTo("青空字幕组");
        assertThat(json.writeValueAsString(card)).doesNotContain("hidden");
    }
}
