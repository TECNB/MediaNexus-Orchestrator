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
    private final AnimeFollowDashboardService service = new AnimeFollowDashboardService(ab, auth, reads, tmdb, tmdbProperties, json, clock);

    @BeforeEach void setup() throws Exception {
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
                """)));
        when(reads.episodes()).thenReturn(List.of(episode("receipt-1","task-1",1,"SUCCEEDED","2026-12-01T10:05:00"),
                new EpisodeRow("110","receipt-2",2,LocalDateTime.parse("2026-12-08T09:00:00"),"task-2","ORGANIZING","strm_delivery",
                        "Show - 02","old error",LocalDateTime.parse("2026-12-08T09:00:00"),LocalDateTime.parse("2026-12-08T09:30:00"))));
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
        assertThat(service.overview().subscriptions().get(1).status()).isEqualTo("COMPLETE");
    }

    @Test void retryUsesLatestAttemptButRetainsFirstReceiptTimeAndUpstreamFailureDoesNotBecomeEmpty() {
        var original = episode("r1","t1",1,"FAILED","2026-12-01T10:05:00");
        var retry = new EpisodeRow("110","r1",1,original.firstReceivedAt(),"retry","SUCCEEDED","succeeded",
                "Show - 01",null,LocalDateTime.parse("2026-12-02T10:00:00"),LocalDateTime.parse("2026-12-02T11:00:00"));
        when(reads.episodes()).thenReturn(List.of(original,retry));
        var current = service.overview().subscriptions().get(1);
        assertThat(current.history()).hasSize(1);
        assertThat(current.history().get(0).taskId()).isEqualTo("retry");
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
                """)));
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

    private EpisodeRow episode(String receipt,String task,int ep,String status,String received) {
        var time=LocalDateTime.parse(received);
        return new EpisodeRow("110",receipt,ep,time,task,status,status.toLowerCase(),"Show - "+ep,null,time,
                "SUCCEEDED".equals(status)?time.plusMinutes(30):null);
    }
}
