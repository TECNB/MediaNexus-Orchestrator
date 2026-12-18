package com.medianexus.orchestrator.service;

import java.math.BigDecimal;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MediaVersionTest {
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"TV", "ANIME"})
    void seasonUsesMatchedDurationsAndOneLabel(String category) {
        var aliases = org.mockito.Mockito.mock(SeriesReleaseAliases.class);
        var planner = new ManualIngestPlanner(new MovieSeriesFileRenameService(), new ReleaseTitleTagParser(), null, aliases);
        var input = new ManualIngestPlanner.Input(category, 42, "Show", null, null, 1, "Show S01", null,
                TmdbTiming.decode(TmdbTiming.encode(Map.of(1, 600L, 2, 1200L))));
        var target = ReleaseTarget.of("Show", null, null, null, 1, null);
        org.mockito.Mockito.when(aliases.enrich(42, target)).thenReturn(new ReleaseTarget(target.titles(), null, 1, null, 2));
        org.mockito.Mockito.when(aliases.runtimes(42, 1)).thenReturn(Map.of(1, 99L, 2, 1200L));
        var files = List.of(new com.medianexus.orchestrator.integration.openlist.OpenListFileInfo(
                "Show.S01E01.1080p.mkv", 600000000L, false, "/stage", "a", 99L, 3840, 2160, null),
                new com.medianexus.orchestrator.integration.openlist.OpenListFileInfo(
                "Show.S01E02.1080p.mkv", 750000000L, false, "/stage", "b", 123L, 3840, 2160, null));
        String dir = "/TV/Show/Season 01";
        var decision = planner.plan("/stage", dir, files, input);
        assertTrue(decision.completeSeason(), decision.checks().toString());
        var entries = decision.plan().publication().entries();
        var version = planner.measure(input, entries, files);
        assertEquals("1080p 6.0Mbps", version.label(1));
        assertEquals("TMDB", version.parts().get(1).timing());
        assertNull(MediaVersion.measure(entries, files, Map.of(1, 600L)).rate());
        assertEquals(List.of("Show - S01E01 - 1080p 6.0Mbps.mkv", "Show - S01E02 - 1080p 6.0Mbps.mkv"),
                MediaVersion.name(entries, dir, 1, version.label(1)).stream().map(e -> e.targetName()).toList());
        var partial = new ManualIngestPlanner.Input(category, 42, "Show", null, null, 1, "Show S01",
                "SELECTED_SERIES; replacementVersion=add:" + "a".repeat(64) + "; reason=ok");
        assertNotEquals("PASS", planner.plan("/stage", dir, files.subList(0, 1), partial).verdict());
    }

    @Test void migrationUsesSeasonTotalAndRejectsContradictoryEpisodes() {
        var pointers = new ArrayList<ManualReplacement.Pointer>();
        var files = new ArrayList<com.medianexus.orchestrator.integration.openlist.OpenListFileInfo>();
        for (int n : List.of(1, 2)) {
            String name = "Show S01E0" + n + " 720p.mkv";
            pointers.add(new ManualReplacement.Pointer("item" + n, "/p" + n, "/media/" + name, n, null));
            files.add(new com.medianexus.orchestrator.integration.openlist.OpenListFileInfo(name,
                    111L, false, "/media", "id" + n, 99L, 3840, 2160, null));
        }
        var sizes = Map.of(files.get(0).name(), 900000000L, files.get(1).name(), 900000000L);
        var seconds = Map.of(1, 600L, 2, 1200L);
        var stock = VersionInventory.read("season", "/TV/Show/Season 01", 1, pointers, files, sizes, seconds);
        assertEquals(1, stock.versions().size());
        assertEquals("720p 8.0Mbps", stock.versions().get(0).label());
        assertTrue(stock.migrations().values().stream().allMatch(n -> n.endsWith(" - 720p 8.0Mbps.mkv")));
        assertThrows(ManualReplacement.Conflict.class, () -> stock.require("add:" + "a".repeat(64)));
        assertThrows(ManualReplacement.Conflict.class, () -> VersionInventory.read("season", "/TV/Show/Season 01", 2, pointers, files, sizes, seconds));
        pointers.add(pointers.get(0));
        assertThrows(ManualReplacement.Conflict.class, () -> VersionInventory.read("season", "/TV/Show/Season 01", 1, pointers, files, sizes, seconds));
    }

    @Test void sharedSubtitleKeepsLanguageAndFlagsAndVideoGetsLabel() {
        var entries = List.of(new com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.Entry(
                1, "/stage/file.mkv", "Old.mkv", 123, null, "VIDEO", ""),
                new com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.Entry(
                2, "/stage/file.zh.forced.srt", "Old.zh.forced.srt", 23, null, "SUBTITLE", ""));
        var renamed = MediaVersion.name(entries, "/Movies/Legacy (2025)", null, "720p 3.2Mbps");
        assertEquals("Legacy (2025) - 720p 3.2Mbps.mkv", renamed.get(0).targetName());
        assertEquals("Legacy (2025).zh.forced.srt", renamed.get(1).targetName());
    }

    @Test void sameCd2PathStampAndBytesDoNotProveSameContent() {
        var old = new MediaVersion.Part(1, "a.mkv", "cd2:path", null, 123, 10L, "FILE");
        var incoming = new MediaVersion.Part(1, "/stage/a.mkv", "cd2:path", null, 123, 10L, "FILE");
        var stock = List.of(new MediaVersion.Stock("prior", "720p", null, List.of(old)));
        assertEquals("新增", new MediaVersion("id", List.of(incoming), "1080p", null, "").choose(stock, null).action());
    }

    @Test void matchingHashRequiresAllEpisodesAndEqualBytes() {
        var part = new MediaVersion.Part(1, "a", "new", "a".repeat(40), 123, 10L, "FILE");
        var old = new MediaVersion.Part(1, "b", "old", "a".repeat(40), 123, 10L, "FILE");
        var stock = List.of(new MediaVersion.Stock("prior", "720p", null, List.of(old)));
        assertEquals("复用", new MediaVersion("id", List.of(part), "1080p", null, "").choose(stock, null).action());
        var extra = new MediaVersion.Part(2, "c", "c", null, 123, 20L, "FILE");
        assertEquals("新增", new MediaVersion("id", List.of(part, extra), "1080p", null, "").choose(stock, null).action());
    }

    @Test void versionWriteRejectsMissingIncomingIdentityEvenWhenSizeMatches() {
        var plan = com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.publish("/stage", "/movie",
                List.of(new com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.Entry(
                        1, "/stage/a.mkv", "a.mkv", 123, null, "VIDEO", "")));
        var previous = new MediaVersion.Part(null, "a.mkv", "old", null, 123, null, "UNKNOWN");
        var old = new ManualReplacement.Existing("movie", "/movie", "/backup", "namespace",
                Map.of("a.mkv", 123L), List.of(), List.of());
        var stock = new VersionInventory("rev", List.of(new MediaVersion.Stock("old", "720p", null,
                List.of(previous))), Map.of());
        var unknown = new MediaVersion.Part(null, "/stage/a.mkv", null, null, 123, null, "UNKNOWN");
        var incoming = new MediaVersion("new", List.of(unknown), "1080p", null, "");
        var refusal = assertThrows(ManualReplacement.Conflict.class,
                () -> VersionPublication.plan(old, stock, "replace:rev:old", incoming, plan));
        assertTrue(refusal.getMessage().contains("身份不明"));
    }

    @Test void samePathAndSizeCannotAuthorizeRetryAfterFileIdentityChanges() {
        var part = new MediaVersion.Part(null, "old.mkv", "prior", null, 123, 12L, "FILE");
        var publication = new VersionPublication(null, null, Map.of(), Set.of("old.mkv"), Map.of(), List.of(part));
        var current = new com.medianexus.orchestrator.integration.openlist.OpenListFileInfo(
                "old.mkv", 123L, false, "/movie", "different");
        assertThrows(ManualReplacement.Conflict.class, () -> publication.requireIdentities(List.of(current), true, null, null));
    }

    MediaVersion version(String rate) {
        return new MediaVersion("new", List.of(), "1080p", rate == null ? null : new BigDecimal(rate), "");
    }
    @Test void movieUsesOnlyCd2AndPersistedTmdbTiming() {
        String name = "Arrival.2160p.HDR10.mkv";
        var files = List.of(new com.medianexus.orchestrator.integration.openlist.OpenListFileInfo(
                name, 9L, false, "/stage", "id", 1L, 640, 360, null));
        var entries = List.of(new com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.Entry(
                1, "/stage/" + name, null, 600000000L, null, "VIDEO", ""));
        var seconds = TmdbTiming.decode(TmdbTiming.encode(Map.of(0, 600L)));
        assertEquals("2160p 8.0Mbps HDR10", MediaVersion.measure(entries, files, seconds).label(1));
        assertEquals("2160p HDR10", MediaVersion.measure(entries, files, Map.of()).label(1));
        var pointer = new ManualReplacement.Pointer("movie", "/p", "/media/" + name, null, null);
        var old = VersionInventory.read("movie", "/Movies/Arrival", null, List.of(pointer), files,
                Map.of(name, 600000000L), seconds);
        assertEquals("2160p 8.0Mbps HDR10", old.versions().get(0).label());
    }

    @Test void precisionAndTargetAreIndependent() {
        var old = new MediaVersion.Stock("old", "1080p 25.1Mbps", new BigDecimal("25.123"), List.of());
        var other = new MediaVersion.Stock("other", "2160p 30.0Mbps", new BigDecimal("30"), List.of());
        var stocks = List.of(old, other);
        assertEquals("1080p 25.11Mbps", version("25.11").choose(stocks, null).label());
        assertEquals("1080p 25.12Mbps", version("25.12").choose(List.of(
                new MediaVersion.Stock("a", old.label(), new BigDecimal("25.11"), List.of())), null).label());
        assertEquals("old", version("25.123").choose(stocks, null).target());
        assertThrows(ManualReplacement.Conflict.class, () -> version("25.123").choose(stocks, "other"));
        assertThrows(ManualReplacement.Conflict.class, () -> version(null).choose(List.of(
                new MediaVersion.Stock("a", "1080p", null, List.of())), null));
        assertThrows(ManualReplacement.Conflict.class, () -> version("25.123").choose(List.of(old, old), null));
    }
}
