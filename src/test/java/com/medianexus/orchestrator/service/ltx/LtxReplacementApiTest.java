package com.medianexus.orchestrator.service.ltx;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.config.*;
import com.medianexus.orchestrator.controller.AdminLtxReplacementController;
import com.medianexus.orchestrator.integration.clouddrive.CloudDrive2Files;
import com.medianexus.orchestrator.integration.javdb.*;
import com.medianexus.orchestrator.integration.onboarding.CloudDriveAccountClient;
import com.medianexus.orchestrator.integration.pikpak.PikPakPatClient;
import com.medianexus.orchestrator.mapper.*;
import com.medianexus.orchestrator.service.*;
import com.medianexus.orchestrator.service.settings.targets.IngestTargetRegistry;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.ExecutorService;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

/** Public LTX query/start seam. All remote integrations are isolated fixtures. */
class LtxReplacementApiTest {
    @TempDir Path root;
    final ObjectMapper json = new ObjectMapper();
    final SystemSettingMapper settings = mock(SystemSettingMapper.class);
    final LtxRunMapper mapper = mock(LtxRunMapper.class);
    final AdultMagnetIngestTaskMapper tasks = mock(AdultMagnetIngestTaskMapper.class);
    final AdultMagnetIngestTaskLogMapper logs = mock(AdultMagnetIngestTaskLogMapper.class);
    final PikPakPatClient pat = mock(PikPakPatClient.class);
    final CloudDrive2Files files = mock(CloudDrive2Files.class);
    final StrmDeliveryService delivery = mock(StrmDeliveryService.class);
    final Map<String, com.medianexus.orchestrator.model.AdultMagnetIngestTask> taskRows = new HashMap<>();
    final Map<String, LtxRunLedger.RunRow> runs = new LinkedHashMap<>();
    final Map<String, LtxRunLedger.ItemRow> items = new LinkedHashMap<>();
    LtxReplacementService service;
    LtxRunLedger ledger;

