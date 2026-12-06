package com.medianexus.orchestrator.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.config.AutoBangumiProperties;
import com.medianexus.orchestrator.integration.autobangumi.AutoBangumiClient;
import com.medianexus.orchestrator.integration.tmdb.TmdbClient;
import java.sql.ResultSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.web.server.ResponseStatusException;

class AutoBangumiBindingRegistryTest {
    private final ObjectMapper json = new ObjectMapper();
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final AutoBangumiClient ab = mock(AutoBangumiClient.class);
    private final TmdbClient tmdb = mock(TmdbClient.class);
    private final AutoBangumiProperties config = new AutoBangumiProperties();
    private final AutoBangumiBindingRegistry registry = new AutoBangumiBindingRegistry(jdbc, json, ab, config, tmdb);
    private com.fasterxml.jackson.databind.node.ObjectNode rule;
    private final AtomicReference<String> stored = new AtomicReference<>();
    private final AtomicReference<Integer> claimed = new AtomicReference<>();
    @BeforeEach @SuppressWarnings("unchecked") void setup() throws Exception {
        config.setBaseUrl("http://ab:7892"); config.setDownloaderId("medianexus-handoff");
        registry.run(null);
        rule = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree("""
          {"id":109,"official_title":"某暗部的少女共栖","title_raw":"Item","group_name":"Group","season":1,
           "season_raw":"","episode_offset":0,"season_offset":0,"episode_type":"episode","rss_link":"https://example.org/rss", "year":"2025",
           "downloader_id":"medianexus-handoff"}
          """);
        when(ab.read("bangumi/get/109")).thenReturn(rule);
        when(ab.read("plugins/medianexus-bridge/legacy")).thenReturn(json.readTree("[]"));
        when(tmdb.searchChartTitles("某暗部的少女共栖", "SERIES")).thenReturn(json.readTree("""
          [{"id":42,"name":"某暗部的少女共栖","original_name":"Original","first_air_date":"2025-10-01"}]
          """));
        when(tmdb.getTvDetails(42, "zh-CN")).thenReturn(json.readTree("""
          {"id":42,"name":"某暗部的少女共栖","original_name":"Original","first_air_date":"2025-10-01",
           "seasons":[{"id":100,"season_number":1}]}
          """));
        when(tmdb.getTvSeasonDetails(42, 1, "zh-CN")).thenReturn(json.readTree("{\"id\":100,\"season_number\":1}"));
        when(jdbc.update(startsWith("INSERT"), anyString(), anyString())).thenAnswer(call -> { stored.set(call.getArgument(2)); return 1; });
        when(jdbc.update(startsWith("UPDATE"), anyInt(), anyString(), anyInt())).thenAnswer(call -> { if (claimed.get() == null) claimed.set(call.getArgument(1)); return 1; });
        when(jdbc.query(anyString(), any(RowMapper.class), anyString())).thenAnswer(call -> {
            if (stored.get() == null) return List.of();
            ResultSet rs = mock(ResultSet.class);
            when(rs.getObject("rule_id", Integer.class)).thenReturn(claimed.get());
            when(rs.getString("intent_json")).thenReturn(stored.get());
            return List.of(((RowMapper<?>)call.getArgument(1)).mapRow(rs, 0));
        });
    }
    @Test void intentExistsBeforeRuleIdAndFirstHookClaimsOnlyExactTrustedRule() {
        var intent = registry.verify(rule, 7L); registry.register(intent);
        assertThat(claimed.get()).isNull();
        var bound = registry.resolve("oracle-ab", "109");
        assertThat(bound.tmdbId()).isEqualTo(42); assertThat(bound.userId()).isEqualTo(7L);
        assertThat(claimed.get()).isEqualTo(109);
        rule.put("group_name", "Changed");
        assertThatThrownBy(() -> registry.resolve("oracle-ab", "109")).hasMessageContaining("differs");
    }
    @Test void existingRuleWithoutDownloaderCanBindButCannotCaptureUntilParentSetsExpectedDownloader() {
        rule.remove("downloader_id");
        assertThat(registry.bindExisting(109, 7L).tmdbId()).isEqualTo(42);
        assertThatThrownBy(() -> registry.resolve("oracle-ab", "109")).hasMessageContaining("differs");
        rule.put("downloader_id", "medianexus-handoff");
        assertThat(registry.resolve("oracle-ab", "109").ruleId()).isEqualTo("109");
        verify(ab, never()).subscribe(any(), any());
    }
    @Test void unboundArchivedWrongIdentityAndWrongInstanceFailClosed() {
        assertThatThrownBy(() -> registry.resolve("oracle-ab", "109")).hasMessageContaining("no server binding");
        assertThatThrownBy(() -> registry.resolve("other", "109")).isInstanceOf(ResponseStatusException.class);
        rule.put("archived", true);
        assertThatThrownBy(() -> registry.bindExisting(109, 7L)).hasMessageContaining("归档");
        rule.put("archived", false); rule.put("id", 110);
        assertThatThrownBy(() -> registry.bindExisting(109, 7L)).hasMessageContaining("身份不一致");
        assertThat(stored.get()).isNull();
    }
    @Test void legacyTmdbIdentityCanBindWhileArchivedWithoutEnablingOrDownloading() throws Exception {
        rule.put("deleted", true).put("archived", true).put("needs_review", true);
        when(ab.read("plugins/medianexus-bridge/legacy")).thenReturn(json.readTree("""
                [{"rule_id":109,"tmdb_id":42,"title":"某暗部的少女共栖","original_title":"Original","season":1}]
                """));
        assertThat(registry.bindExisting(109, 7L).tmdbId()).isEqualTo(42);
        assertThat(rule.path("archived").asBoolean()).isTrue();
        assertThatThrownBy(() -> registry.resolve("oracle-ab", "109")).hasMessageContaining("归档");
        verify(ab, never()).subscribe(any(), any());
    }

