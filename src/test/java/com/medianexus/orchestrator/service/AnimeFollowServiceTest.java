package com.medianexus.orchestrator.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.config.AutoBangumiProperties;
import com.medianexus.orchestrator.integration.autobangumi.AutoBangumiClient;
import com.medianexus.orchestrator.model.User;
import com.medianexus.orchestrator.integration.tmdb.TmdbClient;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import com.medianexus.orchestrator.integration.guangya.TorrentFileTable;
import com.medianexus.orchestrator.integration.guangya.TorrentFileTable.Entry;
import com.medianexus.orchestrator.integration.pansou.PanSouMagnetIdentity;
import org.springframework.test.util.ReflectionTestUtils;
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

    @Test void reviewUsesExplicitSeasonGroupAndFeedDate() throws Exception {
        var rule=json.createObjectNode().put("season",2).put("official_title","野生的大魔王出现了！")
                .put("title_raw","Yasei no Last Boss ga Arawareta").put("group_name","Nix-Raws")
                .put("source","CR").put("dpi","1080p").put("subtitle","简繁内封")
                .put("rss_link","https://mikanani.me/RSS/Search?searchstr=野生");
        var client=mock(HttpClient.class);
        var response=mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(200);
        when(response.body()).thenReturn("""
            <rss><channel><item><title>[Nix-Raws] 野生的大魔王出现了！ / Yasei no Last Boss ga Arawareta S02E12 [CR WEB-DL 1080p AVC AAC][简繁内封]</title>
            <torrent><pubDate>2026-12-12T21:33:26.365582</pubDate></torrent></item></channel></rss>
            """.getBytes(StandardCharsets.UTF_8));
        when(client.send(any(),any())).thenReturn(response);
        ReflectionTestUtils.setField(service,"feedHttp",client);
        assertThat(service.episodeEvidence(rule)).containsEntry(12,java.time.LocalDate.of(2026,12,12));
        assertThat(service.episodeEvidence(rule.put("season",1))).isEmpty();
        var nyaaRule = rule.deepCopy().put("rss_link", "https://nyaa.si/?page=rss&q=Gecko+Da+Wang+Rao+Ming");
        assertThat(service.episodeEvidence(nyaaRule)).isEmpty();
    }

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

    @Test void analysisSeparatesSpyVersionsAndUsesLocalMikanDates() throws Exception {
        var item = analyze("桜都字幕组", "简繁内封", 0, """
                [桜都字幕组] 间谍过家家 第三季 / Spy x Family (2025) [01-03Fin][1080p][简繁内封]
                [桜都字幕组] 间谍过家家 第三季 / Spy x Family (2025) [01][1080p][简体内嵌]
                [桜都字幕组] 间谍过家家 第二季 / Spy x Family [01][1080p][简繁内封]
                [桜都字幕组] 间谍过家家 第三季 / Spy x Family [01][2160p][简繁内封]
                [桜都字幕组] 间谍过家家 第三季 / Spy x Family [SP][01][1080p][简繁内封]
                [桜都字幕组] 间谍过家家 第三季 / Spy x Family (2025) [01][1080p][简繁内封]
                [桜都字幕组] 间谍过家家 第三季 / Spy x Family (2025) [02][1080p][简繁内封]
                [桜都字幕组] 间谍过家家 第三季 / Spy x Family (2025) [03][1080p][简繁内封]
                [桜都字幕组] 间谍过家家 第三季 / Spy x Family (2025) [03v2][1080p][简繁内封]
                """);
        assertThat(item.recommended()).isTrue();
        assertThat(item.coverageCount()).isEqualTo(3);
        assertThat(item.samples()).extracting(AnimeFollowService.Sample::bytes)
                .containsExactly(540000000L, 540000000L, 540000000L);
        assertThat(item.estimatedMbps()).isEqualByComparingTo("3.00");
        assertThat(item.medianDelayDays()).isEqualTo(2);
    }

    @Test void analysisRequiresMappedFullSeasonAndExplicitSimplifiedEvidence() throws Exception {
        var item = analyze("绿茶字幕组", "简繁日内封", -37, """
                [绿茶字幕组] 间谍过家家 第3期/SPY×FAMILY Season 3 [38][WebRip][1080p][繁简日内封]
                [绿茶字幕组] 间谍过家家 第3期/SPY×FAMILY Season 3 [39][WebRip][1080p][繁日内嵌]
                [绿茶字幕组] 间谍过家家 第3期/SPY×FAMILY Season 3 [39][WebRip][1080p][中字内封]
                [绿茶字幕组] 间谍过家家 第3期/SPY×FAMILY Season 3 [40][WebRip][1080p][简日繁内封]
                [绿茶字幕组] 间谍过家家 第3期/SPY×FAMILY Season 3 [41][WebRip][1080p][简繁日内封]
                """);
        assertThat(item.recommended()).isFalse();
        assertThat(item.samples()).extracting(AnimeFollowService.Sample::episode).containsExactly(3, 1);
    }

    @Test void continuousNumbersApplyToAnalysisAndEarlySubscription() throws Exception {
        var item = analyze("云光字幕组", "简体双语", 0, """
                [云光字幕组] 间谍过家家第三季Spy x Family Season 3 [38][简体双语][1080p]
                [云光字幕组] 间谍过家家第三季Spy x Family Season 3 [39][简体双语][1080p]
                [云光字幕组] 间谍过家家第三季Spy x Family Season 3 [40][END][简体双语][1080p]
                """, true);
        assertThat(item.recommended()).isTrue();
        assertThat(item.samples()).extracting(AnimeFollowService.Sample::episode).containsExactly(3, 2, 1);
        assertThat(item.medianDelayDays()).isEqualTo(2);
    }

    @Test void mixedNumberingNeverShiftsLocalEpisodes() throws Exception {
        var item = analyze("绿茶字幕组", "简日内嵌", 0, """
                [绿茶字幕组] 间谍过家家 第3期/SPY×FAMILY Season 3 [01][WebRip][1080p][简日内嵌]
                [绿茶字幕组] 间谍过家家 第3期/SPY×FAMILY Season 3 [38][WebRip][1080p][简日内嵌]
                [绿茶字幕组] 间谍过家家 第3期/SPY×FAMILY Season 3 [39][WebRip][1080p][简日内嵌]
                [绿茶字幕组] 间谍过家家 第3期/SPY×FAMILY Season 3 [40][WebRip][1080p][简日内嵌]
                """);
        assertThat(item.coverageCount()).isEqualTo(1);
        assertThat(item.recommended()).isFalse();
    }

    private AnimeFollowService.AnalysisItem analyze(String group, String subtitle, int offset, String titles) throws Exception {
        return analyze(group, subtitle, offset, titles, false);
    }

    @SuppressWarnings("unchecked")
    private AnimeFollowService.AnalysisItem analyze(String group, String subtitle, int offset, String titles, boolean earlySubscribe) throws Exception {
        candidate();
        var rule = json.createObjectNode().put("official_title", "间谍过家家").put("title_raw", "Spy x Family")
                .put("season", 3).put("group_name", group).put("dpi", "1080p").put("subtitle", subtitle)
                .put("episode_offset", offset).put("rss_link", "https://mikanani.me/RSS/Bangumi?bangumiId=3754");
        var pack = rule.deepCopy().put("title_raw", "Spy x Family 01-13Fin")
                .put("rss_link", "https://mikanani.me/RSS/Bangumi?bangumiId=3754&subgroupid=203");
        when(ab.search("间谍过家家", "mikan")).thenReturn(List.of(rule, pack));
        var tmdb = mock(TmdbClient.class);
        when(tmdb.searchTv("间谍过家家", "zh-CN")).thenReturn(json.readTree("""
                [{"id":120089,"name":"间谍过家家"}]
                """));
        when(tmdb.getTvDetails(120089, "zh-CN")).thenReturn(json.readTree("""
                {"seasons":[{"season_number":0,"episode_count":2},{"season_number":1,"episode_count":25},
                {"season_number":2,"episode_count":12},{"season_number":3,"episode_count":3}]}
                """));
        when(tmdb.getTvSeasonDetails(120089, 3, "zh-CN")).thenReturn(json.readTree("""
                {"season_number":3,"episodes":[{"episode_number":1,"air_date":"2025-12-13"},
                {"episode_number":2,"air_date":"2025-12-20"},{"episode_number":3,"air_date":"2025-12-27","episode_type":"finale"}]}
                """));
        var follow = new AnimeFollowService(ab, config, auth, store, bindings, tmdb);
        var http = mock(HttpClient.class);
        ReflectionTestUtils.setField(follow, "feedHttp", http);
        HttpResponse<byte[]> response = mock(HttpResponse.class);
        when(http.send(any(), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<byte[]>>any())).thenReturn(response);
        when(response.statusCode()).thenReturn(200);
        var xml = new StringBuilder("<rss><channel>");
        for (String title : titles.lines().toList()) {
            boolean sample = title.contains("(2025)") && title.endsWith("[1080p][简繁内封]") && !title.contains("v2");
            String date = title.contains("v2") ? "2026-01-01" : (title.contains("[03]") || title.contains("[40]")) ? "2025-12-29"
                    : (title.contains("[02]") || title.contains("[39]")) ? "2025-12-22" : "2025-12-15";
            xml.append("<item><title>").append(title).append("</title><torrent><pubDate>")
                    .append(date).append("T12:15:11.352")
                    .append("</pubDate></torrent><enclosure length='").append(sample ? 540000000 : 200000000)
                    .append("'/></item>");
        }
        when(response.body()).thenReturn(xml.append("</channel></rss>").toString().getBytes(StandardCharsets.UTF_8));
        try {
            var refs = follow.search("间谍过家家", "mikan").items().stream()
                    .map(AnimeFollowService.Candidate::candidateRef).toList();
            if (earlySubscribe) {
                when(bindings.verify(any(),eq(1L))).thenReturn(new AutoBangumiBindingRegistry.Intent(
                        "http://ab", rule.path("rss_link").asText(), "Spy x Family", group, 3, 3, "", 0, -37,
                        "media", "间谍过家家", "Spy x Family", 120089, 1L));
                doThrow(new AutoBangumiClient.ApiFailure("TRANSPORT")).when(ab).subscribe(any(), eq("mikan"));
                assertThatThrownBy(() -> follow.subscribe(refs.get(0))).hasMessageContaining("待核实");
                verify(ab).subscribe(argThat(r -> r.path("episode_offset").asInt() == -37), eq("mikan"));
                verify(bindings).verify(argThat(r -> r.path("episode_offset").asInt() == -37), eq(1L));
                assertThat(rule.path("episode_offset").asInt()).isZero();
            }
            var items = follow.analysis(refs).items();
            assertThat(items).extracting(AnimeFollowService.AnalysisItem::candidateRef).containsExactly(refs.get(0));
            return items.get(0);
        } finally { follow.closeAnalysisReads(); }
    }

    @Test void languageSearchPreservesIdentityAndFormat() {
        var rule = json.createObjectNode().put("group_name","绿茶字幕组").put("subtitle","繁简日内封")
                .put("rss_link","https://mikanani.me/RSS/Search?searchstr=绿茶字幕组+SPY+FAMILY+第3期+繁简日内封+WebRip+1080p");
        String expanded = java.net.URLDecoder.decode(AnimeFollowService.languageQuery(rule), StandardCharsets.UTF_8);
        assertThat(expanded).contains("绿茶字幕组 SPY FAMILY 第3期 日 简 繁 内封 WebRip 1080p");
        rule.put("subtitle","繁日内嵌");
        assertThat(AnimeFollowService.languageQuery(rule)).isEqualTo(rule.path("rss_link").asText());
    }

    @Test void continuousPackIsBoundToCandidateOwnerHashAndSeason() throws Exception {
        String ref = candidate();
        var id = new PanSouMagnetIdentity("a".repeat(40));
        var table = new TorrentFileTable(id, "暗部", List.of(new Entry("暗部 [38].mkv", 300),
                new Entry("暗部 [39].mkv", 500)), 800);
        var pack = AnimeSeasonPack.verify(table, ref, 321, 3, 2, 37, 0, "1080p");
        @SuppressWarnings("unchecked")
        var cache = (com.google.common.cache.Cache<String, AnimeSeasonPack.Verified>)
                ReflectionTestUtils.getField(service, "verifiedPacks");
        cache.put(ref + ":" + id.btih(), new AnimeSeasonPack.Verified(pack, table, "暗部"));
        assertThat(service.requirePack(ref, id.btih(), 321, 3).table()).isSameAs(table);
        assertThatThrownBy(() -> service.requirePack(ref, id.btih(), 321, 2)).hasMessageContaining("不符");
        assertThatThrownBy(() -> service.requirePack(ref, "b".repeat(40), 321, 3)).hasMessageContaining("不符");
        var other = new User(); other.setId(2L); when(auth.requireAdminUser()).thenReturn(other);
        assertThatThrownBy(() -> service.requirePack(ref, id.btih(), 321, 3)).hasMessageContaining("不符");
    }

    @Test void packRequiresUniqueCompleteSeasonAndChecksResolution() {
        var id = new PanSouMagnetIdentity("a".repeat(40));
        var files = List.of(new Entry("Spy x Family S3 - 01 [2160p AV1].mkv", 300L),
                new Entry("Spy x Family S3 - 02 [2160p AV1].mkv", 500L), new Entry("poster.jpg", 20L));
        var table = new TorrentFileTable(id, "Spy", files, 820);
        var pack = AnimeSeasonPack.verify(table,"ref",1,3,2,37,0,"2160p");
        assertThat(pack.median()).isEqualTo(400L);
        assertThat(pack.firstEpisode()).isOne();
        assertThat(pack.continuous()).isFalse();
        assertThat(AnimeSeasonPack.verify(table,"ref",1,3,3,37,0,"2160p")).isNull();
        assertThat(AnimeSeasonPack.verify(table,"ref",1,2,2,37,0,"2160p")).isNull();
        assertThat(AnimeSeasonPack.verify(table,"ref",1,3,2,37,0,"1080p")).isNull();
        var absolute = new TorrentFileTable(id, "Spy", List.of(new Entry("Spy [38].mkv",300),
                new Entry("Spy [39].mkv",500)),800);
        assertThat(AnimeSeasonPack.verify(absolute,"ref",1,3,2,37,0,"1080p").continuous()).isTrue();
        assertThat(AnimeSeasonPack.verify(absolute,"ref",1,3,2,36,0,"1080p")).isNull();
        assertThat(AnimeSeasonPack.supported("https://other.invalid/Download/20251228/" + id.btih() + ".torrent")).isFalse();
    }
}