    @BeforeEach void fixture() {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
                new org.apache.ibatis.builder.MapperBuilderAssistant(
                        new com.baomidou.mybatisplus.core.MybatisConfiguration(), "ltx"),
                com.medianexus.orchestrator.model.AdultMagnetIngestTask.class);
        when(mapper.runs()).thenAnswer(call -> new ArrayList<>(runs.values()));
        when(mapper.run(anyString())).thenAnswer(call -> runs.get(call.getArgument(0)));
        doAnswer(call -> { var row = (LtxRunLedger.RunRow) call.getArgument(0); runs.put(row.id, row); return null; })
                .when(mapper).saveRun(any());
        doAnswer(call -> { var row = (LtxRunLedger.ItemRow) call.getArgument(0); items.put(row.id, row); return null; })
                .when(mapper).saveItem(any());
        when(mapper.items(anyString())).thenAnswer(call -> items.values().stream()
                .filter(row -> row.runId.equals(call.getArgument(0))).toList());
        when(mapper.candidateItems(anyString())).thenAnswer(call -> items.values().stream()
                .filter(row -> Objects.equals(row.candidateKey, call.getArgument(0))).toList());
        when(mapper.unresolvedItems()).thenAnswer(call -> items.values().stream()
                .filter(row -> row.taskId != null && !"DONE".equals(row.stage)).toList());
        when(mapper.taskItem(anyString())).thenAnswer(call -> items.values().stream()
                .filter(row -> Objects.equals(row.taskId, call.getArgument(0))).findFirst().orElse(null));
        when(tasks.insert(any(com.medianexus.orchestrator.model.AdultMagnetIngestTask.class))).thenAnswer(call -> {
            var task = (com.medianexus.orchestrator.model.AdultMagnetIngestTask) call.getArgument(0);
            taskRows.put(task.getId(), task); return 1;
        });
        when(tasks.selectById(anyString())).thenAnswer(call -> taskRows.get(call.getArgument(0)));
        ledger = new LtxRunLedger(mapper, tasks, logs, json);
        var cloud = new CloudDrive2Properties(); cloud.setStrmPathPrefix(root.toString());
        var props = new PikPakPatProperties(); props.setAdultPrefix("/adult");
        when(pat.matches("/adult/__ltx_replace__")).thenReturn(true);
        service = new LtxReplacementService(settings, json, cloud, props, pat, files,
                mock(CloudDriveAccountClient.class), mock(IngestTargetRegistry.class),
                mock(JavdbMetadataSource.class), mock(JavdbClient.class), mock(AutoSymlinkRefreshService.class));
        ReflectionTestUtils.setField(service, "ledger", ledger);
        ReflectionTestUtils.setField(service, "delivery", delivery);
        ReflectionTestUtils.setField(service, "readback", mock(LtxReadback.class));
        var runner = mock(ExecutorService.class);
        doAnswer(call -> { ((Runnable) call.getArgument(0)).run(); return null; }).when(runner).execute(any());
        ReflectionTestUtils.setField(service, "runner", runner);
    }

    @Test void keepsAll61ItemsStablePagesAndGlobalSkipCountsAcrossServiceRestart() throws Exception {
        var today = LocalDate.now(ZoneId.of("Asia/Shanghai"));
        var date = root.resolve("Adult/JAV/" + today.getMonthValue() + "." + today.getDayOfMonth());
        for (int i = 0; i < 61; i++) Files.createDirectories(date.resolve("ABC-" + i + "-LTX"));
        service.start("DAILY");
        var run = service.view().lastRun();
        assertThat(run.skipped()).isEqualTo(61);
        assertThat(run.detailsAvailable()).isTrue();
        assertThat(service.view().currentRun()).isNull();
        var page = service.items(run.id(), "SKIPPED", "ALREADY_LTX", "ABC", 2, 50);
        assertThat(page.total()).isEqualTo(61);
        assertThat(page.items()).hasSize(11);
        assertThat(page.reasonCounts()).containsEntry("ALREADY_LTX", 61L);
        var narrow = service.items(run.id(), "SKIPPED", "NO_LTX_SOURCE", "absent", 1, 10);
        assertThat(narrow.total()).isZero();
        assertThat(narrow.reasonCounts()).containsEntry("ALREADY_LTX", 61L);
        ReflectionTestUtils.setField(service, "ledger", new LtxRunLedger(mapper, tasks, logs, json));
        assertThat(service.items(run.id(), "SKIPPED", null, null, 2, 50).items())
                .extracting(LtxReplacementService.Item::id).containsExactlyElementsOf(
                        page.items().stream().map(LtxReplacementService.Item::id).toList());
        verifyNoInteractions(tasks, logs);
    }

    @Test void excludesTemporaryDirectoriesButKeepsFormalTitlesInDailyAndWeeklyWindows() throws Exception {
        var today = LocalDate.now(ZoneId.of("Asia/Shanghai"));
        for (String scope : List.of("DAILY", "WEEKLY")) {
            var day = "DAILY".equals(scope) ? today : today.minusDays(10);
            var date = root.resolve("Adult/JAV/" + day.getMonthValue() + "." + day.getDayOfMonth());
            Files.createDirectories(date.resolve("adult-task-fixture-01"));
            Files.createDirectories(date.resolve("adult-task-fixture-02/ABC-LTX"));
            Files.createDirectories(date.resolve("__ltx_replace__"));
            Files.createDirectories(date.resolve("__ltx_replace__-fixture"));
            Files.createDirectories(date.resolve("IDPC-041"));
            Files.createDirectories(date.resolve("ABC-001-LTX"));
            service.start(scope);
            var run = service.view().lastRun();
            assertThat(run.skipped()).isEqualTo(2);
            assertThat(run.failed()).isZero();
            assertThat(service.items(run.id(), "SKIPPED", null, null, 1, 10).items())
                    .extracting(LtxReplacementService.Item::folder)
                    .containsExactly("ABC-001-LTX", "IDPC-041");
            assertThat(service.items(run.id(), "SKIPPED", "STRM_COUNT", null, 1, 10).items())
                    .singleElement().satisfies(item -> assertThat(item.folder()).isEqualTo("IDPC-041"));
        }
        verifyNoInteractions(tasks, logs);
        verify(pat, never()).submit(anyString(), anyString());
    }

    @Test void startReturnsDurableIdentityBeforeWorkerRunsAndKeepsPriorCompletionSeparate() throws Exception {
        Files.createDirectories(root.resolve("Adult/JAV"));
        service.start("DAILY");
        String previous = service.view().lastRun().id();
        var runner = mock(ExecutorService.class);
        ReflectionTestUtils.setField(service, "runner", runner);
        var accepted = service.start("WEEKLY");
        assertThat(accepted.currentRun().id()).isNotBlank().isNotEqualTo(previous);
        assertThat(accepted.lastRun().id()).isEqualTo(previous);
        assertThat(runs.get(accepted.currentRun().id()).finishedAt).isNull();
        assertThatThrownBy(() -> service.start("DAILY")).hasMessageContaining("已有");
    }

    @Test void legacySummaryExplicitlyDoesNotInventLostDetails() {
        when(settings.selectSettingValue("ltx_replacement_last_run")).thenReturn("""
                {"scope":"DAILY","status":"SUCCEEDED","started_at":"2026-01-01T00:00:00Z",
                 "finished_at":"2026-01-01T01:00:00Z","replaced":2,"skipped":61,"failed":0,"lines":["last40"]}
                """);
        var run = service.view().lastRun();
        assertThat(run.detailsAvailable()).isFalse();
        assertThat(run.skipped()).isEqualTo(61);
        assertThatThrownBy(() -> service.items(run.id(), null, null, null, 1, 10))
                .hasMessageContaining("明细");
    }

    @Test void preflightFailureHasNoTaskAndAllFailedSummary() {
        service.start("DAILY"); // no STRM root
        var run = service.view().lastRun();
        assertThat(run.status()).isEqualTo("FAILED");
        assertThat(run.failed()).isEqualTo(1);
        assertThat(service.items(run.id(), "FAILED", null, null, 1, 10).items())
                .allSatisfy(item -> { assertThat(item.taskId()).isNull(); assertThat(item.detailPath()).isNull(); });
        verifyNoInteractions(tasks, logs, pat);
    }

    @Test void consecutiveUnconfirmedPublicationsStopBeforeThirdClaim() throws Exception {
        Files.createDirectories(root.resolve("Adult/JAV"));
        var run = ledger.begin("DAILY", new LtxReplacement.Settings(false, 7, 30));
        var probe = (LtxReadback) ReflectionTestUtils.getField(service, "readback");
        doThrow(new InterruptedException("读取中断")).when(probe).verifyPublished(any());
        for (int i = 0; i < 3; i++) {
            var item = ledger.inspect(run, "12.6", "ABC-" + i, false);
            var p = progress();
            ledger.attachTask(item, p);
            ledger.checkpoint(item, p, "PUBLISHED", "ORGANIZING", "fixture");
        }
        try { service.start("DAILY"); } finally { Thread.interrupted(); }
        assertThat(run.status).isEqualTo("PAUSED_READ");
        assertThat(ledger.items(run.id)).filteredOn(i -> "FAILED".equals(i.outcome)).hasSize(2);
        verify(files, never()).delete(any());
        verify(pat, never()).submit(anyString(), anyString());
    }

    @Test void resumesOriginalDownloadAndDeliveryAfterRestartWithoutResubmission() throws Exception {
        Files.createDirectories(root.resolve("Adult/JAV"));
        var run = ledger.begin("DAILY", new LtxReplacement.Settings(false, 7, 30)); run.scanComplete = true;
        var item = ledger.inspect(run, "12.6", "ABC-001", false);
        var p = progress(); ledger.attachTask(item, p);
        String taskId = item.taskId;
        p.remoteTaskId = "original-remote";
        ledger.checkpoint(item, p, "DOWNLOADING", "DOWNLOADING", "fixture");
        when(pat.task("original-remote")).thenReturn(new com.medianexus.orchestrator.integration.openlist.OpenListOfflineTaskInfo(
                "original-remote", 2, "complete", 100, 32L, null));
        Files.write(Path.of(p.mountFile), new byte[32]);
        when(files.list("/cloud/download", true)).thenReturn(List.of(new CloudDrive2Files.Listed("new.mp4", "/cloud/download/new.mp4", 32, false)));
        var original = List.of(new CloudDrive2Files.Listed("old.mp4", p.cloudFile, 32, false));
        when(files.list("/cloud/target", true)).thenReturn(original, original,
                List.of(new CloudDrive2Files.Listed("old.mp4.bak-ltx", p.cloudFile + ".bak-ltx", 32, false)), List.of(),
                List.of(new CloudDrive2Files.Listed("new.mp4", "/cloud/target/new.mp4", 32, false)));
        when(delivery.status("ltx", "original-delivery")).thenReturn("COMPLETE");
        var cloud = (CloudDrive2Properties) ReflectionTestUtils.getField(service, "cloudDrive");
        cloud.setCloudDrivePathPrefix("/cloud"); cloud.setMediaSourcePathPrefix(root.toString());
        Files.createDirectories(root.resolve("download")); Files.write(root.resolve("download/new.mp4"), new byte[32]);
        ReflectionTestUtils.setField(service, "ledger", new LtxRunLedger(mapper, tasks, logs, json));
        service.start("DAILY");
        assertThat(service.view().lastRun().id()).isEqualTo(run.id);
        assertThat(item.taskId).isEqualTo(taskId);
        assertThat(item.outcome).isEqualTo("REPLACED");
        assertThat(taskRows.get(taskId).getStatus()).isEqualTo("SUCCEEDED");
        verify(pat).task("original-remote"); verify(pat, never()).submit(anyString(), anyString());
        verify(delivery).enqueue(eq("ADULT"), anyString(), anyList(), argThat(c -> c.taskId().equals("original-delivery")));
    }

    @Test void unknownSubmitDoesNotReplayAndDoesNotBlockUnrelatedNextRun() throws Exception {
        Files.createDirectories(root.resolve("Adult/JAV"));
        var run = ledger.begin("DAILY", new LtxReplacement.Settings(false, 7, 30)); run.scanComplete = true;
        var item = ledger.inspect(run, "12.6", "ABC-001", false);
        var p = progress(); ledger.attachTask(item, p);
        ledger.checkpoint(item, p, "SUBMIT_INTENT", "SUBMITTED", "fixture");
        service.start("DAILY");
        assertThat(item.outcome).isEqualTo("FAILED");
        assertThat(item.stage).isEqualTo("SUBMIT_INTENT");
        assertThat(item.taskStatus).isEqualTo("INTERRUPTED");
        assertThat(service.view().currentRun()).isNull();
        assertThat(service.view().lastRun().failed()).isEqualTo(1);
        assertThat(service.start("WEEKLY").currentRun().id()).isNotEqualTo(run.id);
        verify(pat, never()).submit(anyString(), anyString());
        verifyNoInteractions(files, delivery);
    }

    @Test void mixedFailureAndSkipIsPartialAndCompletedCandidateIsTargetScoped() throws Exception {
        Files.createDirectories(root.resolve("Adult/JAV"));
        var run = ledger.begin("DAILY", new LtxReplacement.Settings(false, 7, 30)); run.scanComplete = true;
        var good = ledger.inspect(run, "12.6", "ABC-LTX", false);
        ledger.finish(good, "SKIPPED", "ALREADY_LTX", "已是 LTX 版本", "fixture");
        var bad = ledger.inspect(run, "12.6", "ABC-001", false);
        ledger.finish(bad, "FAILED", "PREFLIGHT_FAILED", "前置检查失败", "fixture");
        service.start("DAILY");
        assertThat(service.view().lastRun().status()).isEqualTo("PARTIAL_SUCCESS");
        assertThat(service.view().lastRun().skipped()).isEqualTo(1);
        assertThat(service.view().lastRun().failed()).isEqualTo(1);
        String first = ReflectionTestUtils.invokeMethod(service, "candidateKey", "/a/title.mp4", "ed2k:abc");
        String second = ReflectionTestUtils.invokeMethod(service, "candidateKey", "/b/title.mp4", "ed2k:abc");
        good.candidateKey = first; good.outcome = "REPLACED";
        assertThat(ledger.previousCandidate(first, "new-item")).isSameAs(good);
        assertThat(ledger.previousCandidate(second, "new-item")).isNull();
    }

    @Test void waitsForMovedFileVisibilityBeforeSendingRename() throws Exception {
        Files.createDirectories(root.resolve("Adult/JAV"));
        var run = ledger.begin("DAILY", new LtxReplacement.Settings(false, 7, 30)); run.scanComplete = true;
        var item = ledger.inspect(run, "12.6", "ABC-001", false);
        var p = progress(); p.downloadedName = "new.mp4 LTX"; p.downloadedPath = "/cloud/download/new.mp4 LTX";
        ledger.attachTask(item, p); ledger.checkpoint(item, p, "MOVED", "ORGANIZING", "fixture");
        var moved = new CloudDrive2Files.Listed(p.downloadedName, "/cloud/target/" + p.downloadedName, 32, false);
        var cloud = (CloudDrive2Properties) ReflectionTestUtils.getField(service, "cloudDrive");
        cloud.setVisibilityTimeout(java.time.Duration.ofSeconds(1));
        cloud.setVisibilityPollInterval(java.time.Duration.ofMillis(1));
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        when(files.list("/cloud/target", true)).thenAnswer(call -> reads.incrementAndGet() <= 8 ? List.of() : List.of(moved));
        doAnswer(call -> {
            Files.write(Path.of(p.mountFile), new byte[32]); return null;
        }).when(files).rename("/cloud/target/" + p.downloadedName, "old.mp4");
        when(delivery.status("ltx", p.deliveryId)).thenReturn("COMPLETE");
        service.start("DAILY");
        assertThat(item.outcome).isEqualTo("REPLACED");
        var order = inOrder(files);
        order.verify(files, times(10)).list("/cloud/target", true);
        order.verify(files).rename("/cloud/target/" + p.downloadedName, "old.mp4");
        verify(pat, never()).submit(anyString(), anyString());
    }

    @Test void pausesUnseenMovedFileAtConfiguredDeadlineWithoutRenaming() throws Exception {
        var run = ledger.begin("WEEKLY", new LtxReplacement.Settings(false, 7, 30)); run.scanComplete = true;
        var item = ledger.inspect(run, "11.11", "not-visible", false);
        var p = progress(); p.downloadedName = "new.mp4 LTX";
        ledger.attachTask(item, p); ledger.checkpoint(item, p, "MOVED", "ORGANIZING", "fixture");
        var cloud = (CloudDrive2Properties) ReflectionTestUtils.getField(service, "cloudDrive");
        cloud.setVisibilityTimeout(java.time.Duration.ofMillis(20));
        cloud.setVisibilityPollInterval(java.time.Duration.ofMillis(1));
        when(files.list("/cloud/target", true)).thenReturn(List.of());
        service.resumeTask(item.taskId);
        assertThat(item.stage).isEqualTo("MOVED");
        assertThat(item.outcome).isEqualTo("FAILED");
        verify(files, never()).rename(anyString(), anyString());
        verify(files, never()).move(anyString(), anyString());
        verify(pat, never()).submit(anyString(), anyString());
    }

    @Test void singleTaskRecoveryReusesCompletedRenameAndDoesNotTouchOtherItems() throws Exception {
        var run = ledger.begin("WEEKLY", new LtxReplacement.Settings(false, 7, 30)); run.scanComplete = true;
        var item = ledger.inspect(run, "11.11", "TYSF-026-C", false);
        var p = progress(); p.downloadedName = "new.mp4 LTX"; p.downloadedPath = "/cloud/download/new.mp4 LTX";
        ledger.attachTask(item, p); ledger.checkpoint(item, p, "RENAME_INTENT", "ORGANIZING", "fixture");
        ledger.pause(item, "old failure");
        var other = ledger.inspect(run, "11.12", "other", false);
        ledger.attachTask(other, progress()); ledger.pause(other, "unrelated failure");
        Files.write(Path.of(p.mountFile), new byte[32]);
        when(files.list("/cloud/target", true)).thenReturn(List.of(new CloudDrive2Files.Listed("old.mp4", p.cloudFile, 32, false)));
        when(delivery.status("ltx", p.deliveryId)).thenReturn("COMPLETE");
        String taskId = item.taskId;
        service.resumeTask(taskId);
        assertThat(item.taskId).isEqualTo(taskId);
        assertThat(item.outcome).isEqualTo("REPLACED");
        assertThat(other.outcome).isEqualTo("FAILED");
        assertThat(other.stage).isEqualTo("READY");
        verify(files, never()).rename(anyString(), anyString());
        verify(files, never()).move(anyString(), anyString());
        verify(pat, never()).submit(anyString(), anyString());
    }

    @Test void preservesSanitizedCauseWhenTaskPauses() throws Exception {
        Files.createDirectories(root.resolve("Adult/JAV"));
        var run = ledger.begin("DAILY", new LtxReplacement.Settings(false, 7, 30)); run.scanComplete = true;
        var item = ledger.inspect(run, "12.6", "ABC-001", false);
        var p = progress(); p.downloadedName = "new.mp4"; p.downloadedPath = "/cloud/download/new.mp4";
        ledger.attachTask(item, p); ledger.checkpoint(item, p, "MOVED", "ORGANIZING", "fixture");
        when(files.list("/cloud/target", true)).thenReturn(List.of(new CloudDrive2Files.Listed("new.mp4", "/cloud/target/new.mp4", 32, false)));
        doThrow(new IllegalStateException("CD2 rename rejected: source unavailable {\"password\":\"json-sensitive\"} https://example.invalid/a?token=secret authorization=hidden"))
                .when(files).rename("/cloud/target/new.mp4", "old.mp4");
        service.start("DAILY");
        assertThat(item.detail).contains("CD2 rename rejected", "RENAME_INTENT")
                .doesNotContain("secret", "hidden", "json-sensitive", "https://");
        assertThat(item.stage).isEqualTo("RENAME_INTENT");
    }

    @Test void confirmedUnmovedDownloadRestoresOriginalWithoutReplayingMove() throws Exception {
        Files.createDirectories(root.resolve("Adult/JAV"));
        var run = ledger.begin("DAILY", new LtxReplacement.Settings(false, 7, 30)); run.scanComplete = true;
        var item = ledger.inspect(run, "12.6", "ABC-001", false);
        var p = progress(); p.originalBytes = 48L;
        p.downloadedPath = "/cloud/download/new.mp4"; p.downloadedName = "new.mp4";
        ledger.attachTask(item, p); ledger.checkpoint(item, p, "MOVE_INTENT", "ORGANIZING", "fixture");
        var cloudFiles = new ArrayList<CloudDrive2Files.Listed>();
        cloudFiles.add(new CloudDrive2Files.Listed("old.mp4.bak-ltx", p.cloudFile + ".bak-ltx", 48, false));
        when(files.list("/cloud/target", true)).thenAnswer(call -> List.copyOf(cloudFiles));
        when(files.list("/cloud/download", true)).thenReturn(List.of(
                new CloudDrive2Files.Listed("new.mp4", p.downloadedPath, 32, false)));
        doAnswer(call -> {
            cloudFiles.clear(); cloudFiles.add(new CloudDrive2Files.Listed("old.mp4", p.cloudFile, 48, false));
            Files.write(Path.of(p.mountFile), new byte[48]); return null;
        }).when(files).rename(p.cloudFile + ".bak-ltx", "old.mp4");
        service.start("DAILY");
        assertThat(item.outcome).isEqualTo("FAILED");
        assertThat(item.reasonCode).isEqualTo("ORIGINAL_RESTORED");
        assertThat(item.stage).isEqualTo("DONE");
        assertThat(Files.size(Path.of(p.mountFile))).isEqualTo(48);
        assertThat(taskRows.get(item.taskId).getStatus()).isEqualTo("FAILED");
        verify(files).rename(p.cloudFile + ".bak-ltx", "old.mp4");
        verify(files, never()).move(anyString(), anyString());
        verify(files, never()).delete(anyList());
    }

    @Test void deliveryIntentWithoutLocalRecordEnqueuesSameIdentityAndCompletes() throws Exception {
        Files.createDirectories(root.resolve("Adult/JAV"));
        var run = ledger.begin("DAILY", new LtxReplacement.Settings(false, 7, 30)); run.scanComplete = true;
        var item = ledger.inspect(run, "12.6", "ABC-001", false);
        var p = progress(); ledger.attachTask(item, p);
        ledger.checkpoint(item, p, "DELIVERY_INTENT", "ORGANIZING", "fixture");
        when(delivery.status("ltx", p.deliveryId)).thenReturn(null, "COMPLETE");
        service.start("DAILY");
        assertThat(item.outcome).isEqualTo("REPLACED");
        verify(delivery).enqueue(eq("ADULT"), eq("/adult/JAV/12.6/title"), anyList(),
                argThat(completion -> completion.taskId().equals(p.deliveryId)));
        verify(files, never()).move(anyString(), anyString());
        verify(pat, never()).submit(anyString(), anyString());
    }

    @Test void successfulResumeExplicitlyClearsNullableTaskColumnsInSqlUpdate() {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
                new org.apache.ibatis.builder.MapperBuilderAssistant(
                        new com.baomidou.mybatisplus.core.MybatisConfiguration(), "ltx"),
                com.medianexus.orchestrator.model.AdultMagnetIngestTask.class);
        var run = ledger.begin("DAILY", new LtxReplacement.Settings(false, 7, 30));
        var item = ledger.inspect(run, "12.6", "ABC-001", false);
        var p = progress(); ledger.attachTask(item, p);
        ledger.pause(item, "old failure");
        clearInvocations(tasks);
        ledger.checkpoint(item, p, "PUBLISHED", "ORGANIZING", "resumed");
        ledger.finish(item, "REPLACED", "REPLACED", "已替换", "complete");
        var updates = org.mockito.ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper.class);
        verify(tasks, times(2)).update(isNull(com.medianexus.orchestrator.model.AdultMagnetIngestTask.class), updates.capture());
        var resumed = updates.getAllValues().get(0);
        assertThat(resumed.getSqlSet()).contains("error_message=", "finished_at=", "openlist_task_ids=");
        assertThat(resumed.getParamNameValuePairs().values()).containsNull();
        var completed = updates.getAllValues().get(1);
        assertThat(completed.getSqlSet()).contains("error_message=", "finished_at=");
        assertThat(completed.getParamNameValuePairs().values()).containsNull();
        verify(tasks, never()).updateById(any(com.medianexus.orchestrator.model.AdultMagnetIngestTask.class));
    }

    @Test void reportFreezesAtCompletionAndNeverCountsSubmissionAsReplacement() {
        var run = ledger.begin("DAILY", new LtxReplacement.Settings(false, 7, 30), "SCHEDULED");
        assertThat(service.report(run.id).summary().total()).isNull();
        ledger.scanned(run, 1);
        var item = ledger.inspect(run, "12.6", "ABC-001", false);
        var p = progress();
        ledger.attachTask(item, p);
        ledger.checkpoint(item, p, "DOWNLOADING", "DOWNLOADING", "正在下载");
        var events = new ArrayList<com.medianexus.orchestrator.model.AdultMagnetIngestTaskLog>();
        for (String stage : List.of("LTX_READY", "LTX_DOWNLOADING")) {
            var log = new com.medianexus.orchestrator.model.AdultMagnetIngestTaskLog();
            log.setStage(stage);
            log.setTaskId(item.taskId);
            log.setCreatedAt(LocalDateTime.of(2026, 12, 6, 1, events.size()));
            events.add(log);
        }
        when(mapper.timeline(run.id)).thenReturn(events);
        var live = service.report(run.id);
        assertThat(live.summary().run().replaced()).isZero();
        assertThat(live.summary().total()).isOne();
        var card = live.items().get(0);
        assertThat(card.display().step()).isEqualTo("DOWNLOAD");
        assertThat(card.milestones().get("DOWNLOAD") - card.milestones().get("CREATE")).isEqualTo(60000L);
        assertThat(card.detailPath()).isEqualTo("/tasks/adult/" + item.taskId);
        ledger.pause(item, "待核实");
        run.scanComplete = true;
        ledger.complete(run);
        var summary = org.mockito.ArgumentCaptor.forClass(String.class);
        var report = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(mapper).archive(eq(run.id), eq(run.finishedAt), summary.capture(), report.capture());
        assertThat(report.getValue()).doesNotContain("ed2k", "sourceUrl", "progressJson");
        when(mapper.history(5L)).thenReturn(List.of(summary.getValue()));
        when(mapper.report(run.id)).thenReturn(report.getValue());
        ledger.finish(item, "REPLACED", "REPLACED", "已替换", "后续核实成功");
        ledger.complete(run);
        assertThat(service.history(2).items().get(0).triggerType()).isEqualTo("SCHEDULED");
        assertThat(service.report(run.id).items().get(0).outcome()).isEqualTo("FAILED");
        assertThat(service.report(run.id).summary().run().replaced()).isZero();
        assertThatThrownBy(() -> service.history(0)).hasMessageContaining("页码");
    }

    private LtxRunLedger.Progress progress() {
        var p = new LtxRunLedger.Progress(); p.candidateKey = "target-source";
        p.mountFile = root.resolve("old.mp4").toString(); p.ingestFile = "/adult/JAV/12.6/title/old.mp4";
        p.cloudFile = "/cloud/target/old.mp4"; p.tempCloud = "/cloud/download"; p.tempIngest = "/adult/download";
        p.sourceUrl = "ed2k://|file|new-LTX.mp4|32|01234567890123456789012345678901|/";
        p.expectedBytes = 32; p.deliveryId = "original-delivery"; return p;
    }


    @Test void everyLtxEndpointRequiresAdmin() {
        var auth = mock(AuthService.class);
        doThrow(new IllegalStateException("admin required")).when(auth).requireAdminUser();
        var controller = new AdminLtxReplacementController(auth, service);
        assertThatThrownBy(() -> controller.pause("id")).hasMessage("admin required");
        assertThatThrownBy(controller::get).hasMessage("admin required");
        assertThatThrownBy(() -> controller.run(new AdminLtxReplacementController.RunRequest("DAILY")))
                .hasMessage("admin required");
        assertThatThrownBy(() -> controller.resume("task-id")).hasMessage("admin required");
        assertThatThrownBy(() -> controller.items("id", null, null, null, 1, 10)).hasMessage("admin required");
    }
}
