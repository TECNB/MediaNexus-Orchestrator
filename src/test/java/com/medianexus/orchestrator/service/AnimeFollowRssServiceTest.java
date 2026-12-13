package com.medianexus.orchestrator.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.medianexus.orchestrator.integration.autobangumi.AutoBangumiClient;
import com.medianexus.orchestrator.model.User;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class AnimeFollowRssServiceTest {
    private final ObjectMapper json = new ObjectMapper();
    private final AuthService auth = mock(AuthService.class);
    private final AutoBangumiClient ab = mock(AutoBangumiClient.class);
    private final AnimeFollowService follow = mock(AnimeFollowService.class);
    private final AutoBangumiBindingRegistry bindings = mock(AutoBangumiBindingRegistry.class);
    private final AnimeFollowRssChanges changes = mock(AnimeFollowRssChanges.class);
    private final AnimeFollowBackfill backfill = mock(AnimeFollowBackfill.class);
    private final AnimeFollowRssService service = new AnimeFollowRssService(auth, ab, follow, bindings, changes, json, mock(AnimeBackfillPreview.class), backfill);
    private final AutoBangumiBindingRegistry.Intent oldIntent = intent("https://old.invalid/feed");
    private ObjectNode rule;

    private AutoBangumiBindingRegistry.Intent intent(String url) {
        return new AutoBangumiBindingRegistry.Intent("http://ab", url, "Raw", "Group", 3, 3, "", 0, -24,
                "medianexus-handoff", "作品", "Original", 123, 7L);
    }
    @BeforeEach void setup() throws Exception {
        var user = new User(); user.setId(7L); when(auth.requireAdminUser()).thenReturn(user);
        rule = (ObjectNode) json.readTree("""
            {"id":32,"official_title":"作品","season":3,"episode_offset":-24,
             "rss_link":"https://old.invalid/feed","title_raw":"Raw","group_name":"Group",
             "deleted":true,"archived":true,"enabled":false}
            """);
        ObjectNode candidate = rule.deepCopy().put("rss_link","https://new.invalid/feed").put("deleted",false).put("archived",false);
        when(ab.providers()).thenReturn(java.util.List.of("mikan"));
        when(ab.search("作品","mikan")).thenReturn(java.util.List.of(candidate));
        when(bindings.verify(candidate,7L)).thenReturn(intent("https://new.invalid/feed"));
        when(bindings.inspectRule(32)).thenReturn(rule);
        when(bindings.intentForRule(rule, 7L)).thenReturn(oldIntent);
        when(ab.read("rss")).thenReturn(json.readTree("[{\"id\":9,\"url\":\"https://old.invalid/feed\",\"parser\":\"mikan\",\"enabled\":false}]"));
    }
    private AnimeFollowRssChanges.Change preview() {
        var result = service.preview(32, new AnimeFollowRssService.Selection(null, "https://new.invalid/feed", "mikan"));
        var capture = ArgumentCaptor.forClass(AnimeFollowRssChanges.Change.class);
        verify(changes).reserve(capture.capture());
        var change = capture.getValue();
        assertThat(change.operationId()).isEqualTo(result.operationId());
        when(changes.get(change.operationId())).thenReturn(change);
        return change;
    }
    private ObjectNode applied(AnimeFollowRssChanges.Change change) throws Exception {
        var result = json.createObjectNode().put("status", "APPLIED").put("operation_id", change.operationId())
                .put("rule_id", 32).put("rss_id", 9);
        when(bindings.matches(change.newIntent(), rule)).thenReturn(true);
        when(ab.read("rss")).thenReturn(json.readTree("[{\"id\":9,\"url\":\"https://new.invalid/feed\",\"parser\":\"mikan\"}]"));
        return result;
    }
    @Test void previewOnlyStoresPlanAndPreservesIdentityOffsetsAndDisabledState() {
        var change = preview();
        assertThat(change.newIntent()).isEqualTo(intent("https://new.invalid/feed"));
        assertThat(change.payload().path("expected").path("rule")).isEqualTo(rule);
        verify(ab, never()).applyRssChange(anyInt(), any());
        verify(ab, never()).subscribe(any(), any());
        verify(bindings, never()).recordRuleIntent(anyInt(), any());
        verify(changes, never()).sending(any());
    }
    @Test void confirmedSaveReadsBackAndRepeatConfirmationDoesNotWrite() throws Exception {
        var change = preview(); var result = applied(change);
        when(ab.applyRssChange(32, change.payload())).thenReturn(result);
        assertThat(service.confirm(change.operationId()).status()).isEqualTo("CONFIRMED");
        var order = inOrder(changes, bindings, ab);
        order.verify(ab).rssOperation(change.operationId());
        order.verify(bindings).recordRuleIntent(32, oldIntent);
        order.verify(changes).sending(change.operationId());
        order.verify(ab).applyRssChange(32, change.payload());
        order.verify(bindings).finishRssChange(change);
        order.verify(changes).confirmed(change.operationId());
        when(changes.get(change.operationId())).thenReturn(new AnimeFollowRssChanges.Change(change.operationId(), 32, 7,
                change.payload(), change.oldIntent(), change.newIntent(), "CONFIRMED"));
        service.confirm(change.operationId());
        verify(ab, times(1)).applyRssChange(anyInt(), any());
    }
    @Test void lostResponseReusesOperationAndDoesNotResubmitAppliedWrite() throws Exception {
        var change = preview(); var result = applied(change);
        when(ab.applyRssChange(32, change.payload())).thenThrow(new AutoBangumiClient.ApiFailure("TRANSPORT"));
        assertThatThrownBy(() -> service.confirm(change.operationId())).hasMessageContaining("正在核实换源结果");
        verify(changes, never()).cancelled(any());
        when(ab.rssOperation(change.operationId())).thenReturn(result);
        assertThat(service.confirm(change.operationId()).status()).isEqualTo("CONFIRMED");
        verify(ab, times(1)).applyRssChange(anyInt(), any());
    }
    @Test void staleSnapshotCancelsOnlyTheOriginalOperation() {
        var change = preview();
        when(ab.applyRssChange(32, change.payload())).thenThrow(new AutoBangumiClient.ApiFailure("HTTP_409"));
        assertThat(service.confirm(change.operationId()).status()).isEqualTo("CANCELLED");
        verify(changes).cancelled(change.operationId()); verify(bindings, never()).finishRssChange(any());
    }
    @Test void occupiedLocalRssRejectsBeforeAbWrite() {
        var change = preview();
        doThrow(new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST,"occupied RSS"))
                .when(bindings).requireRssAvailable(oldIntent,change.newIntent(),32);
        assertThat(service.confirm(change.operationId()).status()).isEqualTo("CANCELLED");
        verify(ab,never()).applyRssChange(anyInt(),any());
    }

    @Test void realMigratedTitlesRetainSingleSeasonEpisodeAcrossDualNumbersAndTitleFractions() {
        var properties = new com.medianexus.orchestrator.config.OpenListProperties();
        properties.setAnimeRenameTemplate("{title} S{seasonFormat}E{episodeFormat}");
        properties.setAnimeExcludePatterns("特别篇,\\d-\\d,总集");
        var episodes = new AnimeEpisodeRenameService(properties);
        assertThat(episodes.regularEpisode("[ToonsHub] 乱马1/2 / Ranma 1-2 (2024) Season 3 - 10 [1080P]")).contains(10);
        assertThat(episodes.regularEpisode("[LoliHouse] Slime 4th Season - 24(96) [1080p]")).contains(24);
        assertThat(episodes.regularEpisode("[三明治摆烂组] 倪亚 / Nia Liston - 08 - [1080P]")).contains(8);
        assertThat(episodes.renameRegularEpisode("[ToonsHub] Ranma 1-2 (2024) Season 3 - 10 [1080P].mkv","乱马½",3,0))
                .get().extracting(AnimeEpisodeRenameService.RenameResult::episodeNumber).isEqualTo(10);
        assertThat(episodes.renameRegularEpisode("[LoliHouse] Slime - 24(96) [1080p].mkv","史莱姆",4,0))
                .get().extracting(AnimeEpisodeRenameService.RenameResult::episodeNumber).isEqualTo(24);
    }

    @Test void ownerAuthorizationCandidateAndUrlValidationRejectBeforeWrites() {
        var change = preview(); var other = new User(); other.setId(8L); when(auth.requireAdminUser()).thenReturn(other);
        assertThatThrownBy(() -> service.confirm(change.operationId())).hasMessageContaining("不存在");
        when(auth.requireAdminUser()).thenThrow(new IllegalStateException("admin required"));
        assertThatThrownBy(() -> service.confirm(UUID.randomUUID().toString())).hasMessageContaining("admin required");
        for (String url : new String[]{"file:///etc/passwd", "https://u:p@host/rss", "https://host/rss#fragment", "https://host:99999/rss"})
            assertThatThrownBy(() -> AnimeFollowRssService.validateUrl(url)).hasMessageContaining("RSS 地址");
        verify(ab, never()).applyRssChange(anyInt(), any());
    }

    @Test void unidentifiedManualSourceCannotBeApplied() {
        assertThatThrownBy(() -> service.preview(32,new AnimeFollowRssService.Selection(null,"https://unverified.invalid/private","mikan")))
                .hasMessageContaining("核实");
        verify(changes,never()).reserve(any());
    }

    @Test void lookupFailureBeforeSendLeavesPreviewRetryable() throws Exception {
        var change = preview();
        when(ab.rssOperation(change.operationId())).thenThrow(new AutoBangumiClient.ApiFailure("TRANSPORT")).thenReturn(null);
        assertThatThrownBy(() -> service.confirm(change.operationId())).hasMessageContaining("正在核实换源结果");
        verify(changes, never()).sending(any());
        var result = applied(change);
        when(ab.applyRssChange(32, change.payload())).thenReturn(result);
        assertThat(service.confirm(change.operationId()).status()).isEqualTo("CONFIRMED");
        verify(ab).applyRssChange(32, change.payload());
    }

    @Test void pendingWriteWithoutAnUpstreamReceiptIsNotReplayed() {
        var change = preview();
        when(changes.get(change.operationId())).thenReturn(new AnimeFollowRssChanges.Change(change.operationId(), 32, 7,
                change.payload(), change.oldIntent(), change.newIntent(), "SENDING"));
        assertThatThrownBy(() -> service.confirm(change.operationId())).hasMessageContaining("未重放");
        verify(ab,never()).applyRssChange(anyInt(),any());
    }

    @Test void saveAndFillWaitsForConfirmedSourceAndReusesOriginalId() throws Exception {
        var change = preview();
        var approved = ((ObjectNode)change.payload()).putObject("approved");
        approved.putObject("1").put("group","B");
        var id = UUID.fromString(change.operationId());
        var result = applied(change);
        when(ab.applyRssChange(32, change.payload())).thenReturn(result);
        when(backfill.submit(32,id,false,approved)).thenReturn(new AnimeFollowBackfill.Batch(id,true,"完成",java.util.List.of()));
        assertThat(service.saveAndFill(change.operationId(),false).batch().operationId()).isEqualTo(id);
        var order = inOrder(changes,backfill);
        order.verify(changes).confirmed(change.operationId());
        order.verify(backfill).submit(32,id,false,approved);
    }
}
