package com.medianexus.orchestrator.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.integration.clouddrive.RecoveryDrive;
import static com.medianexus.orchestrator.integration.clouddrive.RecoveryDrive.*;
import com.medianexus.orchestrator.integration.clouddrive.CloudDrive2LibraryOrganizer;
import com.medianexus.orchestrator.integration.openlist.OpenListClient;
import com.medianexus.orchestrator.integration.openlist.OpenListFileInfo;
import com.medianexus.orchestrator.mapper.OrganizationJournalMapper;
import com.medianexus.orchestrator.mapper.OrganizationJournalMapper.Row;
import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.Snapshot;
import com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

class ManualOrganizationTest {
    @Test void readsOnlySelectedVideoParentsOnceAndChecksSizes() {
        var entries = List.of(new LibraryOrganizationPlan.Entry(1, "/temp/show/a.mkv", null, 5L, 1, "VIDEO", ""),
                new LibraryOrganizationPlan.Entry(2, "/temp/show/b.mkv", null, 6L, 2, "VIDEO", ""),
                new LibraryOrganizationPlan.Entry(3, "/temp/extras/c.txt", null, 1L, null, "RETAIN", ""));
        var a = new OpenListFileInfo("a.mkv", 5L, false, "/temp/show", "a", 30L, null, null, null);
        var b = new OpenListFileInfo("b.mkv", 6L, false, "/temp/show", "b");
        when(client.listFiles("/temp/show", true)).thenReturn(List.of(a, b)).thenReturn(List.of(a))
                .thenReturn(List.of(a, new OpenListFileInfo("b.mkv", 7L, false, "/temp/show")));
        assertThat(manual.stagedVideos(entries)).containsExactly(a, b);
        verify(client).listFiles("/temp/show", true);
        verify(client, never()).findFiles(anyString(), anyBoolean());
        verify(client, never()).listFiles("/temp/extras", true);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> manual.stagedVideos(entries));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> manual.stagedVideos(entries));
    }

    @Test void ordinaryPlanUsesCd2WithoutPat() {
        when(client.usesPat(temp)).thenReturn(true);
        when(client.listFiles(temp, true)).thenThrow(new com.medianexus.orchestrator.integration.openlist.OpenListClientException(
                "timeout", new java.net.http.HttpTimeoutException("timeout")));
        when(cd2.capture(plan)).thenReturn(new Snapshot(plan, "proof", Map.of(), List.of()));
        start("PASS");
        verify(client, never()).listFiles(anyString(), anyBoolean());
        verify(planner).measure(eq(input), anyList(), eq(List.of(new OpenListFileInfo("film.mkv", 123L, false, temp))));
    }

    @Test void versionPlanDoesNotProceedOnMetadataTimeout() {
        org.springframework.test.util.ReflectionTestUtils.setField(manual, "auth", mock(AuthService.class));
        var selected = new ManualIngestPlanner.Input("MOVIE", 42, "Arrival", null, 2016, null, null,
                "MANUAL; replacementVersion=add:" + "a".repeat(64) + "; reason=ok");
        when(planner.plan(eq(temp), eq(target), anyList(), eq(selected)))
                .thenReturn(new ManualIngestPlanner.Decision(plan, List.of(), "PASS"));
        when(client.usesPat(temp)).thenReturn(true);
        when(client.listFiles(temp, true)).thenThrow(new com.medianexus.orchestrator.integration.openlist.OpenListClientException(
                "timeout", new java.net.http.HttpTimeoutException("timeout")));
        manual.start("movie", "task", "hash", 1L, temp, target, selected, "owner");
        verify(client).listFiles(temp, true);
        verify(planner, never()).measure(any(), anyList(), anyList());
        verifyNoInteractions(replacement, delivery);
    }

    @Test void preservesBothMoveErrorAndLaterVerificationFailure() {
        var move = mock(com.medianexus.orchestrator.integration.clouddrive.CloudDrive2MoveFailure.class);
        when(move.summary()).thenReturn("CD2 移动请求异常 INTERNAL · 诊断编号 abc");
        var failure = new com.medianexus.orchestrator.integration.clouddrive.CloudDrive2ClientException(
                "禁止重发 · 缺少目录 Season 1", io.grpc.Status.Code.FAILED_PRECONDITION, null);
        failure.addSuppressed(move);
        assertThat(ManualOrganization.diagnostic(failure)).contains("缺少目录 Season 1", "INTERNAL", "诊断编号 abc");
    }

    private final OrganizationJournalMapper mapper = mock(OrganizationJournalMapper.class);
    private final ObjectMapper json = new ObjectMapper();
    private final TransactionTemplate tx = mock(TransactionTemplate.class);
    private final ManualIngestPaths paths = mock(ManualIngestPaths.class);
    private final OpenListClient client = mock(OpenListClient.class);
    private final OfflineIngestScheduler scheduler = mock(OfflineIngestScheduler.class);
    private final ManualIngestPlanner planner = mock(ManualIngestPlanner.class);
    private final CloudDrive2LibraryOrganizer cd2 = mock(CloudDrive2LibraryOrganizer.class);
    private final ManualReplacement replacement = mock(ManualReplacement.class);
    private final StrmDeliveryService delivery = mock(StrmDeliveryService.class);
    private final OrganizationRecoveryAcceptance acceptance = mock(OrganizationRecoveryAcceptance.class);
    private final IngestExceptionNotifier notices = mock(IngestExceptionNotifier.class);
    private final ManualOrganization manual = new ManualOrganization(mapper, json, tx, paths, client, scheduler,
            planner, cd2, replacement, notices, mock(IngestTaskEvents.class), delivery, acceptance);
    private final String temp = "/B/MediaNexus-Ingest/task";
    private final String target = "/B/Movies/Arrival";
    private final ManualIngestPlanner.Input input = new ManualIngestPlanner.Input("MOVIE", 42, "Arrival", null, 2016, null, null, null);
    private final LibraryOrganizationPlan plan = LibraryOrganizationPlan.publish(temp, target, List.of(
            new LibraryOrganizationPlan.Entry(1, temp + "/film.mkv", "Arrival.mkv", 123, null, "VIDEO", "正片")));
    private Row row;
    private String failPhase;

    ManualOrganizationTest() {
        when(paths.media("task", "MOVIE", target)).thenReturn(temp);
        when(client.offlineDirectoryForPath(target)).thenReturn(new OpenListClient.OfflineDirectory("account", "/", "/Movies/Arrival"));
        when(mapper.insertManual(anyString(), eq("task"), anyString(), anyString())).thenAnswer(call -> {
            row = new Row(call.getArgument(0), "task", call.getArgument(2), "MANUAL", "RUNNING", 0, call.getArgument(3), 0, 0, null);
            return 1;
        });
        when(mapper.get(anyString(), eq("task"))).thenAnswer(call -> row);
        when(mapper.checkpoint(any(), anyString(), eq("MANUAL"), anyString(), anyLong(), eq(0), isNull())).thenAnswer(call -> {
            assertThat((Row) call.getArgument(0)).isEqualTo(row);
            String payload = call.getArgument(1);
            if (json.readTree(payload).path("phase").asText().equals(failPhase)) {
                failPhase = null;
                return 0;
            }
            row = new Row(row.taskType(), row.taskId(), payload, "MANUAL", call.getArgument(3), row.version() + 1,
                    row.ownerToken(), call.getArgument(4), 0, null);
            return 1;
        });
        when(mapper.manualStage(anyString(), eq("task"), anyString(), anyString(), any())).thenReturn(1);
        doAnswer(call -> {
            call.<Consumer<TransactionStatus>>getArgument(0).accept(mock(TransactionStatus.class));
            return null;
        }).when(tx).executeWithoutResult(any());
        when(cd2.readStaging(temp)).thenReturn(List.of(new OpenListFileInfo("film.mkv", 123L, false, temp)));
    }

    @Test void reverifyOnlyReviewedAdditionAndNeverExchangeAfterRestart() throws Exception {
        String id = "989b35f8-c532-4c00-8a42-20be7e98ece1";
        var archive = mock(ManualReplacementArchive.class);
        var auth = mock(AuthService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(manual, "auth", auth);
        when(paths.media(id, "TV", target)).thenReturn(temp);
        when(mapper.manualStage(eq("series"), eq(id), anyString(), anyString(), any())).thenReturn(1);
        when(mapper.get("series", id)).thenAnswer(call -> row);
        when(client.usesPat(target)).thenReturn(true);
        var state = new ManualOrganization.State();
        state.temp = temp;
        state.target = target;
        state.userId = 1L;
        state.hash = "hash";
        state.directory = client.offlineDirectoryForPath(target);
        state.input = new ManualIngestPlanner.Input("TV", 226529, "Show", null, 2024, 1, null,
                "SELECTED_SERIES; replacementVersion=add:" + "a".repeat(64) + "; reason=ok");
        state.phase = "REVIEW";
        state.step = ManualOrganization.Step.ROLLBACK;
        state.rollbackReason = "DELIVERY_EMBY_PENDING";
        state.milestones.put("T4", 1L);
        var done = com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.ActionState.DONE;
        for (String key : List.of("root", "task", "incoming")) state.actions.put("exchange:0:true:" + key, done);
        var prior = new java.util.ArrayList<MediaVersion.Part>();
        var incoming = new java.util.ArrayList<MediaVersion.Part>();
        var pointers = new java.util.ArrayList<ManualReplacement.Pointer>();
        var retained = new java.util.HashMap<String, Long>();
        var migrations = new java.util.HashMap<String, String>();
        var files = new java.util.ArrayList<OpenListFileInfo>();
        var entries = new java.util.ArrayList<LibraryOrganizationPlan.Entry>();
        for (int n = 1; n <= 8; n++) {
            String old = "old" + n + ".mp4", a = "a" + n + ".mp4", b = "b" + n + ".mkv";
            prior.add(new MediaVersion.Part(n, old, old, null, 100, null, "UNKNOWN"));
            incoming.add(new MediaVersion.Part(n, temp + "/" + b, b, null, 200, null, "UNKNOWN"));
            state.actions.put("version:" + old, done);
            retained.put(a, 100L);
            migrations.put(old, a);
            pointers.add(new ManualReplacement.Pointer(old, "/" + old + ".strm", "/" + old, n, null));
            files.add(new OpenListFileInfo(a, 100L, false, target, old));
            files.add(new OpenListFileInfo(b, 200L, false, target, b));
            entries.add(new LibraryOrganizationPlan.Entry(n, temp + "/" + b, b, 200, n, "VIDEO", ""));
        }
        var old = new ManualReplacement.Existing("season", target, "/backup", "proof", Map.of(), pointers, List.of());
        state.publication = new VersionPublication(old, new MediaVersion.Choice("新增", "2160p", null),
                retained, java.util.Set.of(), migrations, prior);
        state.media = new MediaVersion("new", incoming, "2160p", null, "");
        var frozen = LibraryOrganizationPlan.publish(temp, target, entries);
        state.decision = new ManualIngestPlanner.Decision(frozen, List.of(), "PASS", java.util.Set.of(), true);
        state.snapshot = new Snapshot(frozen, "proof", Map.of(), List.of(), "CD2_STAGED", Map.of(), "account", retained);
        row = new Row("series", id, json.writeValueAsString(state), "MANUAL", "WAITING", 40, "owner", Long.MAX_VALUE, 0, null);
        assertThat(manual.status(row).actions()).containsExactly("REVERIFY");
        var other = new Row("series", "other", row.payload(), "MANUAL", "WAITING", 40, "owner", Long.MAX_VALUE, 0, null);
        var refused = IllegalStateException.class;
        org.junit.jupiter.api.Assertions.assertThrows(refused, () -> manual.decide(other, "REVERIFY", 40));
        org.junit.jupiter.api.Assertions.assertThrows(refused, () -> manual.decide(row, "RECHECK", 40));
        org.junit.jupiter.api.Assertions.assertThrows(refused, () -> manual.decide(row, "REVERIFY", 39));
        state.actions.put("exchange:0:true:new:b1.mkv", done);
        var changed = new Row("series", id, json.writeValueAsString(state), "MANUAL", "WAITING", 40, "owner", Long.MAX_VALUE, 0, null);
        org.junit.jupiter.api.Assertions.assertThrows(refused, () -> manual.decide(changed, "REVERIFY", 40));
        var wrong = new java.util.ArrayList<>(files);
        wrong.set(0, new OpenListFileInfo("a1.mp4", 100L, false, target, "changed"));
        when(client.listFiles(target, true)).thenReturn(wrong, files);
        org.junit.jupiter.api.Assertions.assertThrows(refused, () -> manual.decide(row, "REVERIFY", 40));
        verifyNoInteractions(delivery, cd2, replacement, acceptance);
        manual.decide(row, "REVERIFY", 40);
        verify(delivery).reverifyAddition(eq(target), argThat(v -> v.size() == 16), any());
        verify(replacement).verifyVersions(any(), any(), any());
        verify(cd2).verifyFiles(any());
        var restarted = new ManualOrganization(mapper, json, tx, paths, client, scheduler, planner, cd2,
                replacement, notices, mock(IngestTaskEvents.class), delivery, acceptance);
        org.springframework.test.util.ReflectionTestUtils.setField(restarted, "auth", auth);
        org.springframework.test.util.ReflectionTestUtils.setField(restarted, "archive", archive);
        when(delivery.status("manual_series", id)).thenReturn("FAILED");
        restarted.run(row);
        assertThat(restarted.read(row).phase).isEqualTo("DELIVERY_FAILED");
        verifyNoInteractions(archive, acceptance);
        verify(cd2, never()).resume(any(), anyMap(), any());
        verify(delivery, never()).enqueue(any(), any(), any(), any());
    }

    @Test void receiptRecheckOnlyReopensUnwrittenOriginalAndReadsAgain() {
        when(paths.media("task", "TV", target)).thenReturn(temp);
        var series = new ManualIngestPlanner.Input("TV", 42, "Show", null, null, 1, "Show S01",
                "ISOLATED; reason=已齐集; file_table_source=test\noriginal_file=01.mkv; bytes=123; preview=false; camera=false");
        var stopped = new ManualIngestPlanner.Decision(plan, List.of(new ManualIngestPlanner.Check(
                "identity", "身份", "CONFLICT", "受理文件表与实收清单不一致")), "STOP");
        when(planner.plan(eq(temp), eq(target), anyList(), eq(series))).thenReturn(stopped);
        manual.start("series", "task", "hash", 1L, temp, target, series, "owner");
        assertThat(manual.status(row).actions()).containsExactly("RECHECK");
        var state = manual.read(row);
        state.milestones.put("T4", 1L);
        assertThat(state.stoppedReceipt(row)).isFalse();
        when(mapper.reopenReceipt("task", 1L, "hash", temp, target, 42, 1)).thenReturn(1);
        manual.decide(row, "RECHECK", row.version());
        assertThat(manual.read(row).decision).isNull();
        manual.run(row);
        verify(cd2, times(2)).readStaging(temp);
        assertThat(manual.status(row).actions()).isEmpty();
        verifyNoInteractions(replacement, delivery);
    }

    private void start(String verdict) {
        when(planner.plan(eq(temp), eq(target), anyList(), eq(input)))
                .thenReturn(new ManualIngestPlanner.Decision(plan, List.of(), verdict));
        manual.start("movie", "task", "hash", 1L, temp, target, input, "owner");
    }

    private void continueWith(String action) {
        manual.decide(row, action, row.version());
        manual.run(row);
    }

    @Test void isolatedMovieCannotBeRetiredWithoutAnInventory() throws Exception {
        var snapshot = new Snapshot(plan, "proof", Map.of(), List.of(), "CD2_STAGED", Map.of(), "account");
        var previous = new OrganizationRecoveryJournal.Payload(snapshot, Map.of(), "oldHash",
                client.offlineDirectoryForPath(target), 1, 0, 1, 42, null, true, null);
        var prior = new Row("movie", "old", json.writeValueAsString(previous), "VERIFY", "ISOLATED", 3, "old", 0, 1, "identity");
        when(mapper.get("movie", "old")).thenReturn(prior);
        when(mapper.supersedeIsolated(prior)).thenReturn(1);
        when(scheduler.isolatedPredecessor(any())).thenReturn("movie:old");
        var old = new ManualReplacement.Existing("old", target, "/backup", "proof", Map.of(), List.of(), List.of());
        when(replacement.inspectIsolated(input, plan, snapshot)).thenReturn(old);
        when(cd2.capture(plan)).thenReturn(snapshot);
        when(delivery.status("manual_movie", "task")).thenReturn("COMPLETE");
        start("PASS");
        assertThat(manual.status(row).phase()).isEqualTo("STOPPED");
        verify(mapper, never()).supersedeIsolated(any());
        verify(scheduler, never()).releaseSuperseded(anyString());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"rename", "gather", "publishFiles", "supplement"})
    void fileReviewExplainsProgressAndConsumesOnlyExplicitRecheck(String operation) {
        when(cd2.capture(plan)).thenReturn(new Snapshot(plan, "proof", Map.of(), List.of()));
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        doAnswer(call -> {
            var cp = call.<CloudDrive2LibraryOrganizer.PublishRecheck>getArgument(2);
            var sources = List.of(temp + "/film.mkv");
            var targets = List.of(temp + "/Arrival.mkv");
            String key = "CD2_STAGED:0:" + operation;
            if (attempts.incrementAndGet() == 1) {
                cp.scope(key, operation, sources, targets);
                cp.save(key, com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.ActionState.SENT);
                cp.returned(key);
            } else {
                assertThat(cp.consumeFileRecheck(key, "publish", sources, targets)).isFalse();
                assertThat(cp.consumeFileRecheck(key, operation, List.of("other"), targets)).isFalse();
                assertThat(cp.consumeFileRecheck(key, operation, sources, targets)).isTrue();
            }
            assertThat(cp.consumeFileRecheck(key, operation, sources, targets)).isFalse();
            throw new com.medianexus.orchestrator.integration.clouddrive.CloudDrive2FileReview(
                    ("rename".equals(operation) ? "暂存文件重命名待核查 · 已自动补改一次" : "文件移动待核查 · 已自动补移一次")
                            + "，本批已确认 0/1 个文件（Arrival.mkv）");
        }).when(cd2).resume(any(), anyMap(), any());
        start("PASS");
        assertThat(manual.status(row).message()).contains("待核查", "0/1", "已自动补", "Arrival.mkv",
                "已暂停发布", "无需重新下载", "核查并继续").doesNotContain("计划外");
        assertThat(manual.status(row).actions()).containsExactly("RECHECK");
        continueWith("RECHECK");
        assertThat(attempts.get()).isEqualTo(2);
    }

    @Test void publicationObservationsNeverPromoteReceiptToDone() {
        when(cd2.capture(plan)).thenReturn(new Snapshot(plan, "proof", Map.of(), List.of()));
        doAnswer(call -> {
            var checkpoint = call.<com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.Checkpoint>getArgument(2);
            String key = "CD2_STAGED:0:rename";
            checkpoint.scope(key, "rename", List.of("film.mkv"), List.of("Arrival.mkv"));
            checkpoint.save(key, com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.ActionState.SENT);
            assertThat(manual.status(row).batches().get(0).returned()).isNull();
            checkpoint.returned(key);
            assertThat(manual.status(row).batches().get(0).returned()).isNotNull();
            assertThat(manual.status(row).batches().get(0).confirmed()).isNull();
            checkpoint.save(key, com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.ActionState.DONE);
            return null;
        }).when(cd2).resume(any(), anyMap(), any());
        start("PASS");
        var batch = manual.status(row).batches().get(0);
        assertThat(batch.confirmed()).isGreaterThanOrEqualTo(batch.returned());
        assertThat(batch.sources()).containsExactly("film.mkv");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"legacy", "INTERNAL", "DEADLINE_EXCEEDED", "returned"})
    void automaticDirectoryRetryStillRequiresReceiptAndSinglePermit(String outcome) throws Exception {
        var snapshot = new Snapshot(plan, "proof", Map.of(), List.of(), "CD2_STAGED", Map.of(), "account");
        when(cd2.capture(plan)).thenReturn(snapshot);
        String key = "CD2_STAGED:2:publish";
        var sources = List.of(temp + "/Arrival");
        var targets = List.of(target);
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        doAnswer(call -> {
            var cp = call.<CloudDrive2LibraryOrganizer.PublishRecheck>getArgument(2);
            int attempt = attempts.incrementAndGet();
            if (attempt == 1) {
                cp.scope(key, "publish", sources, targets);
                cp.save(key, com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.ActionState.SENT);
            }
            if (attempt == 1 && "returned".equals(outcome)) cp.returned(key);
            assertThat(cp.permit(key, List.of("other"), targets)).isNull();
            var permit = cp.permit(key, sources, targets);
            if (attempt == 2 && "returned".equals(outcome)) {
                assertThat(permit).isNotNull();
                permit.verifyBackup().run();
                permit.consume().run();
                assertThat(json.readTree(row.payload()).path("publishRetryConsumed").asLong()).isPositive();
            } else assertThat(permit).isNull();
            var failure = new IllegalStateException("lost receipt");
            if (attempt == 1 && !"legacy".equals(outcome) && !"returned".equals(outcome)) {
                var move = mock(com.medianexus.orchestrator.integration.clouddrive.CloudDrive2MoveFailure.class);
                when(move.getStatusCode()).thenReturn(io.grpc.Status.Code.valueOf(outcome));
                failure.addSuppressed(move);
            }
            throw failure;
        }).when(cd2).resume(any(), anyMap(), any());
        start("PASS");
        if ("legacy".equals(outcome)) {
            var state = json.readValue(row.payload(), ManualOrganization.State.class);
            state.publishRpcInternal = null;
            state.milestones.put("CHECK_ACCEPTED", 1L);
            row = new Row(row.taskType(), row.taskId(), json.writeValueAsString(state), row.phase(), row.status(),
                    row.version(), row.ownerToken(), row.nextCheck(), 0, null);
        }
        manual.run(row);
        manual.run(row);
        assertThat(attempts.get()).isEqualTo(3);
    }

    private void selectedMovie(String oldId) {
        var old = new ManualReplacement.Existing(oldId, target, "/backup", "proof", Map.of(), List.of(), List.of());
        String version = ManualReplacement.version("old", target, List.of());
        var selected = new ManualIngestPlanner.Input("MOVIE", 42, "Arrival", null, 2016, null, null,
                "MANUAL; replacementVersion=" + version + "; reason=ok");
        when(planner.plan(eq(temp), eq(target), anyList(), eq(selected)))
                .thenReturn(new ManualIngestPlanner.Decision(plan, List.of(), "PASS"));
        when(replacement.inspect("MOVIE", 42, null, plan)).thenReturn(old);
        when(cd2.capture(plan)).thenReturn(new Snapshot(plan, "proof", Map.of(), List.of(), "CD2_STAGED", Map.of(), "account"));
        when(delivery.status("manual_movie", "task")).thenReturn("COMPLETE");
        manual.start("movie", "task", "hash", 1L, temp, target, selected, "owner");
    }

    @Test void legacyDigestNeverAuthorizesReplacement() {
        selectedMovie("old");
        assertThat(manual.status(row).phase()).isEqualTo("STOPPED");
        verifyNoInteractions(delivery);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void explicitMovieAdditionRetainsOldSourceThroughJournal(boolean failIdentity) {
        var auth = mock(AuthService.class);
        var archive = mock(ManualReplacementArchive.class);
        org.springframework.test.util.ReflectionTestUtils.setField(manual, "auth", auth);
        org.springframework.test.util.ReflectionTestUtils.setField(manual, "archive", archive);
        var revision = "a".repeat(64);
        var selected = new ManualIngestPlanner.Input("MOVIE", 42, "Arrival", null, 2016, null, null,
                "MANUAL; replacementVersion=add:" + revision + "; reason=ok");
        when(planner.plan(eq(temp), eq(target), anyList(), eq(selected)))
                .thenReturn(new ManualIngestPlanner.Decision(plan, List.of(), "PASS"));
        var incoming = new MediaVersion.Part(null, temp + "/film.mkv", "new", null, 123, 12L, "FILE");
        when(planner.measure(any(), anyList(), anyList())).thenReturn(new MediaVersion("v", List.of(incoming),
                "1080p", new java.math.BigDecimal("8.34"), ""));
        String name = "Arrival - 2160p.mkv";
        var old = new ManualReplacement.Existing("movie", target, "/backup", "proof", Map.of(name, 456L),
                List.of(new ManualReplacement.Pointer("movie", "/p.strm", "/media/" + name, null, null)), List.of());
        var prior = new MediaVersion.Part(null, name, "old", null, 456, null, "UNKNOWN");
        var stock = new VersionInventory(revision, List.of(new MediaVersion.Stock("old", "2160p", null, List.of(prior))), Map.of());
        when(replacement.inventory("MOVIE", 42, null, target, Map.of())).thenReturn(stock);
        when(replacement.inspectVersions(eq(selected), any())).thenReturn(old);
        when(cd2.captureSupplement(any(), eq(old.files()))).thenAnswer(call ->
                new Snapshot(call.getArgument(0), "proof", Map.of(), List.of(), "CD2_STAGED", Map.of(), "account"));
        when(delivery.status("manual_movie", "task")).thenReturn("COMPLETE");
        if (failIdentity) doThrow(new IllegalStateException("wrong identity")).doNothing()
                .when(replacement).verifyVersions(any(), any(), any());
        manual.start("movie", "task", "hash", 1L, temp, target, selected, "owner");
        if (failIdentity) {
            assertThat(manual.read(row).step).isEqualTo(ManualOrganization.Step.VERIFY);
            assertThat(manual.status(row).actions()).isEmpty();
            manual.run(row);
            verify(cd2).resume(any(), anyMap(), any());
        }
        assertThat(manual.status(row).phase()).as(manual.status(row).message()).isEqualTo("COMPLETE");
        assertThat(manual.read(row).publication.retained()).isEqualTo(old.files());
        verify(auth, atLeastOnce()).requireVersionAdmin(1L);
        verify(delivery).enqueue(eq("MOVIE"), eq(target), argThat(v -> v.size() == 2
                && v.get(1).path().endsWith("Arrival - 1080p 8.3Mbps.mkv")), any());
    }

    @Test void legacySeasonCannotConfirmAwayMissingEpisodes() {
        var seasonPlan = LibraryOrganizationPlan.publish(temp, target, List.of(
                new LibraryOrganizationPlan.Entry(1, temp + "/one.mkv", "S02E01.mkv", 123, 1, "VIDEO", "正片")));
        var pointers = List.of(new ManualReplacement.Pointer("one", "one.strm", "one.mkv", 1, null));
        String version = ManualReplacement.version("old", target, pointers);
        var selected = new ManualIngestPlanner.Input("TV", 42, "Show", null, null, 2, null,
                "SELECTED_SERIES; replacementVersion=" + version + "; reason=ok");
        when(paths.media("task", "TV", target)).thenReturn(temp);
        when(planner.plan(eq(temp), eq(target), anyList(), eq(selected)))
                .thenReturn(new ManualIngestPlanner.Decision(seasonPlan, List.of(), "PASS"));
        when(replacement.inspect("TV", 42, 2, seasonPlan)).thenReturn(new ManualReplacement.Existing(
                "old", target, "/backup", "proof", Map.of(), pointers, List.of(2, 4)));
        manual.start("series", "task", "hash", 17L, temp, target, selected, "owner");
        assertThat(manual.status(row).phase()).isEqualTo("STOPPED");
        assertThat(manual.read(row).missing()).containsExactly(2, 4);
        verifyNoInteractions(delivery);
    }

    @Test void movieWithoutIntentCannotConfirmWholeDirectoryReplacement() {
        var old = new ManualReplacement.Existing("old", target, "/backup", "proof", Map.of(), List.of(), List.of());
        when(replacement.inspect("MOVIE", 42, null, plan)).thenReturn(old);
        start("PASS");
        assertThat(manual.status(row).actions()).isEmpty();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> continueWith("CONFIRM_REPLACE"))
                .hasMessageContaining("状态已变化");
        verifyNoInteractions(delivery);
    }

    private void startSeason() {
        var series = new ManualIngestPlanner.Input("TV", 42, "Show", null, null, 2, null, null);
        when(paths.media("task", "TV", target)).thenReturn(temp);
        when(planner.plan(eq(temp), eq(target), anyList(), eq(series)))
                .thenReturn(new ManualIngestPlanner.Decision(plan, List.of(), "PASS"));
        manual.start("series", "task", "hash", 17L, temp, target, series, "owner");
    }

    private ManualOrganization restart(RecoveryDrive drive) {
        return new ManualOrganization(mapper, json, tx, paths, client, scheduler, planner, drive.organizer(client),
                replacement, notices, mock(IngestTaskEvents.class), delivery, acceptance);
    }

    private RecoveryDrive publishEpisodes(int count) {
        return publishEpisodes(count, "series", "TV", new RecoveryDrive());
    }

    private RecoveryDrive partialMove(String type, String category) {
        var drive = new RecoveryDrive();
        drive.partial = true;
        return publishEpisodes(20, type, category, drive);
    }

    private RecoveryDrive publishEpisodes(int count, String type, String category, RecoveryDrive drive) {
        String stage = STAGE.replace("/Cloud", "/pikpak");
        String season = TARGET.replace("/Cloud", "/pikpak");
        var series = new ManualIngestPlanner.Input(category, 42, "Show", null, null, 1, null, null);
        when(paths.media("task", category, season)).thenReturn(stage);
        when(client.offlineDirectoryForPath(anyString())).thenReturn(new OpenListClient.OfflineDirectory("account", "/", "/"));
        var entries = new java.util.ArrayList<LibraryOrganizationPlan.Entry>();
        for (int i = 1; i <= count; i++) {
            String file = "E" + i + ".mkv";
            drive.tree.put(STAGE + "/Pack/" + file, 100L + i);
            entries.add(new LibraryOrganizationPlan.Entry(i, stage + "/Pack/" + file, file, 100L + i, i, "VIDEO", ""));
        }
        if (drive.tree.containsKey(STAGE + "/notes.txt"))
            entries.add(new LibraryOrganizationPlan.Entry(count + 1, stage + "/notes.txt", null, 5L, null, "RETAIN", ""));
        when(planner.plan(eq(stage), eq(season), anyList(), eq(series))).thenReturn(
                new ManualIngestPlanner.Decision(LibraryOrganizationPlan.publish(stage, season, entries), List.of(), "PASS"));
        when(delivery.status("manual_" + type, "task")).thenReturn("COMPLETE");
        restart(drive).start(type, "task", "hash", 17L, stage, season, series, "owner");
        return drive;
    }

    private void elapseRecoveryWindow() throws Exception {
        var s = manual.read(row);
        s.observedAt -= 300_000;
        s.uncertainSince -= 300_000;
        if (s.formalProbeAt != 0) s.formalProbeAt -= 300_000;
        s.batches.replaceAll((key,b) -> new OrganizationRecoveryJournal.PublicationBatch(key, b.operation(), b.sources(),
                b.targets(), b.registered() - 300_000, b.returned(), b.confirmed(), b.blocked()));
        row = new Row(row.taskType(), "task", json.writeValueAsString(s), "MANUAL", row.status(), row.version(), "owner", 0, 0, null);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"series,TV", "anime,ANIME"})
    void partialInternalRepairsOnlyFourThenSendsNextTenAcrossRestart(String type, String category) throws Exception {
        var drive = partialMove(type, category);
        assertThat(manual.status(row).message()).contains("6/10");
        assertThat(manual.status(row).actions()).isEmpty();
        assertThat(row.nextCheck()).isGreaterThan(System.currentTimeMillis());
        assertThat(manual.status(row).batches().get(0).returned()).isNull();
        verifyNoInteractions(delivery);
        drive.failRead = true;
        restart(drive).run(row);
        drive.failRead = false;
        restart(drive).run(row);
        assertThat(manual.read(row).observedSources).hasSize(4);
        assertThat(drive.moves).hasSize(1);
        elapseRecoveryWindow();
        restart(drive).run(row);
        assertThat(drive.moves).hasSize(3);
        assertThat(drive.moves.get(1)).isEqualTo(drive.moves.get(0).subList(6, 10));
        assertThat(drive.moves.get(2)).hasSize(10).doesNotContainAnyElementsOf(drive.moves.get(0));
        assertThat(row.status()).as(manual.status(row).message()).isEqualTo("COMPLETE");
        verify(delivery).enqueue(eq(category), anyString(), argThat(v -> v.size() == 20), any());
        verify(acceptance).recordCompletion(eq(type), eq("task"), any());
        assertThat(drive.deletes).isZero();
        restart(drive).cleanup(row);
        assertThat(drive.deletes).isOne();
        assertThat(row.nextCheck()).isEqualTo(Long.MAX_VALUE);
    }

    @Test void failedRepairGateRestoresEvidenceButUnknownSubsetIsNeverReplayed() throws Exception {
        var drive = partialMove("series", "TV");
        restart(drive).run(row);
        elapseRecoveryWindow();
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        drive.onStageRead = () -> {
            if (reads.incrementAndGet() == 2) throw new IllegalStateException("late read failure");
        };
        restart(drive).run(row);
        assertThat(drive.moves).hasSize(1);
        assertThat(manual.read(row).sentSources).hasSize(10);
        restart(drive).run(row);
        elapseRecoveryWindow();
        drive.loseMove = true;
        restart(drive).run(row);
        assertThat(manual.read(row).sentSources).hasSize(4);
        for (int i = 0; i < 5; i++) {
            elapseRecoveryWindow();
            restart(drive).run(row);
        }
        assertThat(drive.moves).hasSize(2);
        assertThat(row.nextCheck()).isBetween(System.currentTimeMillis() + 9_000, System.currentTimeMillis() + 10_000);
        assertThat(manual.status(row).actions()).isEmpty();
        verifyNoInteractions(delivery);
    }

    @Test void startupShortensOnlyOrphanedFinalManifestWait() throws Exception {
        var drive = new RecoveryDrive();
        drive.tree.put(STAGE + "/notes.txt", 5L);
        drive.staleFormal = true;
        publishEpisodes(2, "series", "TV", drive);
        var journal = new OrganizationRecoveryJournal(mapper, json, scheduler, client, drive.organizer(client), acceptance);
        var runner = restart(drive);
        org.springframework.test.util.ReflectionTestUtils.setField(journal, "manual", runner);
        when(mapper.unfinished()).thenAnswer(call -> List.of(row));
        long later = System.currentTimeMillis() + 960_000;
        var state = manual.read(row);
        state.retryCount = 7;
        String payload = json.writeValueAsString(state);
        row = new Row("series", "task", payload, "MANUAL", "RUNNING", row.version(), "unknown", later, 0, null);
        journal.startupGuardInstalled();
        assertThat(row.nextCheck()).isEqualTo(later);
        state.actions.clear();
        row = new Row("series", "task", json.writeValueAsString(state), "MANUAL", "RUNNING", row.version(),
                "RETIRED:old", later, 0, null);
        journal.startupGuardInstalled();
        assertThat(row.nextCheck()).isEqualTo(later);
        row = new Row("series", "task", payload, "MANUAL", "RUNNING", row.version(), "RETIRED:old", later, 0, null);
        int reads = drive.postMoveReads.size();
        journal.startupGuardInstalled();
        assertThat(row.nextCheck() - System.currentTimeMillis()).isBetween(9000L, 10000L);
        assertThat(row.payload()).isEqualTo(payload);
        assertThat(runner.activeCheckDue(row.nextCheck())).isTrue();
        assertThat(drive.postMoveReads).hasSize(reads);
        assertThat(drive.moves).hasSize(1);
        verifyNoInteractions(delivery);
    }

    @Test void retainedFilesRecheckReadFailureAfterLastMoveOnRestart() {
        var drive = new RecoveryDrive();
        drive.tree.put(STAGE + "/notes.txt", 5L);
        drive.staleFormal = true;
        publishEpisodes(2, "series", "TV", drive);
        assertThat(manual.read(row).cleanupKey).isNull();
        assertThat(row.nextCheck() - System.currentTimeMillis()).isBetween(1000L, 2000L);
        drive.failRead = true;
        restart(drive).run(row);
        assertThat(row.nextCheck() - System.currentTimeMillis()).isBetween(4000L, 5000L);
        verifyNoInteractions(delivery);
        drive.failRead = drive.staleFormal = false;
        restart(drive).run(row);
        assertThat(row.status()).isEqualTo("COMPLETE");
        assertThat(drive.moves).hasSize(1);
        assertThat(drive.tree).containsEntry(STAGE + "/notes.txt", 5L);
        assertThat(drive.deletes).isZero();
    }

    @Test void completedWritesRecheckMissingAndUnavailableManifestWithoutReplaying() {
        var drive = new RecoveryDrive();
        drive.staleFormal = true;
        publishEpisodes(2, "series", "TV", drive);
        for (long delay : List.of(2000L, 5000L, 10000L, 10000L)) {
            assertThat(row.status()).isEqualTo("RUNNING");
            assertThat(row.nextCheck() - System.currentTimeMillis()).isBetween(delay - 1000, delay);
            assertThat(drive.moves).hasSize(1);
            assertThat(drive.deletes).isZero();
            verifyNoInteractions(delivery);
            drive.failRead = !drive.failRead;
            restart(drive).run(row);
        }
        drive.staleFormal = false;
        restart(drive).run(row);
        assertThat(row.status()).isEqualTo("COMPLETE");
        assertThat(drive.moves).hasSize(1);
    }

    @Test void normalMoveReadsOrdinarilyBeforeIndependentDelivery() {
        var drive = publishEpisodes(2);
        assertThat(row.status()).isEqualTo("COMPLETE");
        assertThat(drive.postMoveReads.subList(0, 2)).containsExactly("N " + STAGE + "/Pack", "N " + TARGET);
        assertThat(drive.postMoveReads).contains("F " + TARGET).doesNotContain("F " + STAGE + "/Pack");
    }

    @Test void unknownAllVisibleWaitsForFormalCacheAcrossRestart() throws Exception {
        var drive = new RecoveryDrive();
        drive.loseReceipt = true;
        publishEpisodes(2, "series", "TV", drive);
        assertThat(row.status()).isEqualTo("RUNNING");
        for (int i = 0; i < 4; i++) restart(drive).run(row);
        assertThat(drive.postMoveReads).allMatch(read -> read.startsWith("N "));
        drive.staleFormal = true;
        crossStagingCache();
        restart(drive).run(row);
        drive.staleFormal = false;
        restart(drive).run(row);
        assertThat(drive.postMoveReads).filteredOn(("F " + TARGET)::equals).hasSize(1);
        verifyNoInteractions(delivery);
        drive.tree.put(STAGE + "/Pack/E1.mkv", 101L);
        elapseRecoveryWindow();
        restart(drive).run(row);
        verifyNoInteractions(delivery);
        drive.tree.remove(STAGE + "/Pack/E1.mkv");
        restart(drive).run(row);
        assertThat(row.status()).isEqualTo("COMPLETE");
        assertThat(drive.moves).hasSize(1);
    }

    private void crossStagingCache() throws Exception {
        var state = manual.read(row);
        state.uncertainSince -= 20_000;
        state.batches.replaceAll((key,b) -> new OrganizationRecoveryJournal.PublicationBatch(key, b.operation(), b.sources(),
                b.targets(), b.registered() - 20_000, null, null, false));
        row = new Row("series", "task", json.writeValueAsString(state), "MANUAL", "RUNNING", row.version(), "owner", 0, 0, null);
    }

    @Test void crossCacheProofDoesNotWaitFiveMinutesOrRequireMissingHash() throws Exception {
        var drive = new RecoveryDrive();
        drive.loseReceipt = true;
        drive.sourceHash = "a".repeat(40);
        publishEpisodes(2, "series", "TV", drive);
        crossStagingCache();
        drive.targetHash = "b".repeat(40);
        restart(drive).run(row);
        verifyNoInteractions(delivery);
        drive.targetHash = null;
        restart(drive).run(row);
        assertThat(row.status()).isEqualTo("COMPLETE");
        assertThat(drive.moves).hasSize(1);
        assertThat(drive.postMoveReads).doesNotContain("F " + STAGE + "/Pack");
    }

    @Test void freshContradictionCannotStartRepairWindow() throws Exception {
        var drive = partialMove("series", "TV");
        drive.staleFormal = true;
        restart(drive).run(row);
        assertThat(manual.read(row).observedSources).isEmpty();
        elapseRecoveryWindow();
        drive.staleFormal = false;
        restart(drive).run(row);
        assertThat(drive.moves).hasSize(1);
        assertThat(manual.read(row).observedSources).hasSize(4);
    }

    @Test void stableReturnedMoveRepairsBeforeCombinedTimeout() throws Exception {
        var drive = partialMove("series", "TV");
        restart(drive).run(row);
        var state = manual.read(row);
        state.observedAt -= 16_000;
        row = new Row("series", "task", json.writeValueAsString(state), "MANUAL", "RUNNING", row.version(), "owner", 0, 0, null);
        restart(drive).run(row);
        assertThat(drive.moves).extracting(List::size).containsExactly(10, 4, 10);
        assertThat(row.status()).isEqualTo("COMPLETE");
    }

    @Test void zeroProgressReturnedInternalRepairsAutomaticallyAndCompletes() throws Exception {
        var drive = new RecoveryDrive();
        drive.zeroProgressInternalCount = 1;
        publishEpisodes(10, "series", "TV", drive);
        restart(drive).run(row);
        var state = manual.read(row);
        state.observedAt -= 16_000;
        row = new Row("series", "task", json.writeValueAsString(state), "MANUAL", "RUNNING", row.version(), "owner", 0, 0, null);
        restart(drive).run(row);
        assertThat(drive.moves).extracting(List::size).containsExactly(10, 10);
        assertThat(row.status()).isEqualTo("COMPLETE");
    }

    @Test void zeroProgressReturnedInternalStopsAfterTwoRepairs() throws Exception {
        var drive = new RecoveryDrive();
        drive.zeroProgressInternalCount = 10;
        publishEpisodes(10, "series", "TV", drive);
        for (int i = 0; i < 4; i++) {
            restart(drive).run(row);
            elapseRecoveryWindow();
            restart(drive).run(row);
        }
        assertThat(drive.moves).hasSize(3);
        assertThat(row.status()).isEqualTo("RUNNING");
        verifyNoInteractions(delivery);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void disconnectedPartialWaitsForBudgetThenOnlyRepairsOutstandingFiles(boolean late) throws Exception {
        var drive = new RecoveryDrive();
        drive.partial = drive.disconnect = true;
        publishEpisodes(16, "series", "TV", drive);
        restart(drive).run(row);
        var state = manual.read(row);
        state.observedAt -= 30_000;
        state.batches.replaceAll((key,b) -> new OrganizationRecoveryJournal.PublicationBatch(key, b.operation(), b.sources(),
                b.targets(), b.registered() - 230_000, null, null, false));
        row = new Row("series", "task", json.writeValueAsString(state), "MANUAL", "RUNNING", row.version(), "owner", 0, 0, null);
        restart(drive).run(row);
        assertThat(drive.moves).hasSize(1);
        verifyNoInteractions(delivery);
        assertThat(manual.status(row).message()).contains("移动回执未知");
        if (late) {
            for (String path : drive.moves.get(0).subList(6, 10))
                drive.tree.put(TARGET + path.substring(path.lastIndexOf('/')), drive.tree.remove(path));
        }
        elapseRecoveryWindow();
        restart(drive).run(row);
        if (late) assertThat(drive.moves).extracting(List::size).containsExactly(10, 6);
        else {
            assertThat(drive.moves).extracting(List::size).containsExactly(10, 4, 6);
            assertThat(drive.moves.get(1)).isEqualTo(drive.moves.get(0).subList(6, 10));
        }
        assertThat(row.status()).isEqualTo("COMPLETE");
    }

    @Test void legacyPartialNeedsFrozenIdentityEvenAfterBudget() throws Exception {
        var drive = partialMove("series", "TV");
        var state = manual.read(row);
        state.sentSources = Map.of();
        state.returnedMoveError = null;
        row = new Row("series", "task", json.writeValueAsString(state), "MANUAL", "RUNNING", row.version(), "owner", 0, 0, null);
        for (int i = 0; i < 3; i++) {
            elapseRecoveryWindow();
            restart(drive).run(row);
        }
        assertThat(drive.moves).hasSize(1);
        verifyNoInteractions(delivery);
    }

    @Test void activeChecksDispatchWithoutEarlyRepair() throws Exception {
        var drive = partialMove("series", "TV");
        var journal = new OrganizationRecoveryJournal(mapper, json, scheduler, client, drive.organizer(client), acceptance);
        var runner = restart(drive);
        org.springframework.test.util.ReflectionTestUtils.setField(journal, "manual", runner);
        String process = (String) org.springframework.test.util.ReflectionTestUtils.getField(journal, "process");
        journal.startupGuardInstalled();
        when(mapper.due(anyLong(), anyString(), anyString())).thenAnswer(call ->
                row.nextCheck() <= call.<Long>getArgument(0) ? List.of(row) : List.of());
        doAnswer(call -> { call.<Runnable>getArgument(2).run(); return null; })
                .when(scheduler).enqueueManualRecovery(eq("series:task"), any(), any());
        for (long delay : List.of(2000L, 5000L, 10000L, 10000L)) {
            assertThat(row.nextCheck() - System.currentTimeMillis()).isBetween(delay - 1000, delay);
            journal.dispatch();
            long version = row.version();
            row = new Row("series", "task", row.payload(), "MANUAL", "RUNNING", version, process, 0, 0, null);
            journal.dispatch();
            assertThat(row.version()).isGreaterThan(version);
            assertThat(runner.activeCheckDue(row.nextCheck() - 1)).isFalse();
            assertThat(runner.activeCheckDue(row.nextCheck())).isTrue();
            assertThat(runner.activeCheckDue(row.nextCheck())).isFalse();
            assertThat(drive.moves).hasSize(1);
        }
        verify(scheduler, times(4)).enqueueManualRecovery(eq("series:task"), any(), any());
        verifyNoInteractions(delivery);
    }

    @Test void completedCleanupIsDispatchedAfterRestartWithoutReservingTarget() {
        var drive = publishEpisodes(2);
        var real = drive.organizer(client);
        var journal = new OrganizationRecoveryJournal(mapper, json, scheduler, client, real, acceptance);
        org.springframework.test.util.ReflectionTestUtils.setField(journal, "manual", restart(drive));
        when(mapper.dueCleanup(anyLong())).thenReturn(row);
        journal.startupGuardInstalled();
        journal.cleanup();
        var work = org.mockito.ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).enqueueStageCleanup(work.capture());
        work.getValue().run();
        assertThat(drive.deletes).isOne();
        assertThat(row.nextCheck()).isEqualTo(Long.MAX_VALUE);
        verify(scheduler).retainOrganizationRecovery(anyString(), any(OpenListClient.OfflineDirectory.class), anyString());
    }

    @Test void contradictoryOrReplacedSourceNeverAuthorizesRepair() throws Exception {
        var drive = partialMove("series", "TV");
        restart(drive).run(row);
        elapseRecoveryWindow();
        drive.tree.put(TARGET + "/E7.mkv", 107L);
        restart(drive).run(row);
        drive.tree.remove(TARGET + "/E7.mkv");
        drive.swapped = STAGE + "/Pack/E7.mkv";
        restart(drive).run(row);
        assertThat(drive.moves).hasSize(1);
        assertThat(manual.read(row).observedSources).isEmpty();
        assertThat(drive.deletes).isZero();
        verifyNoInteractions(delivery);
    }

    @Test void cleanupBlockedBeforeWriteRetriesAfterSuccessWithoutTouchingLateFile() {
        var drive = publishEpisodes(2);
        assertThat(row.status()).as(manual.status(row).message()).isEqualTo("COMPLETE");
        verify(acceptance).recordCompletion(eq("series"), eq("task"), any());
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        drive.onStageRead = () -> {
            if (reads.incrementAndGet() == 2) drive.tree.put(STAGE + "/late.mkv", 1L);
        };
        restart(drive).cleanup(row);
        assertThat(drive.deletes).isZero();
        assertThat(manual.read(row).batches.get(manual.read(row).cleanupKey).blocked()).isTrue();
        assertThat(row.status()).isEqualTo("COMPLETE");
        drive.tree.remove(STAGE + "/late.mkv");
        drive.swapped = STAGE;
        restart(drive).cleanup(row);
        assertThat(drive.deletes).isZero();
        drive.swapped = null;
        restart(drive).cleanup(row);
        assertThat(drive.deletes).isOne();
        assertThat(drive.tree).containsEntry(TARGET + "/E1.mkv", 101L);
        verify(delivery).enqueue(any(), any(), any(), any());
    }

    @Test void lateFileAfterFinalCheckSurvivesCleanup() {
        var drive = publishEpisodes(2);
        drive.lateFile = true;
        restart(drive).cleanup(row);
        assertThat(drive.tree).containsEntry(STAGE + "/Pack/late.mkv", 1L);
        assertThat(row.status()).isEqualTo("COMPLETE");
        assertThat(drive.deletes).isZero();
    }

    @Test void delayedSuccessfulRepairDoesNotResend() throws Exception {
        var drive = partialMove("series", "TV");
        drive.delayedMove = true;
        for (int i = 0; i < 6; i++) {
            restart(drive).run(row);
            elapseRecoveryWindow();
        }
        assertThat(drive.moves).hasSize(2);
        for (String source : drive.moves.get(1))
            drive.tree.put(TARGET + source.substring(source.lastIndexOf('/')), drive.tree.remove(source));
        drive.delayedMove = false;
        restart(drive).run(row);
        assertThat(drive.moves).extracting(List::size).containsExactly(10, 4, 10);
        assertThat(row.status()).isEqualTo("COMPLETE");
    }

    @Test void cleanupUnknownReceiptNeverRepeatsDelete() {
        var drive = publishEpisodes(2);
        drive.loseDelete = true;
        restart(drive).cleanup(row);
        assertThat(row.nextCheck() - System.currentTimeMillis()).isBetween(14000L, 15000L);
        restart(drive).cleanup(row);
        assertThat(drive.deletes).isOne();
        assertThat(manual.read(row).cleanupKey).isNotNull();
        drive.tree.remove(STAGE);
        restart(drive).cleanup(row);
        assertThat(manual.read(row).cleanupKey).isNull();
        assertThat(row.status()).isEqualTo("COMPLETE");
    }

    @Test void pendingSeriesResumesAtVerificationWithoutConfirmation() {
        when(cd2.capture(plan)).thenReturn(new Snapshot(plan, "proof", Map.of(), List.of(), "CD2_STAGED", Map.of(), "account"));
        when(delivery.status("manual_series", "task")).thenReturn("COMPLETE");
        doThrow(new OrganizationVerificationException("EMBY_SERIES_INDEX_OR_IDENTITY_PENDING", false))
                .doNothing().when(acceptance).verify(eq("series"), any());
        startSeason();
        assertThat(row.status()).isEqualTo("RUNNING");
        assertThat(row.nextCheck()).isPositive();
        manual.run(row);
        verify(cd2).resume(any(), anyMap(), any());
        verify(acceptance, never()).prepareSeriesRepair(any());
        verify(acceptance).recordCompletion(eq("series"), eq("task"), any());
    }

    @Test void pendingSeriesBacksOffAfterThirtySecondsWithoutWriting() throws Exception {
        when(cd2.capture(plan)).thenReturn(new Snapshot(plan, "proof", Map.of(), List.of(), "CD2_STAGED", Map.of(), "account"));
        when(delivery.status("manual_series", "task")).thenReturn("COMPLETE");
        doThrow(new OrganizationVerificationException("EMBY_SERIES_INDEX_OR_IDENTITY_PENDING", false))
                .when(acceptance).verify(eq("series"), any());
        startSeason();
        var state = manual.read(row);
        state.identityWaitStarted = System.currentTimeMillis() - 30_000;
        row = new Row("series", "task", json.writeValueAsString(state), "MANUAL", "RUNNING", row.version(), "owner", 0, 0, null);
        manual.run(row);
        assertThat(manual.status(row).actions()).isEmpty();
        assertThat(row.nextCheck()).isGreaterThan(System.currentTimeMillis());
        verify(acceptance, never()).prepareSeriesRepair(any());
    }

    @Test void unverifiedSeasonConflictNeverReidentifiesParent() {
        when(cd2.capture(plan)).thenReturn(new Snapshot(plan, "proof", Map.of(), List.of(), "CD2_STAGED", Map.of(), "account"));
        when(delivery.status("manual_series", "task")).thenReturn("COMPLETE");
        doThrow(new OrganizationVerificationException("EMBY_SERIES_IDENTITY_CONFLICT", true))
                .when(acceptance).verify(eq("series"), any());
        startSeason();
        assertThat(manual.status(row).actions()).isEmpty();
        verify(acceptance, never()).prepareSeriesRepair(any());
        verify(acceptance, never()).recordCompletion(any(), any(), any());
    }

    @Test void seriesRepairPersistsIntentAndOnlyObservesAfterLostResponse() throws Exception {
        var series = new ManualIngestPlanner.Input("TV", 42, "Show", null, null, 2, null, null);
        when(paths.media("task", "TV", target)).thenReturn(temp);
        when(planner.plan(eq(temp), eq(target), anyList(), eq(series)))
                .thenReturn(new ManualIngestPlanner.Decision(plan, List.of(
                        new ManualIngestPlanner.Check("identity", "", "PASS", ""),
                        new ManualIngestPlanner.Check("episodes", "", "PASS", "")), "PASS"));
        when(cd2.capture(plan)).thenReturn(new Snapshot(plan, "proof", Map.of(), List.of(), "CD2_STAGED", Map.of(), "account"));
        when(delivery.status("manual_series", "task")).thenReturn("COMPLETE");
        var conflict = new OrganizationVerificationException("EMBY_SERIES_IDENTITY_CONFLICT", true);
        doThrow(conflict).doThrow(conflict).doThrow(conflict).doNothing().when(acceptance).verify(eq("series"), any());
        var apply = mock(Runnable.class);
        when(acceptance.prepareSeriesRepair(any())).thenReturn(new OrganizationRecoveryAcceptance.SeriesRepair("7", apply));
        doAnswer(call -> {
            assertThat(manual.read(row).seriesRepairItem).isEqualTo("7");
            throw new com.medianexus.orchestrator.integration.emby.EmbyClientException("timeout");
        }).when(apply).run();
        manual.start("series", "task", "hash", 17L, temp, target, series, "owner");
        verify(apply).run(); // The first confirmed mismatch triggers the only write.
        manual.run(row);
        manual.run(row);
        verify(acceptance, never()).recordCompletion(any(), any(), any());
        manual.run(row);
        verify(apply).run();
        verify(acceptance).verifyRepairedSeries(any(), eq("7"));
        verify(cd2).resume(any(), anyMap(), any());
        verify(acceptance).recordCompletion(eq("series"), eq("task"), any());
    }

    @Test void oldBackupCheckpointCannotResumeDirectoryMove() throws Exception {
        when(cd2.capture(plan)).thenReturn(new Snapshot(plan, "proof", Map.of(), List.of(), "CD2_STAGED", Map.of(), "account"));
        start("PASS");
        var state = manual.read(row);
        state.step = ManualOrganization.Step.BACKUP;
        state.existing = new ManualReplacement.Existing("old", target, "/backup", "proof", Map.of(), List.of(), List.of());
        state.actions.put("replacement:root", com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.ActionState.DONE);
        row = new Row("movie", "task", json.writeValueAsString(state), "MANUAL", "RUNNING", row.version(), "owner", 0, 0, null);
        manual.run(row);
        assertThat(manual.status(row).phase()).isEqualTo("REVIEW");
    }

    @Test void failedGateCheckpointsCannotAuthorizeIdentityOrReplacement() {
        failPhase = "IDENTITY_CONFIRM";
        start("CONFIRM");
        assertThat(manual.status(row).actions()).isEmpty();
        manual.run(row);
        assertThat(manual.status(row).phase()).isEqualTo("IDENTITY_CONFIRM");
        verifyNoInteractions(replacement);
        when(replacement.inspect("MOVIE", 42, null, plan)).thenReturn(new ManualReplacement.Existing(
                "old", target, "/backup", "proof", Map.of(), List.of(), List.of()));
        continueWith("CONFIRM_IDENTITY");
        assertThat(manual.status(row).phase()).isEqualTo("STOPPED");
        verify(cd2, never()).capture(any());
        verify(cd2).readStaging(temp);
        verify(planner).plan(eq(temp), eq(target), anyList(), eq(input));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"RETIRED:old", "test:9223372036854775807:old"})
    void restartContinuesOriginalDeliveryWithoutRepublishing(String previousOwner) {
        when(cd2.capture(plan)).thenReturn(new Snapshot(plan, "proof", Map.of(), List.of(), "CD2_STAGED", Map.of(), "account"));
        when(delivery.status("manual_movie", "task")).thenReturn("MOUNT", "COMPLETE");
        start("PASS");
        row = new Row("movie", "task", row.payload(), "MANUAL", "RUNNING", row.version(), previousOwner, 0, 0, null);
        var journal = new OrganizationRecoveryJournal(mapper, json, scheduler, client, cd2, acceptance);
        org.springframework.test.util.ReflectionTestUtils.setField(journal, "manual", manual);
        org.springframework.test.util.ReflectionTestUtils.setField(journal, "process", "test:123:new");
        when(mapper.unfinished()).thenReturn(List.of(row));
        when(mapper.due(anyLong(), anyString(), anyString())).thenReturn(List.of(row));
        when(mapper.claim(row, "test:123:new")).thenAnswer(call -> {
            row = new Row("movie", "task", row.payload(), "MANUAL", "RUNNING", row.version() + 1, "test:123:new", 0, 0, null);
            return 1;
        });
        journal.startupGuardInstalled();
        journal.dispatch();
        var work = org.mockito.ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).enqueueManualRecovery(eq("movie:task"), argThat(s -> target.equals(s.target) && "hash".equals(s.hash)), work.capture());
        work.getValue().run();
        verify(cd2).readStaging(temp);
        verify(cd2).resume(any(), anyMap(), any());
        verify(delivery).enqueue(any(), any(), any(), any());
        verify(acceptance).recordCompletion(eq("movie"), eq("task"), any());
        assertThat(row.status()).isEqualTo("COMPLETE");
    }

    @Test void pausedManualPredecessorIsNeverClosedByLegacySubmission() throws Exception {
        var snapshot = new Snapshot(plan, "proof", Map.of(), List.of(), "CD2_STAGED", Map.of(), "account");
        var previous = new ManualOrganization.State();
        previous.input = input;
        previous.target = target;
        previous.directory = client.offlineDirectoryForPath(target);
        previous.snapshot = snapshot;
        previous.phase = "DELIVERY_FAILED";
        previous.step = ManualOrganization.Step.DELIVERY;
        var prior = new Row("movie", "old", json.writeValueAsString(previous), "MANUAL", "WAITING", 5,
                "RETIRED:old", Long.MAX_VALUE, 0, null);
        when(mapper.get("movie", "old")).thenReturn(prior);
        when(mapper.manualStage(eq("movie"), eq("old"), eq("stopped"), eq("FAILED"), anyString())).thenReturn(1);
        when(mapper.checkpoint(eq(prior), contains("STOPPED"), eq("MANUAL"), eq("COMPLETE"), eq(Long.MAX_VALUE),
                eq(0), isNull())).thenReturn(1);
        when(scheduler.isolatedPredecessor(any())).thenReturn("movie:old");
        var old = new ManualReplacement.Existing("old", target, "/backup", "proof", Map.of(), List.of(), List.of());
        when(replacement.inspectIsolated(input, plan, snapshot)).thenReturn(old);
        when(cd2.capture(plan)).thenReturn(snapshot);
        when(delivery.status("manual_movie", "task")).thenReturn("MOUNT", "COMPLETE");
        start("PASS");
        assertThat(manual.status(row).phase()).isEqualTo("STOPPED");
        verify(scheduler, never()).releaseSuperseded(anyString());
        verify(mapper, never()).manualStage(eq("movie"), eq("old"), eq("stopped"), eq("FAILED"), anyString());
    }

    @Test void identityMismatchOnlyRechecksVerificationWithoutRepublishing() {
        var snapshot = new Snapshot(plan, "proof", Map.of(), List.of(), "CD2_STAGED", Map.of(), "account");
        when(cd2.capture(plan)).thenReturn(snapshot);
        when(delivery.status("manual_movie", "task")).thenReturn("COMPLETE");
        doThrow(new OrganizationVerificationException("EMBY_IDENTITY_MISMATCH", true)).doNothing()
                .when(acceptance).verify(eq("movie"), any());
        start("PASS");
        assertThat(manual.status(row).actions()).isEmpty();
        verify(acceptance, never()).recordCompletion(any(), any(), any());
        manual.run(row);
        verify(scheduler, never()).markRecoveryIsolated(any(), any());
        verify(cd2).resume(any(), anyMap(), any());
        assertThat(row.status()).isEqualTo("COMPLETE");
    }

    @Test void lostDeliveryReceiptChecksManifestAndAutoResumesOriginalDelivery() {
        var snapshot = new Snapshot(plan, "proof", Map.of(), List.of(), "CD2_STAGED", Map.of(), "account");
        when(cd2.capture(plan)).thenReturn(snapshot);
        doThrow(new IllegalStateException("receipt lost")).doNothing().when(delivery).enqueue(any(), any(), any(), any());
        start("PASS");
        when(delivery.status("manual_movie", "task")).thenReturn("FAILED");
        manual.run(row);
        assertThat(manual.status(row).actions()).isEmpty();
        assertThat(row.nextCheck()).isGreaterThan(System.currentTimeMillis());
        verify(delivery, never()).resumeSaved(any(), any());
        verify(scheduler, never()).markRecoveryIsolated(anyString(), any());
        when(delivery.status("manual_movie", "task")).thenReturn("FAILED", "COMPLETE");
        manual.run(row);
        verify(delivery).resumeSaved("manual_movie", "task");
        verify(cd2).resume(eq(snapshot), anyMap(), any());
        verify(acceptance).recordCompletion(eq("movie"), eq("task"), any());
        assertThat(row.status()).isEqualTo("COMPLETE");
    }
}
