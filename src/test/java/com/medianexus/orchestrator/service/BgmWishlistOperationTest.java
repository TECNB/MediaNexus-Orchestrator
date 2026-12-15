package com.medianexus.orchestrator.service;

import com.medianexus.orchestrator.dto.admin.response.AdminMediaDeletionTaskResponse;
import com.medianexus.orchestrator.dto.bgm.BgmWishlistContract.*;
import com.medianexus.orchestrator.dto.bgm.BgmWishlistOperationContract.*;
import com.medianexus.orchestrator.dto.bgm.BgmWishlistOperationContract.Operation;
import com.medianexus.orchestrator.dto.resources.response.ProwlarrReleaseItemResponse;
import com.medianexus.orchestrator.mapper.UserMapper;
import com.medianexus.orchestrator.model.User;
import com.medianexus.orchestrator.service.BgmWishlistSourceStore.*;
import org.junit.jupiter.api.Test;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BgmWishlistOperationTest {
    @Test void weComSendsFoundBeforeCreationEvenWithoutChineseTitle() {
        Fixture f = new Fixture();
        var release = prepareWeComSeries(f);
        var identity = weComSeries();
        when(f.tasks.createSeries(any(), any(), eq(f.owner))).thenReturn(new BgmWishlistTaskGateway.ActiveTask("SERIES", "task", "PENDING"));
        f.service.openWeCom("found", f.owner, "作品 S01");
        f.service.enqueueWeCom("found", identity, null);
        f.executor.runPending();
        var order = org.mockito.Mockito.inOrder(f.notifications, f.tasks);
        order.verify(f.notifications).sendToWeComUser(eq(1L), contains(":found:"), contains("已找到资源"), contains("2 集"), anyString());
        order.verify(f.tasks).createSeries(any(), eq(release), eq(f.owner));
        assertEquals("CREATED", f.rows.get("found").entries().get(0).status());
    }

    private Identity weComSeries() {
        return new Identity("SERIES", 1, 1, "作品", "Original", 2024, "SERIES");
    }

    private ProwlarrReleaseItemResponse prepareWeComSeries(Fixture f) {
        var release = f.release("Original 1080p").withEvidence(new com.medianexus.orchestrator.dto.resources.response.ReleaseFileEvidence(
                "RECOMMENDABLE", "完整", 2300000000L, 2000000000L, 2, false, false), List.of("1080p"));
        when(f.wishlist.evaluateWeComTarget(any())).thenAnswer(call -> {
            Item item = call.getArgument(0);
            return new Item(item.subjectId(), item.title(), item.originalTitle(), item.coverUrl(), item.year(), item.updatedAt(),
                    item.identity(), "ABSENT", "AVAILABLE", true, List.of(), null, false, "NOT_CHECKED", null, null, false);
        });
        when(f.tasks.weComCandidates(any(), any())).thenReturn(List.of(release));
        return release;
    }

    @Test void weComReportsSeasonRejectionInsteadOfGenericFailure() {
        Fixture f = new Fixture();
        prepareWeComSeries(f);
        when(f.tasks.createSeries(any(), any(), eq(f.owner)))
                .thenThrow(new ReleaseSubmissionSafety.Rejected("未标明季度，无法确认目标季"));
        f.service.openWeCom("season", f.owner, "作品 S01");
        f.service.enqueueWeCom("season", weComSeries(), null);
        f.executor.runPending();
        var entry = f.rows.get("season").entries().get(0);
        assertEquals("SKIPPED", entry.status());
        assertEquals("REJECTED", entry.reason().code());
        assertNull(entry.task());
        verify(f.notifications).sendToWeComUser(eq(1L), contains(":REJECTED:"), anyString(),
                eq("未创建入库任务：未标明季度，无法确认目标季"), anyString());
        assertFalse(new ReleaseSubmissionSafety.Rejected("/private/filename").notice().contains("filename"));
    }

    @Test void riskContractBindsSnakeCaseAndDefaultsLegacyConstructorsToFalse() throws Exception {
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        CandidateInput confirmed = json.readValue("""
                {"subjectId":2,"candidateKey":"candidate","accept_unverified_risk":true}
                """, CandidateInput.class);
        assertTrue(json.valueToTree(confirmed).path("accept_unverified_risk").asBoolean());
        assertFalse(json.valueToTree(new CandidateInput(2L, "candidate")).path("accept_unverified_risk").asBoolean());
        Fixture f = new Fixture();
        var supply = json.valueToTree(new SupplyInput(3L, new IdentityInput("SERIES", 3, 1), f.release("中文")));
        ((com.fasterxml.jackson.databind.node.ObjectNode) supply).put("accept_unverified_risk", true);
        assertTrue(json.valueToTree(json.treeToValue(supply, SupplyInput.class)).path("accept_unverified_risk").asBoolean());
        assertFalse(json.valueToTree(new SupplyInput(3L, new IdentityInput("SERIES", 3, 1), f.release("中文")))
                .path("accept_unverified_risk").asBoolean());
        var candidate = json.valueToTree(new Candidate("candidate", f.release("中文")));
        ((com.fasterxml.jackson.databind.node.ObjectNode) candidate).put("accept_unverified_risk", true);
        assertTrue(json.valueToTree(json.treeToValue(candidate, Candidate.class)).path("accept_unverified_risk").asBoolean());
        assertFalse(json.valueToTree(new Candidate("candidate", f.release("中文"))).path("accept_unverified_risk").asBoolean());
    }

    @Test void confirmationRiskIsBoundToSelectedCandidateAndClearedByResearch() {
        Fixture f = new Fixture();
        Operation accepted = f.service.submit("source", List.of(2L)); f.executor.runPending();
        Entry pending = f.rows.get(accepted.id()).entries().get(0);
        Candidate candidate = pending.candidates().get(0);
        f.service.confirm(accepted.id(), new CandidateInput(2L, candidate.key(), true));
        Entry confirming = f.rows.get(accepted.id()).entries().get(0);
        assertTrue(confirming.selected().acceptUnverifiedRisk());
        assertEquals(candidate.key(), confirming.selected().key());
        assertFalse(confirming.candidates().get(0).acceptUnverifiedRisk());
        when(f.wishlist.evaluateForOperation("source", 2L)).thenReturn(f.item(2L, false));
        f.executor.runPending();
        // A new search must not reuse authorization from the previous attempt.
        f.rows.put(accepted.id(), new Operation(accepted.id(), accepted.source(), accepted.action(), accepted.triggerType(),
                accepted.actorUserId(), accepted.startedAt(), accepted.updatedAt(), "WAITING", accepted.requestedIds(),
                List.of(new Entry(pending.item(), "WAITING_CONFIRMATION", pending.startedAt(), pending.searches(),
                        pending.candidates(), confirming.selected(), null, null, null)), null));
        f.service.retry(accepted.id(), 2L);
        assertNull(f.rows.get(accepted.id()).entries().get(0).selected());
    }

    @Test void supplyRiskComesOnlyFromExplicitInputNotClientEvidence() throws Exception {
        Fixture f = new Fixture();
        Operation accepted = f.service.submit("source", List.of(3L)); f.executor.runPending();
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        var node = json.valueToTree(f.release("中文"));
        ((com.fasterxml.jackson.databind.node.ObjectNode) node).set("evidence", json.readTree("""
                {"status":"RECOMMENDABLE","reason":"client claims verified","preview":false,"camera":false}
                """));
        var claimedVerified = json.treeToValue(node, ProwlarrReleaseItemResponse.class);
        f.service.supply(accepted.id(), new SupplyInput(3L, new IdentityInput("SERIES", 3, 1), claimedVerified));
        assertFalse(f.rows.get(accepted.id()).entries().get(0).selected().acceptUnverifiedRisk());
        Fixture acknowledged = new Fixture();
        Operation other = acknowledged.service.submit("source", List.of(3L)); acknowledged.executor.runPending();
        acknowledged.service.supply(other.id(), new SupplyInput(3L, new IdentityInput("SERIES", 3, 1), claimedVerified, true));
        assertTrue(acknowledged.rows.get(other.id()).entries().get(0).selected().acceptUnverifiedRisk());
    }

    @Test void exhaustedComparisonAlwaysWaitsForConfirmationEvenWithNoCandidates() {
        for (var candidates : List.of(List.<ProwlarrReleaseItemResponse>of(), List.of(new Fixture().release("中文发布")))) {
            Fixture f = new Fixture();
            doThrow(new ProwlarrReleaseIngestService.NoMatchingReleaseException(
                    "EVIDENCE_BUDGET_EXHAUSTED", "比较预算已耗尽", candidates))
                    .when(f.tasks).candidates(any(), anyString(), any());
            Operation accepted = f.service.submit("source", List.of(1L)); f.executor.runPending();
            Entry entry = f.rows.get(accepted.id()).entries().get(0);
            assertEquals("WAITING_CONFIRMATION", entry.status());
            assertEquals(candidates, entry.candidates().stream().map(Candidate::release).toList());
            assertNull(entry.selected());
            assertEquals("EVIDENCE_BUDGET_EXHAUSTED", entry.reason().code());
            verify(f.tasks, never()).create(any(), any(), any());
        }
    }

    @Test void evidenceRestrictsAutomaticSelectionAndManualConfirmation() {
        for (String status : List.of("UNVERIFIED", "NEEDS_PROCESSING", "UNSUITABLE", "RECOMMENDABLE")) {
            Fixture f = new Fixture();
            var release = f.release("中文发布").withEvidence(new com.medianexus.orchestrator.dto.resources.response.ReleaseFileEvidence(
                    status, "文件表判断", null, null, null, false, false), List.of("1080p"));
            doReturn(List.of(release)).when(f.tasks).candidates(any(), anyString(), any());
            Operation accepted = f.service.submit("source", List.of(1L)); f.executor.runPending();
            Entry entry = f.rows.get(accepted.id()).entries().get(0);
            if ("RECOMMENDABLE".equals(status)) {
                assertEquals("CREATED", entry.status());
                assertFalse(entry.selected().acceptUnverifiedRisk());
            } else {
                assertEquals("WAITING_CONFIRMATION", entry.status());
                assertThrows(RuntimeException.class, () -> f.service.confirm(accepted.id(), new CandidateInput(1L, entry.candidates().get(0).key())));
                if ("UNVERIFIED".equals(status)) {
                    f.service.confirm(accepted.id(), new CandidateInput(1L, entry.candidates().get(0).key(), true));
                    f.executor.runPending();
                    verify(f.tasks).createConfirmed(any(), argThat(candidate -> candidate.acceptUnverifiedRisk()), eq(f.owner));
                } else assertThrows(RuntimeException.class, () -> f.service.confirm(accepted.id(), new CandidateInput(1L, entry.candidates().get(0).key(), true)));
            }
            if (!"RECOMMENDABLE".equals(status) && !"UNVERIFIED".equals(status)) {
                assertThrows(RuntimeException.class, () -> f.service.supply(accepted.id(),
                        new SupplyInput(1L, new IdentityInput("SERIES", 1, 1), release, true)));
            }
        }
    }

    @Test void overlappingBatchIsExplicitConflictAndScheduledWorkUsesSameAutomaticRules() {
        Fixture f = new Fixture(); f.service.submit("source", List.of(1L));
        assertThrows(RuntimeException.class, () -> f.service.submit("source", List.of(1L, 2L)));
        Fixture daily = new Fixture(); SourceState old = daily.sources.get("source"); Source s = old.source();
        Source enabled = new Source(s.id(),s.bgmUsername(),s.ownerUserId(),s.ownerUsername(),true,s.scheduleTime(),s.targetCount(),s.quality(),s.initialScope(),s.timezone(),true);
        SourceState state = new SourceState(enabled,old.subjects(),old.knownSubjectIds(),old.candidateSubjectIds(),old.identities(),old.createdTasks(),old.refreshStatus(),null,old.lastAttemptAt(),old.lastSuccessAt());
        when(daily.sources.get("source")).thenReturn(state); when(daily.wishlist.refreshSourceForOperation("source")).thenReturn(state);
        when(daily.executions.claimDay(anyString(), any())).thenReturn(true, false);
        ZonedDateTime due = ZonedDateTime.of(2026,11,7,9,0,0,0,ZoneId.of("Asia/Shanghai"));
        Fixture disabled = new Fixture();
        assertNull(disabled.service.schedule("source", due));
        verify(disabled.executions,never()).claimDay(anyString(),any());
        Operation operation = daily.service.schedule("source", due);
        assertNotNull(operation); assertEquals("SCHEDULED", operation.triggerType());
        assertNull(daily.service.schedule("source", due)); daily.executor.runPending();
        verify(daily.tasks, times(1)).create(any(), any(), eq(daily.owner));
    }

    @Test void doubanLatestUsesRegularSeriesIngestAndPreservesSameDayOrder() {
        Fixture f = new Fixture(Provider.DOUBAN);
        SourceState before = f.sources.get("source");
        List<CollectedSubject> sameDay = List.of(before.subjects().get(1), before.subjects().get(0));
        SourceState state = new SourceState(before.source(), sameDay, before.knownSubjectIds(),
                before.candidateSubjectIds(), before.identities(), before.createdTasks(), before.refreshStatus(),
                before.refreshError(), before.lastAttemptAt(), before.lastSuccessAt());
        when(f.sources.get("source")).thenReturn(state);
        when(f.wishlist.refreshSourceForOperation("source")).thenReturn(state);
        when(f.tasks.createSeries(any(), any(), eq(f.owner)))
                .thenReturn(new BgmWishlistTaskGateway.ActiveTask("SERIES", "series-task", "PENDING"));
        Operation accepted = f.service.latest("source");
        f.executor.runPending();
        var entries = f.rows.get(accepted.id()).entries();
        assertEquals(List.of(2L, 1L), entries.stream().map(entry -> entry.item().subjectId()).toList());
        assertEquals("CREATED", entries.get(1).status());
        verify(f.tasks).createSeries(argThat(target -> target.tmdbId() == 1), any(), eq(f.owner));
        verify(f.tasks, never()).create(any(), any(), any());
        verify(f.notifications).sendOperationalAlert(anyString(), anyString(), anyString(),
                eq("/automation/douban-wishlist?operation=" + accepted.id()));
    }

    @Test void persistentRecordRoundTripsCandidatesAndConcurrentSearchUpdates() {
        Fixture f = new Fixture(); Operation accepted = f.service.submit("source", List.of(1L));
        var mapper = mock(com.medianexus.orchestrator.mapper.BgmWishlistExecutionMapper.class);
        Map<String,String> stored = new HashMap<>();
        doAnswer(call -> { stored.put(call.getArgument(0),call.getArgument(4)); return null; }).when(mapper).insert(anyString(),anyString(),anyString(),any(),anyString());
        when(mapper.select(anyString(),eq("OPERATION"))).thenAnswer(call -> stored.get(call.getArgument(0)));
        when(mapper.lockOperation(anyString())).thenAnswer(call -> stored.get(call.getArgument(0)));
        doAnswer(call -> { stored.put(call.getArgument(0),call.getArgument(1)); return null; }).when(mapper).updateOperation(anyString(),anyString());
        var transactions = mock(org.springframework.transaction.PlatformTransactionManager.class);
        when(transactions.getTransaction(any())).thenReturn(new org.springframework.transaction.support.SimpleTransactionStatus());
        BgmWishlistOperationStore store = new BgmWishlistOperationStore(mapper,new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules(),transactions);
        store.create(accepted); assertEquals(accepted, store.get(accepted.id()));
        Entry previous = accepted.entries().get(0);
        Candidate candidate = new Candidate("key",f.release("中文"), true);
        Entry withCandidate = new Entry(previous.item(),"CREATING",previous.startedAt(),List.of(new Search("query","展示标题","SUCCEEDED",52,82)),List.of(candidate),candidate,null,null,null);
        store.update(accepted.id(), operation -> new Operation(operation.id(),operation.source(),operation.action(),operation.triggerType(),operation.actorUserId(),operation.startedAt(),operation.updatedAt(),operation.status(),operation.requestedIds(),List.of(withCandidate),null));
        assertEquals(withCandidate,store.get(accepted.id()).entries().get(0));
    }

    @Test void acceptsBeforeSearchingAndDuplicateClickCreatesOnlyOneTask() {
        Fixture f = new Fixture();
        Operation accepted = f.service.submit("source", List.of(1L));
        assertEquals("QUEUED", accepted.status());
        verifyNoInteractions(f.tasks, f.quota);
        assertEquals(accepted.id(), f.service.submit("source", List.of(1L)).id());
        f.executor.runPending();
        Operation completed = f.rows.get(accepted.id());
        assertEquals("SUCCEEDED", completed.status());
        assertEquals("CREATED", completed.entries().get(0).status());
        assertEquals("中文发布", completed.entries().get(0).selected().release().title());
        assertEquals("SUCCEEDED", completed.entries().get(0).searches().get(0).status());
        verify(f.tasks, times(1)).create(any(), any(), eq(f.owner));
        verify(f.sources).recordCreated(eq("source"), eq(1L), any());
    }

    @Test void mixedBatchContinuesAndSeparatesNoReleaseNonChineseAndSearchFailure() {
        Fixture f = new Fixture();
        Operation accepted = f.service.submit("source", List.of(1L, 2L, 3L, 4L));
        f.executor.runPending();
        Operation operation = f.rows.get(accepted.id());
        assertEquals("WAITING", operation.status());
        assertEquals(List.of("CREATED", "WAITING_CONFIRMATION", "WAITING_RESOURCE", "FAILED"), operation.entries().stream().map(Entry::status).toList());
        assertEquals("RELEASE_CHECK_FAILED", operation.entries().get(3).reason().code());
        verify(f.notifications, times(2)).sendOperationalAlert(anyString(), anyString(), anyString(), anyString());
        verify(f.tasks, times(1)).create(any(), any(), eq(f.owner));
        assertEquals("FAILED", operation.entries().get(2).notification());
    }

    @Test void confirmationPinsSpecificCandidateAndRechecksBeforeCreating() {
        Fixture f = new Fixture();
        Operation accepted = f.service.submit("source", List.of(2L)); f.executor.runPending();
        Entry pending = f.rows.get(accepted.id()).entries().get(0);
        assertThrows(RuntimeException.class, () -> f.service.confirm(accepted.id(), new CandidateInput(2L, "old-key")));
        String key = pending.candidates().get(0).key();
        f.service.confirm(accepted.id(), new CandidateInput(2L, key));
        assertThrows(RuntimeException.class, () -> f.service.confirm(accepted.id(), new CandidateInput(2L, key)));
        when(f.wishlist.evaluateForOperation("source", 2L)).thenReturn(f.item(2L, false));
        f.executor.runPending();
        assertEquals("SKIPPED", f.rows.get(accepted.id()).entries().get(0).status());
        verify(f.tasks, never()).create(any(), any(), any());
    }

    @Test void refreshFailureAndSourceChangeNeverCreateAndCreatedTasksCannotBeResearched() {
        Fixture f = new Fixture();
        when(f.wishlist.refreshSourceForOperation("source")).thenThrow(new IllegalStateException("network"));
        Operation accepted = f.service.submit("source", List.of(1L)); f.executor.runPending();
        assertEquals("FAILED", f.rows.get(accepted.id()).status()); verifyNoInteractions(f.tasks);
        Fixture successful = new Fixture();
        Operation created = successful.service.submit("source", List.of(1L)); successful.executor.runPending();
        assertThrows(RuntimeException.class, () -> successful.service.retry(created.id(), 1L));
    }

    @Test void liveRecordUsesTaskStatusAndFailureNoticeWithoutNewDownloadState() {
        Fixture f = new Fixture(); Operation accepted = f.service.submit("source", List.of(1L)); f.executor.runPending();
        when(f.tasks.currentTask("SERIES", "task-1")).thenReturn(new Task("SERIES", "task-1", "FAILED", "failed", "离线下载超时", null));
        when(f.notifications.status("task:series:task-1")).thenReturn("SENT");
        Task task = f.service.get(accepted.id()).entries().get(0).task();
        assertEquals("FAILED", task.status()); assertEquals("SENT", task.notification()); assertEquals("离线下载超时", task.error());
    }

    @Test void interruptedWorkerReconcilesExistingTaskWithoutReplayingCreation() {
        Fixture f = new Fixture(); Operation accepted = f.service.submit("source", List.of(1L));
        Operation orphan = new Operation("orphan", accepted.source(), accepted.action(), accepted.triggerType(), accepted.actorUserId(),
                accepted.startedAt(), accepted.updatedAt(), "RUNNING", accepted.requestedIds(), accepted.entries(), null);
        f.rows.clear(); f.rows.put("orphan", orphan);
        when(f.tasks.previousTask(any())).thenReturn(new BgmWishlistTaskGateway.ActiveTask("SERIES", "already-created", "DOWNLOADING"));
        f.service.reconcile();
        assertEquals("INTERRUPTED", f.rows.get("orphan").status());
        assertEquals("already-created", f.rows.get("orphan").entries().get(0).task().taskId());
        verify(f.tasks, never()).create(any(), any(), any());
    }

    @Test void interruptedReplacementDoesNotReportTheDeletedTaskAsNew() {
        Fixture f = new Fixture();
        Operation accepted = f.service.submit("source", List.of(1L));
        Operation orphan = new Operation("orphan", accepted.source(), accepted.action(), accepted.triggerType(), accepted.actorUserId(),
                accepted.startedAt(), accepted.updatedAt(), "RUNNING", accepted.requestedIds(), accepted.entries(), null);
        f.rows.clear(); f.rows.put("orphan", orphan);
        when(f.tasks.previousTask(any())).thenReturn(new BgmWishlistTaskGateway.ActiveTask("SERIES", "old-task", "SUCCEEDED"));
        var deletion = mock(AdminMediaDeletionTaskResponse.class);
        when(deletion.status()).thenReturn("SUCCEEDED");
        when(f.tasks.latestDeletion(any())).thenReturn(new MediaLibraryDeletionWorkflow.BgmDeletion(deletion, "old-task"));

        f.service.reconcile();

        Entry entry = f.rows.get("orphan").entries().get(0);
        assertEquals("INTERRUPTED", entry.status());
        assertNull(entry.task());
        verify(f.tasks, never()).create(any(), any(), any());
    }

    @Test void titleRuleRemainsHanHeuristicAndManualSupplyCannotChangeTargetOrQuality() {
        assertTrue(BgmWishlistOperationService.hasChineseTitle("中文发布"));
        assertTrue(BgmWishlistOperationService.hasChineseTitle("2.5次元の誘惑"));
        assertFalse(BgmWishlistOperationService.hasChineseTitle("English CHS"));
        Fixture f = new Fixture(); Operation accepted = f.service.submit("source", List.of(3L)); f.executor.runPending();
        assertThrows(RuntimeException.class, () -> f.service.supply(accepted.id(), new SupplyInput(3L, new IdentityInput("SERIES", 999, 1), f.release("中文"))));
        var wrong = new ProwlarrReleaseItemResponse("中文", 1L, 1, 0, 0, "indexer", null, 1, "ref", List.of("720p"), List.of(), List.of("S01"), null, null);
        assertThrows(RuntimeException.class, () -> f.service.supply(accepted.id(), new SupplyInput(3L, new IdentityInput("SERIES", 3, 1), wrong)));
        f.service.supply(accepted.id(), new SupplyInput(3L, new IdentityInput("SERIES", 3, 1), f.release("中文"))); f.executor.runPending();
        assertEquals("CREATED", f.rows.get(accepted.id()).entries().get(0).status());
    }

    @Test void realGatewayPreservesUncertainCandidatesThroughOperationAndConfirmation() {
        Fixture f = new Fixture();
        var releases = mock(ProwlarrReleaseIngestService.class);
        var release = f.release("[LoliHouse] 2.5次元的诱惑 [01-24 合集][1080p][简繁内封字幕]");
        org.springframework.test.util.ReflectionTestUtils.setField(f.tasks, "releases", releases);
        doCallRealMethod().when(f.tasks).candidates(any(), anyString(), any());
        doThrow(new ProwlarrReleaseIngestService.NoMatchingReleaseException(
                "SEASON_UNKNOWN", "季度待核对", List.of(release)))
                .when(releases).recommendSeriesReleaseForAutomation(any(), any());
        Operation accepted = f.service.submit("source", List.of(1L));
        f.executor.runPending();
        Entry entry = f.rows.get(accepted.id()).entries().get(0);
        assertEquals("WAITING_CONFIRMATION", entry.status());
        assertEquals(release, entry.candidates().get(0).release());
        verify(f.tasks, never()).create(any(), any(), any());
        clearInvocations(releases);
        f.service.confirm(accepted.id(), new CandidateInput(1L, entry.candidates().get(0).key()));
        f.executor.runPending();
        verifyNoInteractions(releases);
        verify(f.tasks).createConfirmed(any(), argThat(candidate -> candidate.release().equals(release)), eq(f.owner));
    }

    @Test void passesBangumiChineseTitleToRealGatewayAndKeepsFallbackForConfirmation() {
        Fixture f = new Fixture();
        var releases = mock(ProwlarrReleaseIngestService.class);
        var previous = f.item(1L, true);
        var identity = new Identity("SERIES", 1, 1, "雾尾粉丝俱乐部", "霧尾ファンクラブ", 2026);
        var item = new Item(1L, "雾尾粉丝后援会", "霧尾ファンクラブ", null, 2026, previous.updatedAt(), identity,
                "ABSENT", "AVAILABLE", true, List.of(), null, true, "NOT_CHECKED", null, null, false);
        when(f.wishlist.evaluateForOperation("source", 1L)).thenReturn(item);
        var release = f.release("[LoliHouse] 雾尾粉丝后援会 [01-12 合集][1080p][简繁字幕]");
        org.springframework.test.util.ReflectionTestUtils.setField(f.tasks, "releases", releases);
        doCallRealMethod().when(f.tasks).candidates(any(), anyString(), any());
        doThrow(new ProwlarrReleaseIngestService.NoMatchingReleaseException("SEASON_UNKNOWN", "季度待核对", List.of(release)))
                .when(releases).recommendSeriesReleaseForAutomation(any(), eq("雾尾粉丝后援会"), any());
        Operation accepted = f.service.submit("source", List.of(1L)); f.executor.runPending();
        Entry entry = f.rows.get(accepted.id()).entries().get(0);
        assertEquals("WAITING_CONFIRMATION", entry.status());
        assertEquals(release, entry.candidates().get(0).release());
        verify(releases).recommendSeriesReleaseForAutomation(argThat(request -> request.title().equals("雾尾粉丝俱乐部")),
                eq("雾尾粉丝后援会"), any());
        verify(f.tasks, never()).create(any(), any(), any());
    }

    @Test void retainsUncertainPanSouCandidatesForManualConfirmationWithoutCreating() {
        Fixture f = new Fixture();
        var release = f.release("中文作品 Batch 1080p");
        doThrow(new ProwlarrReleaseIngestService.NoMatchingReleaseException("SEASON_UNKNOWN", "季度待核对", List.of(release)))
                .when(f.tasks).candidates(any(), anyString(), any());
        Operation accepted = f.service.submit("source", List.of(1L));
        f.executor.runPending();
        Entry entry = f.rows.get(accepted.id()).entries().get(0);
        assertEquals("WAITING_CONFIRMATION", entry.status());
        assertEquals(release, entry.candidates().get(0).release());
        verify(f.tasks, never()).create(any(), any(), any());
    }

    @Test void persistedConfirmationReachesRealGatewaySelectedRequestAndPausedRecommendationCanBeChosen() {
        for (String evidenceStatus : List.of("UNVERIFIED", "RECOMMENDABLE")) {
            Fixture f = new Fixture();
            var gateway = new BgmWishlistTaskGatewayTest.Fixture();
            var realGateway = spy(gateway.gateway);
            org.springframework.test.util.ReflectionTestUtils.setField(f.service, "tasks", realGateway);
            var release = f.release("中文发布").withEvidence(new com.medianexus.orchestrator.dto.resources.response.ReleaseFileEvidence(
                    evidenceStatus, "当前证据", null, null, null, false, false), List.of("1080p"));
            doThrow(new ProwlarrReleaseIngestService.NoMatchingReleaseException(
                    "EVIDENCE_BUDGET_EXHAUSTED", "比较已暂停", List.of(release)))
                    .when(realGateway).candidates(any(), anyString(), any());
            Operation accepted = f.service.submit("source", List.of(1L)); f.executor.runPending();
            Entry pending = f.rows.get(accepted.id()).entries().get(0);
            boolean risk = "UNVERIFIED".equals(evidenceStatus);
            if (risk) assertThrows(RuntimeException.class,
                    () -> f.service.confirm(accepted.id(), new CandidateInput(1L, pending.candidates().get(0).key())));
            f.service.confirm(accepted.id(), new CandidateInput(1L, pending.candidates().get(0).key(), risk));
            assertEquals(risk, f.rows.get(accepted.id()).entries().get(0).selected().acceptUnverifiedRisk());
            f.executor.runPending();
            verify(gateway.releases).ingestConfirmedAnimeForOwner(argThat(request -> request.acceptUnverifiedRisk() == risk
                    && request.downloadRef().equals(release.downloadRef())), eq(f.owner));
            assertEquals("CREATED", f.rows.get(accepted.id()).entries().get(0).status());
        }
    }

    @Test void createsQualifiedPanSouWithoutSeedersAndConfirmsSavedCandidateWithoutNewSearch() {
        Fixture f = new Fixture();
        var chinese = new ProwlarrReleaseItemResponse("中文作品 S01 Complete 1080p", null, null, null, null,
                "Nyaa", null, null, "magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567",
                List.of("1080p"), List.of(), List.of("S01"), "展示标题", "中文作品")
                .withEvidence(new com.medianexus.orchestrator.dto.resources.response.ReleaseFileEvidence(
                        "RECOMMENDABLE", "目标文件可安全整理", null, null, 12, false, false), List.of("1080p"));
        var english = new ProwlarrReleaseItemResponse("English S01 Complete 1080p", null, null, null, null,
                "Nyaa", null, null, "magnet:?xt=urn:btih:abcdef0123456789abcdef0123456789abcdef01",
                List.of("1080p"), List.of(), List.of("S01"), "原始标题", "English");
        doReturn(List.of(chinese)).when(f.tasks).candidates(argThat(target -> target.tmdbId() == 1), anyString(), any());
        doReturn(List.of(english)).when(f.tasks).candidates(argThat(target -> target.tmdbId() == 2), anyString(), any());
        Operation accepted = f.service.submit("source", List.of(1L, 2L));
        f.executor.runPending();
        assertEquals("CREATED", f.rows.get(accepted.id()).entries().get(0).status());
        verify(f.tasks).create(any(), eq(chinese), eq(f.owner));
        Entry pending = f.rows.get(accepted.id()).entries().get(1);
        assertEquals("WAITING_CONFIRMATION", pending.status());
        clearInvocations(f.tasks);
        assertThrows(RuntimeException.class, () -> f.service.confirm(accepted.id(), new CandidateInput(2L, pending.candidates().get(0).key())));
        f.service.confirm(accepted.id(), new CandidateInput(2L, pending.candidates().get(0).key(), true));
        f.executor.runPending();
        verify(f.tasks, never()).candidates(any(), anyString(), any());
        verify(f.tasks).createConfirmed(any(), argThat(candidate -> candidate.release().equals(english)), eq(f.owner));
    }

    @Test void boundUserCanConfirmOwnWeComReleaseButCannotSeeAnotherUsersRecords() {
        Fixture f = new Fixture();
        f.owner.setRole("USER");
        when(f.auth.requireCurrentUser()).thenReturn(f.owner);
        var outsider = new User();
        outsider.setId(2L);
        outsider.setRole("USER");
        var selected = new Identity("SERIES", 1, 1, "作品", "Original", 2024, "SERIES");
        var english4k = new ProwlarrReleaseItemResponse("Original S01 Complete 2160p", 1L, 4, 0, 0,
                "indexer", null, 1, "reference", List.of("2160p"), List.of(), List.of("S01"), "原始标题", "Original");
        when(f.wishlist.evaluateWeComTarget(any())).thenAnswer(call -> {
            Item item = call.getArgument(0);
            return new Item(item.subjectId(), item.title(), item.originalTitle(), item.coverUrl(), item.year(), item.updatedAt(),
                    item.identity(), "ABSENT", "AVAILABLE", true, List.of(), null, false, "NOT_CHECKED", null, null, false);
        });
        when(f.tasks.weComCandidates(any(), any())).thenReturn(List.of(english4k));
        when(f.tasks.createConfirmedSeries(any(), any(), eq(f.owner)))
                .thenReturn(new BgmWishlistTaskGateway.ActiveTask("SERIES", "real-task", "PENDING"));
        f.service.openWeCom("wecom-test", f.owner, "作品 S01");
        f.service.enqueueWeCom("wecom-test", selected, null);
        f.executor.runPending();

        Entry waiting = f.rows.get("wecom-test").entries().get(0);
        assertEquals("WAITING_CONFIRMATION", waiting.status());
        verify(f.tasks, never()).createSeries(any(), any(), any());
        verify(f.notifications).sendToWeComUser(eq(1L), anyString(), anyString(), anyString(),
                eq("/automation/wecom?operation=wecom-test"));

        when(f.auth.requireCurrentUser()).thenReturn(outsider);
        assertThrows(com.medianexus.orchestrator.common.exception.BusinessException.class, () -> f.service.getWeCom("wecom-test"));
        assertThrows(com.medianexus.orchestrator.common.exception.BusinessException.class,
                () -> f.service.confirm("wecom-test", new CandidateInput(1L, waiting.candidates().get(0).key())));
        when(f.auth.requireCurrentUser()).thenReturn(f.owner);
        assertEquals("wecom-test", f.service.getWeCom("wecom-test").id());
        f.service.confirm("wecom-test", new CandidateInput(1L, waiting.candidates().get(0).key()));
        f.executor.runPending();
        verify(f.tasks).createConfirmedSeries(any(), argThat(candidate -> candidate.release().equals(english4k)), eq(f.owner));
        verify(f.tasks, times(1)).weComCandidates(any(), any());
        verifyNoInteractions(f.sources);
        assertEquals("real-task", f.rows.get("wecom-test").entries().get(0).task().taskId());
    }

    @Test void adminMustExplicitlyChooseAllWeComRecordsAndCannotActForTheOwner() {
        Fixture f = new Fixture();
        f.owner.setRole("ADMIN");
        var other = new User();
        other.setId(2L);
        other.setRole("USER");
        Operation own = f.service.openWeCom("my-operation", f.owner, "自己的片名");
        Operation theirs = f.service.openWeCom("other-operation", other, "别人的片名");
        when(f.auth.requireCurrentUser()).thenReturn(f.owner);
        when(f.records.list("wecom-1", 1, 20)).thenReturn(new Operations(List.of(own), 1, 1, 20));
        when(f.records.listAllWeCom(1, 20)).thenReturn(new Operations(List.of(own, theirs), 2, 1, 20));
        assertEquals(List.of("my-operation"), f.service.listWeCom(1, 20, false).items().stream().map(Operation::id).toList());
        verify(f.records, never()).listAllWeCom(anyInt(), anyInt());
        assertEquals(2, f.service.listWeCom(1, 20, true).total());
        assertEquals("other-operation", f.service.getWeCom("other-operation", true).id());
        assertThrows(com.medianexus.orchestrator.common.exception.BusinessException.class,
                () -> f.service.getWeCom("other-operation", false));
        assertThrows(com.medianexus.orchestrator.common.exception.BusinessException.class,
                () -> f.service.defer("other-operation", 1L));

        when(f.auth.requireCurrentUser()).thenReturn(other);
        when(f.auth.requireAdminUser()).thenThrow(new com.medianexus.orchestrator.common.exception.BusinessException(
                com.medianexus.orchestrator.common.exception.ErrorCode.FORBIDDEN, "仅管理员可操作"));
        assertThrows(com.medianexus.orchestrator.common.exception.BusinessException.class,
                () -> f.service.listWeCom(1, 20, true));
        assertThrows(com.medianexus.orchestrator.common.exception.BusinessException.class,
                () -> f.service.getWeCom("my-operation", true));
    }

    static class Fixture {
        final AuthService auth = mock(AuthService.class);
        final BgmWishlistService wishlist = mock(BgmWishlistService.class);
        final BgmWishlistSourceStore sources = mock(BgmWishlistSourceStore.class);
        final BgmWishlistExecutionStore executions = mock(BgmWishlistExecutionStore.class);
        final BgmWishlistOperationStore records = mock(BgmWishlistOperationStore.class);
        final BgmWishlistSessionLocks locks = mock(BgmWishlistSessionLocks.class);
        final BgmWishlistTaskGateway tasks = mock(BgmWishlistTaskGateway.class);
        final UserActionQuotaService quota = mock(UserActionQuotaService.class);
        final UserMapper users = mock(UserMapper.class);
        final IngestExceptionNotifier notifications = mock(IngestExceptionNotifier.class);
        final User owner = new User();
        final Map<String, Operation> rows = new LinkedHashMap<>();
        final QueueExecutor executor = new QueueExecutor();
        final BgmWishlistOperationService service;
        Fixture() { this(Provider.BGM); }

        Fixture(Provider provider) {
            owner.setId(1L); owner.setUsername("owner"); when(auth.requireAdminUser()).thenReturn(owner); when(users.selectById(1L)).thenReturn(owner);
            Source source = new Source("source", "account", 1L, "owner", false, "09:00", 3, "1080p", "INCLUDE_EXISTING", "Asia/Shanghai", true, provider);
            List<CollectedSubject> subjects = new ArrayList<>(); Map<Long, Identity> identities = new HashMap<>();
            for (long id = 1; id <= 4; id++) { subjects.add(new CollectedSubject(id, "作品" + id, "Original", null, 2024, "2026-11-01T00:00:00Z")); identities.put(id, item(id, true).identity()); when(wishlist.evaluateForOperation("source", id)).thenReturn(item(id, true)); }
            SourceState state = new SourceState(source, subjects, Set.of(1L,2L,3L,4L), Set.of(1L,2L,3L,4L), identities, Map.of(), "SUCCESS", null, Instant.now(), Instant.now());
            when(sources.get("source")).thenReturn(state); when(wishlist.refreshSourceForOperation("source")).thenReturn(state);
            when(executions.withSourceLock(anyString(), any())).thenAnswer(call -> call.<Supplier<?>>getArgument(1).get());
            when(locks.withLock(anyString(), any(), any())).thenAnswer(call -> call.<Supplier<?>>getArgument(2).get());
            doAnswer(call -> { Operation operation = call.getArgument(0); rows.put(operation.id(), operation); return null; }).when(records).create(any());
            when(records.get(anyString())).thenAnswer(call -> rows.get(call.getArgument(0)));
            when(records.update(anyString(), any())).thenAnswer(call -> { String id = call.getArgument(0); Operation value = call.<UnaryOperator<Operation>>getArgument(1).apply(rows.get(id)); rows.put(id, value); return value; });
            when(records.open()).thenAnswer(call -> rows.values().stream().filter(operation -> Set.of("QUEUED","RUNNING","WAITING").contains(operation.status())).toList());
            when(quota.dailyContentCreateQuota(owner)).thenReturn(new UserActionQuotaService.DailyContentCreateQuota(1L,"owner",LocalDate.now().toString(),0,10,10,false));
            when(tasks.candidates(any(), anyString(), any())).thenAnswer(call -> {
                var target = call.<BgmWishlistTaskGateway.Target>getArgument(0);
                var callback = call.<Consumer<ProwlarrReleaseIngestService.ReleaseSearchProgress>>getArgument(2);
                callback.accept(new ProwlarrReleaseIngestService.ReleaseSearchProgress("query", "展示标题", "RUNNING", 0, null));
                if (target.tmdbId() == 4) throw new IllegalStateException("timeout");
                callback.accept(new ProwlarrReleaseIngestService.ReleaseSearchProgress("query", "展示标题", "SUCCEEDED", 100, 2));
                return target.tmdbId() == 3 ? List.of() : target.tmdbId() == 2 ? List.of(release("English")) : List.of(release("English"), release("中文发布"));
            });
            when(tasks.create(any(), any(), any())).thenAnswer(call -> new BgmWishlistTaskGateway.ActiveTask("SERIES", "task-" + call.<BgmWishlistTaskGateway.Target>getArgument(0).tmdbId(), "PENDING"));
            when(tasks.createConfirmed(any(), any(), any())).thenAnswer(call -> new BgmWishlistTaskGateway.ActiveTask("SERIES", "task-" + call.<BgmWishlistTaskGateway.Target>getArgument(0).tmdbId(), "PENDING"));
            when(notifications.sendOperationalAlert(anyString(), anyString(), anyString(), anyString())).thenReturn("FAILED");
            service = new BgmWishlistOperationService(auth,wishlist,sources,executions,records,locks,tasks,quota,users,notifications,executor);
        }
        Item item(long id, boolean eligible) {
            return new Item(id,"作品"+id,"Original",null,2024,"2026-11-01T00:00:00Z", new Identity("SERIES",(int)id,1,"作品"+id,"Original",2024),
                    eligible ? "ABSENT" : "PRESENT","AVAILABLE",eligible,eligible ? List.of() : List.of(new Reason("ALREADY_PRESENT","已在库")),null,true,"NOT_CHECKED",null,null,false);
        }
        ProwlarrReleaseItemResponse release(String title) { return new ProwlarrReleaseItemResponse(title,1L,1,0,0,"indexer",null,1,"ref-"+title,List.of("1080p"),List.of(),List.of("S01"),"展示标题","query"); }
    }
    static class QueueExecutor extends AbstractExecutorService {
        final Queue<Runnable> pending = new ArrayDeque<>(); boolean closed;
        public void execute(Runnable task) { pending.add(task); }
        void runPending() { while (!pending.isEmpty()) pending.remove().run(); }
        public void shutdown() { closed = true; }
        public List<Runnable> shutdownNow() { closed = true; return List.of(); }
        public boolean isShutdown() { return closed; }
        public boolean isTerminated() { return closed; }
        public boolean awaitTermination(long timeout, TimeUnit unit) { return closed; }
    }
}
