package com.medianexus.orchestrator.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.config.AutoBangumiBridgeConfig.Binding;
import com.medianexus.orchestrator.integration.autobangumi.AutoBangumiClient;
import com.medianexus.orchestrator.integration.tmdb.TmdbClient;
import com.medianexus.orchestrator.model.User;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class AnimeFollowBackfillTest {
    private final AuthService auth = mock(AuthService.class);
    private final AutoBangumiClient ab = mock(AutoBangumiClient.class);
    private final AutoBangumiBindingRegistry bindings = mock(AutoBangumiBindingRegistry.class);
    private final TmdbClient tmdb = mock(TmdbClient.class);
    private final AnimeSeasonInventory inventory = mock(AnimeSeasonInventory.class);
    private final AutoBangumiReleaseService releases = mock(AutoBangumiReleaseService.class);
    private final AnimeBackfillBatches batches = mock(AnimeBackfillBatches.class);
    private final com.medianexus.orchestrator.mapper.AutoBangumiReceiptMapper receipts =
            mock(com.medianexus.orchestrator.mapper.AutoBangumiReceiptMapper.class);
    private final AnimeFollowBackfill backfill = new AnimeFollowBackfill(auth, bindings, inventory, tmdb, ab, releases, batches,receipts);
    private final SeasonDelivery delivery = mock(SeasonDelivery.class);
    @org.junit.jupiter.api.BeforeEach void stock() {
        org.springframework.test.util.ReflectionTestUtils.setField(backfill, "delivery", delivery);
        when(delivery.check(any())).thenReturn(new SeasonDelivery.Stock("now", null, null, List.of()));
    }

    @Test void existingVideoWithoutPointerIsNeverDownloaded() throws Exception {
        aired();
        when(inventory.check(4059, 1)).thenReturn(new AnimeSeasonInventory.Snapshot("VERIFIED", List.of(), "now"));
        when(delivery.check(any())).thenReturn(new SeasonDelivery.Stock("now", null, null, List.of(
                new SeasonDelivery.Episode(1, true, false, false, false, "缺少播放入口"))));
        var result = backfill.submitSelected(65, id, true, java.util.Set.of(1));
        assertThat(result.results()).singleElement().satisfies(row -> assertThat(row.reason()).contains("缺少播放入口"));
        verifyNoInteractions(ab);
    }

    private final ObjectMapper json = new ObjectMapper();
    private final Binding binding = new Binding("oracle-ab", "65", "FX战士久留美", "FX", 4059, 1, 0, 7L);
    private final UUID id = UUID.randomUUID();

    @Test void oneClickFillsOnlyAiredMissingEpisodeAndKeepsTheSubscriptionAndInventory() throws Exception {
        var user = new User(); user.setId(7L);
        when(auth.requireAdminUser()).thenReturn(user);
        when(batches.begin(id, 65, 7L)).thenReturn(true);
        when(bindings.resolve("oracle-ab", "65")).thenReturn(binding);
        var owned = List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 11);
        when(inventory.check(4059, 1)).thenReturn(new AnimeSeasonInventory.Snapshot("VERIFIED", owned, "2026-12-12T00:00:00+08:00"));
        when(tmdb.getTvSeasonDetails(4059, 1, "zh-CN")).thenReturn(json.readTree("""
            {"season_number":1,"episodes":[{"episode_number":9,"air_date":"2025-01-01"},
              {"episode_number":10,"air_date":"2025-01-02"},{"episode_number":11,"air_date":"2025-01-03"},
              {"episode_number":12,"air_date":"2099-01-04"},{"episode_number":13}]}
            """));
        when(ab.read("plugins/medianexus-bridge/rules/65/backfill?episodes=10")).thenReturn(json.readTree("""
            {"rule_id":65,"season":1,"episode_offset":0,"choices":[{"episode":10,"status":"FOUND","source":"OTHER",
             "title":"[LoliHouse] FX战士久留美 - 10 [1080p][简繁内封]","group":"LoliHouse","btih":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}]}
            """));
        when(releases.acceptBackfill(new AutoBangumiReleaseService.Request("oracle-ab", "65", "magnet:?xt=urn:btih:"+"a".repeat(40),
                "[LoliHouse] FX战士久留美 - 10 [1080p][简繁内封]", 10), binding, "LoliHouse", id.toString()))
                .thenReturn(new AutoBangumiReleaseService.Result("ACCEPTED", "task-10", "PENDING", "created", null));
        var batch = backfill.submit(65, id);
        assertThat(batch.results()).singleElement().satisfies(item -> {
            assertThat(item.episode()).isEqualTo(10);
            assertThat(item.status()).isEqualTo("SUBMITTED");
            assertThat(item.taskId()).isEqualTo("task-10");
            assertThat(item.group()).isEqualTo("LoliHouse");
        });
        assertThat(owned).hasSize(10);
        verify(ab, never()).subscribe(any(), any());
        verify(ab, never()).applyRssChange(anyInt(), any());
    }

    @Test void automaticSplitsWaitWindowsAndDoesNotTrustAnEarlyFallback() throws Exception {
        var today=java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"));
        var details=json.readTree("""
            {"season_number":1,"episodes":[{"episode_number":1,"air_date":"2020-01-01"},
             {"episode_number":2,"air_date":"%s"},{"episode_number":3,"air_date":"2020-01-02"}]}
            """.formatted(today.minusDays(1)));
        var schedule=AnimeSeasonSchedule.from(details,null,1,today);
        when(bindings.resolve("oracle-ab","65")).thenReturn(binding);
        when(batches.begin(any(),eq(65),eq(7L))).thenReturn(true);
        when(inventory.check(4059,1)).thenReturn(new AnimeSeasonInventory.Snapshot("VERIFIED",List.of(),"now"));
        when(tmdb.getTvSeasonDetails(4059,1,"zh-CN")).thenReturn(details);
        when(receipts.failedAttempts(4059,1,3)).thenReturn(3);
        String route="plugins/medianexus-bridge/rules/65/backfill?episodes=";
        when(ab.read(route+"1")).thenReturn(json.readTree("""
            {"rule_id":65,"season":1,"episode_offset":0,"choices":[{"status":"NOT_FOUND","episode":1}]}
            """));
        when(ab.read(route+"2&allow_other=false")).thenReturn(json.readTree("""
            {"rule_id":65,"season":1,"episode_offset":0,"choices":[{"episode":2,"status":"FOUND","source":"OTHER",
             "title":"FX - 02","group":"Other","btih":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}]}
            """));
        var result=backfill.automatic(new AnimeFollowBackfill.Maintenance(binding,false,schedule,schedule,false),java.util.Set.of(1,2,3));
        assertThat(result.results()).extracting(AnimeFollowBackfill.Item::episode).containsExactly(1,2);
        verify(ab).read(route+"1");
        verify(ab).read(route+"2&allow_other=false");
        verify(releases,never()).acceptBackfill(any(),any(),any(),any());
        verifyNoInteractions(auth);
    }

    private void admin() {
        var user = new User();
        user.setId(7L);
        when(auth.requireAdminUser()).thenReturn(user);
        when(batches.begin(id, 65, 7L)).thenReturn(true);
        when(bindings.resolve("oracle-ab", "65")).thenReturn(binding);
    }

    private void aired() throws Exception {
        admin();
        when(tmdb.getTvSeasonDetails(4059, 1, "zh-CN")).thenReturn(json.readTree("""
            {"season_number":1,"episodes":[{"episode_number":1,"air_date":"2025-01-01"},
             {"episode_number":2,"air_date":"2025-01-02"},{"episode_number":3,"air_date":"2025-01-03"}]}
            """));
        when(inventory.check(4059, 1)).thenReturn(new AnimeSeasonInventory.Snapshot("VERIFIED", List.of(), "2026-01-01T00:00:00Z"));
    }

    @Test void onlyAdminCanReadOrSubmit() {
        when(auth.requireAdminUser()).thenThrow(new IllegalStateException("仅管理员"));
        assertThatThrownBy(() -> backfill.submit(65, id)).hasMessage("仅管理员");
        assertThatThrownBy(() -> backfill.read(65, id)).hasMessage("仅管理员");
        verifyNoInteractions(ab, bindings, tmdb, inventory, releases, batches);
    }

    @Test void partialBatchReportsEachSourceAndDuplicateCallOnlyReturnsStoredResult() throws Exception {
        aired();
        when(ab.read("plugins/medianexus-bridge/rules/65/backfill?episodes=1,2,3")).thenReturn(json.readTree("""
            {"rule_id":65,"season":1,"episode_offset":0,"choices":[
             {"episode":1,"status":"FOUND","source":"CURRENT","title":"[A] FX - 01 [1080p][简繁内封]",
              "group":"A","btih":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"},
             {"episode":2,"status":"FOUND","source":"OTHER","title":"[B] FX - 02 [1080p][简繁内封]",
              "group":"B","btih":"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"},
             {"episode":3,"status":"NOT_FOUND"}]}
            """));
        when(releases.acceptBackfill(any(), eq(binding), anyString(), eq(id.toString()))).thenReturn(
                new AutoBangumiReleaseService.Result("ACCEPTED", "task-1", "PENDING", "created", null),
                new AutoBangumiReleaseService.Result("ACCEPTED", "task-2", "PENDING", "created", null));
        var batch = backfill.submit(65, id);
        assertThat(batch.results()).extracting(AnimeFollowBackfill.Item::status).containsExactly("SUBMITTED", "SUBMITTED", "NOT_FOUND");
        assertThat(batch.results()).extracting(AnimeFollowBackfill.Item::source).containsExactly("CURRENT", "OTHER", null);
        when(batches.begin(id, 65, 7L)).thenReturn(false);
        when(batches.read(id, 65, 7L)).thenReturn(batch);
        assertThat(backfill.submit(65, id)).isEqualTo(batch);
        verify(releases, times(2)).acceptBackfill(any(), any(), anyString(), anyString());
    }

    @Test void unavailableStockNeverResumesOrDiscovers() throws Exception {
        aired();
        when(inventory.check(4059, 1)).thenReturn(AnimeSeasonInventory.Snapshot.unknown("UNAVAILABLE"));
        assertThat(backfill.submit(65, id).message()).contains("暂时无法确认库存");
        verifyNoInteractions(ab, releases);
    }

    @Test void unresolvedOriginalTasksAndNewlyCollectedEpisodesCannotBeResubmitted() throws Exception {
        aired();
        when(inventory.check(4059, 1)).thenReturn(
                new AnimeSeasonInventory.Snapshot("VERIFIED", List.of(), "2026-01-01T00:00:00Z"),
                new AnimeSeasonInventory.Snapshot("VERIFIED", List.of(3), "2026-01-01T00:01:00Z"));
        when(releases.existingEpisode(4059, 1, 1)).thenReturn(
                new AutoBangumiReleaseService.Result("VERIFY", "task-1", "SUCCEEDED", "done", "核查交付与同步"));
        when(releases.existingEpisode(4059, 1, 2)).thenReturn(
                new AutoBangumiReleaseService.Result("RESUMED", "task-2", "PENDING", "created", "续接原任务"));
        when(ab.read("plugins/medianexus-bridge/rules/65/backfill?episodes=3"))
                .thenThrow(new AutoBangumiClient.ApiFailure("TRANSPORT"));
        var batch = backfill.submit(65, id);
        assertThat(batch.results()).extracting(AnimeFollowBackfill.Item::status).containsExactly("VERIFY", "SUBMITTED", "SKIPPED");
        assertThat(batch.results()).extracting(AnimeFollowBackfill.Item::taskId).containsExactly("task-1", "task-2", null);
        verify(releases, never()).acceptBackfill(any(), any(), any(), any());
    }

    @Test void deliveredSeasonVideosRequireVerificationEvenWithoutTitleNumbers() {
        var reads = mock(com.medianexus.orchestrator.mapper.AnimeFollowReadMapper.class);
        when(reads.publications()).thenReturn(List.of(
                new com.medianexus.orchestrator.mapper.AnimeFollowReadMapper.Publication(42, 3, "whole", "[8,9]"),
                new com.medianexus.orchestrator.mapper.AnimeFollowReadMapper.Publication(42, 1, "other", "[10]")));
        var store = new AnimeBackfillBatches(mock(org.springframework.jdbc.core.JdbcTemplate.class), json,
                mock(AnimeEpisodeRenameService.class), reads);
        var blocked = store.otherTasks(42, 3, List.of(9, 10));
        assertThat(blocked).containsOnlyKeys(9);
        assertThat(blocked.get(9).status()).isEqualTo("VERIFY");
        assertThat(blocked.get(9).taskId()).isEqualTo("whole");
    }

    @Test void exceptionsRequireOptInAndOnlyRetryTheObservedParent() throws Exception {
        aired();
        when(inventory.check(4059,1)).thenReturn(new AnimeSeasonInventory.Snapshot("VERIFIED",List.of(2,3),"now"));
        when(releases.existingEpisode(4059,1,1)).thenReturn(
                new AutoBangumiReleaseService.Result("RETRY","original","SUCCEEDED","done",null));
        assertThat(backfill.submitSelected(65,id,false,java.util.Set.of(1)).results().get(0).status()).isEqualTo("SKIPPED");
        verifyNoInteractions(ab);
        var next = UUID.randomUUID();
        when(batches.begin(next,65,7L)).thenReturn(true);
        when(ab.read(anyString())).thenReturn(json.readTree("""
            {"rule_id":65,"season":1,"episode_offset":0,"choices":[{"episode":1,"status":"FOUND",
            "source":"OTHER","title":"[B] FX - 01","group":"B","btih":"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"}]}
            """));
        when(releases.retryBackfill(any(),eq(binding),eq("B"),eq(next.toString()),eq("original")))
                .thenReturn(new AutoBangumiReleaseService.Result("ACCEPTED","new","PENDING","created",null));
        assertThat(backfill.submit(65,next).results().get(0).taskId()).isEqualTo("new");
        verify(releases,never()).acceptBackfill(any(),any(),any(),any());
    }

    @Test void missingScheduleAllowsRssOnlyWithoutAuthorizingEpisodes() throws Exception {
        var inspect = new AnimeBackfillPreview(ab, tmdb, inventory, batches, releases);
        var intent = new AutoBangumiBindingRegistry.Intent("origin","url","raw","A",2,2,"",0,0,"ab","FX","FX",4059,7);
        when(inventory.check(4059,2)).thenReturn(new AnimeSeasonInventory.Snapshot("VERIFIED",List.of(1),"now"));
        when(tmdb.getTvSeasonDetails(4059,2,"zh-CN")).thenThrow(new com.medianexus.orchestrator.integration.tmdb.TmdbClientException(
                com.medianexus.orchestrator.integration.tmdb.TmdbClientException.Reason.UPSTREAM, "season unavailable"));
        var payload = json.createObjectNode();
        payload.putObject("expected").putObject("rss").put("enabled",true);
        payload.putObject("replacement");
        var response = json.readTree("""
            {"rule_id":65,"season":2,"episode_offset":0,"resources":[{"episode":2,"eligible":true}],
             "choices":[{"episode":2,"status":"FOUND","title":"A - 02"}]}
            """);
        when(ab.previewResources(65,payload.path("replacement"),List.of())).thenReturn(response);
        var plan = inspect.inspect(65,intent,payload);
        assertThat(plan.notice()).contains("仅可保存 RSS");
        assertThat(plan.resources().get(0).selected()).isFalse();
        assertThat(payload.path("approved").size()).isZero();
        verifyNoInteractions(batches, releases);
    }

    @Test void previewIncludesFallbackAndStopsWhenSourceChanged() throws Exception {
        aired();
        var inspect = new AnimeBackfillPreview(ab, tmdb, inventory, batches, releases);
        var intent = new AutoBangumiBindingRegistry.Intent("origin","url","raw","A",1,1,"",0,0,"ab","FX","FX",4059,7);
        when(inventory.check(4059,1)).thenReturn(new AnimeSeasonInventory.Snapshot("VERIFIED",List.of(1),"now"));
        var payload = json.createObjectNode();
        payload.putObject("expected").putObject("rss").put("enabled",true);
        payload.putObject("replacement");
        when(releases.existingEpisode(4059,1,2)).thenReturn(
                new AutoBangumiReleaseService.Result("RETRY","old","FAILED","failed",null));
        when(releases.existingEpisode(4059,1,3)).thenReturn(
                new AutoBangumiReleaseService.Result("SKIPPED","busy","DOWNLOADING","downloading","处理中"));
        var response = json.readTree("""
            {"rule_id":65,"season":1,"episode_offset":0,
             "resources":[{"episode":1,"title":"A - 01"},{"episode":3,"title":"A - 03","eligible":true}],
             "choices":[{"episode":2,"status":"FOUND","source":"OTHER","group":"B","title":"B - 02",
                         "btih":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","resolution":"1080p","subtitle":"简中"}]}
            """);
        when(ab.previewResources(65,payload.path("replacement"),List.of(2))).thenReturn(response);
        when(releases.matchesEpisode("B - 02",2,0)).thenReturn(true);
        var plan = inspect.inspect(65,intent,payload);
        assertThat(plan.count()).isEqualTo(2);
        assertThat(plan.resources()).extracting(AnimeBackfillPreview.Resource::reason).containsExactly("已收录","处理中","将补集");
        assertThat(plan.resources().get(2).exception()).isTrue();
        assertThat(plan.resources().get(2).source()).isEqualTo("OTHER");
        ((com.fasterxml.jackson.databind.node.ObjectNode)response.path("choices").get(0)).put("group","C");
        when(ab.read(anyString())).thenReturn(response);
        assertThat(backfill.submit(65,id,true,payload.path("approved")).results().get(0).reason()).contains("已变化");
        verify(releases,never()).retryBackfill(any(),any(),any(),any(),any());
    }
}
