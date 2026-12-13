package com.medianexus.orchestrator.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.config.AutoBangumiProperties;
import com.medianexus.orchestrator.integration.autobangumi.AutoBangumiClient;
import com.medianexus.orchestrator.model.User;
import java.util.List;
import org.junit.jupiter.api.Test;

class AnimeFollowServiceTest {
    private final ObjectMapper json = new ObjectMapper();
    private final AutoBangumiClient ab = mock(AutoBangumiClient.class);
    private final AuthService auth = mock(AuthService.class);
    private final UserActionQuotaService quota = mock(UserActionQuotaService.class);
    private final AnimeFollowSubmissionStore store = mock(AnimeFollowSubmissionStore.class);
    private final AutoBangumiProperties config = new AutoBangumiProperties();
    private final AutoBangumiBindingRegistry bindings = mock(AutoBangumiBindingRegistry.class);
    private final AnimeFollowService service = new AnimeFollowService(ab, config, auth, store, bindings);

    private String candidate() throws Exception {
        var user = new User(); user.setId(1L); when(auth.requireAdminUser()).thenReturn(user);
        config.setBaseUrl("http://ab"); config.setDownloaderId("media");
        when(ab.providers()).thenReturn(List.of("mikan"));
        when(ab.rules()).thenReturn(json.readTree("[]"));
        when(ab.search("暗部", "mikan")).thenReturn(List.of(json.readTree("""
                {"official_title":"暗部","title_raw":"Item","season":1,"group_name":"绿茶","dpi":"1080p",
                 "rss_link":"https://mikanani.me/RSS/Search?searchstr=Item","episode_type":"episode"}
                """)));
        when(ab.downloaderInstances()).thenReturn(json.readTree("{\"instances\":[{\"id\":\"media\",\"provider\":\"medianexus\"}]}"));
        when(bindings.verify(any(),eq(1L))).thenReturn(new AutoBangumiBindingRegistry.Intent(
                "http://ab", "https://mikanani.me/RSS/Search?searchstr=Item", "Item", "绿茶", 1, 1, "", 0, 0,
                "media", "暗部", "Original", 321, 1L));
        return service.search("暗部", "mikan").items().get(0).candidateRef();
    }
    @Test void searchIssuesOwnerBoundReferenceWithoutWrites() throws Exception {
        String ref = candidate();
        verify(ab, never()).subscribe(any(), any());
        var other = new User(); other.setId(2L); when(auth.requireAdminUser()).thenReturn(other);
        assertThatThrownBy(() -> service.subscribe(ref)).hasMessageContaining("失效");
        verifyNoInteractions(quota, store);
    }
    @Test void existingDisabledRuleIsNotReenabledOrResubmitted() throws Exception {
        String ref = candidate();
        when(ab.rules()).thenReturn(json.readTree("[{\"id\":109,\"official_title\":\"Other localized title\",\"title_raw\":\"Item\",\"group_name\":\"绿茶\",\"season\":1,\"deleted\":true}]"));
        assertThat(service.subscribe(ref).status()).isEqualTo("exists");
        verify(ab, never()).subscribe(any(), any()); verifyNoInteractions(quota, store);
    }
    @Test void lostResponseCannotBeAutomaticallyReplayed() throws Exception {
        String ref = candidate();
        doThrow(new AutoBangumiClient.ApiFailure("TRANSPORT")).when(ab).subscribe(any(), eq("mikan"));
        assertThatThrownBy(() -> service.subscribe(ref)).hasMessageContaining("待核实");
        assertThatThrownBy(() -> service.subscribe(ref)).hasMessageContaining("待核实");
        verify(ab, times(1)).subscribe(any(), any());
        verify(store, times(1)).reserve(any(), any(User.class));
    }
    @Test void lostSubscribeResponseReadsBackSavedRuleWithoutCreatingAnotherSubscription() throws Exception {
        String ref=candidate();
        var created=json.readTree("[{\"id\":110,\"title_raw\":\"Item\",\"group_name\":\"绿茶\",\"season\":1}]");
        when(ab.rules()).thenReturn(json.readTree("[]"),created);
        doThrow(new AutoBangumiClient.ApiFailure("TRANSPORT")).when(ab).subscribe(any(),any());
        assertThat(service.subscribe(ref).ruleId()).isEqualTo(110);
        verify(ab,times(1)).subscribe(any(),any());verify(store).accepted(any(),eq(110));
    }

    @Test void anotherGroupFindsEnabledSeasonBeforeSubmitting() throws Exception {
        String ref = candidate();
        var other = json.readTree("[{\"id\":20,\"official_title\":\"暗部\",\"title_raw\":\"Item\",\"group_name\":\"NEST\",\"season\":1}]");
        ((com.fasterxml.jackson.databind.node.ObjectNode) other.get(0)).put("rss_link","https://other.invalid/rss");
        when(ab.read("rss")).thenReturn(json.readTree("""
                [{"url":"https://other.invalid/rss","enabled":true}]
                """));
        when(ab.rules()).thenReturn(other);
        when(bindings.intentForRule(other.get(0),1L)).thenReturn(new AutoBangumiBindingRegistry.Intent(
                "http://ab", "https://other.invalid/rss", "Item", "NEST", 1, 1, "", 0, 0,
                "media", "暗部", "Original", 321, 1L));
        var conflict=service.subscribe(ref);
        assertThat(conflict.status()).isEqualTo("exists");
        assertThat(conflict.ruleId()).isEqualTo(20);
        verify(ab,never()).subscribe(any(),any());
        verifyNoInteractions(store);
    }

    @Test void migrationBlockPreventsNewSubscription() throws Exception {
        String ref = candidate(); config.setDownloaderId("migration-disabled");
        assertThatThrownBy(() -> service.subscribe(ref)).hasMessageContaining("未创建");
        verify(ab, never()).subscribe(any(), any()); verifyNoInteractions(quota, store);
    }
}
