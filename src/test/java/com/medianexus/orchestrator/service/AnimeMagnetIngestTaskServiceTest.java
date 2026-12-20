package com.medianexus.orchestrator.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.config.OpenListProperties;
import com.medianexus.orchestrator.dto.magnet.request.AnimeMagnetIngestTaskCreateRequest;
import com.medianexus.orchestrator.integration.openlist.OpenListClient;
import com.medianexus.orchestrator.integration.openlist.OpenListOfflineTaskInfo;
import com.medianexus.orchestrator.integration.openlist.OpenListLibraryOrganizer;
import com.medianexus.orchestrator.integration.openlist.OpenListFileInfo;
import com.medianexus.orchestrator.mapper.AnimeMagnetIngestTaskLogMapper;
import com.medianexus.orchestrator.mapper.AnimeMagnetIngestTaskMapper;
import com.medianexus.orchestrator.model.AnimeMagnetIngestTask;
import com.medianexus.orchestrator.model.User;
import com.medianexus.orchestrator.model.UserActionType;
import com.medianexus.orchestrator.support.IngestTargetFixtures;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.AutowiredAnnotationBeanPostProcessor;
import org.springframework.test.util.ReflectionTestUtils;

class AnimeMagnetIngestTaskServiceTest {

    private final AnimeMagnetIngestTaskMapper taskMapper = mock(AnimeMagnetIngestTaskMapper.class);
    private final AnimeMagnetIngestTaskLogMapper taskLogMapper = mock(AnimeMagnetIngestTaskLogMapper.class);
    private final TestAuthService authService = new TestAuthService();
    private final TestUserActionQuotaService quotaService = new TestUserActionQuotaService();
    private final MediaLibraryPresenceService mediaLibraryPresenceService = mock(MediaLibraryPresenceService.class);
    private final ControlledExecutor taskExecutor = new ControlledExecutor();
    private final IngestTaskNotifier notifier = mock(IngestTaskNotifier.class);
    private final AtomicReference<AnimeMagnetIngestTask> insertedTask = new AtomicReference<>();
    private final AnimeMagnetIngestTaskService service = new AnimeMagnetIngestTaskService(
            taskMapper,
            taskLogMapper,
            null,
            null,
            null,
            null,
            authService,
            quotaService,
            null,
            mediaLibraryPresenceService,
            taskExecutor,
            IngestTargetFixtures.legacy(),
            notifier
    );

    @BeforeEach
    void setUp() {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(new org.apache.ibatis.builder.MapperBuilderAssistant(
                new com.baomidou.mybatisplus.core.MybatisConfiguration(), ""), AnimeMagnetIngestTask.class);
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(new org.apache.ibatis.builder.MapperBuilderAssistant(
                new com.baomidou.mybatisplus.core.MybatisConfiguration(), ""), com.medianexus.orchestrator.model.AnimeMagnetIngestTaskLog.class);
        ReflectionTestUtils.setField(service, "strmDeliveryService", mock(StrmDeliveryService.class));
        User user = new User();
        user.setId(1L);
        user.setRole("USER");
        authService.currentUser = user;
        when(taskMapper.selectOne(any())).thenReturn(null);
        when(taskMapper.insert(any(AnimeMagnetIngestTask.class))).thenAnswer(invocation -> {
            insertedTask.set(invocation.getArgument(0));
            return 1;
        });
    }

    @Test void cloudRecheckRejectsMissingActiveAndCompletedDownloads() {
        var client = mock(OpenListClient.class);
        ReflectionTestUtils.setField(service, "openListClient", client);
        var task = new AnimeMagnetIngestTask();
        task.setOpenlistTaskId("remote");
        when(client.offlineTaskInfo("remote")).thenReturn(
                new com.medianexus.orchestrator.integration.openlist.OpenListOfflineTaskInfo("remote",4,"missing",0,null,""),
                new com.medianexus.orchestrator.integration.openlist.OpenListOfflineTaskInfo("remote",1,"running",50,null,""),
                new com.medianexus.orchestrator.integration.openlist.OpenListOfflineTaskInfo("remote",2,"complete",100,null,""),
                new com.medianexus.orchestrator.integration.openlist.OpenListOfflineTaskInfo("remote",7,"failed",0,null,""));
        assertThat(service.cloudStopped(task)).isFalse();
        assertThat(service.cloudStopped(task)).isFalse();
        assertThat(service.cloudStopped(task)).isFalse();
        assertThat(service.cloudStopped(task)).isTrue();
    }