    @Test void sourceSelectedSeasonDoesNotRequireCatalogSeasonDetails() {
        rule.put("season",2);
        clearInvocations(tmdb);
        var intent=registry.verify(rule,7L);
        assertThat(intent.season()).isEqualTo(2);
        verify(tmdb,never()).getTvSeasonDetails(anyInt(),anyInt(),anyString());
    }

    @Test void migratedIdentityPreservesOriginalTitleAndCustomSeasonWithoutCatalogRevalidation() throws Exception {
        rule.put("season",3).put("archived",true);
        when(ab.read("plugins/medianexus-bridge/legacy")).thenReturn(json.readTree("""
                [{"rule_id":109,"tmdb_id":42,"title":"原目录作品名","original_title":"Original","season":3}]
                """));
        clearInvocations(tmdb);
        var binding=registry.bindExisting(109,7L);
        assertThat(binding.title()).isEqualTo("原目录作品名");
        assertThat(binding.season()).isEqualTo(3);
        verifyNoInteractions(tmdb);
    }

    @Test void pendingRssIntentBridgesAbCommitBeforeLocalBindingFinalization() {
        var old = registry.verify(rule, 7L); registry.register(old);
        rule.put("rss_link", "https://new.invalid/rss");
        var next = new AutoBangumiBindingRegistry.Intent(old.origin(), "https://new.invalid/rss", old.rawTitle(),
                old.groupName(), old.season(), old.sourceSeason(), old.rawSeason(), old.seasonOffset(),
                old.episodeOffset(), old.downloaderId(), old.title(), old.originalTitle(), old.tmdbId(), old.owner());
        var pending = mock(AnimeFollowRssChanges.class);
        org.springframework.test.util.ReflectionTestUtils.setField(registry, "rssChanges", pending);
        when(pending.pending(109)).thenReturn(new AnimeFollowRssChanges.Change("op", 109, 7L,
                json.createObjectNode(), old, next, "SENDING"));
        assertThat(registry.resolve("oracle-ab", "109").tmdbId()).isEqualTo(42);
        assertThat(claimed.get()).isNull();
        rule.put("episode_offset", 1);
        assertThatThrownBy(() -> registry.resolve("oracle-ab", "109")).hasMessageContaining("differs");
    }

    @Test void ambiguousYearMismatchAndWrongSeasonCannotChooseTarget() throws Exception {
        when(tmdb.searchChartTitles(anyString(), eq("SERIES"))).thenReturn(json.readTree("""
          [{"id":42,"name":"某暗部的少女共栖","first_air_date":"2025-01-01"},
           {"id":43,"name":"某暗部的少女共栖","first_air_date":"2025-02-02"}]
          """));
        assertThatThrownBy(() -> registry.verify(rule, 7L)).hasMessageContaining("唯一");
        rule.put("year", "2024");
        assertThatThrownBy(() -> registry.verify(rule, 7L)).hasMessageContaining("唯一");
        assertThat(stored.get()).isNull();
    }
}
