package com.medianexus.orchestrator.integration.smartstrm;

import java.nio.file.*;
import static org.mockito.Mockito.*;
import com.medianexus.orchestrator.integration.emby.EmbyClient;
import com.medianexus.orchestrator.integration.emby.SubtitleContent;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class SubtitleLinkServiceTest {
    @TempDir Path root;
    List<Path> links() throws Exception {
        try (var list = Files.list(root)) { return list.filter(Files::isSymbolicLink).toList(); }
    }
    @Test void sameNumberInOtherShowSeasonOrEpisodeDoesNotReceiveLinks() throws Exception {
        for (String base : List.of("Show - S01E01", "Other - S01E01", "Show - S01E02", "Show - S02E01"))
            for (String label : List.of("720p", "1080p"))
                Files.writeString(root.resolve(base + " - " + label + ".strm"), base);
        var sub = Files.writeString(root.resolve("Show - S01E01.zh.srt"), "one");
        var paths = List.of(sub.toString());
        SubtitleLinkService.reconcile(root, paths);
        assertEquals(2, links().size());
        for (var link : links()) assertTrue(link.getFileName().toString().startsWith("Show - S01E01 - "));
        Path link = links().get(0);
        Files.delete(link);
        Files.createSymbolicLink(link, Path.of("../outside.srt"));
        assertThrows(IllegalStateException.class, () -> SubtitleLinkService.reconcile(root, paths));
        assertEquals(2, links().size());
    }

    @Test void legacyReleaseTagsPreserveBothOriginalsPerEpisode() throws Exception {
        String base = "Show - S01E01";
        var a = Files.writeString(root.resolve(base + " - 1080p 3.0Mbps.strm"), "a");
        var b = Files.writeString(root.resolve(base + " - 2160p 13.5Mbps HDR.strm"), "b");
        var one = Files.writeString(root.resolve(base + " 1080p x264.zh.srt"), "one");
        var two = Files.writeString(root.resolve(base + " 2160p WEB-DL H.265 HDR.zh.srt"), "two");
        Files.writeString(root.resolve("Show - S01E02 1080p x264.zh.srt"), "other");
        SubtitleLinkService.reconcile(root, List.of(a.toString()));
        SubtitleLinkService.reconcile(root, List.of(b.toString()));
        assertEquals(4, links().size());
        for (var pointer : List.of(a, b)) {
            var tracks = SubtitleLinkService.expected(pointer);
            assertEquals(List.of(one, two), tracks.stream().map(SubtitleLinkService.Expected::original).toList());
            for (var track : tracks) assertTrue(Files.isSameFile(track.original(), track.track()));
        }
    }

    @Test void sameLegacyBodyAndLanguageShareOneTrackWithoutDeletingOriginals() throws Exception {
        var pointer = Files.writeString(root.resolve("Show - S01E01 - 1080p.strm"), "a");
        var one = Files.writeString(root.resolve("Show - S01E01 1080p x264.zh-CN.srt"), "same");
        var two = Files.writeString(root.resolve("Show - S01E01 2160p WEB-DL H.265 HDR.zh-CN.srt"), "same");
        SubtitleLinkService.restoreLinks(root, pointer);
        assertEquals(1, links().size());
        assertEquals("same", Files.readString(one));
        assertEquals("same", Files.readString(two));
    }

    @Test void revisionsRebuildAndRemoval() throws Exception {
        var first = Files.writeString(root.resolve("Legacy (2025) - 360p 1.1Mbps.strm"), "a");
        var second = Files.writeString(root.resolve("Legacy (2025) - 1080p 2.2Mbps.strm"), "b");
        var paths = List.of(first.toString(), second.toString());
        SubtitleLinkService.reconcile(root, paths);
        assertTrue(links().isEmpty());
        var body = Files.writeString(root.resolve("Legacy (2025).zh.forced.srt"), "one");
        SubtitleLinkService.reconcile(root, paths);
        var old = links();
        assertEquals(2, old.size());
        for (var link : old) assertEquals(body.getFileName(), Files.readSymbolicLink(link));
        Files.writeString(body, "two");
        SubtitleLinkService.reconcile(root, paths);
        assertTrue(Collections.disjoint(old, links()));
        for (var link : links()) { assertEquals("two", Files.readString(link)); Files.delete(link); }
        SubtitleLinkService.reconcile(root, paths);
        assertEquals(2, links().size());
        Files.delete(first);
        SubtitleLinkService.reconcile(root, paths);
        assertEquals(1, links().size());
        Files.delete(second);
        SubtitleLinkService.reconcile(root, paths);
        assertTrue(links().isEmpty());
        assertTrue(Files.exists(body));
    }

    @Test void originalAndLinkedTracksRequireCurrentBody() throws Exception {
        Path a = Files.writeString(root.resolve("Film - 720p.strm"), "a");
        Path b = Files.writeString(root.resolve("Film - 1080p.strm"), "b");
        Path original = Files.writeString(root.resolve("Film - 720p.zh.srt"), "one");
        var paths = List.of(a.toString(), b.toString());
        assertEquals(Set.of(a, b), SubtitleLinkService.reconcile(root, paths));
        var client = mock(EmbyClient.class, CALLS_REAL_METHODS);
        var served = new java.util.concurrent.atomic.AtomicReference<>("one");
        doAnswer(call -> call.<SubtitleContent>getArgument(4).matches(served.get().getBytes()))
                .when(client).matchesTrack(anyString(), anyString(), anyInt(), anyString(), any());
        for (var pointer : List.of(a, b)) {
            var source = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode()
                    .put("Id", pointer.toString()).put("Path", pointer.toString());
            var tracks = source.putArray("MediaStreams");
            assertThrows(java.io.IOException.class, () -> client.verifyLinkedSubtitles("film", source, pointer));
            var track = SubtitleLinkService.expected(pointer).get(0).track();
            tracks.addObject().put("Type", "Subtitle").put("IsExternal", true).put("Index", 2).put("Path", track.toString());
            client.verifyLinkedSubtitles("film", source, pointer);
            if (pointer.equals(a)) {
                Files.writeString(original, "two");
                assertThrows(IllegalStateException.class, () -> client.verifyLinkedSubtitles("film", source, pointer));
                Files.writeString(original, "one");
            }
            if (pointer.equals(b)) {
                Files.delete(track);
                assertThrows(java.io.IOException.class, () -> client.verifyLinkedSubtitles("film", source, pointer));
                SubtitleLinkService.reconcile(root, paths);
                client.verifyLinkedSubtitles("film", source, pointer);
                Files.writeString(original, "two");
                SubtitleLinkService.reconcile(root, paths);
                assertThrows(java.io.IOException.class, () -> client.verifyLinkedSubtitles("film", source, pointer));
                var revised = SubtitleLinkService.expected(pointer);
                ((com.fasterxml.jackson.databind.node.ObjectNode) tracks.get(0)).put("Path", revised.get(0).track().toString());
                served.set("two");
                client.verifyLinkedSubtitles("film", source, revised);
                Files.delete(original);
                assertThrows(java.io.IOException.class, () -> client.verifyLinkedSubtitles("film", source, revised));
            }
        }
    }
}
