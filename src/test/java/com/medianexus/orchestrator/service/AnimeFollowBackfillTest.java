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
    private final AnimeFollowBackfill backfill = new AnimeFollowBackfill(auth, bindings, inventory, tmdb, ab, releases, batches);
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
        assertThat(backfill.submit(65, id).message()).contains("库存待核实");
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
}
