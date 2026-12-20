package com.medianexus.orchestrator.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.config.OpenListProperties;
import com.medianexus.orchestrator.integration.clouddrive.CloudDrive2LibraryOrganizer;
import com.medianexus.orchestrator.integration.openlist.OpenListClient;
import com.medianexus.orchestrator.integration.openlist.OpenListFileInfo;
import com.medianexus.orchestrator.mapper.AdultMagnetIngestTaskLogMapper;
import com.medianexus.orchestrator.mapper.AdultMagnetIngestTaskMapper;
import com.medianexus.orchestrator.mapper.AdultPublicationMapper;
import com.medianexus.orchestrator.model.AdultMagnetIngestTask;
import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.ActionState;
import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.Checkpoint;
import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.Snapshot;
import com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class AdultPublicationTest {
    private final String id = "9d7d71a9-de44-4b1b-a456-2715987c565f";
    private final String target = "/adult/JAV/12.1";
    private final String staging = "/adult/MediaNexus-Ingest/" + id + "-1";
    private final List<String> keys = List.of("a".repeat(40), "b".repeat(40));
    private final List<String> links = keys.stream().map(key -> "magnet:?xt=urn:btih:" + key).toList();
    private final AdultMagnetIngestTask task = new AdultMagnetIngestTask();
    private final ObjectMapper json = new ObjectMapper();
    private final AdultPublicationMapper mapper = mock(AdultPublicationMapper.class);
    private final OpenListClient client = mock(OpenListClient.class);
    private final CloudDrive2LibraryOrganizer cd2 = mock(CloudDrive2LibraryOrganizer.class);
    private final ManualIngestPaths paths = mock(ManualIngestPaths.class);
    private final ManualIngestPlanner planner = mock(ManualIngestPlanner.class);
    private final AdultPublication publication = new AdultPublication(mapper, json, paths, planner, cd2, client);
    private final List<AdultPublicationMapper.Item> rows = new ArrayList<>();
    private final OfflineIngestScheduler scheduler = mock(OfflineIngestScheduler.class);
    private final StrmDeliveryService delivery = mock(StrmDeliveryService.class);
    private final AdultMagnetIngestTaskMapper tasks = mock(AdultMagnetIngestTaskMapper.class);
    private final ExecutorService executor = mock(ExecutorService.class);
    private final AdultMagnetIngestService service = new AdultMagnetIngestService(tasks,
            mock(AdultMagnetIngestTaskLogMapper.class), client, new OpenListProperties(), null,
            mock(AuthService.class), null, json, executor, executor, null);
    private final List<OfflineIngestScheduler.DownloadRequest> requests = new ArrayList<>();

    private final List<Long> delays = new ArrayList<>();
    private final java.util.ArrayDeque<Runnable> rechecks = new java.util.ArrayDeque<>();

    @org.junit.jupiter.api.AfterEach void close() { service.stopPublicationTimer(); }

    @BeforeEach void setup() throws Exception {
        var timer = new java.util.concurrent.ScheduledThreadPoolExecutor(1) {
            @Override public java.util.concurrent.ScheduledFuture<?> schedule(Runnable job, long delay,
                    java.util.concurrent.TimeUnit unit) {
                if (unit != java.util.concurrent.TimeUnit.SECONDS) return super.schedule(job, delay, unit);
                delays.add(delay);
                rechecks.add(job);
                return null;
            }
        };
        ReflectionTestUtils.setField(service, "publicationTimer", timer);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "adult"), AdultMagnetIngestTask.class);
        task.setId(id);
        task.setCategory("JAV");
        task.setSourceType("MANUAL_MAGNET");
        task.setStatus("ORGANIZING");
        task.setStage("review");
        task.setTargetPath(target);
        task.setMagnetHashes(String.join("\n", keys));
        task.setDownloadLinksJson(json.writeValueAsString(links));
        task.setMagnetCount(2);
        when(tasks.selectById(id)).thenReturn(task);
        when(tasks.selectList(any())).thenReturn(List.of(task));
        when(tasks.update(any(Wrapper.class))).thenReturn(1);
        when(paths.adult(eq(id), anyInt(), eq(target))).thenAnswer(call -> "/adult/MediaNexus-Ingest/" + id + "-" + call.getArgument(1));
        when(client.offlineDirectoryForPath(anyString())).thenAnswer(call -> new OpenListClient.OfflineDirectory("original", "/", call.getArgument(0)));
        when(mapper.items(id)).thenAnswer(call -> List.copyOf(rows));
        when(mapper.insert(eq(id), anyInt(), anyString())).thenAnswer(call -> {
            rows.add(new AdultPublicationMapper.Item(call.getArgument(1), "QUEUED", 0, call.getArgument(2)));
            return 1;
        });
        when(mapper.checkpoint(eq(id), anyInt(), anyLong(), anyString(), anyString())).thenAnswer(call -> {
            int index = call.getArgument(1);
            long revision = call.getArgument(2);
            if (rows.get(index - 1).revision() != revision) return 0;
            rows.set(index - 1, new AdultPublicationMapper.Item(index, call.getArgument(3), revision + 1, call.getArgument(4)));
            return 1;
        });
        publication.create(task, 1, keys.get(0));
        publication.create(task, 2, keys.get(1));
        ReflectionTestUtils.setField(service, "publication", publication);
        ReflectionTestUtils.setField(service, "offlineScheduler", scheduler);
        ReflectionTestUtils.setField(service, "strmDeliveryService", delivery);
        when(executor.submit(any(Runnable.class))).thenAnswer(call -> { call.<Runnable>getArgument(0).run(); return null; });
        when(scheduler.enqueueBatch(anyList())).thenAnswer(call -> {
            requests.clear();
            requests.addAll(call.getArgument(0));
            for (var request : requests) if (request.finishedOrganization() != null) request.finishedOrganization().run();
            return List.of();
        });
        doAnswer(call -> { call.<Runnable>getArgument(1).run(); return null; })
                .when(scheduler).finishBatchAfter(anyList(), any());
    }

    private AdultPublication realPlanning() {
        var real = new ManualIngestPlanner(new MovieSeriesFileRenameService(), new ReleaseTitleTagParser(),
                mock(MovieReleaseAliases.class), mock(SeriesReleaseAliases.class));
        when(cd2.capture(any())).thenAnswer(call -> new Snapshot(call.getArgument(0), "proof", Map.of(), List.of(),
                "CD2_STAGED", Map.of(), "account"));
        return new AdultPublication(mapper, json, paths, real, cd2, client);
    }

    private void downloaded(AdultPublication.Item item) {
        item.transition("SUBMIT_SENT");
        item.accepted("pat:adult:item" + item.index);
        item.transition("DOWNLOADED");
    }

    @Test void realPlanUsesFeatureDirectoryAndKeepsSubtitleWhileDiscardingOnlyPromotion() {
        var item = realPlanning().items(task, keys).get(0);
        downloaded(item);
        when(cd2.readStaging(staging)).thenReturn(List.of(
                new OpenListFileInfo("main.mkv", 900000000L, false, staging + "/ABC-123"),
                new OpenListFileInfo("main.chs.srt", 720L, false, staging + "/ABC-123"),
                new OpenListFileInfo("推广说明.txt", 300L, false, staging + "/DEF-456")));
        item.publish(links.get(0), ignored -> {});
        var plan = publication.decisions(id).get(0).plan();
        assertThat(plan.targetDirectory()).isEqualTo(target + "/ABC-123");
        assertThat(plan.expectedTargetNames()).containsExactlyInAnyOrder("ABC-123.mkv", "ABC-123.zh-CN.srt");
        assertThat(item.deleted()).isOne();
        assertThat(item.videos()).containsExactly(new StrmDeliveryService.Video(target + "/ABC-123/ABC-123.mkv", 900000000L));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "'',main.mp4,ABC-123.srt",
            "&dn=ABC-123,ABC-123_DEF-456.mp4,ABC-123.srt",
            "&dn=ABC-123&dn=DEF-456,ABC-123.mp4,ABC-123.srt",
            "&dn=ABC-123,DEF-456.mp4,ABC-123.srt",
            "'',ABC-123.mp4,DEF-456.srt",
            "'',ABC-123.mp4,unknown.bin",
            "'',ABC-123.mp4,ABC-123.mkv"
    })
    void unsafeInventoryIsFrozenWithoutWrites(String declaration, String name, String other) {
        var item = realPlanning().items(task, keys).get(0);
        downloaded(item);
        when(cd2.readStaging(staging)).thenReturn(List.of(new OpenListFileInfo(name, 900000000L, false, staging),
                new OpenListFileInfo(other, 900000000L, false, staging)));
        item.publish(links.get(0) + declaration, ignored -> {});
        assertThat(item.failed()).isTrue();
        assertThat(publication.decisions(id).get(0).verdict()).isEqualTo("STOP");
        verify(cd2).readStaging(staging);
        verifyNoMoreInteractions(cd2);
    }

    @Test void recoveredOtherBatchRejectsSameDirectoryAndRechecksOriginalBeforeSingleDelivery() {
        task.setCategory("OTHER");
        var real = realPlanning();
        ReflectionTestUtils.setField(service, "publication", real);
        var items = real.items(task, keys);
        items.forEach(this::downloaded);
        when(cd2.readStaging(anyString())).thenAnswer(call -> List.of(
                new OpenListFileInfo("Original.mp4", 900000000L, false, call.getArgument(0))));
        items.get(0).publish(links.get(0), ignored -> {});
        doThrow(new IllegalStateException("source reappeared")).doNothing().when(cd2).verifyFiles(any());
        service.resumePublications();
        assertThat(rows).extracting(AdultPublicationMapper.Item::phase).containsExactly("PUBLISHED", "FAILED");
        verifyNoInteractions(delivery);
        rechecks.remove().run();
        verify(cd2, times(2)).readStaging(anyString());
        verify(cd2).capture(any());
        verify(cd2).resume(any(), any(), any());
        verify(delivery).enqueueAndCheckpoint(eq("ADULT"), eq(target), eq(List.of(
                new StrmDeliveryService.Video(target + "/Original/Original.mp4", 900000000L))),
                eq(new StrmDeliveryService.Completion("adult", id, "PARTIAL_SUCCESS", 0, 0)), any());
        verifyNoMoreInteractions(delivery);
        verify(client, never()).submitAdultDownload(any(), any(), any());
    }

    @Test void restartObservesAcceptedIdAndNeverResubmitsUnknownItem() {
        var items = publication.items(task, keys);
        items.get(0).transition("SUBMIT_SENT");
        items.get(0).accepted("pat:adult:first");
        items.get(1).transition("SUBMIT_SENT");
        service.resumePublications();
        assertThat(requests).hasSize(1);
        assertThat(requests.get(0).acceptedUpstreamId()).isEqualTo("pat:adult:first");
        assertThat(requests.get(0).path()).isEqualTo(target);
        verify(scheduler).retainRestartClaim("adult:" + id, items.get(1).staging, keys.get(1));
        verify(scheduler, never()).retainRestartClaim(eq("adult:" + id), eq(target), anyString());
        verify(scheduler, never()).completeRestartClaim(any(), any());
        verify(client, never()).submitAdultDownload(any(), any(), any());
        verifyNoInteractions(cd2, delivery);
    }

    @Test void newBatchSubmitsToSeparateOriginalAccountDirectoriesAndDeliversTogether() {
        String second = staging.substring(0, staging.length() - 1) + "2";
        when(client.submitAdultDownload(anyString(), anyString(), any())).thenAnswer(call -> {
            String name = staging.equals(call.getArgument(0)) ? "first" : "second";
            call.<java.util.function.Consumer<String>>getArgument(2).accept("parent-" + name);
            return "pat:adult:" + name;
        });
        when(cd2.readStaging(anyString())).thenAnswer(call -> {
            String path = call.getArgument(0);
            return List.of(new OpenListFileInfo(path.equals(staging) ? "ABC-123.mp4" : "ABC-124.mp4", 900000000L, false, path));
        });
        when(planner.plan(anyString(), anyString(), anyList(), any())).thenAnswer(call -> {
            String path = call.getArgument(0);
            String name = call.<List<OpenListFileInfo>>getArgument(2).get(0).name();
            var plan = LibraryOrganizationPlan.publish(path, call.getArgument(1), List.of(
                    new LibraryOrganizationPlan.Entry(1, path + "/" + name, name, 900000000L, null, "VIDEO", "正片")));
            return new ManualIngestPlanner.Decision(plan, List.of(), "PASS");
        });
        when(cd2.capture(any())).thenAnswer(call -> new Snapshot(call.getArgument(0), "proof", Map.of(), List.of(),
                "CD2_STAGED", Map.of(), "account"));
        doAnswer(call -> {
            for (var request : requests) {
                var download = request.download();
                download.prepare();
                String receipt = download.submit();
                download.submitted(receipt);
                download.organize(receipt);
                verifyNoInteractions(delivery);
            }
            call.<Runnable>getArgument(1).run();
            return null;
        }).when(scheduler).finishBatchAfter(anyList(), any());
        service.resumePublications();
        assertThat(rows.get(0).payload()).contains("adult-stage:parent-first");
        assertThat(rows.get(1).payload()).contains("adult-stage:parent-second");
        verify(cd2).prepareStaging(staging);
        verify(cd2).prepareStaging(second);
        verify(delivery).enqueueAndCheckpoint(eq("ADULT"), eq(target), eq(List.of(
                new StrmDeliveryService.Video(target + "/ABC-123/ABC-123.mp4", 900000000L),
                new StrmDeliveryService.Video(target + "/ABC-124/ABC-124.mp4", 900000000L))),
                eq(new StrmDeliveryService.Completion("adult", id, "SUCCEEDED", 0, 0)), any());
        verifyNoMoreInteractions(delivery);
    }

    @Test void changedAccountStopsBeforeScheduling() {
        when(client.offlineDirectoryForPath(staging)).thenReturn(new OpenListClient.OfflineDirectory("different", "/", staging));
        service.recheckPublication(id);
        verify(scheduler, never()).enqueueBatch(any());
        verifyNoInteractions(delivery, cd2);
    }

    @Test void lostMoveReceiptKeepsFrozenPlanAndDeliversPublishedSubsetOnce() {
        var items = publication.items(task, keys);
        var item = items.get(0);
        item.transition("SUBMIT_SENT");
        item.accepted("pat:adult:first");
        item.transition("DOWNLOADED");
        items.get(1).transition("FAILED");
        var files = List.of(new OpenListFileInfo("ABC-123.mp4", 900000000L, false, staging));
        var plan = LibraryOrganizationPlan.publish(staging, target + "/ABC-123", List.of(
                new LibraryOrganizationPlan.Entry(1, staging + "/ABC-123.mp4", "ABC-123.mp4", 900000000L, null, "VIDEO", "正片")));
        var decision = new ManualIngestPlanner.Decision(plan, List.of(), "PASS");
        var snapshot = new Snapshot(plan, "proof", Map.of(), List.of(), "CD2_STAGED", Map.of(), "account");
        when(cd2.readStaging(staging)).thenReturn(files);
        when(planner.plan(eq(staging), eq(plan.targetDirectory()), eq(files), any())).thenReturn(decision);
        when(cd2.capture(plan)).thenReturn(snapshot);
        doAnswer(call -> {
            call.<Checkpoint>getArgument(2).save("move", ActionState.SENT);
            throw new IllegalStateException("lost receipt");
        }).when(cd2).resume(eq(snapshot), eq(Map.of()), any());
        doAnswer(call -> {
            call.<Checkpoint>getArgument(2).save("move", ActionState.DONE);
            return null;
        }).when(cd2).resume(eq(snapshot), eq(Map.of("move", ActionState.SENT)), any());
        service.resumePublications();
        assertThat(rows.get(0).phase()).isEqualTo("FILES");
        assertThat(publication.decisions(id)).containsExactly(decision);
        verifyNoInteractions(delivery);
        rechecks.remove().run();
        verify(cd2).readStaging(staging);
        verify(cd2).capture(plan);
        verify(cd2).resume(eq(snapshot), eq(Map.of("move", ActionState.SENT)), any());
        verify(cd2).verifyFiles(snapshot);
        assertThat(rows.get(0).phase()).isEqualTo("PUBLISHED");
        verify(delivery).enqueueAndCheckpoint(eq("ADULT"), eq(target), eq(List.of(
                new StrmDeliveryService.Video(target + "/ABC-123/ABC-123.mp4", 900000000L))),
                eq(new StrmDeliveryService.Completion("adult", id, "PARTIAL_SUCCESS", 0, 0)), any());
        verify(scheduler).completeRestartClaim("adult:" + id, keys.get(0));
        verify(client, never()).submitAdultDownload(any(), any(), any());
    }

    @Test void boundedPatReadReleasesLaneAndIsolatesOnlyUnresolvedResource() throws Exception {
        var real = realPlanning();
        ReflectionTestUtils.setField(service, "publication", real);
        real.items(task, keys).forEach(this::downloaded);
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        var release = new java.util.concurrent.CountDownLatch(1);
        var requestsSeen = new java.util.concurrent.atomic.AtomicInteger();
        server.createContext("/", exchange -> {
            requestsSeen.incrementAndGet();
            try { release.await(16, java.util.concurrent.TimeUnit.SECONDS); }
            catch (InterruptedException stopped) { Thread.currentThread().interrupt(); }
            finally { exchange.close(); }
        });
        server.start();
        try {
            var config = new com.medianexus.orchestrator.config.PikPakPatProperties();
            config.setApiBase("http://127.0.0.1:" + server.getAddress().getPort());
            config.setAdultPrefix("/adult");
            config.setAdultToken("fixture");
            var pat = new com.medianexus.orchestrator.integration.pikpak.PikPakPatClient(config, new OpenListProperties(), json);
            when(cd2.readStaging(anyString())).thenAnswer(call -> List.of(new OpenListFileInfo(
                    staging.equals(call.getArgument(0)) ? "ABC-123.mp4" : "DEF-456.mp4", 900000000L, false, call.getArgument(0))));
            doAnswer(call -> {
                if (call.<Snapshot>getArgument(0).plan().targetDirectory().endsWith("/ABC-123")) {
                    if (requestsSeen.get() == 0) pat.fileAtPath("/adult/video.mp4");
                    throw new IllegalStateException("unresolved");
                }
                return null;
            }).when(cd2).resume(any(), anyMap(), any());
            long start = System.nanoTime();
            service.resumePublications();
            long elapsed = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertThat(elapsed).isBetween(9000L, 13000L);
            assertThat(requestsSeen.get()).isOne();
            verify(scheduler).retainRestartClaim("adult:" + id, staging, keys.get(0));
            verify(scheduler, never()).retainRestartClaim(eq("adult:" + id), eq(target), anyString());
            assertThat(rows).extracting(AdultPublicationMapper.Item::phase).containsExactly("FILES", "PUBLISHED");
            for (int i = 0; i < 9; i++) rechecks.remove().run();
            assertThat(delays).containsExactly(2L, 5L, 10L, 10L, 10L, 10L, 10L, 10L, 10L);
            assertThat(delays.stream().mapToLong(Long::longValue).sum()).isEqualTo(77L);
            assertThat(rechecks).isEmpty();
            assertThat(rows).extracting(AdultPublicationMapper.Item::phase).containsExactly("ISOLATED", "PUBLISHED");
            verify(delivery).enqueueAndCheckpoint(eq("ADULT"), eq(target), eq(List.of(
                    new StrmDeliveryService.Video(target + "/DEF-456/DEF-456.mp4", 900000000L))),
                    eq(new StrmDeliveryService.Completion("adult", id, "PARTIAL_SUCCESS", 0, 0)), any());
            verify(cd2, times(2)).capture(any());
            verify(client, never()).submitAdultDownload(any(), any(), any());
        } finally {
            release.countDown();
            server.stop(0);
        }
    }
}
