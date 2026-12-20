package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.config.CloudDrive2Properties;
import com.medianexus.orchestrator.config.SmartStrmProperties;
import com.medianexus.orchestrator.integration.emby.EmbyClient;
import com.medianexus.orchestrator.integration.emby.EmbyItem;
import com.medianexus.orchestrator.mapper.StrmDeliveryMapper;
import com.medianexus.orchestrator.service.settings.targets.IngestTargetRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class StrmDeliveryServiceTest {
    @TempDir Path temp;
    IngestTargetRegistry targets = mock(IngestTargetRegistry.class);
    StrmDeliveryMapper mapper = mock(StrmDeliveryMapper.class);
    AutoSymlinkRefreshService refresh = mock(AutoSymlinkRefreshService.class);
    MountedVideoMetadata mountedVideos = mock(MountedVideoMetadata.class);
    EmbyClient emby = mock(EmbyClient.class);
    ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    AtomicReference<StrmDeliveryMapper.Row> stored = new AtomicReference<>();
    SmartStrmProperties properties = new SmartStrmProperties();
    Path root;
    Path mounted;
    StrmDeliveryService delivery;
    List<StrmDeliveryService.Video> videos = List.of(new StrmDeliveryService.Video("/ingest/Movie/one.mkv", 32),
            new StrmDeliveryService.Video("/ingest/Movie/two.mp4", 64));
    StrmDeliveryService.Completion completion = new StrmDeliveryService.Completion("movie", "task", "SUCCEEDED", 2, 0);

    @BeforeEach void setup() throws Exception {
        when(emby.listUsers()).thenReturn(List.of(new com.medianexus.orchestrator.integration.emby.EmbyUserAccount("admin", "admin", true, false)));
        root = Files.createDirectories(temp.resolve("strm")).toRealPath();
        mounted = Files.createDirectories(temp.resolve("mounted")).toRealPath();
        var binding = new IngestTargetRegistry.CategoryBinding("target", "target", "MOVIE", "/ingest", "uuid",
                new ObjectMapper().writeValueAsString(java.util.Map.of("media_dir", mounted.toString())), root.toString(), "library");
        when(targets.bindingForPath("MOVIE", "/ingest/Movie")).thenReturn(Optional.of(binding));
        properties.setCompletionTimeout(Duration.ofMinutes(5));
        properties.setPollInterval(Duration.ZERO);
        when(mapper.get(anyString(), anyString())).thenAnswer(inv -> stored.get());
        when(mapper.insert(anyString(), anyString(), anyString(), anyLong())).thenAnswer(inv -> {
            stored.set(new StrmDeliveryMapper.Row(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2),
                    "PREPARE", inv.getArgument(3), 0, 0, null)); return 1;
        });
        when(mapper.due(anyLong())).thenAnswer(inv -> stored.get() == null || List.of("COMPLETE", "FAILED").contains(stored.get().phase())
                ? List.of() : List.of(stored.get()));
        when(mapper.claim(any(), anyLong())).thenAnswer(inv -> {
            var r = stored.get();
            stored.set(new StrmDeliveryMapper.Row(r.taskType(), r.taskId(), r.payload(), r.phase(), r.deadline(), r.version()+1, inv.getArgument(1), r.lastError()));
            return 1;
        });
        when(mapper.checkpoint(any(), anyString(), anyString(), anyLong(), nullable(String.class))).thenAnswer(inv -> {
            StrmDeliveryMapper.Row old = inv.getArgument(0);
            if (stored.get().version() != old.version()) return 0;
            stored.set(new StrmDeliveryMapper.Row(old.taskType(), old.taskId(), inv.getArgument(1), inv.getArgument(2),
                    old.deadline(), old.version()+1, inv.getArgument(3), inv.getArgument(4))); return 1;
        });
        when(mapper.resume(any(), anyString(), anyLong())).thenAnswer(call -> {
            var old = stored.get();
            stored.set(new StrmDeliveryMapper.Row(old.taskType(), old.taskId(), old.payload(), call.getArgument(1),
                    call.getArgument(2), old.version()+1, 0, "DELIVERY_ADMIN_RESUMED")); return 1;
        });
        delivery = service();
    }

    StrmDeliveryService service() {
        var cloud = new CloudDrive2Properties(); cloud.setStrmPathPrefix(root.toString());
        return new StrmDeliveryService(mapper, new ObjectMapper(), targets, new LocalStrmDeletion(cloud),
                mountedVideos, refresh, emby, properties, events);
    }
    Path pointer(String name, String source) throws Exception {
        Path dir = Files.createDirectories(root.resolve("Movie"));
        return Files.writeString(dir.resolve(name), mounted + "/Movie/" + source + "\n");
    }
    void tick(int count) { for (int i=0; i<count; i++) delivery.pollOnce(); }
    void enqueue() { delivery.enqueue("MOVIE", "/ingest/Movie", videos, completion); }
    void indexed(Path path) {
        when(emby.findVideoItemsByPath(path.toString())).thenReturn(List.of(new EmbyItem("id-" + path.getFileName(), "", "Movie", path.toString(), null, null)));
    }

    @Test void groupedSeasonRequiresIndependentItemsAndFourReadableSources() throws Exception {
        var binding = new IngestTargetRegistry.CategoryBinding("target", "target", "TV", "/ingest", "uuid",
                new ObjectMapper().writeValueAsString(java.util.Map.of("media_dir", mounted.toString())),
                root.toString(), "library");
        when(targets.bindingForPath("TV", "/ingest/Movie")).thenReturn(Optional.of(binding));
        Files.createDirectories(mounted.resolve("Movie"));
        var files = new java.util.ArrayList<StrmDeliveryService.Video>();
        var visible = new java.util.ArrayList<com.fasterxml.jackson.databind.JsonNode>();
        when(emby.subtitleItems("admin", "season", "Episode", "Path,ParentId")).thenReturn(visible);
        for (int number : List.of(1, 2)) {
            var detail = new ObjectMapper().createObjectNode().put("IndexNumber", number);
            var sources = detail.putArray("MediaSources");
            for (String label : List.of("720p", "1080p")) {
                String name = "Show - S01E0" + number + " - " + label;
                String id = "episode" + number;
                var link = pointer(name + ".strm", name + ".mkv");
                Files.writeString(mounted.resolve("Movie/" + name + ".mkv"), name);
                files.add(new StrmDeliveryService.Video("/ingest/Movie/" + name + ".mkv", name.length(), number, null));
                sources.addObject().put("Path", mounted.resolve("Movie/" + name + ".mkv").toString()).put("Id", label);
                String pathId = "720p".equals(label) ? id : id + "-alt";
                when(emby.findVideoItemsByPath(link.toString())).thenReturn(List.of(
                        new EmbyItem(pathId, name, "Episode", link.toString(), null, null, "series", "Show", 1)));
                var row = new ObjectMapper().createObjectNode().put("Id", pathId).put("Path", link.toString())
                        .put("Type", "Episode").put("IndexNumber", number).put("ParentId", "season")
                        .put("SeriesId", "series").put("ParentIndexNumber", 1);
                if (id.equals(pathId)) visible.add(row);
                when(emby.subtitleMovie(null, pathId)).thenReturn(row);
                when(emby.playbackSources("admin", id)).thenReturn(sources);
            }
        }
        var completion = new StrmDeliveryService.Completion("manual_series", "task", "SUCCEEDED", 2, 0);
        delivery.enqueue("TV", "/ingest/Movie", files, completion);
        var duplicate = visible.get(0);
        visible.add(duplicate);
        tick(1);
        assertEquals("DELIVERY_EMBY_PENDING", stored.get().lastError());
        visible.remove(2);
        var row = stored.get();
        var json = new ObjectMapper();
        var saved = json.readValue(row.payload(), StrmDeliveryService.Payload.class);
        saved.progress().failedStep = "VERIFY";
        saved.progress().failure = "DELIVERY_EMBY_PENDING";
        stored.set(new StrmDeliveryMapper.Row(row.taskType(), row.taskId(), json.writeValueAsString(saved),
                "FAILED", 0, row.version(), 0, "DELIVERY_DEADLINE_EXCEEDED"));
        assertThrows(IllegalStateException.class, () -> delivery.reverifyAddition("/ingest/Movie", files.subList(0, 3), completion));
        verify(mapper, never()).resume(any(), anyString(), anyLong());
        for (int number : List.of(1, 2)) Files.writeString(root.resolve("Movie/Show - S01E0" + number + " 1080p x264.zh-CN.srt"), "one");
        delivery.reverifyAddition("/ingest/Movie", files, completion);
        assertEquals("REVERIFY", stored.get().phase());
        delivery = service();
        tick(6);
        verify(emby, times(4)).verifyLinkedSubtitles(anyString(), any(), anyList(), anyString());
        verify(emby, times(2)).notifyMediaCreated(anyList());
        verify(emby, never()).notifyMediaDeleted(anyList());
        verify(refresh, never()).submitDeliveryRefresh(anyString(), anyString());
        assertEquals("COMPLETE", stored.get().phase(), stored.get().lastError());
    }

    @Test void groupedMovieRequiresDistinctSourceIdsAndSubtitles() throws Exception {
        completion = new StrmDeliveryService.Completion("manual_movie", "task", "SUCCEEDED", 1, 0);
        videos = List.of(new StrmDeliveryService.Video("/ingest/Movie/one.mkv", 3, 0, null),
                new StrmDeliveryService.Video("/ingest/Movie/two.mp4", 3, 0, null));
        var first = pointer("Movie - 1080p.strm", "one.mkv");
        var second = pointer("Movie - 2160p.strm", "two.mp4");
        var subtitle = Files.writeString(first.resolveSibling("Movie.zh.srt"), "one");
        Files.createDirectories(mounted.resolve("Movie"));
        Files.writeString(mounted.resolve("Movie/one.mkv"), "one");
        Files.writeString(mounted.resolve("Movie/two.mp4"), "two");
        var details = new ObjectMapper().createObjectNode();
        var sources = details.putArray("MediaSources");
        sources.addObject().put("Path", first.toString()).put("Id", "a");
        sources.addObject().put("Path", second.toString()).put("Id", "b");
        when(emby.findVideoItemsByPath(first.toString())).thenReturn(List.of(
                new EmbyItem("same", "Movie", "Movie", first.toString(), null, null)));
        when(emby.subtitleMovie("admin", "same")).thenReturn(details.put("Type", "Movie").put("Path", first.toString()));
        when(emby.playbackSources("admin", "same")).thenReturn(sources);
        ((com.fasterxml.jackson.databind.node.ObjectNode) sources.get(1)).put("Id", "a");
        enqueue();
        tick(5);
        assertEquals("VERIFY", stored.get().phase(), stored.get().lastError());
        ((com.fasterxml.jackson.databind.node.ObjectNode) sources.get(1)).put("Id", "b");
        doThrow(new java.io.IOException("pending")).doNothing().when(emby)
                .verifyLinkedSubtitles(eq("same"), any(), eq(com.medianexus.orchestrator.integration.smartstrm.SubtitleLinkService.expected(second)), anyString());
        tick(1);
        assertEquals("DELIVERY_SUBTITLE_PENDING", stored.get().lastError());
        clearInvocations(emby);
        Files.delete(subtitle);
        tick(1);
        assertEquals("DELIVERY_SUBTITLE_PENDING", stored.get().lastError());
        Files.writeString(subtitle, "one");
        tick(2);
        assertEquals("COMPLETE", stored.get().phase());
    }

    @Test void failedParentDoesNotBlockOneVerifiedFileOrAuthorizeSiblingPointer() throws Exception {
        var done = new StrmDeliveryService.Completion("adult","task","PARTIAL_SUCCESS",2,1);
        var manifest = new StrmDeliveryService.Manifest("ADULT", "/ingest/Movie", videos, done,
                "target", "/ingest", mounted.toString(), root.toString(), "library", null);
        var payload = new StrmDeliveryService.Payload(manifest, List.of(), 0, 0, null);
        stored.set(new StrmDeliveryMapper.Row("adult","task",new ObjectMapper().writeValueAsString(payload),
                "FAILED",0,0,0,"DELIVERY_DEADLINE_EXCEEDED"));
        Path one = pointer("one.strm","one.mkv");
        Path bad = pointer("two.strm","one.mkv");
        assertTrue(delivery.acceptsMetadata("task", one.toString(), "library"));
        assertFalse(delivery.acceptsMetadata("task", bad.toString(), "library"));
        assertFalse(delivery.acceptsMetadata("task", one.toString(), "other"));
        verify(mountedVideos).requireRegularFile(mounted + "/Movie/one.mkv",32);
        assertEquals("FAILED",stored.get().phase());
        verifyNoInteractions(refresh,events);
    }

    private StrmDeliveryService.Evidence evidence() {
        return delivery.evidence(completion.type(), completion.taskId());
    }

    private void expire() {
        var row = stored.get();
        stored.set(new StrmDeliveryMapper.Row(row.taskType(), row.taskId(), row.payload(), row.phase(), 0,
                row.version(), row.nextCheck(), row.lastError()));
        tick(2);
        assertEquals("FAILED", stored.get().phase());
    }

    @Test void manualMountAndUnsentFailuresResumeTheRightStepWithoutInventingAcceptance() throws Exception {
        completion = new StrmDeliveryService.Completion("manual_movie", "task", "SUCCEEDED", 2, 0);
        assertNull(evidence());
        doThrow(new IllegalStateException("private failure")).doNothing().when(mountedVideos)
                .requireRegularFile(mounted + "/Movie/one.mkv", 32);
        when(refresh.submitDeliveryRefresh("MOVIE", "/ingest/Movie"))
                .thenReturn(AutoSymlinkRefreshService.RefreshOutcome.skipped("unsent"),
                        AutoSymlinkRefreshService.RefreshOutcome.submitted("accepted"));
        enqueue(); tick(1); expire();
        assertEquals("MOUNT", evidence().phase());
        assertEquals("DELIVERY_MOUNT_PENDING", evidence().error());
        assertTrue(evidence().milestones().isEmpty());
        assertEquals("FAILED", evidence().files().get(0).mount());
        assertEquals("VERIFIED", evidence().files().get(1).mount());
        verifyNoInteractions(refresh, emby);
        delivery = service();
        delivery.resumeSaved(completion.type(), completion.taskId());
        assertEquals("PREPARE", stored.get().phase());
        tick(1);
        assertEquals("GENERATE", stored.get().phase());
        verify(refresh).submitDeliveryRefresh("MOVIE", "/ingest/Movie");
        expire();
        assertEquals("STRM", evidence().phase());
        assertEquals("DELIVERY_GENERATION_NOT_SUBMITTED", evidence().error());
        assertEquals(Set.of("T5"), evidence().milestones().keySet());
        long mountedAt = evidence().milestones().get("T5");
        delivery.resumeSaved(completion.type(), completion.taskId());
        assertEquals("GENERATE", stored.get().phase());
        tick(1);
        assertEquals(mountedAt, evidence().milestones().get("T5").longValue());
        assertEquals(Set.of("T5", "T6"), evidence().milestones().keySet());
        Path one = pointer("z.strm", "one.mkv");
        Path two = pointer("a.strm", "two.mp4");
        indexed(one);
        tick(3); expire();
        assertEquals("EMBY", evidence().phase());
        assertEquals("VERIFIED", evidence().files().get(0).emby());
        assertEquals("PENDING", evidence().files().get(1).emby());
        assertEquals(Set.of("T5", "T6", "T7"), evidence().milestones().keySet());
        indexed(two);
        delivery.resumeSaved(completion.type(), completion.taskId());
        assertEquals("VERIFY", stored.get().phase());
        tick(1);
        assertEquals("COMPLETE", evidence().phase());
        assertEquals(Set.of("T5", "T6", "T7", "T8"), evidence().milestones().keySet());
        verify(refresh, times(2)).submitDeliveryRefresh(anyString(), anyString());
        verify(emby).notifyMediaCreated(any());
    }

    @Test void ordinaryDeliverySkipsBothSourceProbesAndWaitsForExactIndex() throws Exception {
        when(refresh.submitDeliveryRefresh("MOVIE", "/ingest/Movie"))
                .thenReturn(AutoSymlinkRefreshService.RefreshOutcome.submitted("accepted"));
        enqueue();
        assertEquals("STRM", evidence().phase());
        tick(1);
        assertEquals("GENERATING", stored.get().phase());
        Path one = pointer("one.strm", "one.mkv");
        Path two = pointer("two.strm", "two.mp4");
        tick(3);
        verify(emby).notifyMediaCreated(any());
        verifyNoInteractions(events);
        indexed(one); indexed(two);
        tick(1);
        assertEquals("COMPLETE", stored.get().phase());
        assertTrue(evidence().files().stream().allMatch(file -> "SKIPPED".equals(file.mount())));
        assertFalse(evidence().milestones().containsKey("T5"));
        verifyNoInteractions(mountedVideos);
        verify(refresh, never()).requireDeliverySources(anyString(), anyString(), anyMap());
        verify(refresh).submitDeliveryRefresh(anyString(), anyString());
    }

    @Test void adultPlaybackRequiresReadMountAndKeepsOriginalPointerAcrossOutage() throws Exception {
        var binding = new IngestTargetRegistry.CategoryBinding("target", "target", "ADULT", "/ingest", "uuid",
                new ObjectMapper().writeValueAsString(java.util.Map.of("media_dir", mounted.toString())), root.toString(), "library");
        when(targets.bindingForPath("ADULT", "/ingest/Movie")).thenReturn(Optional.of(binding));
        completion = new StrmDeliveryService.Completion("adult", "task", "SUCCEEDED", 1, 0);
        Path read = Files.createDirectory(temp.resolve("readonly")).toRealPath();
        Path file = Files.write(Files.createDirectories(read.resolve("Movie")).resolve("one.mkv"), new byte[32]);
        Path info = Files.createFile(temp.resolve("mountinfo"));
        String valid = "22 21 0:99 / " + read + " ro,nosuid - fuse.rclone medianexus-adult-read ro";
        org.springframework.test.util.ReflectionTestUtils.setField(delivery, "adultPlayback",
                new AdultPlaybackMount(mounted, read, info));
        var output = pointer("one.strm", "one.mkv");
        delivery.enqueue("ADULT", "/ingest/Movie", List.of(videos.get(0)), completion);
        tick(1);
        verifyNoInteractions(refresh, emby, events);
        assertEquals("DELIVERY_MOUNT_PENDING", stored.get().lastError());
        Files.writeString(info, valid);
        tick(1);
        verify(mountedVideos, atLeastOnce()).requireRegularFile(file.toString(), 32);
        verify(refresh).requireDeliverySources("ADULT", "/ingest/Movie", java.util.Map.of(mounted + "/Movie/one.mkv", 32L));
        verify(refresh, never()).submitDeliveryRefresh(any(), any());
        Files.writeString(info, "");
        indexed(output);
        tick(1);
        verifyNoInteractions(events);
        Files.writeString(info, valid);
        tick(2);
        verify(events).publishEvent(new StrmDeliveryService.Delivered(completion));
        assertEquals("COMPLETE", evidence().phase());
        assertEquals("VERIFIED", evidence().files().get(0).mount());
        assertEquals(mounted + "/Movie/one.mkv", Files.readString(output).trim());
    }

    @Test void adultSubdirectoriesShareOneGenerationAndKeepIndependentPointerAndIndexEvidence() throws Exception {
        completion = new StrmDeliveryService.Completion("adult", "task", "SUCCEEDED", 2, 0);
        var binding = new IngestTargetRegistry.CategoryBinding("target", "target", "ADULT", "/ingest", "uuid",
                new ObjectMapper().writeValueAsString(java.util.Map.of("media_dir", mounted.toString())), root.toString(), "library");
        when(targets.bindingForPath("ADULT", "/ingest/day")).thenReturn(Optional.of(binding));
        var batch = List.of(new StrmDeliveryService.Video("/ingest/day/A/main.mkv", 32),
                new StrmDeliveryService.Video("/ingest/day/B/main.mkv", 64));
        when(refresh.submitDeliveryRefresh("ADULT", "/ingest/day"))
                .thenReturn(AutoSymlinkRefreshService.RefreshOutcome.submitted("accepted"));
        completion = new StrmDeliveryService.Completion("adult", "task", "SUCCEEDED", 2, 0);
        delivery.enqueue("ADULT", "/ingest/day", batch, completion);
        tick(2);
        Path b = Files.writeString(Files.createDirectories(root.resolve("day/B")).resolve("main.strm"),
                mounted + "/day/B/main.mkv");
        tick(1);
        assertEquals("PENDING", evidence().files().get(0).strm());
        assertEquals(new StrmDeliveryService.FileStatus(batch.get(1).path(), "SKIPPED", "VERIFIED", "PENDING", null, "main.strm"),
                evidence().files().get(1));
        assertFalse(evidence().milestones().containsKey("T7"));
        verifyNoInteractions(emby);
        Path a = Files.writeString(Files.createDirectories(root.resolve("day/A")).resolve("main.strm"),
                mounted + "/day/A/main.mkv");
        indexed(a); indexed(b); // same basename, same item ID, two paths
        tick(3);
        assertTrue(evidence().files().stream().allMatch(f -> f.emby().equals("FAILED")));
        assertFalse(evidence().milestones().containsKey("T8"));
        when(emby.findVideoItemsByPath(b.toString())).thenReturn(List.of(new EmbyItem("b", "", "Movie", b.toString(), null, null)));
        tick(1);
        assertEquals("COMPLETE", evidence().phase());
        verify(refresh).submitDeliveryRefresh("ADULT", "/ingest/day");
        verify(events).publishEvent(new StrmDeliveryService.Delivered(completion));
    }

    @Test void resumedMountFailureRetainsManifestAndSkipsStaleProbe() throws Exception {
        enqueue();
        var row = stored.get();
        var payload = new ObjectMapper().readValue(row.payload(), StrmDeliveryService.Payload.class);
        payload.progress().failedStep = "PREPARE";
        payload.progress().phase = "MOUNT";
        payload.progress().mount(0, "FAILED", "missing");
        stored.set(new StrmDeliveryMapper.Row(row.taskType(), row.taskId(), new ObjectMapper().writeValueAsString(payload),
                "FAILED", 0, row.version(), 0, "DELIVERY_DEADLINE_EXCEEDED"));
        assertEquals("FAILED", evidence().files().get(0).mount());
        delivery.resumeSaved(completion.type(), completion.taskId());
        when(refresh.submitDeliveryRefresh("MOVIE", "/ingest/Movie"))
                .thenReturn(AutoSymlinkRefreshService.RefreshOutcome.submitted("accepted"));
        tick(1);
        assertEquals("GENERATING", stored.get().phase());
        assertEquals("SKIPPED", evidence().files().get(0).mount());
        assertNull(evidence().files().get(0).mountIssue());
        verifyNoInteractions(mountedVideos);
        verify(refresh).submitDeliveryRefresh("MOVIE", "/ingest/Movie");
    }

    @Test void historicalUnknownGenerationOnlyObservesAndLeavesMissingEvidenceUnknown() throws Exception {
        enqueue();
        var row = stored.get();
        var legacy = (com.fasterxml.jackson.databind.node.ObjectNode) new ObjectMapper().readTree(row.payload());
        legacy.remove("progress");
        stored.set(new StrmDeliveryMapper.Row(row.taskType(), row.taskId(), legacy.toString(), "FAILED",
                row.deadline(), row.version(), 0, "DELIVERY_DEADLINE_EXCEEDED"));
        assertTrue(evidence().milestones().isEmpty());
        assertEquals(new StrmDeliveryService.FileStatus(videos.get(0).path(), "UNKNOWN", "UNKNOWN", "UNKNOWN"),
                evidence().files().get(0));
        delivery.resumeSaved(completion.type(), completion.taskId());
        tick(2);
        assertEquals("GENERATING", stored.get().phase());
        indexed(pointer("one.strm", "one.mkv")); indexed(pointer("two.strm", "two.mp4"));
        tick(3);
        assertEquals("COMPLETE", evidence().phase());
        assertFalse(evidence().milestones().containsKey("T6"));
        verify(refresh, never()).submitDeliveryRefresh(anyString(), anyString());
    }

    @Test void adminResumesFailedObservationWithoutReplayingUnknownGeneration() throws Exception {
        enqueue(); tick(3);
        var row = stored.get();
        stored.set(new StrmDeliveryMapper.Row(row.taskType(), row.taskId(), row.payload(), "FAILED",
                row.deadline(), row.version(), 0, "expired"));
        clearInvocations(refresh);
        delivery.resume("MOVIE", "/ingest/Movie", videos, completion);
        assertEquals("GENERATING", stored.get().phase());
        tick(2);
        verify(refresh, never()).submitDeliveryRefresh(anyString(), anyString());
    }

    @Test void failedWaitingCheckpointCannotInsertAnOrphanDelivery() {
        assertThrows(IllegalStateException.class, () -> delivery.enqueueAndCheckpoint("MOVIE", "/ingest/Movie", videos,
                completion, () -> { throw new IllegalStateException("checkpoint failed"); }));
        verify(mapper, never()).insert(anyString(), anyString(), anyString(), anyLong());
    }

    @Test void conflictingPointersKeepOtherEvidence() throws Exception {
        pointer("one.strm", "one.mkv");
        pointer("other.strm", "one.mkv");
        pointer("two.strm", "two.mp4");
        enqueue(); tick(1);
        var proof = evidence();
        assertEquals("DELIVERY_OUTPUT_AMBIGUOUS", proof.error());
        assertTrue(proof.observations().containsKey("strm"));
        assertEquals("FAILED", proof.files().get(0).strm());
        assertTrue(proof.files().get(0).pointerName().contains("other.strm"));
        assertEquals("VERIFIED", proof.files().get(1).strm());
        verifyNoInteractions(emby);
    }

    @Test void rejectsMissingTemporaryAndWrongContent() throws Exception {
        assertThrows(IllegalStateException.class, () -> delivery.verifiedStrmPaths("MOVIE", "/ingest/Movie", videos));
        pointer("one.strm", "one.mkv");
        Path hidden = Files.createDirectories(root.resolve("Movie/__ltx_replace__123"));
        Files.writeString(hidden.resolve("two.strm"), mounted + "/Movie/two.mp4");
        assertThrows(IllegalStateException.class, () -> delivery.verifiedStrmPaths("MOVIE", "/ingest/Movie", videos));
        pointer("two.mp4.strm", "wrong.mp4");
        assertThrows(IllegalStateException.class, () -> delivery.verifiedStrmPaths("MOVIE", "/ingest/Movie", videos));
        verifyNoInteractions(emby, refresh, events);
    }

    @Test void committedDeliveryWakesWorkerWithoutWaitingForTimer() throws Exception {
        indexed(pointer("one.strm", "one.mkv"));
        indexed(pointer("two.strm", "two.mp4"));
        delivery.initialize();
        TransactionSynchronizationManager.initSynchronization();
        try {
            enqueue();
            verify(mapper, never()).due(anyLong());
            var callbacks = TransactionSynchronizationManager.getSynchronizations();
            assertEquals(1, callbacks.size());
            callbacks.get(0).afterCommit();
            verify(events, timeout(2000)).publishEvent(new StrmDeliveryService.Delivered(completion));
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
            delivery.close();
        }
    }

    @Test void readyGenerationNotifiesImmediatelyAndPendingIndexYieldsToNextPoll() throws Exception {
        properties.setPollInterval(Duration.ofSeconds(2));
        when(refresh.submitDeliveryRefresh("MOVIE", "/ingest/Movie")).thenAnswer(inv -> {
            pointer("one.strm", "one.mkv");
            pointer("two.strm", "two.mp4");
            return AutoSymlinkRefreshService.RefreshOutcome.submitted("accepted");
        });
        enqueue();
        tick(1);
        assertEquals("VERIFY", stored.get().phase());
        assertEquals("DELIVERY_EMBY_PENDING", stored.get().lastError());
        assertTrue(stored.get().nextCheck() <= System.currentTimeMillis());
        verify(emby).notifyMediaCreated(any());
        verify(emby, times(4)).findVideoItemsByPath(anyString());
        verifyNoInteractions(events);
        indexed(root.resolve("Movie/one.strm"));
        indexed(root.resolve("Movie/two.strm"));
        tick(1);
        assertEquals("COMPLETE", stored.get().phase());
        verify(emby).notifyMediaCreated(any());
        verify(refresh).submitDeliveryRefresh(anyString(), anyString());
    }

    @Test void completeManifestAndExactEmbyPassWithoutGeneration() throws Exception {
        Path one = pointer("one.mkv.strm", "one.mkv");
        Path two = pointer("two.strm", "two.mp4");
        indexed(one); indexed(two);
        assertEquals(List.of(one.toString(), two.toString()), delivery.verifiedStrmPaths("MOVIE", "/ingest/Movie", videos));
        enqueue(); tick(1);
        assertEquals("COMPLETE", stored.get().phase());
        verify(events).publishEvent(new StrmDeliveryService.Delivered(completion));
        verify(refresh, never()).requireDeliverySources(anyString(), anyString(), anyMap());
        verify(refresh, never()).submitDeliveryRefresh(anyString(), anyString());
        verify(emby, never()).notifyMediaCreated(any());
        verify(mountedVideos, atLeastOnce()).requireRegularFile(mounted + "/Movie/one.mkv", 32);
        verify(mountedVideos, atLeastOnce()).requireRegularFile(mounted + "/Movie/two.mp4", 64);
    }

    @Test void unknownNotificationIsObservedAcrossRestartNeverReplayed() throws Exception {
        Path one = pointer("one.strm", "one.mkv"); Path two = pointer("two.strm", "two.mp4");
        doThrow(new IllegalStateException("secret remote response")).when(emby).notifyMediaCreated(any());
        enqueue(); tick(5);
        assertEquals("NOTIFY_UNKNOWN", stored.get().phase());
        delivery = service(); tick(4);
        verify(emby, times(1)).notifyMediaCreated(List.of(one.toString(), two.toString()));
        indexed(one); indexed(two); tick(6);
        assertEquals("COMPLETE", stored.get().phase());
        verify(emby, times(1)).notifyMediaCreated(any());
        verify(events).publishEvent(new StrmDeliveryService.Delivered(completion));
    }

    @Test void refusesPointerSymlinkAndImmutableManifestConflict() throws Exception {
        Path one = pointer("one.strm", "one.mkv");
        Files.createSymbolicLink(root.resolve("Movie/two.strm"), one);
        assertThrows(IllegalStateException.class, () -> delivery.verifiedStrmPaths("MOVIE", "/ingest/Movie", videos));
        enqueue();
        assertThrows(IllegalStateException.class, () -> delivery.enqueue("MOVIE", "/ingest/Movie", List.of(videos.get(0)), completion));
        assertThrows(IllegalArgumentException.class, () -> delivery.verifiedStrmPaths("MOVIE", "/ingest/Movie", List.of()));
    }
    @Test void generationUnknownSurvivesRestartWithoutSecondSubmission() throws Exception {
        when(refresh.submitDeliveryRefresh("MOVIE", "/ingest/Movie"))
                .thenThrow(new IllegalStateException("remote secret"));
        enqueue(); tick(3);
        assertEquals("GENERATING", stored.get().phase());
        delivery = service(); tick(3);
        verify(refresh, times(1)).submitDeliveryRefresh("MOVIE", "/ingest/Movie");
        Path one = pointer("one.strm", "one.mkv"); Path two = pointer("two.strm", "two.mp4");
        indexed(one); indexed(two); tick(5);
        assertEquals("COMPLETE", stored.get().phase());
    }

    @Test void pilotGenerationRestartsWithTheFrozenSourceAndNeverReplaysAnUnknownWrite() throws Exception {
        var generation = mock(com.medianexus.orchestrator.integration.smartstrm.SmartStrmGeneration.class);
        var pilot = mock(AdultRclonePilot.class);
        var route = new AdultRclonePilot.Route("adult", "/ingest", mounted.toString(), root.toString(), "pilot", "adult-jav");
        var binding = new IngestTargetRegistry.CategoryBinding("target", "target", "ADULT", "/ingest", "cd2",
                "{\"media_dir\":\"/old-cd2\"}", root.toString(), "adult-other");
        when(targets.bindingForPath("ADULT", "/ingest/Movie")).thenReturn(Optional.of(binding));
        var done = new StrmDeliveryService.Completion("adult", "task", "SUCCEEDED", 0, 0);
        var src = mounted.resolve("Movie/one.mkv");
        doThrow(new IllegalStateException("reply lost"))
                .when(generation).submitPilotFile("pilot", mounted.toString(), root.toString(), src);
        for (int process = 0; process < 2; process++) {
            delivery = service();
            org.springframework.test.util.ReflectionTestUtils.setField(delivery, "smart", generation);
            org.springframework.test.util.ReflectionTestUtils.setField(delivery, "adultPilot", pilot);
            if (process == 0) delivery.enqueueAdultPilot("/ingest/Movie", List.of(videos.get(0)), done, route, () -> {});
            tick(3);
            assertEquals("PILOT_GENERATING", stored.get().phase());
        }
        verify(generation, times(1)).submitPilotFile("pilot", mounted.toString(), root.toString(), src);
        Path path = pointer("one.strm", "one.mkv");
        indexed(path);
        tick(4);
        assertEquals("VERIFY", stored.get().phase());
        verify(events, never()).publishEvent(new StrmDeliveryService.Delivered(done));
        when(emby.findLibraryVideoItemsByPath("adult-jav", path.toString()))
                .thenReturn(List.of(new EmbyItem("id-jav", "", "Movie", path.toString(), null, null)));
        tick(2);
        assertEquals("COMPLETE", stored.get().phase());
        verify(events).publishEvent(new StrmDeliveryService.Delivered(done));
        verifyNoInteractions(refresh);
    }

    @Test void listenerMustSucceedBeforeCompleteAndDeadlinePublishesSafeFailure() throws Exception {
        Path one = pointer("one.strm", "one.mkv"); Path two = pointer("two.strm", "two.mp4");
        indexed(one); indexed(two);
        doThrow(new IllegalStateException("listener unavailable")).when(events).publishEvent(any(StrmDeliveryService.Delivered.class));
        enqueue(); tick(4);
        assertEquals("VERIFY", stored.get().phase());
        var r = stored.get();
        stored.set(new StrmDeliveryMapper.Row(r.taskType(), r.taskId(), r.payload(), r.phase(), 0,
                r.version(), r.nextCheck(), r.lastError()));
        tick(2);
        assertEquals("FAILED", stored.get().phase());
        verify(events).publishEvent(new StrmDeliveryService.Failed(completion, "DELIVERY_DEADLINE_EXCEEDED"));
    }

    @Test void allowsAccountAliasInsideRootButRejectsDuplicateMapping() throws Exception {
        Path actual = Files.createDirectories(root.resolve("account/Movie"));
        Files.createSymbolicLink(root.resolve("Movie"), actual);
        Path one = pointer("one.strm", "one.mkv"); Path two = pointer("two.strm", "two.mp4");
        assertEquals(List.of(one.toString(), two.toString()), delivery.verifiedStrmPaths("MOVIE", "/ingest/Movie", videos));
        pointer("one.mkv.strm", "one.mkv");
        assertThrows(IllegalStateException.class, () -> delivery.verifiedStrmPaths("MOVIE", "/ingest/Movie", videos));
    }
    @Test void chunksPersistProgressAndNeverReplayUnknownChunkAfterRestart() throws Exception {
        var many = new java.util.ArrayList<StrmDeliveryService.Video>();
        for (int i = 0; i < 201; i++) {
            String name = String.format("video%03d.mkv", i);
            many.add(new StrmDeliveryService.Video("/ingest/Movie/" + name, 32));
            pointer(name + ".strm", name);
        }
        var sent = new java.util.ArrayList<List<String>>();
        doAnswer(inv -> {
            List<String> paths = List.copyOf(inv.getArgument(0)); sent.add(paths);
            if (sent.size() == 1) { for (String path : paths) indexed(Path.of(path)); return null; }
            throw new IllegalStateException("unknown chunk");
        }).when(emby).notifyMediaCreated(any());
        delivery.enqueue("MOVIE", "/ingest/Movie", many, completion);
        tick(3);
        assertEquals(List.of(200, 1), sent.stream().map(List::size).toList());
        assertEquals("NOTIFY_UNKNOWN", stored.get().phase());
        delivery = service(); tick(3);
        assertEquals(2, sent.size());
        indexed(Path.of(sent.get(1).get(0))); tick(3);
        assertEquals("COMPLETE", stored.get().phase());
        assertEquals(2, sent.size());
    }

    @Test void nearPathAndDuplicateEmbyItemsNeverComplete() throws Exception {
        Path one = pointer("one.strm", "one.mkv"); Path two = pointer("two.strm", "two.mp4");
        indexed(two);
        var wrong = new EmbyItem("wrong", "", "Movie", one + ".other", null, null);
        when(emby.findVideoItemsByPath(one.toString())).thenReturn(List.of(wrong));
        enqueue(); tick(5);
        assertEquals("VERIFY", stored.get().phase());
        var exact = new EmbyItem("exact", "", "Movie", one.toString(), null, null);
        when(emby.findVideoItemsByPath(one.toString())).thenReturn(List.of(exact, exact)); tick(2);
        assertEquals("VERIFY", stored.get().phase());
        verifyNoInteractions(events);
    }

    @Test void rejectsUnregisteredUnsafeAndNonPositiveManifest() {
        assertThrows(IllegalArgumentException.class, () -> delivery.verifiedStrmPaths("MOVIE", "/ingest/Movie",
                List.of(new StrmDeliveryService.Video("/ingest/Movie/one.mkv", 0))));
        assertThrows(IllegalArgumentException.class, () -> delivery.verifiedStrmPaths("MOVIE", "/ingest/Movie",
                List.of(new StrmDeliveryService.Video("/ingest/Else/one.mkv", 32))));
        when(targets.bindingForPath("MOVIE", "/ingest/Movie")).thenReturn(Optional.empty());
        assertThrows(IllegalStateException.class, () -> delivery.verifiedStrmPaths("MOVIE", "/ingest/Movie", videos));
        assertThrows(IllegalArgumentException.class, () -> delivery.verifiedStrmPaths("MOVIE", "/ingest/adult-task-1", videos));
        assertThrows(IllegalArgumentException.class, () -> delivery.verifiedStrmPaths("MOVIE", "/ingest/../Movie", videos));
    }

    @Test void legacyClaimRequiresCurrentLibraryAndExactFile() throws Exception {
        var done = new StrmDeliveryService.Completion("adult","task","PARTIAL_SUCCESS",2,1);
        var manifest = new StrmDeliveryService.Manifest("ADULT", "/ingest/Movie", videos, done,
                "target", "/ingest", mounted.toString(), root.toString(), "old", null);
        var payload = new StrmDeliveryService.Payload(manifest, List.of(), 0, 0, null);
        stored.set(new StrmDeliveryMapper.Row("adult","task",new ObjectMapper().writeValueAsString(payload),
                "FAILED",0,0,0,"FAILED"));
        String one = pointer("one.strm","one.mkv").toString();
        String source = mounted + "/Movie/one.mkv";
        when(emby.findLibraryVideoItemsByPath("jav",one)).thenReturn(List.of(new EmbyItem("id","","Movie",one,null,null)));
        when(emby.listLibraries()).thenReturn(List.of(new com.medianexus.orchestrator.integration.emby.EmbyLibrary(
                "old","Adult - Other",List.of())));
        assertEquals("VERIFIED",delivery.legacyJavEvidence("task",one,"jav","id",source));
        assertNotEquals("VERIFIED",delivery.legacyJavEvidence("task",one,"jav","other",source));
        assertNotEquals("VERIFIED",delivery.legacyJavEvidence("task",one,"jav","id",mounted+"/Movie/two.mp4"));
        stored.set(null);
        assertNotEquals("VERIFIED",delivery.legacyJavEvidence("task",one,"jav","id",source));
        when(mapper.javDirectory("task")).thenReturn("/ingest/Movie");
        var binding = targets.bindingForPath("MOVIE","/ingest/Movie");
        when(targets.bindingForPath("ADULT","/ingest/Movie")).thenReturn(binding);
        Files.createDirectories(Path.of(source).getParent());
        Files.writeString(Path.of(source),"test");
        assertEquals("VERIFIED",delivery.legacyJavEvidence("task",one,"jav","id",source));
        Path sub = Files.createDirectories(mounted.resolve("Movie/film"));
        String nested = Files.writeString(sub.resolve("one.mkv"),"test").toString();
        Files.createDirectories(root.resolve("Movie/film"));
        String entry = pointer("film/one.strm","film/one.mkv").toString();
        when(emby.findLibraryVideoItemsByPath("jav",entry)).thenReturn(List.of(new EmbyItem("id","","Movie",entry,null,null)));
        assertEquals("VERIFIED",delivery.legacyJavEvidence("task",entry,"jav","id",nested));
        Files.writeString(Path.of(one), nested);
        assertNotEquals("VERIFIED",delivery.legacyJavEvidence("task",one,"jav","id",nested));
        verifyNoInteractions(refresh,events);
    }

    @Test void verifiedSeriesUsesOneParentAndSeason() {
        var first = new EmbyItem("ep1", "第一集", "Episode", "/1", null, null, "series", "库名", 1);
        var second = new EmbyItem("ep2", "第二集", "Episode", "/2", null, null, "series", "库名", 1);
        assertEquals(new StrmDeliveryService.VerifiedWork("series","库名",1),
                StrmDeliveryService.verifiedWork("ANIME", List.of(first, second)));
        assertNull(StrmDeliveryService.verifiedWork("TV", List.of(first,
                new EmbyItem("ep3", "", "Episode", "/3", null, null, "other", "库名", 1))));
        assertNull(StrmDeliveryService.verifiedWork("TV", List.of(first,
                new EmbyItem("ep3", "", "Episode", "/3", null, null, "series", "库名", 2))));
        assertNull(StrmDeliveryService.verifiedWork("TV", List.of(new EmbyItem("s", "", "Season", "/s", null, null))));
        assertEquals(new StrmDeliveryService.VerifiedWork("m","电影",null),
                StrmDeliveryService.verifiedWork("MOVIE", List.of(new EmbyItem("m","电影","Movie","/m",null,null))));
    }
}