    @Test void startupLeavesJournalOwnedAnimeWithItsDurableRecoveryInsteadOfBlockingAllDownloads() {
        var scheduler = mock(OfflineIngestScheduler.class);
        ReflectionTestUtils.setField(service, "offlineScheduler", scheduler);
        service.markUnfinishedTasksInterrupted();
        verify(taskMapper).selectList(org.mockito.ArgumentMatchers.argThat(query -> query.getSqlSegment().contains("NOT EXISTS")));
        verify(scheduler, never()).retainRestartClaim(anyString(), anyString(), anyString());
        @SuppressWarnings("rawtypes")
        ArgumentCaptor<com.baomidou.mybatisplus.core.conditions.Wrapper> update =
                ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.Wrapper.class);
        verify(taskMapper).update(update.capture());
        assertThat(update.getValue().getSqlSegment()).contains("NOT EXISTS", "library_organization_journal", "task_type='anime'");
    }

    @Test void startupRetainsUnjournaledAnimePathAndResourceKey() {
        var scheduler = mock(OfflineIngestScheduler.class);
        ReflectionTestUtils.setField(service, "offlineScheduler", scheduler);
        var task = new AnimeMagnetIngestTask();
        task.setId("original"); task.setStatus("DOWNLOADING"); task.setSavePath("/anime/title"); task.setMagnetHash("known-hash");
        when(taskMapper.selectList(any())).thenReturn(List.of(task));
        service.markUnfinishedTasksInterrupted();
        verify(scheduler).retainRestartClaim("anime:original", "/anime/title", "known-hash");
    }

    @Test
    void exposesOneExplicitSpringInjectionConstructor() {
        AutowiredAnnotationBeanPostProcessor processor = new AutowiredAnnotationBeanPostProcessor();

        assertThat(processor.determineCandidateConstructors(
                AnimeMagnetIngestTaskService.class,
                "animeMagnetIngestTaskService"
        )).hasSize(1);
    }

    @Test
    void recentTasksQueryFiltersManualSourcesBeforeLimit() {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
                new org.apache.ibatis.builder.MapperBuilderAssistant(
                        new com.baomidou.mybatisplus.core.MybatisConfiguration(),
                        ""
                ),
                AnimeMagnetIngestTask.class
        );
        service.listTasks();

        @SuppressWarnings("rawtypes")
        ArgumentCaptor<com.baomidou.mybatisplus.core.conditions.Wrapper> query =
                ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.Wrapper.class);
        verify(taskMapper).selectList(query.capture());
        assertThat(query.getValue().getSqlSegment())
                .contains("source_type", "IS NULL", "ORDER BY created_at DESC", "LIMIT 20");
    }

    @Test
    void createsAnimeTaskWithChineseFolderEvenWhenThemoviedbNameIsProvided() {
        AnimeMagnetIngestTaskService service = serviceWithAnimePathTemplate();

        service.createTask(new AnimeMagnetIngestTaskCreateRequest(
                "magnet:?xt=urn:btih:frierenhash",
                null,
                null,
                "葬送的芙莉莲",
                "葬送的芙莉莲",
                "Frieren: Beyond Journey's End",
                2,
                "Frieren: Beyond Journey's End",
                209867
        ));

        assertThat(insertedTask.get().getTitle()).isEqualTo("葬送的芙莉莲");
        assertThat(insertedTask.get().getBgmId()).isNull();
        assertThat(insertedTask.get().getName()).isEqualTo("Frieren: Beyond Journey's End");
        assertThat(insertedTask.get().getTmdbId()).isEqualTo(209867);
        assertThat(insertedTask.get().getSavePath()).isEqualTo("/pikpak/Media/Anime/葬送的芙莉莲/Season 02");
    }

    @Test
    void removesNewRetryAttemptWhenTaskSchedulingIsRejected() {
        taskExecutor.reject = true;

        assertThatThrownBy(() -> service.createRetryTask(
                originalTask(),
                "magnet:?xt=urn:btih:newhash",
                new TaskRetryReference("anime-group-1", "ANIME", "anime-1")
        ))
                .isInstanceOf(RejectedExecutionException.class);

        verify(taskLogMapper).delete(any());
        verify(taskMapper).deleteById(insertedTask.get().getId());
        org.mockito.Mockito.verifyNoInteractions(notifier);
    }

    @Test void animeMissingBytesStopsBeforeAnyOrganizationWrites() {
        var properties = new OpenListProperties(); properties.setAnimeRenameTemplate("{title} S{seasonFormat}E{episodeFormat}");
        properties.setAnimeExcludePatterns("");
        var client = mock(OpenListClient.class);
        when(client.normalizePath(anyString())).thenAnswer(call -> normalizePath(call.getArgument(0)));
        var task = animeTask();
        when(client.listFiles(task.getTempPath())).thenReturn(List.of(
                new OpenListFileInfo("[Group] Show - 01.mkv", null, false, task.getTempPath())));
        var organizer = mock(com.medianexus.orchestrator.service.organization.LibraryOrganizer.class);
        var worker = new AnimeMagnetIngestTaskService(taskMapper, taskLogMapper, client, properties,
                new AnimeEpisodeRenameService(properties), organizer, authService, quotaService, null,
                mediaLibraryPresenceService, taskExecutor, IngestTargetFixtures.legacy(), notifier);
        assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(worker, "organizeFiles", task)).hasMessageContaining("字节数");
        org.mockito.Mockito.verifyNoInteractions(organizer);
    }

    @Test void freezesAnimePlanAndCompletesOnlyAfterMatchingDeliveryOnce() {
        var properties = new OpenListProperties(); properties.setAnimeRenameTemplate("{title} S{seasonFormat}E{episodeFormat}");
        properties.setAnimeExcludePatterns("");
        var client = mock(OpenListClient.class);
        when(client.normalizePath(anyString())).thenAnswer(call -> normalizePath(call.getArgument(0)));
        when(client.joinPath(anyString(), anyString())).thenAnswer(call -> normalizePath(call.getArgument(0) + "/" + call.getArgument(1)));
        var task = animeTask(); task.setTempPath("/downloads/anime");
        when(client.listFiles(task.getTempPath())).thenReturn(List.of(new OpenListFileInfo("[Group] Show - 01.mkv", 1024L, false, task.getTempPath())));
        when(client.listFiles(task.getSavePath())).thenReturn(List.of(new OpenListFileInfo("old.mkv", 99L, false, task.getSavePath())));
        var worker = new AnimeMagnetIngestTaskService(taskMapper, taskLogMapper, client, properties,
                new AnimeEpisodeRenameService(properties), mock(com.medianexus.orchestrator.service.organization.LibraryOrganizer.class),
                authService, quotaService, null, mediaLibraryPresenceService, taskExecutor, IngestTargetFixtures.legacy(), notifier);
        var delivery = mock(StrmDeliveryService.class); ReflectionTestUtils.setField(worker, "strmDeliveryService", delivery);
        org.mockito.Mockito.doAnswer(call -> {
            ((Runnable) call.getArgument(4)).run();
            return null;
        }).when(delivery).enqueueAndCheckpoint(anyString(), anyString(), org.mockito.ArgumentMatchers.anyList(),
                any(), any(Runnable.class));
        when(taskMapper.selectById(task.getId())).thenReturn(task);
        when(taskMapper.update(any())).thenAnswer(call -> {
            com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<?> update = call.getArgument(0);
            var matcher = java.util.regex.Pattern.compile("(status|stage)=#\\{ew.paramNameValuePairs\\.(MPGENVAL\\d+)\\}").matcher(update.getSqlSet());
            while (matcher.find()) ReflectionTestUtils.setField(task, matcher.group(1), update.getParamNameValuePairs().get(matcher.group(2)));
            return 1;
        });
        Object result = ReflectionTestUtils.invokeMethod(worker, "organizeFiles", task);
        @SuppressWarnings("unchecked") var videos = (List<StrmDeliveryService.Video>) ReflectionTestUtils.getField(result, "videos");
        assertThat(videos).containsExactly(new StrmDeliveryService.Video(task.getSavePath() + "/Show S01E01.mkv", 1024L));
        ReflectionTestUtils.invokeMethod(worker, "enqueueDelivery", task, "upstream-id", result);
        var completion = new StrmDeliveryService.Completion("anime", task.getId(), "SUCCEEDED", 1, 0);
        verify(delivery).enqueueAndCheckpoint(eq("ANIME"), eq(task.getSavePath()), eq(videos), eq(completion), any(Runnable.class));
        assertThat(task.getStage()).isEqualTo("strm_delivery");
        verify(notifier, never()).animeCompleted(any());
        worker.onStrmDelivered(new StrmDeliveryService.Delivered(new StrmDeliveryService.Completion("series", task.getId(), "SUCCEEDED", 1, 0)));
        assertThat(task.getStatus()).isEqualTo("ORGANIZING");
        task.setStatus("INTERRUPTED");
        worker.onStrmDelivered(new StrmDeliveryService.Delivered(completion));
        worker.onStrmDelivered(new StrmDeliveryService.Delivered(completion));
        assertThat(task.getStatus()).isEqualTo("SUCCEEDED");
        verify(notifier, times(1)).animeCompleted(task);
    }

    @Test void animeRejectsEmptyWrongAndZeroByteManifestsWithoutEnqueue() throws Exception {
        var properties = new OpenListProperties(); var client = mock(OpenListClient.class);
        when(client.normalizePath(anyString())).thenAnswer(call -> normalizePath(call.getArgument(0)));
        var worker = new AnimeMagnetIngestTaskService(taskMapper, taskLogMapper, client, properties,
                new AnimeEpisodeRenameService(properties), null, authService, quotaService, null,
                mediaLibraryPresenceService, taskExecutor, IngestTargetFixtures.legacy(), notifier);
        var delivery = mock(StrmDeliveryService.class); ReflectionTestUtils.setField(worker, "strmDeliveryService", delivery);
        when(taskMapper.update(any())).thenReturn(1);
        var task = animeTask(); when(taskMapper.selectById(task.getId())).thenReturn(task);
        var type = java.util.Arrays.stream(AnimeMagnetIngestTaskService.class.getDeclaredClasses())
                .filter(value -> value.getSimpleName().equals("OrganizeResult")).findFirst().orElseThrow();
        var constructor = type.getDeclaredConstructor(int.class, int.class, List.class); constructor.setAccessible(true);
        for (var videos : List.of(List.<StrmDeliveryService.Video>of(),
                List.of(new StrmDeliveryService.Video("/downloads/wrong.mkv", 1024L)),
                List.of(new StrmDeliveryService.Video(task.getSavePath() + "/Show.mkv", 0L))))
            ReflectionTestUtils.invokeMethod(worker, "enqueueDelivery", task, "upstream-id", constructor.newInstance(1, 0, videos));
        org.mockito.Mockito.verifyNoInteractions(delivery);
        verify(notifier, never()).animeCompleted(any());
        task.setStage("delivery_failed");
        assertThatThrownBy(() -> worker.createRetryTask(task, "magnet:?xt=urn:btih:new", null)).hasMessageContaining("无需重新下载");
    }

    @Test void animeDeliveryFailurePreservesFilesAndIsNotSuccess() {
        var task = animeTask(); task.setStatus("ORGANIZING"); task.setStage("strm_delivery");
        when(taskMapper.selectById(task.getId())).thenReturn(task); when(taskMapper.update(any())).thenReturn(1);
        service.onStrmDeliveryFailed(new StrmDeliveryService.Failed(
                new StrmDeliveryService.Completion("anime", task.getId(), "SUCCEEDED", 2, 1), "wrong STRM content"));
        var update = ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper.class);
        verify(taskMapper).update(update.capture());
        assertThat(update.getValue().getParamNameValuePairs().values()).contains("FAILED", "delivery_failed");
        verify(notifier, never()).animeCompleted(any());
    }
    @Test
    void animePreservesUnmatchedAndForeignSubtitlesEvenInsideDeletedAuxiliaryDirectory() {
        OpenListProperties properties = new OpenListProperties();
        properties.setAnimeRenameTemplate("{title} S{seasonFormat}E{episodeFormat}");
        properties.setAnimeExcludePatterns("特别篇,总集");
        OpenListClient client = mock(OpenListClient.class);
        when(client.normalizePath(anyString())).thenAnswer(invocation -> normalizePath(invocation.getArgument(0)));
        when(client.joinPath(anyString(), anyString())).thenAnswer(invocation ->
                normalizePath(invocation.getArgument(0) + "/" + invocation.getArgument(1)));
        String root = "/anime/Show/Season 01";
        when(client.listFiles(root)).thenReturn(List.of(
                new OpenListFileInfo("[Group] Show - 01.mkv", 1024L, false, root),
                new OpenListFileInfo("unknown.srt", 64L, false, root),
                new OpenListFileInfo("Scans", null, true, root)));
        when(client.findFiles(root)).thenReturn(List.of(
                new OpenListFileInfo("unknown.srt", 64L, false, root),
                new OpenListFileInfo("arbitrary.srt", 64L, false, root + "/Scans/nested"),
                new OpenListFileInfo("[Group] Show - 01.2160p.chs.srt", 64L, false, root + "/subs"),
                new OpenListFileInfo("[Group] Show - 01.尝鲜版.chs.srt", 64L, false, root + "/subs"),
                new OpenListFileInfo("[Group] Show - 01.jpn.srt", 64L, false, root + "/简体"),
                new OpenListFileInfo("[Group] Show - 02.chs.srt", 64L, false, root + "/subs")));
        java.util.concurrent.atomic.AtomicReference<com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan> plan =
                new java.util.concurrent.atomic.AtomicReference<>();
        AnimeMagnetIngestTaskService service = new AnimeMagnetIngestTaskService(
                taskMapper, taskLogMapper, client, properties, new AnimeEpisodeRenameService(properties),
                (organization, observer) -> plan.set(organization), authService, quotaService, null,
                mediaLibraryPresenceService, taskExecutor, IngestTargetFixtures.legacy(), notifier);

        ReflectionTestUtils.invokeMethod(service, "organizeFiles", animeTask());

        assertThat(plan.get().deletions()).isEmpty();
        assertThat(plan.get().renames()).hasSize(1);
        assertThat(plan.get().cleanupExcludedDirectories()).contains(root + "/Scans", root + "/Scans/nested", root + "/subs");
    }

    @Test
    void animeOrganizeDeletesAuxiliaryDirectoriesWithoutScanningThemWhenRootHasEpisodes() {
        OpenListProperties properties = new OpenListProperties();
        properties.setAnimeRenameTemplate("{title} S{seasonFormat}E{episodeFormat}");
        properties.setAnimeExcludePatterns("特别篇,\\d-\\d,总集");
        OpenListClient openListClient = mock(OpenListClient.class);
        when(openListClient.normalizePath(anyString())).thenAnswer(invocation -> normalizePath(invocation.getArgument(0)));
        when(openListClient.joinPath(anyString(), anyString())).thenAnswer(invocation ->
                normalizePath(invocation.getArgument(0) + "/" + invocation.getArgument(1)));
        when(openListClient.listFiles("/anime/Show/Season 01")).thenReturn(List.of(
                new OpenListFileInfo("[Group] Show - 01.mkv", 1024L, false, "/anime/Show/Season 01"),
                new OpenListFileInfo("[Group] Show - 01.ass", 64L, false, "/anime/Show/Season 01"),
                new OpenListFileInfo("Scans", null, true, "/anime/Show/Season 01"),
                new OpenListFileInfo("CDs", null, true, "/anime/Show/Season 01"),
                new OpenListFileInfo("NCOP", null, true, "/anime/Show/Season 01")
        ));

        AnimeMagnetIngestTaskService service = new AnimeMagnetIngestTaskService(
                taskMapper,
                taskLogMapper,
                openListClient,
                properties,
                new AnimeEpisodeRenameService(properties),
                new OpenListLibraryOrganizer(openListClient),
                authService,
                quotaService,
                null,
                mediaLibraryPresenceService,
                taskExecutor,
                IngestTargetFixtures.legacy(),
                notifier
        );

        ReflectionTestUtils.invokeMethod(service, "organizeFiles", animeTask());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> deletedNames = ArgumentCaptor.forClass(List.class);
        verify(openListClient).remove(eq("/anime/Show/Season 01"), deletedNames.capture());
        assertThat(deletedNames.getValue()).containsExactly("Scans", "CDs", "NCOP");
        verify(openListClient, never()).listFiles("/anime/Show/Season 01/Scans");
        verify(openListClient, never()).listFiles("/anime/Show/Season 01/CDs");
        verify(openListClient, never()).listFiles("/anime/Show/Season 01/NCOP");
    }


    @Test
    void animeOrganizeSplitsLargeRenameAndMoveBatches() {
        OpenListProperties properties = new OpenListProperties();
        properties.setAnimeRenameTemplate("{title} S{seasonFormat}E{episodeFormat}");
        properties.setAnimeExcludePatterns("特别篇,\\d-\\d,总集");
        OpenListClient openListClient = mock(OpenListClient.class);
        when(openListClient.normalizePath(anyString())).thenAnswer(invocation -> normalizePath(invocation.getArgument(0)));
        when(openListClient.joinPath(anyString(), anyString())).thenAnswer(invocation ->
                normalizePath(invocation.getArgument(0) + "/" + invocation.getArgument(1)));
        List<OpenListFileInfo> releaseFiles = new ArrayList<>();
        for (int episode = 1; episode <= 25; episode++) {
            releaseFiles.add(new OpenListFileInfo(
                    String.format("[Group] Show - %02d.mkv", episode),
                    1024L,
                    false,
                    "/anime/Show/Season 01/Release"
            ));
        }
        when(openListClient.listFiles("/anime/Show/Season 01")).thenReturn(List.of(
                new OpenListFileInfo("Release", null, true, "/anime/Show/Season 01")
        ));
        when(openListClient.listFiles("/anime/Show/Season 01/Release")).thenReturn(releaseFiles);

        AnimeMagnetIngestTaskService service = new AnimeMagnetIngestTaskService(
                taskMapper,
                taskLogMapper,
                openListClient,
                properties,
                new AnimeEpisodeRenameService(properties),
                new OpenListLibraryOrganizer(openListClient),
                authService,
                quotaService,
                null,
                mediaLibraryPresenceService,
                taskExecutor,
                IngestTargetFixtures.legacy(),
                notifier
        );

        ReflectionTestUtils.invokeMethod(service, "organizeFiles", animeTask());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> renameBatches = ArgumentCaptor.forClass(Map.class);
        verify(openListClient, times(3)).batchRename(eq("/anime/Show/Season 01/Release"), renameBatches.capture());
        assertThat(renameBatches.getAllValues()).extracting(Map::size).containsExactly(10, 10, 5);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> moveBatches = ArgumentCaptor.forClass(List.class);
        verify(openListClient, times(3)).move(
                eq("/anime/Show/Season 01/Release"),
                eq("/anime/Show/Season 01"),
                moveBatches.capture()
        );
        assertThat(moveBatches.getAllValues()).extracting(List::size).containsExactly(10, 10, 5);
    }

    private AnimeMagnetIngestTask originalTask() {
        AnimeMagnetIngestTask task = new AnimeMagnetIngestTask();
        task.setId("anime-1");
        task.setBgmId("1234");
        task.setBgmUrl("https://bgm.tv/subject/1234");
        task.setTitle("Anime");
        task.setNameCn("Anime CN");
        task.setName("Anime Original");
        task.setSeasonNumber(1);
        task.setSavePath("/anime/Anime/Season 01");
        task.setAttemptGroupId("anime-group-1");
        task.setCreatedAt(LocalDateTime.parse("2026-07-01T10:00:00"));
        task.setUpdatedAt(LocalDateTime.parse("2026-07-01T10:00:00"));
        return task;
    }

    private AnimeMagnetIngestTask animeTask() {
        AnimeMagnetIngestTask task = new AnimeMagnetIngestTask();
        task.setId("anime-1");
        task.setTitle("Show");
        task.setSeasonNumber(1);
        task.setSavePath("/anime/Show/Season 01");
        task.setTempPath("/anime/Show/Season 01");
        return task;
    }

    private static String normalizePath(String path) {
        String normalized = path == null ? "" : path.trim().replaceAll("/{2,}", "/");
        if (!normalized.startsWith("/")) {
            normalized = "/" + normalized;
        }
        if (normalized.length() > 1 && normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }

    @Test void bridgeEpisodePlansOnlyExpectedVideoAndRetainsUnknownFiles() {
        var setup = episodePlanner(List.of("[Group] Show - 02.mkv", "readme.txt", "[Group] Show - 03.chs.ass"));
        ReflectionTestUtils.invokeMethod(setup.worker(), "organizeEpisodeFiles", setup.task());
        var plan = ArgumentCaptor.forClass(com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.class);
        verify(setup.journal()).organize(eq("anime"), eq(setup.task().getId()), plan.capture(), eq(1), eq(2), eq(1), eq(42), eq(1), any(), any());
        verify(setup.journal()).refreshAfterOrganization("anime", setup.task().getId());
        assertThat(plan.getValue().expectedTargetNames()).containsExactly("Show S01E03.mkv");
        assertThat(plan.getValue().moves()).hasSize(1);
        assertThat(plan.getValue().deletions()).isEmpty();
        assertThat(plan.getValue().cleanupExcludedDirectories()).contains(setup.task().getTempPath());
    }

    @Test void stagedPendingAnimeWithReceiptOrErrorCannotSubmitAgain() {
        ReflectionTestUtils.setField(service, "manualPaths", new ManualIngestPaths(false, null, null, null));
        var task = animeTask();
        task.setTempPath("/B/MediaNexus-Ingest/" + task.getId());
        task.setStatus("PENDING");
        when(taskMapper.selectList(any())).thenReturn(List.of(task));
        task.setOpenlistTaskId("pat:original");
        service.resumeManualTasks();
        task.setOpenlistTaskId(null);
        task.setErrorMessage("unresolved");
        service.resumeManualTasks();
        assertThat(taskExecutor.executions).isZero();
        task.setErrorMessage(null);
        service.resumeManualTasks();
        assertThat(taskExecutor.executions).isOne();
    }

    @Test void stagedAnimeClaimsLibraryAndRecoversReceiptWithoutSubmittingAgain() {
        var setup = episodePlanner(List.of());
        var task = setup.task();
        task.setSourceType("MANUAL");
        task.setStatus("PENDING");
        task.setMagnetHash("hash");
        task.setMagnet("fixture");
        task.setTempPath("/B/MediaNexus-Ingest/" + task.getId());
        when(taskMapper.selectById(task.getId())).thenReturn(task);
        var scheduler = mock(OfflineIngestScheduler.class);
        ReflectionTestUtils.setField(setup.worker(), "offlineScheduler", scheduler);
        ReflectionTestUtils.setField(setup.worker(), "manualPaths", new ManualIngestPaths(false, null, null, null));
        ReflectionTestUtils.invokeMethod(setup.worker(), "runTask", task.getId());
        var callback = ArgumentCaptor.forClass(OfflineIngestScheduler.Download.class);
        verify(scheduler).scheduleTask(eq("PENDING"), eq(null), eq(task.getSavePath()), eq("hash"), eq(java.time.Duration.ofMinutes(9)), any(), callback.capture());
        var download = callback.getValue();
        download.prepare();
        verify(setup.journal()).prepareManual("anime", task.getId(), task.getTempPath(), task.getSavePath(), "ANIME");
        when(setup.client().addOfflineDownload(task.getTempPath(), "fixture")).thenReturn("pat:original");
        download.recoverSubmittedCheckpoint(download.submit());
        verify(taskMapper, times(2)).update(any());
        download.organize("pat:original");
        verify(setup.client()).addOfflineDownload(anyString(), anyString());
        verify(setup.journal()).startManual(eq("anime"), eq(task.getId()), eq("hash"), any(),
                eq(task.getTempPath()), eq(task.getSavePath()), any());
    }

    @Test void manualAnimeSeasonUsesPatJournalInsteadOfCd2Organizer() {
        var setup = episodePlanner(List.of("Show - 02.mkv"));
        setup.task().setSourceType("MANUAL");
        when(setup.client().usesPat(setup.task().getSavePath())).thenReturn(true);
        ReflectionTestUtils.invokeMethod(setup.worker(), "organizeFiles", setup.task());
        verify(setup.journal()).organize(eq("anime"), eq(setup.task().getId()), any(), anyInt(), anyInt(), anyInt(),
                eq(42), eq(1), any(), any());
        verify(setup.organizer(), never()).organize(any(), any());
    }

    @Test void bridgeEpisodeRejectsWrongMultipleDecimalAndOccupiedVideoWithoutWrites() {
        for (var names : List.of(List.of("Show - 03.mkv"), List.of("Show - 02.mkv", "Show - 03.mkv"),
                List.of("Show - 02.5.mkv"), List.of("Show - 01-02.mkv"))) {
            var setup = episodePlanner(names);
            assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(setup.worker(), "organizeEpisodeFiles", setup.task()))
                    .isInstanceOf(IllegalStateException.class);
            org.mockito.Mockito.verifyNoInteractions(setup.organizer());
        }
        var setup = episodePlanner(List.of("Show - 02.mkv"));
        when(setup.client().listFiles(setup.task().getSavePath())).thenReturn(List.of(
                new OpenListFileInfo("show S01e03.MKV", 1024L, false, setup.task().getSavePath())));
        assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(setup.worker(), "organizeEpisodeFiles", setup.task()))
                .hasMessageContaining("already exists");
        org.mockito.Mockito.verifyNoInteractions(setup.organizer());
    }

    @Test void bridgeEpisodeRecoveryResumesSameTaskOnlyOnOrganizationLaneAndFreezesFailure() {
        var setup = episodePlanner(List.of("Show - 02.mkv"));
        var scheduler = prepareEpisodeRecovery(setup);
        var callback = ArgumentCaptor.forClass(Runnable.class);

        var queued = setup.worker().recoverEpisodeOrganization(setup.task().getId());

        assertThat(queued.taskId()).isEqualTo(setup.task().getId());
        assertThat(queued.status()).isEqualTo("QUEUED");
        verify(scheduler).enqueueOrganizationRecovery(eq("anime:" + setup.task().getId()), eq(setup.task().getId()),
                eq(setup.task().getTempPath()), eq("hash"), callback.capture());
        verify(setup.journal(), never()).organize(anyString(), anyString(), any(), anyInt(), anyInt(), anyInt(), anyInt(), any(), any(), any());
        callback.getValue().run();

        verify(setup.client()).requireOrganizationQueuesQuiet(setup.task().getSavePath());
        var evidence = ArgumentCaptor.forClass(OrganizationRecoveryJournal.FrozenTaskEvidence.class);
        verify(setup.journal()).organize(eq("anime"), eq(setup.task().getId()), any(), eq(1), eq(0), eq(1),
                eq(42), eq(1), eq("hash"), evidence.capture());
        assertThat(evidence.getValue().originalStatus()).isEqualTo("FAILED");
        assertThat(evidence.getValue().releaseFileEvidence()).contains("original_stage=failed", "original_error=filename parse failed");
        verify(setup.journal()).refreshAfterOrganization("anime", setup.task().getId());
        var query = ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper.class);
        verify(taskLogMapper, times(2)).selectCount(query.capture());
        assertThat(query.getValue().getSqlSegment()).contains("task_id", "stage", "message");
        assertThat(query.getValue().getParamNameValuePairs().values()).contains(
                setup.task().getId(), "organizing", "离线下载完成，开始整理文件");
        var logs = ArgumentCaptor.forClass(com.medianexus.orchestrator.model.AnimeMagnetIngestTaskLog.class);
        verify(taskLogMapper).insert(logs.capture());
        assertThat(logs.getValue().getDetail()).contains("original_status=FAILED", "filename parse failed");
        verifyNoEpisodeRedownload(setup, scheduler);
    }

    @Test void bridgeEpisodeRecoveryAdoptsCompletedTaskIfJournalCreationWasInterrupted() {
        var setup = episodePlanner(List.of("Show - 02.mkv"));
        var scheduler = prepareEpisodeRecovery(setup);
        setup.task().setStatus("ORGANIZING"); setup.task().setStage("strm_delivery");
        assertThat(setup.worker().recoverEpisodeOrganization(setup.task().getId()).status()).isEqualTo("QUEUED");
        verify(scheduler).enqueueOrganizationRecovery(eq("anime:" + setup.task().getId()), eq(setup.task().getId()),
                eq(setup.task().getTempPath()), eq("hash"), any());
        verifyNoEpisodeRedownload(setup, scheduler);
    }

    @Test void interruptedEpisodeRequiresExactCompletedCloudTaskBeforeRecovery() {
        var setup = episodePlanner(List.of("Show - 02.mkv"));
        var scheduler = prepareEpisodeRecovery(setup);
        setup.task().setStatus("INTERRUPTED");
        setup.task().setOpenlistTaskId("pat:media:test");
        setup.task().setErrorMessage("[OFFLINE_UNRESOLVED] 服务重启");
        when(taskLogMapper.selectCount(any())).thenReturn(0L);
        when(setup.client().offlineTaskInfo("pat:media:test")).thenReturn(
                new OpenListOfflineTaskInfo("pat:media:test", 4, "missing", 0, null, ""),
                new OpenListOfflineTaskInfo("pat:media:other", 2, "PHASE_TYPE_COMPLETE", 100, null, ""),
                new OpenListOfflineTaskInfo("pat:media:test", 1, "PHASE_TYPE_RUNNING", 99, null, ""),
                new OpenListOfflineTaskInfo("pat:media:test", 2, "PHASE_TYPE_COMPLETE", 100, null, ""));
        for (int i = 0; i < 3; i++)
            assertThatThrownBy(() -> setup.worker().recoverEpisodeOrganization(setup.task().getId()))
                    .hasMessageContaining("下载完成证据");
        org.mockito.Mockito.verifyNoInteractions(scheduler);
        assertThat(setup.worker().recoverEpisodeOrganization(setup.task().getId()).status()).isEqualTo("QUEUED");
        verifyNoEpisodeRedownload(setup, scheduler);
    }

    @Test void bridgeEpisodeRecoveryRequiresAdminAndCompletedDownloadEvidence() {
        var setup = episodePlanner(List.of("Show - 02.mkv"));
        var scheduler = prepareEpisodeRecovery(setup);
        authService.currentUser.setRole("USER");
        assertThatThrownBy(() -> setup.worker().recoverEpisodeOrganization(setup.task().getId()))
                .hasMessageContaining("仅管理员");
        org.mockito.Mockito.verifyNoInteractions(scheduler, setup.journal());
        authService.currentUser.setRole("ADMIN");
        when(taskLogMapper.selectCount(any())).thenReturn(0L);
        assertThatThrownBy(() -> setup.worker().recoverEpisodeOrganization(setup.task().getId()))
                .hasMessageContaining("下载完成证据");
        org.mockito.Mockito.verifyNoInteractions(scheduler);
        verifyNoEpisodeRedownload(setup, scheduler);
    }

    @Test void bridgeEpisodeRecoveryRejectsReceiptMismatchAndMissingReceipt() {
        for (String mismatch : List.of("missing", "task", "hash", "tmdb", "season", "episode")) {
            var setup = episodePlanner(List.of("Show - 02.mkv"));
            var scheduler = prepareEpisodeRecovery(setup);
            var receipt = new com.medianexus.orchestrator.mapper.AutoBangumiReceiptMapper.Receipt(
                    mismatch.equals("task") ? "another-task" : setup.task().getId(), "oracle-ab", "109",
                    mismatch.equals("hash") ? "other-hash" : "hash", 2, 1, mismatch.equals("episode") ? 4 : 3,
                    mismatch.equals("tmdb") ? 43 : 42, mismatch.equals("season") ? 2 : 1);
            when(setup.receipts().find(setup.task().getId())).thenReturn(mismatch.equals("missing") ? null : receipt);
            assertThatThrownBy(() -> setup.worker().recoverEpisodeOrganization(setup.task().getId()))
                    .hasMessageContaining("凭据不匹配");
            org.mockito.Mockito.verifyNoInteractions(scheduler);
            verify(setup.journal(), never()).organize(anyString(), anyString(), any(), anyInt(), anyInt(), anyInt(), anyInt(), any(), any(), any());
            verifyNoEpisodeRedownload(setup, scheduler);
        }
    }

    @Test void bridgeEpisodeRecoveryReturnsExistingJournalWithoutAdmissionOrPlanning() {
        var setup = episodePlanner(List.of("Show - 02.mkv"));
        var scheduler = prepareEpisodeRecovery(setup);
        setup.task().setStatus("ORGANIZING");
        var existing = new OrganizationRecoveryJournal.RecoveryStatus("anime", setup.task().getId(), "FILES", "WAITING", 1, 0L, null);
        when(setup.journal().status("anime", setup.task().getId())).thenReturn(existing);
        assertThat(setup.worker().recoverEpisodeOrganization(setup.task().getId())).isSameAs(existing);
        org.mockito.Mockito.verifyNoInteractions(scheduler);
        verify(setup.receipts(), never()).find(anyString());
        verifyNoEpisodeRedownload(setup, scheduler);
    }

    @Test void bridgeEpisodeRecoveryRechecksEvidenceInsideLaneBeforeAnyFiles() {
        var setup = episodePlanner(List.of("Show - 02.mkv"));
        var scheduler = prepareEpisodeRecovery(setup);
        var callback = ArgumentCaptor.forClass(Runnable.class);
        setup.worker().recoverEpisodeOrganization(setup.task().getId());
        verify(scheduler).enqueueOrganizationRecovery(anyString(), anyString(), anyString(), anyString(), callback.capture());
        when(taskLogMapper.selectCount(any())).thenReturn(0L);
        callback.getValue().run();
        verify(scheduler).refuseOrganizationAdmission("anime:" + setup.task().getId(), setup.task().getTempPath(), "hash");
        verify(setup.client(), never()).findFiles(anyString());
        verify(taskMapper).update(any());
        verifyNoEpisodeRedownload(setup, scheduler);
    }

    @Test void bridgeEpisodeRecoveryRetainsClaimWhenJournalMayHaveBeenCommitted() {
        for (boolean unreadable : List.of(false, true)) {
            var setup = episodePlanner(List.of("Show - 02.mkv"));
            var scheduler = prepareEpisodeRecovery(setup);
            var callback = ArgumentCaptor.forClass(Runnable.class);
            setup.worker().recoverEpisodeOrganization(setup.task().getId());
            verify(scheduler).enqueueOrganizationRecovery(anyString(), anyString(), anyString(), anyString(), callback.capture());
            org.mockito.Mockito.doThrow(new IllegalStateException("journal checkpoint unavailable"))
                    .when(setup.journal()).organize(anyString(), anyString(), any(), anyInt(), anyInt(), anyInt(), anyInt(), any(), any(), any());
            var persisted = new OrganizationRecoveryJournal.RecoveryStatus("anime", setup.task().getId(), "FILES", "WAITING", 1, 0L, null);
            var status = when(setup.journal().status("anime", setup.task().getId())).thenReturn(null);
            if (unreadable) status.thenThrow(new IllegalStateException("database unavailable"));
            else status.thenReturn(persisted);
            callback.getValue().run();
            verify(scheduler, never()).refuseOrganizationAdmission(anyString(), anyString(), anyString());
            verifyNoEpisodeRedownload(setup, scheduler);
        }
    }

    @Test void bridgeEpisodeRecoveryHonorsSchedulerPauseAndClaimRejection() {
        var setup = episodePlanner(List.of("Show - 02.mkv"));
        var scheduler = prepareEpisodeRecovery(setup);
        org.mockito.Mockito.doThrow(new RejectedExecutionException("UNKNOWN pause or claim conflict"))
                .when(scheduler).enqueueOrganizationRecovery(anyString(), anyString(), anyString(), anyString(), any());
        assertThatThrownBy(() -> setup.worker().recoverEpisodeOrganization(setup.task().getId()))
                .isInstanceOf(RejectedExecutionException.class);
        verify(scheduler, never()).refuseOrganizationAdmission(anyString(), anyString(), anyString());
        verify(taskMapper, never()).update(any());
        verifyNoEpisodeRedownload(setup, scheduler);
    }

    @Test void bridgeEpisodeRecoveryRejectsNonAbAndActiveTasks() {
        var setup = episodePlanner(List.of("Show - 02.mkv"));
        var scheduler = prepareEpisodeRecovery(setup);
        setup.task().setSourceType("MANUAL");
        assertThatThrownBy(() -> setup.worker().recoverEpisodeOrganization(setup.task().getId()))
                .hasMessageContaining("AutoBangumi");
        setup.task().setSourceType("AUTOBANGUMI"); setup.task().setStatus("DOWNLOADING");
        assertThatThrownBy(() -> setup.worker().recoverEpisodeOrganization(setup.task().getId()))
                .hasMessageContaining("原任务状态");
        org.mockito.Mockito.verifyNoInteractions(scheduler);
        verifyNoEpisodeRedownload(setup, scheduler);
    }

    @Test void bridgeEpisodeRecoveryPlanningCollisionFailsSameTaskWithoutJournalOrRedownload() {
        var setup = episodePlanner(List.of("Show - 02.mkv"));
        var scheduler = prepareEpisodeRecovery(setup);
        setup.task().setStatus("INTERRUPTED");
        when(setup.client().listFiles(setup.task().getSavePath())).thenReturn(List.of(
                new OpenListFileInfo("Show S01E03.mkv", 1024L, false, setup.task().getSavePath())));
        var callback = ArgumentCaptor.forClass(Runnable.class);
        setup.worker().recoverEpisodeOrganization(setup.task().getId());
        verify(scheduler).enqueueOrganizationRecovery(anyString(), anyString(), anyString(), anyString(), callback.capture());
        callback.getValue().run();
        verify(scheduler).refuseOrganizationAdmission("anime:" + setup.task().getId(), setup.task().getTempPath(), "hash");
        verify(setup.journal(), never()).organize(anyString(), anyString(), any(), anyInt(), anyInt(), anyInt(), anyInt(), any(), any(), any());
        var update = ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper.class);
        verify(taskMapper).update(update.capture());
        assertThat(update.getValue().getSqlSegment()).contains("id");
        assertThat(update.getValue().getParamNameValuePairs().values()).contains("FAILED", setup.task().getId());
        verifyNoEpisodeRedownload(setup, scheduler);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"INTERRUPTED", "FAILED"})
    void bridgeQueuedEpisodeResumesOnlyNeverSubmittedOriginalTaskInIsolatedDirectory(String status) {
        var setup=episodePlanner(List.of("Show - 02.mkv"));
        var scheduler=prepareEpisodeRecovery(setup);
        setup.task().setStatus(status); setup.task().setOpenlistTaskId(null);
        when(taskLogMapper.selectCount(any())).thenReturn(0L);
        assertThat(setup.worker().resumeQueuedEpisode(setup.task().getId())).isEqualTo(setup.task().getId());
        assertThat(taskExecutor.executions).isEqualTo(1);
        verify(taskMapper,never()).insert(any(AnimeMagnetIngestTask.class));
        verify(setup.receipts(),never()).insert(any());
        var claim = ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper.class);
        verify(taskMapper).update(claim.capture());
        assertThat(claim.getValue().getSqlSegment()).contains("status", "openlist_task_id");
        assertThat(claim.getValue().getParamNameValuePairs().values()).contains(status, setup.task().getId(), "PENDING");
        setup.task().setStatus("PENDING"); // 模拟调度线程重新读取已认领的持久任务。
        ReflectionTestUtils.invokeMethod(setup.worker(),"runTask",setup.task().getId());
        verify(scheduler).scheduleTask(eq("PENDING"),eq(null),eq(setup.task().getTempPath()),eq("hash"),eq(java.time.Duration.ofHours(8)),any(),any());
        verify(setup.client(),never()).addOfflineDownload(anyString(),anyString());
    }

    @Test void restartContinuesBackfillWithItsExistingRemoteDownload() {
        var setup = episodePlanner(List.of("Show - 02.mkv"));
        var scheduler = prepareEpisodeRecovery(setup);
        var task = setup.task();
        task.setStatus("DOWNLOADING");
        task.setStage("downloading");
        task.setErrorMessage(null);
        task.setReleaseGuid("anime-backfill:batch");
        task.setOpenlistTaskId("remote-download");
        when(taskMapper.selectList(any())).thenReturn(List.of(task));
        taskExecutor.runImmediately = true;
        setup.worker().resumeBackfills();
        verify(scheduler).scheduleTask(eq("DOWNLOADING"), eq("remote-download"), eq(task.getTempPath()),
                eq("hash"), eq(java.time.Duration.ofMinutes(9)), any(), any());
        verify(setup.client(), never()).addOfflineDownload(anyString(), anyString());
        verify(taskMapper, never()).insert(any(AnimeMagnetIngestTask.class));
    }

    @Test void bridgeQueuedEpisodeWithSubmissionEvidenceCannotBeReplayed() {
        var setup=episodePlanner(List.of("Show - 02.mkv"));
        prepareEpisodeRecovery(setup);setup.task().setStatus("INTERRUPTED");
        assertThatThrownBy(()->setup.worker().resumeQueuedEpisode(setup.task().getId())).hasMessageContaining("从未提交");
        assertThat(taskExecutor.executions).isZero();
        verify(taskMapper,never()).update(any());
    }

    private OfflineIngestScheduler prepareEpisodeRecovery(EpisodePlanner setup) {
        authService.currentUser.setRole("ADMIN");
        setup.task().setStatus("FAILED"); setup.task().setStage("failed");
        setup.task().setErrorMessage("filename parse failed"); setup.task().setMagnetHash("hash");
        when(taskMapper.selectById(setup.task().getId())).thenReturn(setup.task());
        when(taskLogMapper.selectCount(any())).thenReturn(1L);
        var scheduler = mock(OfflineIngestScheduler.class);
        ReflectionTestUtils.setField(setup.worker(), "offlineScheduler", scheduler);
        return scheduler;
    }

    private void verifyNoEpisodeRedownload(EpisodePlanner setup, OfflineIngestScheduler scheduler) {
        verify(setup.client(), never()).addOfflineDownload(anyString(), anyString());
        verify(taskMapper, never()).insert(any(AnimeMagnetIngestTask.class));
        verify(setup.receipts(), never()).insert(any());
        verify(scheduler, never()).enqueue(anyString(), anyString(), any(), any(), any());
        assertThat(taskExecutor.executions).isZero();
    }

    @Test void bridgePersistsIsolatedTaskWithoutSeasonAbsenceCheckOrAutomaticQueueReplay() {
        var worker = serviceWithAnimePathTemplate();
        String id = java.util.UUID.randomUUID().toString();
        var binding = new com.medianexus.orchestrator.config.AutoBangumiBridgeConfig.Binding("oracle-ab", "109", "Show", "Original", 42, 1, 0, 1L);
        var task = worker.persistEpisodeTask(id, authService.currentUser, binding, "magnet:?xt=urn:btih:hash", "hash", "Show - 02");
        assertThat(task.getSourceType()).isEqualTo("AUTOBANGUMI");
        assertThat(task.getTempPath()).isEqualTo(task.getSavePath() + "/autobangumi-" + id);
        verifyNoSeasonAbsenceCheck();
        taskExecutor.reject = true;
        worker.scheduleEpisodeTask(id);
        verify(taskMapper, never()).deleteById(id);
        verify(taskMapper).update(any());
    }
    private void verifyNoSeasonAbsenceCheck() { org.mockito.Mockito.verifyNoInteractions(mediaLibraryPresenceService); }

    private EpisodePlanner episodePlanner(List<String> names) {
        var properties = new OpenListProperties(); properties.setAnimeRenameTemplate("{title} S{seasonFormat}E{episodeFormat}");
        properties.setAnimeExcludePatterns("");
        properties.setAutobangumiFollowTimeout(java.time.Duration.ofHours(8));
        properties.setOfflineTimeout(java.time.Duration.ofMinutes(9));
        var client = mock(OpenListClient.class);
        when(client.normalizePath(anyString())).thenAnswer(call -> normalizePath(call.getArgument(0)));
        when(client.joinPath(anyString(), anyString())).thenAnswer(call -> normalizePath(call.getArgument(0) + "/" + call.getArgument(1)));
        var task = animeTask(); task.setId(java.util.UUID.randomUUID().toString()); task.setSourceType("AUTOBANGUMI"); task.setTmdbId(42);
        task.setTempPath(task.getSavePath() + "/autobangumi-" + task.getId());
        var files = names.stream().map(name -> new OpenListFileInfo(name, 1024L, false, task.getTempPath())).toList();
        when(client.findFiles(task.getTempPath(), true)).thenReturn(files);
        when(client.listFiles(task.getTempPath())).thenReturn(files);
        when(client.listFiles(task.getSavePath())).thenReturn(List.of());
        var organizer = mock(com.medianexus.orchestrator.service.organization.LibraryOrganizer.class);
        var worker = new AnimeMagnetIngestTaskService(taskMapper, taskLogMapper, client, properties,
                new AnimeEpisodeRenameService(properties), organizer, authService, quotaService, null,
                mediaLibraryPresenceService, taskExecutor, IngestTargetFixtures.legacy(), notifier);
        var receipts = mock(com.medianexus.orchestrator.mapper.AutoBangumiReceiptMapper.class);
        when(receipts.find(task.getId())).thenReturn(new com.medianexus.orchestrator.mapper.AutoBangumiReceiptMapper.Receipt(
                task.getId(), "oracle-ab", "109", "hash", 2, 1, 3, 42, 1));
        ReflectionTestUtils.setField(worker, "bridgeReceipts", receipts);
        var journal = mock(OrganizationRecoveryJournal.class);
        ReflectionTestUtils.setField(worker, "organizationJournal", journal);
        when(taskMapper.update(any())).thenReturn(1);
        return new EpisodePlanner(worker, task, client, organizer, journal, receipts);
    }
    private record EpisodePlanner(AnimeMagnetIngestTaskService worker, AnimeMagnetIngestTask task,
            OpenListClient client, com.medianexus.orchestrator.service.organization.LibraryOrganizer organizer,
            OrganizationRecoveryJournal journal, com.medianexus.orchestrator.mapper.AutoBangumiReceiptMapper receipts) {}

    @Test
    void organizeEpisodeFilesRetriesTransientNotFoundAndEmptyStagingUntilVisible() {
        var setup = episodePlanner(List.of("[Group] Show - 02.mkv"));
        setup.worker().stagingVisibilityDelaysMs = new long[]{0L, 0L, 0L};
        var notFound = new com.medianexus.orchestrator.integration.clouddrive.CloudDrive2ClientException(
                "not found", io.grpc.Status.Code.NOT_FOUND, null);
        var file = new OpenListFileInfo("[Group] Show - 02.mkv", 1024L, false, setup.task().getTempPath());
        when(setup.client().findFiles(setup.task().getTempPath(), true))
                .thenThrow(notFound)
                .thenReturn(List.of())
                .thenReturn(List.of(file));

        Object result = ReflectionTestUtils.invokeMethod(setup.worker(), "organizeEpisodeFiles", setup.task());

        assertThat(result).isNotNull();
        verify(setup.client(), times(3)).listFiles(setup.task().getSavePath(), true);
        verify(setup.client(), times(3)).findFiles(setup.task().getTempPath(), true);
        verify(setup.journal()).refreshAfterOrganization("anime", setup.task().getId());
    }

    @Test
    void organizeEpisodeFilesFailsCleanlyAfterBoundedNotFoundRetries() {
        var setup = episodePlanner(List.of("[Group] Show - 02.mkv"));
        setup.worker().stagingVisibilityDelaysMs = new long[]{0L, 0L};
        var notFound = new com.medianexus.orchestrator.integration.clouddrive.CloudDrive2ClientException(
                "not found", io.grpc.Status.Code.NOT_FOUND, null);
        when(setup.client().findFiles(setup.task().getTempPath(), true)).thenThrow(notFound);

        assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(setup.worker(), "organizeEpisodeFiles", setup.task()))
                .isSameAs(notFound);
        verify(setup.client(), times(3)).listFiles(setup.task().getSavePath(), true);
        verify(setup.client(), times(3)).findFiles(setup.task().getTempPath(), true);
        org.mockito.Mockito.verifyNoInteractions(setup.journal());
    }

    @Test
    void notifiesNewTaskOnceAfterQueueAcceptanceButNotForAnExistingTask() {
        AnimeMagnetIngestTaskService worker = serviceWithAnimePathTemplate();
        AnimeMagnetIngestTaskCreateRequest request = new AnimeMagnetIngestTaskCreateRequest(
                "magnet:?xt=urn:btih:notificationhash", null, null, "Show", "Show", "Show", 1, "Show", 209867);

        worker.createTask(request);
        verify(notifier).animeStarted(insertedTask.get());
        when(taskMapper.selectOne(any())).thenReturn(insertedTask.get());
        worker.createTask(request);

        verify(notifier, times(1)).animeStarted(insertedTask.get());
        verify(notifier, never()).animeCompleted(any());
    }

    private AnimeMagnetIngestTaskService serviceWithAnimePathTemplate() {
        OpenListProperties properties = new OpenListProperties();
        properties.setTimeout(Duration.ofSeconds(5));
        properties.setAnimePathTemplate("/pikpak/Media/Anime/{themoviedbName}/Season {seasonFormat}");
        OpenListClient openListClient = new OpenListClient(properties, new ObjectMapper());
        return new AnimeMagnetIngestTaskService(
                taskMapper,
                taskLogMapper,
                openListClient,
                properties,
                new AnimeEpisodeRenameService(properties),
                new OpenListLibraryOrganizer(openListClient),
                authService,
                quotaService,
                null,
                mediaLibraryPresenceService,
                taskExecutor,
                IngestTargetFixtures.legacy(),
                notifier
        );
    }

    private static class TestAuthService extends AuthService {

        private User currentUser;

        TestAuthService() {
            super(null, (RegistrationCodeSettingsService) null, null);
        }

        @Override
        public User requireCurrentUser() {
            return currentUser;
        }
    }

    private static class TestUserActionQuotaService extends UserActionQuotaService {

        TestUserActionQuotaService() {
            super(null, null);
        }

        @Override
        public void consumeDailyContentCreate(User user, UserActionType actionType) {
        }
    }

    private static class ControlledExecutor extends AbstractExecutorService {

        private boolean runImmediately;
        private boolean reject;
        private int executions;

        @Override
        public void execute(Runnable command) {
            executions++;
            if (runImmediately) command.run();
            if (reject) {
                throw new RejectedExecutionException("executor stopped");
            }
        }

        @Override
        public void shutdown() {
        }

        @Override
        public List<Runnable> shutdownNow() {
            return List.of();
        }

        @Override
        public boolean isShutdown() {
            return false;
        }

        @Override
        public boolean isTerminated() {
            return false;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return false;
        }
    }
}
