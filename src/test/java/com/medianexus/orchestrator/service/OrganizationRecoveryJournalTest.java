package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.integration.clouddrive.CloudDrive2LibraryOrganizer;
import com.medianexus.orchestrator.integration.openlist.OpenListClient;
import com.medianexus.orchestrator.mapper.OrganizationJournalMapper;
import com.medianexus.orchestrator.mapper.OrganizationJournalMapper.Row;
import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.*;
import com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class OrganizationRecoveryJournalTest {
    final OrganizationJournalMapper db = mock(OrganizationJournalMapper.class);
    final OfflineIngestScheduler lane = mock(OfflineIngestScheduler.class);
    final OpenListClient openList = mock(OpenListClient.class);
    final CloudDrive2LibraryOrganizer files = mock(CloudDrive2LibraryOrganizer.class);
    final OrganizationRecoveryAcceptance acceptance = mock(OrganizationRecoveryAcceptance.class);
    final ObjectMapper json = new ObjectMapper();
    final LibraryOrganizationPlan plan = new LibraryOrganizationPlan("/library", List.of(), List.of(), List.of(), Set.of("video.mkv"), Set.of());
    final Snapshot snapshot = new Snapshot(plan, "mapping", Map.of("/library/video.mkv", "/cloud/video.mkv"),
            List.of(new FileEvidence("/library/video.mkv", "/library/video.mkv", "/library/video.mkv", "official", "a".repeat(40), 100)));
    final OrganizationRecoveryJournal.FrozenTaskEvidence evidence = new OrganizationRecoveryJournal.FrozenTaskEvidence("title", "original", 2026, 1, null, "release", "frozen file table");
    final AtomicReference<Row> row = new AtomicReference<>();
    final OrganizationRecoveryJournal journal;

    OrganizationRecoveryJournalTest() {
        when(files.capture(plan)).thenReturn(snapshot);
        when(openList.offlineDirectoryForPath(anyString())).thenReturn(new OpenListClient.OfflineDirectory("account", "root", "/library"));
        when(db.insert(anyString(), anyString(), anyString(), anyString())).thenAnswer(c -> {
            row.set(new Row(c.getArgument(0), c.getArgument(1), c.getArgument(2), "FILES", "RUNNING", 0, c.getArgument(3), 0, 0, null)); return 1;
        });
        when(db.get(anyString(), anyString())).thenAnswer(c -> row.get());
        when(db.checkpoint(any(), anyString(), anyString(), anyString(), anyLong(), anyInt(), nullable(String.class))).thenAnswer(c -> {
            Row previous = c.getArgument(0);
            if (row.get().version() != previous.version()) return 0;
            row.set(new Row(previous.taskType(), previous.taskId(), c.getArgument(1), c.getArgument(2), c.getArgument(3),
                    previous.version() + 1, previous.ownerToken(), c.getArgument(4), c.getArgument(5), c.getArgument(6))); return 1;
        });
        journal = new OrganizationRecoveryJournal(db, json, lane, openList, files, acceptance);
    }
    void organize() { journal.organize("movie", "id", plan, 1, 0, 1, 1, null, "hash", evidence); }

    @Test void normalPendingUsesPersistedShortObservationWithoutSpendingIsolationBudget() {
        organize();
        when(acceptance.refresh(anyString(), anyString())).thenReturn(AutoSymlinkRefreshService.RefreshOutcome.submitted("accepted"));
        doThrow(new OrganizationVerificationException("STRM_PENDING", false)).when(acceptance).verify(anyString(), any());
        for (int index = 0; index < 15; index++) journal.refreshAfterOrganization("movie", "id");
        assertThat(row.get().status()).isEqualTo("WAITING");
        assertThat(row.get().attempt()).isZero();
        assertThat(row.get().nextCheck() - System.currentTimeMillis()).isBetween(1000L, 5000L);
        assertThat(row.get().payload()).contains("observationStartedAt");
        verify(acceptance, times(1)).refresh(anyString(), anyString());
        verify(files, never()).verifyFiles(any());
    }

    @Test void oldSnapshotJsonDefaultsToCd2AndDoesNotBecomePat() throws Exception {
        var old = json.valueToTree(snapshot);
        ((com.fasterxml.jackson.databind.node.ObjectNode) old).remove(List.of("provider", "directoryIds", "accountProof"));
        assertThat(json.treeToValue(old, Snapshot.class).provider()).isEqualTo("CD2");
    }

    @Test void pendingAfterObservationWindowReturnsToSlowRecovery() throws Exception {
        organize();
        when(acceptance.refresh(anyString(), anyString())).thenReturn(AutoSymlinkRefreshService.RefreshOutcome.submitted("accepted"));
        doThrow(new OrganizationVerificationException("EMBY_INDEX_PENDING", false)).when(acceptance).verify(anyString(), any());
        journal.refreshAfterOrganization("movie", "id");
        var payload = json.readTree(row.get().payload());
        ((com.fasterxml.jackson.databind.node.ObjectNode) payload).put("observationStartedAt", System.currentTimeMillis() - 61000);
        Row previous = row.get();
        row.set(new Row(previous.taskType(), previous.taskId(), json.writeValueAsString(payload), previous.phase(), previous.status(),
                previous.version(), previous.ownerToken(), previous.nextCheck(), previous.attempt(), previous.lastError()));
        journal.refreshAfterOrganization("movie", "id");
        assertThat(row.get().attempt()).isEqualTo(1);
        assertThat(row.get().nextCheck() - System.currentTimeMillis()).isBetween(59000L, 60000L);
    }

    @Test void configuredPatUsesFrozenProviderAndLegacyOverlapCannotRefresh() {
        var pat = mock(com.medianexus.orchestrator.integration.pikpak.PikPakLibraryOrganizer.class);
        org.springframework.test.util.ReflectionTestUtils.setField(journal, "patOrganizer", pat);
        when(pat.matches(anyString())).thenReturn(true);
        var patSnapshot = new Snapshot(plan, "mapping", snapshot.cloudPaths(), snapshot.files(), "PIKPAK_PAT", Map.of("/library", "target"), "account:/");
        when(pat.capture(plan)).thenReturn(patSnapshot);
        organize();
        verify(files, never()).capture(any());
        verify(pat).resume(any(), anyMap(), any());
        assertThat(row.get().payload()).contains("PIKPAK_PAT");
    }

    private com.medianexus.orchestrator.integration.pikpak.PikPakLibraryOrganizer patFiles() {
        var pat = mock(com.medianexus.orchestrator.integration.pikpak.PikPakLibraryOrganizer.class);
        org.springframework.test.util.ReflectionTestUtils.setField(journal, "patOrganizer", pat);
        when(pat.matches(anyString())).thenReturn(true);
        when(pat.capture(plan)).thenReturn(new Snapshot(plan, "mapping", snapshot.cloudPaths(), snapshot.files(),
                "PIKPAK_PAT", Map.of("/library", "target"), "account:/"));
        return pat;
    }

    @Test void normalPatSentDoesNotBlockOnOtherDirectoriesDownloading() {
        var pat = patFiles();
        doThrow(new IllegalStateException("other directory downloading")).when(openList).requireOrganizationQueuesQuiet(anyString());
        doAnswer(c -> { Checkpoint checkpoint = c.getArgument(2);
            checkpoint.save("/library/video.mkv -> /library/new.mkv", ActionState.SENT);
            checkpoint.save("/library/video.mkv -> /library/new.mkv", ActionState.DONE);
            return null;
        }).when(pat).resume(any(), anyMap(), any());
        organize();
        assertThat(row.get().phase()).isEqualTo("REFRESH");
        verify(openList, never()).requireOrganizationQueuesQuiet(anyString());
        verify(lane).retainOrganizationRecovery(eq("movie:id"), any(OpenListClient.OfflineDirectory.class), eq("hash"));
    }

    @Test void unknownPatSentRecoveryStillRequiresQuietWriters() {
        var pat = patFiles();
        doAnswer(c -> { Checkpoint checkpoint = c.getArgument(2);
            checkpoint.save("/library/video.mkv -> /library/new.mkv", ActionState.SENT);
            throw new IllegalStateException("response lost");
        }).when(pat).resume(any(), anyMap(), any());
        organize();
        clearInvocations(pat);
        doThrow(new IllegalStateException("other writer")).when(openList).requireOrganizationQueuesQuiet(anyString());
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(journal, "recover", "movie", "id");
        verify(openList).requireOrganizationQueuesQuiet("/library");
        verify(pat, never()).resume(any(), anyMap(), any());
        assertThat(row.get().phase()).isEqualTo("FILES");
    }

    @Test void ordinaryObservationFailureExhaustionRecordsIsolationOnce() {
        organize();
        when(acceptance.refresh(anyString(), anyString())).thenReturn(AutoSymlinkRefreshService.RefreshOutcome.submitted("accepted"));
        doThrow(new IllegalStateException("unavailable")).when(acceptance).verify(anyString(), any());
        for (int index = 0; index < 13; index++) journal.refreshAfterOrganization("movie", "id");
        assertThat(row.get().status()).isEqualTo("ISOLATED");
        assertThat(row.get().attempt()).isEqualTo(12);
        verify(acceptance, times(1)).recordIsolation("movie", "id", "OBSERVATION_FAILED");
        verify(lane, never()).completeOrganizationRecovery(anyString(), any(OpenListClient.OfflineDirectory.class), anyString());
    }

    @Test void actionDiagnosticsFollowCommittedSentAndDoneWithStableFileCorrelation() {
        var pat = patFiles();
        var events = mock(IngestTaskEvents.class);
        org.springframework.test.util.ReflectionTestUtils.setField(journal, "events", events);
        var file = new FileEvidence("/library/old.mkv", "/library/video.mkv", "/library/video.mkv", "official", "", 100);
        when(pat.capture(plan)).thenReturn(new Snapshot(plan, "mapping", snapshot.cloudPaths(), List.of(file), "PIKPAK_PAT", Map.of("/library", "target"), "account:/"));
        doAnswer(c -> { Checkpoint checkpoint = c.getArgument(2);
            checkpoint.save("/library/old.mkv -> /library/video.mkv", ActionState.SENT);
            checkpoint.save("/library/old.mkv -> /library/video.mkv", ActionState.DONE);
            return null;
        }).when(pat).resume(any(), anyMap(), any());
        doAnswer(c -> {
            Map<String, ?> fields = c.getArgument(3);
            assertThat(row.get().payload()).contains("\"" + fields.get("result") + "\"");
            return null;
        }).when(events).debug(eq("movie"), eq("id"), eq("organization.action"), anyMap());
        organize();
        var captured = org.mockito.ArgumentCaptor.forClass(Map.class);
        verify(events, times(2)).debug(eq("movie"), eq("id"), eq("organization.action"), captured.capture());
        assertThat(captured.getAllValues().get(0)).containsEntry("result", "SENT").containsEntry("file_id", "official")
                .containsEntry("source_path", "/library/old.mkv").containsEntry("target_path", "/library/video.mkv").containsEntry("parent_id", "target");
        assertThat(captured.getAllValues().get(1)).containsEntry("result", "DONE");
        assertThat(captured.getAllValues().get(0).get("operation_id")).isEqualTo(captured.getAllValues().get(1).get("operation_id"));
    }

    @Test void failedActionCheckpointEmitsNoFalseActionAndDoesNotPersistUncommittedSent() {
        var pat = patFiles();
        var events = mock(IngestTaskEvents.class);
        org.springframework.test.util.ReflectionTestUtils.setField(journal, "events", events);
        doReturn(0).when(db).checkpoint(any(), contains("\"SENT\""), anyString(), anyString(), anyLong(), anyInt(), nullable(String.class));
        doAnswer(c -> { Checkpoint checkpoint = c.getArgument(2);
            checkpoint.save("/library/video.mkv -> /library/new.mkv", ActionState.SENT);
            throw new AssertionError("uncommitted checkpoint must not authorize cloud write");
        }).when(pat).resume(any(), anyMap(), any());
        organize();
        verify(events, never()).debug(anyString(), anyString(), eq("organization.action"), anyMap());
        assertThat(row.get().payload()).doesNotContain("SENT");
        assertThat(row.get().status()).isEqualTo("WAITING");
    }

    @Test void diagnosticCollectorFailureDoesNotInterruptCommittedFileActions() {
        var pat = patFiles();
        var events = mock(IngestTaskEvents.class);
        org.springframework.test.util.ReflectionTestUtils.setField(journal, "events", events);
        doThrow(new IllegalStateException("log down")).when(events).debug(anyString(), anyString(), anyString(), anyMap());
        var file = new FileEvidence("/library/video.mkv", "/library/new.mkv", "/library/new.mkv", "official", "", 100);
        when(pat.capture(plan)).thenReturn(new Snapshot(plan, "mapping", snapshot.cloudPaths(), List.of(file),
                "PIKPAK_PAT", Map.of("/library", "target"), "account:/"));
        doAnswer(c -> { Checkpoint checkpoint = c.getArgument(2);
            checkpoint.save("/library/video.mkv -> /library/new.mkv", ActionState.SENT);
            checkpoint.save("/library/video.mkv -> /library/new.mkv", ActionState.DONE);
            return null;
        }).when(pat).resume(any(), anyMap(), any());
        organize();
        assertThat(row.get().phase()).isEqualTo("REFRESH");
        verify(events, times(2)).debug(eq("movie"), eq("id"), eq("organization.action"), anyMap());
    }

    @Test void legacyJournalOnNewPatRouteKeepsProtectionAndCannotRefreshOrChangeProvider() {
        organize();
        var pat = mock(com.medianexus.orchestrator.integration.pikpak.PikPakLibraryOrganizer.class);
        org.springframework.test.util.ReflectionTestUtils.setField(journal, "patOrganizer", pat);
        when(pat.matches(anyString())).thenReturn(true);
        journal.refreshAfterOrganization("movie", "id");
        assertThat(row.get().payload()).contains("\"provider\":\"CD2\"");
        verify(acceptance, never()).refresh(anyString(), anyString());
        verify(pat, never()).resume(any(), anyMap(), any());
        verify(lane, never()).completeOrganizationRecovery(anyString(), any(OpenListClient.OfflineDirectory.class), anyString());
    }

    @Test void unknownFilesRemainOrganizingWithoutSubmittingRefreshOrFailingOriginalDownload() {
        doThrow(new OrganizationVerificationException("PAT_WRITE_OUTCOME_UNKNOWN", false)).when(files).resume(any(), anyMap(), any());
        organize();
        assertThat(row.get().phase()).isEqualTo("FILES");
        assertThat(row.get().status()).isEqualTo("WAITING");
        journal.refreshAfterOrganization("movie", "id");
        verify(acceptance, never()).refresh(anyString(), anyString());
    }

    @Test void movieRepairIntentCommitsBeforeApplyAndUnknownOutcomeIsNeverResent() {
        organize();
        when(acceptance.refresh(anyString(), anyString())).thenReturn(AutoSymlinkRefreshService.RefreshOutcome.submitted("accepted"));
        var movie = new com.medianexus.orchestrator.integration.emby.EmbyMovieIdentitySnapshot(
                "item", "/strm/video.strm", "999", 2014, Set.of("/strm/video.strm"), true, "revision");
        var mismatch = new OrganizationVerificationException("EMBY_IDENTITY_MISMATCH", false, movie, movie.mediaPaths());
        doThrow(mismatch).when(acceptance).verify(eq("movie"), any());
        var candidate = mock(com.medianexus.orchestrator.integration.emby.EmbyRemoteSearchCandidate.class);
        when(acceptance.movieRepairCandidate(any(), eq(movie))).thenReturn(candidate);
        doAnswer(call -> {
            assertThat(row.get().payload()).contains("identityRepair", "revision", "999");
            throw new IllegalStateException("response lost");
        }).when(acceptance).applyMovieRepair(any(), eq(movie), eq(movie.mediaPaths()), eq(candidate));
        journal.refreshAfterOrganization("movie", "id");
        assertThat(row.get().lastError()).isEqualTo("EMBY_REPAIR_OUTCOME_UNKNOWN");
        journal.refreshAfterOrganization("movie", "id");
        verify(acceptance, times(1)).applyMovieRepair(any(), any(), anySet(), any());
        verify(acceptance, never()).recordCompletion(anyString(), anyString(), any());
        verify(files, times(1)).resume(any(), anyMap(), any());
    }

    @Test void repairedIdentityMustVerifyBeforeCompletionAndTerminalEntryNeverWritesAgain() {
        organize();
        when(acceptance.refresh(anyString(), anyString())).thenReturn(AutoSymlinkRefreshService.RefreshOutcome.submitted("accepted"));
        var movie = new com.medianexus.orchestrator.integration.emby.EmbyMovieIdentitySnapshot("item", "/strm/video.strm", "999", 2014,
                Set.of("/strm/video.strm"), true, "revision");
        doThrow(new OrganizationVerificationException("EMBY_IDENTITY_MISMATCH", false, movie, movie.mediaPaths())).doNothing()
                .when(acceptance).verify(eq("movie"), any());
        when(acceptance.movieRepairCandidate(any(), any())).thenReturn(mock(com.medianexus.orchestrator.integration.emby.EmbyRemoteSearchCandidate.class));
        journal.refreshAfterOrganization("movie", "id");
        assertThat(row.get().status()).isEqualTo("COMPLETE");
        journal.refreshAfterOrganization("movie", "id");
        verify(acceptance, times(1)).applyMovieRepair(any(), any(), anySet(), any());
        verify(acceptance, times(2)).verify(eq("movie"), any());
        verify(acceptance, times(1)).recordCompletion(eq("movie"), eq("id"), any());
    }

    @Test void identityIntentDatabaseFailureAuthorizesZeroApplyCalls() {
        organize();
        when(acceptance.refresh(anyString(), anyString())).thenReturn(AutoSymlinkRefreshService.RefreshOutcome.submitted("accepted"));
        var movie = new com.medianexus.orchestrator.integration.emby.EmbyMovieIdentitySnapshot("item", "/strm/video.strm", "999", 2014,
                Set.of("/strm/video.strm"), true, "revision");
        doThrow(new OrganizationVerificationException("EMBY_IDENTITY_MISMATCH", false, movie, movie.mediaPaths()))
                .when(acceptance).verify(eq("movie"), any());
        when(acceptance.movieRepairCandidate(any(), any())).thenReturn(mock(com.medianexus.orchestrator.integration.emby.EmbyRemoteSearchCandidate.class));
        doReturn(0).when(db).checkpoint(any(), anyString(), anyString(), anyString(), anyLong(), anyInt(), eq("EMBY_REPAIR_SENT"));
        journal.refreshAfterOrganization("movie", "id");
        verify(acceptance, never()).applyMovieRepair(any(), any(), anySet(), any());
        verify(acceptance, never()).recordCompletion(anyString(), anyString(), any());
    }

    @Test void explicitConflictIsolatesOnceAndKeepsPerWorkProtection() {
        organize();
        when(acceptance.refresh(anyString(), anyString())).thenReturn(AutoSymlinkRefreshService.RefreshOutcome.submitted("accepted"));
        doThrow(new OrganizationVerificationException("EMBY_MEDIA_SOURCES_CONFLICT", true)).when(acceptance).verify(anyString(), any());
        journal.refreshAfterOrganization("movie", "id");
        assertThat(row.get().status()).isEqualTo("ISOLATED");
        assertThat(row.get().lastError()).isEqualTo("EMBY_MEDIA_SOURCES_CONFLICT");
        journal.refreshAfterOrganization("movie", "id");
        verify(acceptance).recordIsolation("movie", "id", "EMBY_MEDIA_SOURCES_CONFLICT");
        verify(lane, never()).completeOrganizationRecovery(anyString(), any(OpenListClient.OfflineDirectory.class), anyString());
        verify(acceptance, never()).applyMovieRepair(any(), any(), anySet(), any());
    }

    @Test void historicalSucceededMovieCannotAdoptFileMutations() {
        var changes = new LibraryOrganizationPlan("/library", List.of(new LibraryOrganizationPlan.RenameOperation("/library/old.mkv", "video.mkv")),
                List.of(), List.of(), Set.of("video.mkv"), Set.of());
        when(files.capture(changes)).thenReturn(snapshot);
        var historical = new OrganizationRecoveryJournal.FrozenTaskEvidence("title", "original", 2026, 1, null, "release", "table", "SUCCEEDED");
        assertThatThrownBy(() -> journal.organize("movie", "id", changes, 1, 0, 1, 1, null, "hash", historical))
                .hasMessageContaining("零文件变更");
        verify(db, never()).insert(anyString(), anyString(), anyString(), anyString());
        verify(files, never()).resume(any(), anyMap(), any());
    }

    @Test void foreignFirstPageDoesNotStarveNinthOwnerAcrossTicks() {
        organize();
        Row own = row.get();
        List<Row> foreign = new ArrayList<>();
        for (int index = 0; index < 8; index++) foreign.add(new Row("movie", "foreign" + index, own.payload(), "REFRESH", "WAITING", 0,
                "foreign-owner", 0, 0, null));
        when(db.due(anyLong(), anyString(), anyString())).thenAnswer(call -> ((String) call.getArgument(2)).isEmpty() ? foreign : List.of(own));
        org.springframework.test.util.ReflectionTestUtils.setField(journal, "ready", true);
        journal.dispatch(); journal.dispatch();
        verify(lane).enqueueOrganizationRecovery(eq("movie:id"), eq("id"), eq("/library"), eq("hash"), any());
        verify(db, never()).claim(any(), anyString());
    }

    @Test void originalCompletionFailureKeepsVerifyAndClaimsUntilCheckpointSucceeds() {
        organize();
        when(acceptance.refresh(anyString(), anyString())).thenReturn(AutoSymlinkRefreshService.RefreshOutcome.submitted("accepted"));
        doThrow(new org.springframework.dao.TransientDataAccessResourceException("database down")).doNothing()
                .when(acceptance).recordCompletion(anyString(), anyString(), any());
        journal.refreshAfterOrganization("movie", "id");
        assertThat(row.get().phase()).isEqualTo("VERIFY");
        verify(lane, never()).completeOrganizationRecovery(anyString(), any(OpenListClient.OfflineDirectory.class), anyString());
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(journal, "recover", "movie", "id");
        assertThat(row.get().status()).isEqualTo("COMPLETE");
        verify(files, times(1)).resume(any(), anyMap(), any());
        verify(acceptance, times(1)).refresh(anyString(), anyString());
    }

    @Test void planInsertFailureMeansNoFileWrites() {
        doThrow(new IllegalStateException("database down")).when(db).insert(anyString(), anyString(), anyString(), anyString());
        assertThatThrownBy(this::organize).isInstanceOf(IllegalStateException.class);
        verify(files, never()).resume(any(), anyMap(), any());
    }
    @Test void lostOwnershipBeforeIntentMeansNoAuthorizedWrite() {
        doAnswer(c -> {
            Checkpoint checkpoint = c.getArgument(2);
            row.set(new Row("movie", "id", row.get().payload(), "FILES", "RUNNING", 99, "another", 0, 0, null));
            checkpoint.save("rename", ActionState.SENT);
            throw new AssertionError("checkpoint must fail before remote call");
        }).when(files).resume(any(), anyMap(), any());
        assertThatThrownBy(this::organize).isInstanceOf(IllegalStateException.class);
        verify(acceptance, never()).refresh(anyString(), anyString());
    }
    @Test void filesArePersistedBeforeRefreshAndOnlyKnownUnsentRefreshMayRetry() {
        organize();
        assertThat(row.get().phase()).isEqualTo("REFRESH");
        when(acceptance.refresh(anyString(), anyString())).thenReturn(AutoSymlinkRefreshService.RefreshOutcome.skipped("not sent"),
                AutoSymlinkRefreshService.RefreshOutcome.submitted("accepted"));
        journal.refreshAfterOrganization("movie", "id");
        assertThat(row.get().phase()).isEqualTo("REFRESH");
        journal.refreshAfterOrganization("movie", "id");
        assertThat(row.get().status()).isEqualTo("COMPLETE");
        verify(files, times(1)).resume(any(), anyMap(), any());
        verify(lane).completeOrganizationRecovery("movie:id", new OpenListClient.OfflineDirectory("account", "root", "/library"), "hash");
        verify(acceptance, times(2)).refresh(anyString(), anyString());
    }
    @Test void unknownRefreshOutcomeIsObservedWithoutResubmission() {
        organize();
        when(acceptance.refresh(anyString(), anyString())).thenReturn(AutoSymlinkRefreshService.RefreshOutcome.failed("unknown"));
        doThrow(new IllegalStateException("not visible")).doNothing().when(acceptance).verify(anyString(), any());
        journal.refreshAfterOrganization("movie", "id");
        assertThat(row.get().phase()).isEqualTo("VERIFY");
        journal.refreshAfterOrganization("movie", "id");
        verify(acceptance, times(1)).refresh(anyString(), anyString());
        verify(files, times(1)).resume(any(), anyMap(), any());
        assertThat(journal.status("movie", "id").videos()).isEqualTo(1);
        assertThat(row.get().payload()).contains("frozen file table").doesNotContain("raw_url", "https://");
    }
    @Test void mappingAccountChangeBlocksRefresh() {
        organize();
        when(openList.offlineDirectoryForPath(anyString())).thenReturn(new OpenListClient.OfflineDirectory("other", "root", "/library"));
        journal.refreshAfterOrganization("movie", "id");
        verify(acceptance, never()).refresh(anyString(), anyString());
        assertThat(row.get().status()).isEqualTo("WAITING");
    }
    void replaceOwner(String owner) {
        Row previous = row.get();
        row.set(new Row(previous.taskType(), previous.taskId(), previous.payload(), previous.phase(), previous.status(),
                previous.version(), owner, previous.nextCheck(), previous.attempt(), previous.lastError()));
    }

    @Test void retiredOwnerAcrossNamespacesCanBeClaimedWithoutReplayingFiles() {
        organize();
        replaceOwner("RETIRED:foreign-namespace:1:old-process");
        when(db.claim(any(), anyString())).thenAnswer(call -> {
            Row previous = call.getArgument(0);
            replaceOwner(call.getArgument(1));
            return previous.version() == row.get().version() ? 1 : 0;
        });
        when(acceptance.refresh(anyString(), anyString())).thenReturn(AutoSymlinkRefreshService.RefreshOutcome.submitted("accepted"));
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(journal, "recover", "movie", "id");
        verify(db).claim(any(), anyString());
        verify(files, times(1)).resume(any(), anyMap(), any());
        assertThat(row.get().status()).isEqualTo("COMPLETE");
    }

    @Test void foreignOwnerWithoutRetirementRemainsReadonlyAndReportsManualCheck() {
        organize();
        replaceOwner("foreign-namespace:1:old-process");
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(journal, "recover", "movie", "id");
        verify(db, never()).claim(any(), anyString());
        verify(acceptance, never()).refresh(anyString(), anyString());
        verify(files, times(1)).resume(any(), anyMap(), any());
        assertThat(journal.status("movie", "id").status()).isEqualTo("MANUAL_CHECK");
        assertThat(journal.status("movie", "id").lastError()).isEqualTo("OWNER_NOT_RETIRED");
    }

    @Test void retirementRequiresDrainAndBothRemoteQueuesQuiet() {
        organize();
        when(lane.quiesceOrganizationRecovery()).thenReturn(true);
        when(db.unfinished()).thenAnswer(call -> List.of(row.get()));
        journal.retireAfterQuiescence();
        var order = inOrder(lane, openList, files, db);
        order.verify(lane).quiesceOrganizationRecovery();
        order.verify(db).unfinished();
        order.verify(openList).requireOrganizationQueuesQuiet();
        order.verify(files).requireRecoveryWritersQuiet();
        order.verify(db).retireOwner(row.get().ownerToken());
        assertThatThrownBy(this::organize).hasMessageContaining("停止");
    }

    @Test void failedDrainNeverPersistsRetirement() {
        organize();
        when(lane.quiesceOrganizationRecovery()).thenReturn(false);
        journal.retireAfterQuiescence();
        verify(db, never()).retireOwner(anyString());
        verify(files, never()).requireRecoveryWritersQuiet();
    }

    @Test void remoteQueueReadFailureNeverPersistsRetirement() {
        organize();
        when(lane.quiesceOrganizationRecovery()).thenReturn(true);
        when(db.unfinished()).thenAnswer(call -> List.of(row.get()));
        doThrow(new IllegalStateException("queue unknown")).when(files).requireRecoveryWritersQuiet();
        journal.retireAfterQuiescence();
        verify(db, never()).retireOwner(anyString());
    }
}
