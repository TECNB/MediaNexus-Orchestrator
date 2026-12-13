package com.medianexus.orchestrator.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.medianexus.orchestrator.config.AutoBangumiProperties;
import com.medianexus.orchestrator.integration.autobangumi.AutoBangumiClient;
import com.medianexus.orchestrator.model.User;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class AnimeFollowRuleStateTest {
    private final ObjectMapper json = new ObjectMapper();
    private final AuthService auth = mock(AuthService.class);
    private final AutoBangumiClient ab = mock(AutoBangumiClient.class);
    private final AutoBangumiBindingRegistry bindings = mock(AutoBangumiBindingRegistry.class);
    private final AnimeFollowRssChanges changes = mock(AnimeFollowRssChanges.class);
    private final AnimeFollowSubmissionStore submissions = mock(AnimeFollowSubmissionStore.class);
    private final AutoBangumiProperties config = new AutoBangumiProperties();
    private final AnimeFollowService follow = new AnimeFollowService(ab, config, auth, submissions, bindings);
    private final AnimeFollowRuleState states = new AnimeFollowRuleState(auth, ab, bindings, changes, follow, config, json);
    private final Map<Integer,ObjectNode> rules = new ConcurrentHashMap<>();
    private final Map<String,ObjectNode> operations = new ConcurrentHashMap<>();
    private final AtomicInteger writes = new AtomicInteger();

    @BeforeEach void setup() {
        User user = new User(); user.setId(7L); when(auth.requireAdminUser()).thenReturn(user);
        config.setDownloaderId("media");
        var feeds = json.createArrayNode();
        for (int id : new int[]{12,13,14}) {
            String url = "https://feed.invalid/" + id;
            int season = id == 14 ? 2 : 1;
            var rule = json.createObjectNode().put("id",id).put("season",season).put("rss_link",url)
                    .put("archived",true).put("deleted",false).put("downloader_id","media");
            rules.put(id,rule);
            feeds.addObject().put("id",id+10).put("url",url).put("enabled",true);
            when(bindings.inspectRule(id)).thenAnswer(i -> rules.get(id).deepCopy());
            var intent = new AutoBangumiBindingRegistry.Intent("http://ab",url,"Title","G"+id,season,season,"",0,0,
                    "media","Title","Title",123,7L);
            when(bindings.intentForRule(argThat(r -> r!=null && r.path("id").asInt()==id),eq(7L))).thenReturn(intent);
            when(bindings.matches(eq(intent),any())).thenReturn(true);
        }
        when(ab.rules()).thenAnswer(i -> json.valueToTree(rules.values()));
        when(ab.read("rss")).thenReturn(feeds);
        when(ab.rssOperation(anyString())).thenAnswer(i -> operations.get(i.getArgument(0,String.class)));
        when(ab.applyRuleState(anyInt(),any())).thenAnswer(i -> {
            int id = i.getArgument(0);
            ObjectNode payload = i.getArgument(1);
            writes.incrementAndGet();
            rules.get(id).put("archived",!payload.path("enabled").asBoolean()).put("deleted",!payload.path("enabled").asBoolean());
            String op = payload.path("operation_id").asText();
            var result = json.createObjectNode().put("status","APPLIED").put("rule_id",id).put("operation_id",op)
                    .put("rss_id",id+10).put("enabled",payload.path("enabled").asBoolean());
            operations.put(op,result);
            return result;
        });
    }

    @Test void concurrentResumesChooseOneSourcePerSeasonAndPauseFreesIt() throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        try {
            var a = pool.submit(() -> states.change(12,UUID.randomUUID(),true));
            var b = pool.submit(() -> states.change(13,UUID.randomUUID(),true));
            var first = a.get(3,TimeUnit.SECONDS);
            var second = b.get(3,TimeUnit.SECONDS);
            assertThat(java.util.List.of(first.status(),second.status())).containsExactlyInAnyOrder("CONFIRMED","CONFLICT");
            assertThat(first.ruleId()).isEqualTo(second.ruleId());
            assertThat(writes.get()).isOne();
            assertThat(states.change(14,UUID.randomUUID(),true).status()).isEqualTo("CONFIRMED");
            assertThat(states.change(first.ruleId(),UUID.randomUUID(),false).status()).isEqualTo("CONFIRMED");
            assertThat(states.change(first.ruleId()==12?13:12,UUID.randomUUID(),true).status()).isEqualTo("CONFIRMED");
        } finally { pool.shutdownNow(); }
    }

    @Test void timeoutUsesReadOnlyOperationLookupAndAuthorizationPrecedesAccess() {
        UUID id = UUID.randomUUID();
        doAnswer(i -> {
            var change = i.getArgument(0, AnimeFollowRssChanges.Change.class);
            when(changes.get(id.toString())).thenReturn(change);
            return null;
        }).when(changes).beginState(any(),any());
        doReturn(rules.get(12).deepCopy()).doThrow(new AutoBangumiClient.ApiFailure("TRANSPORT"))
                .doAnswer(i -> rules.get(12).deepCopy()).when(bindings).inspectRule(12);
        assertThat(states.change(12,id,true).status()).isEqualTo("UNKNOWN");
        assertThat(states.inspect(id).status()).isEqualTo("CONFIRMED");
        assertThat(writes.get()).isOne();
        clearInvocations(ab,changes);
        when(auth.requireAdminUser()).thenThrow(new IllegalStateException("admin required"));
        assertThatThrownBy(() -> states.change(12,UUID.randomUUID(),false)).hasMessage("admin required");
        assertThatThrownBy(() -> states.inspect(id)).hasMessage("admin required");
        verifyNoInteractions(ab,changes);
    }

    @Test void archivedButPollableRuleIsNotReportedAsPaused() {
        var before = rules.get(12).deepCopy().put("archived", false);
        doReturn(before, before.deepCopy().put("archived",true)).when(bindings).inspectRule(12);
        assertThat(states.change(12,UUID.randomUUID(),false).status()).isEqualTo("UNKNOWN");
    }
}
