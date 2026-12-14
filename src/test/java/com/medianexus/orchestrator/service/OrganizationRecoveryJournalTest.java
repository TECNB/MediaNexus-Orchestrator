package com.medianexus.orchestrator.service;

import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.medianexus.orchestrator.config.AutoSymlinkProperties;
import com.medianexus.orchestrator.config.CloudDrive2Properties;
import com.medianexus.orchestrator.config.SmartStrmProperties;
import com.medianexus.orchestrator.integration.autosymlink.AutoSymlinkClient;
import com.medianexus.orchestrator.integration.autosymlink.AutoSymlinkClientException;
import com.medianexus.orchestrator.integration.emby.EmbyClient;
import com.medianexus.orchestrator.integration.onboarding.CloudDriveAccountClient;
import com.medianexus.orchestrator.integration.smartstrm.*;
import com.medianexus.orchestrator.service.settings.targets.IngestTargetRegistry;
import com.medianexus.orchestrator.integration.clouddrive.CloudDrive2LibraryOrganizer;
import com.medianexus.orchestrator.integration.openlist.OpenListClient;
import com.medianexus.orchestrator.mapper.OrganizationJournalMapper;
import com.medianexus.orchestrator.mapper.OrganizationJournalMapper.Row;
import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.*;
import com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import static com.medianexus.orchestrator.integration.clouddrive.CloudDrive2LibraryOrganizer.AUTOMATIC_PROVIDER;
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
            List.of(new FileEvidence("/library/video.mkv", "/library/video.mkv", "/library/video.mkv", "official", "a".repeat(40), 100)), AUTOMATIC_PROVIDER, Map.of(), null);
    final OrganizationRecoveryJournal.FrozenTaskEvidence evidence = new OrganizationRecoveryJournal.FrozenTaskEvidence("title", "original", 2026, 1, null, "release", "frozen file table");
    final AtomicReference<Row> row = new AtomicReference<>();
    final OrganizationRecoveryJournal journal;
    @TempDir Path temporary;

    OrganizationRecoveryJournalTest() {
        when(files.captureAutomatic(plan)).thenReturn(snapshot);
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

    void observationAge(long age) throws Exception {
        var payload = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(row.get().payload());
        payload.put("observationStartedAt", System.currentTimeMillis() - age);
        Row previous = row.get();
        row.set(new Row(previous.taskType(), previous.taskId(), json.writeValueAsString(payload), previous.phase(),
                previous.status(), previous.version(), previous.ownerToken(), previous.nextCheck(), previous.attempt(), previous.lastError()));
    }

    @Test void missingIdentityWaitsFiveMinutesThenReadyIdentityCompletes() throws Exception {
        organize();
        when(acceptance.refresh(anyString(), anyString())).thenReturn(AutoSymlinkRefreshService.RefreshOutcome.submitted("accepted"));
        doThrow(new OrganizationVerificationException("EMBY_IDENTITY_UNVERIFIED", false))
                .when(acceptance).verify(anyString(), any());
        journal.refreshAfterOrganization("movie", "id");
        observationAge(298000);
        journal.refreshAfterOrganization("movie", "id");
        assertThat(row.get().status()).isEqualTo("WAITING");
        assertThat(row.get().attempt()).isZero();
        assertThat(row.get().nextCheck() - System.currentTimeMillis()).isBetween(1000L, 3000L);
        doNothing().when(acceptance).verify(anyString(), any());
        journal.refreshAfterOrganization("movie", "id");
        assertThat(row.get().status()).isEqualTo("COMPLETE");
        verify(acceptance, times(1)).refresh(anyString(), anyString());
        verify(acceptance, times(1)).recordCompletion(eq("movie"), eq("id"), any());
        verify(acceptance, never()).recordIsolation(anyString(), anyString(), anyString());
        verify(files, times(1)).resume(any(), anyMap(), any());
    }

    @Test void missingIdentityAtFiveMinuteDeadlineIsolatesOnceWithoutCompletion() throws Exception {
        organize();
        when(acceptance.refresh(anyString(), anyString())).thenReturn(AutoSymlinkRefreshService.RefreshOutcome.submitted("accepted"));
        doThrow(new OrganizationVerificationException("EMBY_IDENTITY_UNVERIFIED", false))
                .when(acceptance).verify(anyString(), any());
        journal.refreshAfterOrganization("movie", "id");
        observationAge(300000);
        journal.refreshAfterOrganization("movie", "id");
        journal.refreshAfterOrganization("movie", "id");
        assertThat(row.get().status()).isEqualTo("ISOLATED");
        assertThat(row.get().lastError()).isEqualTo("EMBY_IDENTITY_TIMEOUT");
        verify(acceptance, times(1)).recordIsolation("movie", "id", "EMBY_IDENTITY_TIMEOUT");
        verify(acceptance, never()).recordCompletion(anyString(), anyString(), any());
        verify(acceptance, times(1)).refresh(anyString(), anyString());
        verify(lane, never()).completeOrganizationRecovery(anyString(), any(OpenListClient.OfflineDirectory.class), anyString());
    }

    @Test void newMovieUsesCd2EvenWhenPatMatchesAndNeverFallsBackOnCaptureFailure() {
        var pat = patFiles();
        when(files.captureAutomatic(plan)).thenThrow(new IllegalStateException("not visible")).thenReturn(snapshot);
        assertThatThrownBy(this::organize).hasMessage("not visible");
        verify(db, never()).insert(anyString(), anyString(), anyString(), anyString());
        organize();
        verify(files).resume(eq(snapshot), anyMap(), any());
        assertThat(row.get().payload()).contains(AUTOMATIC_PROVIDER);
        verifyNoInteractions(pat);
    }

    @Test void unexpectedLegacySnapshotCannotStartAutomaticWrites() {
        when(files.captureAutomatic(plan)).thenReturn(new Snapshot(plan, "mapping", snapshot.cloudPaths(), snapshot.files()));
        assertThatThrownBy(this::organize).hasMessageContaining("自动整理必须使用 CD2 快照");
        verify(db, never()).insert(anyString(), anyString(), anyString(), anyString());
        verify(files, never()).resume(any(), anyMap(), any());
    }

    @Test void sharedSeriesTaskUsesCd2AndNarrowsClaimsWhenTargetIsAnime() {
        var pat = patFiles();
        when(acceptance.isAnimeTarget(any())).thenReturn(true);
        journal.organize("series", "id", plan, 1, 0, 1, 1, 1, "hash", evidence);
        verify(files).resume(eq(snapshot), anyMap(), any());
        verify(lane).narrowOrganizationRecovery(eq("series:id"), any(), eq("hash"), anyCollection());
        verifyNoInteractions(pat);
        assertThat(row.get().taskType()).isEqualTo("series");
        assertThat(row.get().payload()).contains(AUTOMATIC_PROVIDER);
    }

    private com.medianexus.orchestrator.integration.pikpak.PikPakLibraryOrganizer patFiles() {
        var pat = mock(com.medianexus.orchestrator.integration.pikpak.PikPakLibraryOrganizer.class);
        ReflectionTestUtils.setField(journal, "patOrganizer", pat);
        when(pat.matches(anyString())).thenReturn(true);
        return pat;
    }

    private void existingJournal(String type, String provider, String phase, Map<String, ActionState> actions) throws Exception {
        var frozen = new Snapshot(plan, "mapping", snapshot.cloudPaths(), snapshot.files(), provider, Map.of(), null);
        var old = new OrganizationRecoveryJournal.Payload(frozen, actions, "hash",
                openList.offlineDirectoryForPath("/library"), 1, 0, 1, 1, null, false, evidence);
        row.set(new Row(type, "id", json.writeValueAsString(old), phase, "WAITING", 1,
                (String) ReflectionTestUtils.getField(journal, "process"), 0, 0, null));
    }

    @Test void frozenPatJournalContinuesWithOriginalProvider() throws Exception {
        var pat = patFiles();
        existingJournal("anime", "PIKPAK_PAT", "FILES", Map.of());
        when(acceptance.refresh(anyString(), anyString())).thenReturn(AutoSymlinkRefreshService.RefreshOutcome.submitted("accepted"));
        when(acceptance.prepareAnimeLibraryDiscovery(any())).thenReturn(() -> {});
        ReflectionTestUtils.invokeMethod(journal, "recover", "anime", "id");
        verify(pat).resume(any(), anyMap(), any());
        verify(pat).verifyFiles(any());
        verifyNoInteractions(files);
        verify(lane).completeOrganizationRecovery(eq("anime:id"), anyCollection(), eq("hash"));
        assertThat(row.get().status()).isEqualTo("COMPLETE");
    }

    @Test void newCd2SentChecksCd2QueueWithoutBlockingOnOtherPatDownloads() {
        var pat = patFiles();
        doThrow(new IllegalStateException("other directory downloading")).when(openList).requireOrganizationQueuesQuiet(anyString());
        doAnswer(c -> { Checkpoint checkpoint = c.getArgument(2);
            checkpoint.save("/library/video.mkv -> /library/new.mkv", ActionState.SENT);
            checkpoint.save("/library/video.mkv -> /library/new.mkv", ActionState.DONE);
            return null;
        }).when(files).resume(any(), anyMap(), any());
        organize();
        assertThat(row.get().phase()).isEqualTo("REFRESH");
        verify(openList, never()).requireOrganizationQueuesQuiet(anyString());
        verify(openList, never()).requireOrganizationQueuesQuiet();
        verify(files).requireRecoveryWritersQuiet();
        verifyNoInteractions(pat);
        verify(lane).retainOrganizationRecovery(eq("movie:id"), any(OpenListClient.OfflineDirectory.class), eq("hash"));
    }

    @Test void unknownPatSentRecoveryStillRequiresQuietWriters() throws Exception {
        var pat = patFiles();
        existingJournal("movie", "PIKPAK_PAT", "FILES", Map.of("move", ActionState.SENT));
        doThrow(new IllegalStateException("other writer")).when(openList).requireOrganizationQueuesQuiet(anyString());
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(journal, "recover", "movie", "id");
        verify(openList).requireOrganizationQueuesQuiet("/library");
        verify(pat, never()).resume(any(), anyMap(), any());
        assertThat(row.get().phase()).isEqualTo("FILES");
    }

    @Test void animeCd2NarrowsOnlyAfterRefreshCheckpointAndKeepsHashUntilAcceptance() {
        patFiles();
        doAnswer(call -> {
            assertThat(row.get().phase()).isEqualTo("REFRESH");
            return null;
        }).when(lane).narrowOrganizationRecovery(anyString(), any(), anyString(), anyCollection());
        journal.organize("anime", "id", plan, 1, 0, 1, 1, 1, "hash", evidence);
        var parent = new OpenListClient.OfflineDirectory("account", "root", "/library");
        var finals = List.of(new OpenListClient.OfflineDirectory("account", "root", "/library/video.mkv", "/library/video.mkv"));
        verify(lane).narrowOrganizationRecovery("anime:id", parent, "hash", finals);
        verify(lane, never()).completeOrganizationRecovery(anyString(), any(OpenListClient.OfflineDirectory.class), anyString());
        verify(lane, never()).completeOrganizationRecovery(anyString(), anyCollection(), anyString());
    }

    @Test void failedFilesToRefreshCheckpointRetainsParentClaim() {
        patFiles();
        doReturn(0).when(db).checkpoint(any(), anyString(), eq("REFRESH"), anyString(), anyLong(), anyInt(), nullable(String.class));
        journal.organize("anime", "id", plan, 1, 0, 1, 1, 1, "hash", evidence);
        assertThat(row.get().phase()).isEqualTo("FILES");
        verify(lane).retainOrganizationRecovery("anime:id", new OpenListClient.OfflineDirectory("account", "root", "/library"), "hash");
        verify(lane, never()).narrowOrganizationRecovery(anyString(), any(), anyString(), anyCollection());
        journal.refreshAfterOrganization("anime", "id");
        verify(acceptance, never()).refresh(anyString(), anyString());
    }

    @Test void unknownAnimeCd2SentRetainsParentClaim() {
        patFiles();
        doAnswer(call -> {
            Checkpoint checkpoint = call.getArgument(2);
            checkpoint.save("move", ActionState.SENT);
            throw new IllegalStateException("response lost");
        }).when(files).resume(any(), anyMap(), any());
        journal.organize("anime", "id", plan, 1, 0, 1, 1, 1, "hash", evidence);
        assertThat(row.get().phase()).isEqualTo("FILES");
        assertThat(row.get().payload()).contains("SENT");
        verify(lane, never()).narrowOrganizationRecovery(anyString(), any(), anyString(), anyCollection());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"FILES", "REFRESH", "VERIFY"})
    void explicitEpisodeFileConfirmationRequiresFinalIdentityAndNeverReplaysActions(String phase) {
        patFiles();
        doThrow(new IllegalStateException("unknown move")).when(files).resume(any(),anyMap(),any());
        journal.organize("anime","id",plan,1,0,1,1,1,"hash",evidence);
        var old=row.get();
        row.set(new Row("anime","id",old.payload(),phase,"WAITING",old.version(),"old-container",0,1,"OWNER_NOT_RETIRED"));
        when(db.confirmObservedFiles(any(),anyString())).thenAnswer(call->{
            Row previous=call.getArgument(0);row.set(new Row("anime","id",previous.payload(),
                    previous.phase().equals("FILES") ? "REFRESH" : previous.phase(),"WAITING",
                    previous.version()+1,call.getArgument(1),0,1,null));return 1;});
        clearInvocations(files);
        journal.confirmEpisodeFiles("id");
        verify(files,atLeastOnce()).verifyFiles(any());
        verify(files,never()).resume(any(),anyMap(),any());
        verify(db).confirmObservedFiles(any(),anyString());
        assertThat(row.get().phase()).isEqualTo(phase.equals("FILES") ? "REFRESH" : phase);
    }

    @Test void explicitEpisodeConfirmationWaitsForCd2WritersBeforeTakingOwnership() throws Exception {
        existingJournal("anime", AUTOMATIC_PROVIDER, "FILES", Map.of("move", ActionState.SENT));
        doThrow(new IllegalStateException("queue busy")).when(files).requireRecoveryWritersQuiet();
        assertThatThrownBy(() -> journal.confirmEpisodeFiles("id")).hasMessage("queue busy");
        verify(files, never()).verifyFiles(any());
        verify(db, never()).confirmObservedFiles(any(), anyString());
    }

    @Test void explicitEpisodeConfirmationWithUnverifiedFileDoesNotClaimOrAdvance() {
        patFiles();
        doThrow(new IllegalStateException("unknown move")).when(files).resume(any(),anyMap(),any());
        journal.organize("anime","id",plan,1,0,1,1,1,"hash",evidence);
        doThrow(new IllegalStateException("not at final path")).when(files).verifyFiles(any());
        assertThatThrownBy(()->journal.confirmEpisodeFiles("id")).hasMessageContaining("final path");
        verify(db,never()).confirmObservedFiles(any(),anyString());
        assertThat(row.get().phase()).isEqualTo("FILES");
    }

    @Test void committedRefreshRepairsFailedClaimHandoffOnNextObservation() {
        patFiles();
        doThrow(new IllegalStateException("handoff failed")).doNothing().when(lane)
                .narrowOrganizationRecovery(anyString(), any(), anyString(), anyCollection());
        journal.organize("anime", "id", plan, 1, 0, 1, 1, 1, "hash", evidence);
        assertThat(row.get().phase()).isEqualTo("REFRESH");
        when(acceptance.refresh(anyString(), anyString())).thenReturn(AutoSymlinkRefreshService.RefreshOutcome.submitted("accepted"));
        doThrow(new OrganizationVerificationException("STRM_PENDING", false)).when(acceptance).verify(anyString(), any());
        journal.refreshAfterOrganization("anime", "id");
        assertThat(row.get().phase()).isEqualTo("VERIFY");
        verify(lane, times(2)).narrowOrganizationRecovery(anyString(), any(), anyString(), anyCollection());
        verify(lane, never()).completeOrganizationRecovery(anyString(), anyCollection(), anyString());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"hash", "other"})
    void publishedIsolationAllowsOnlyExactStagedTarget(String hash) throws Exception {
        var directory = openList.offlineDirectoryForPath("/library");
        var old = new OrganizationRecoveryJournal.Payload(snapshot, Map.of(), "hash", directory, 1, 0, 1, 42, 1, true, evidence);
        when(db.unfinished()).thenReturn(List.of(new Row("series", "old", json.writeValueAsString(old),
                "VERIFY", "ISOLATED", 1, "retired", 0, 1, "EMBY_SERIES_IDENTITY_CONFLICT")));
        try (var scheduler = new OfflineIngestScheduler(openList)) {
            new OrganizationRecoveryJournal(db, json, scheduler, openList, files, acceptance).startupGuardInstalled();
            var state = new ManualOrganization.State();
            state.input = new ManualIngestPlanner.Input("TV", 42, "Show", null, null, 1, null, null);
            state.directory = directory;
            state.target = "/library";
            state.hash = hash;
            assertThat(scheduler.isolatedPredecessor(state.replacementTarget())).isEqualTo("series:old");
            assertThat(scheduler.replaceableIds("series", 42, 1, "/library")).containsExactly("old");
            assertThat(scheduler.replaceableIds("series", 42, 2, "/library")).isEmpty();
            var download = mock(OfflineIngestScheduler.Download.class);
            when(download.replacementTarget(directory)).thenReturn(
                    new OfflineIngestScheduler.ReplacementTarget(43, 1, "/library", directory), state.replacementTarget());
            var denied = scheduler.enqueue("/library", hash, Duration.ofMinutes(1), Duration.ofSeconds(1), download);
            assertThatThrownBy(() -> denied.get(2, java.util.concurrent.TimeUnit.SECONDS)).hasMessageContaining("已隔离");
            verify(download, never()).prepare();
            doThrow(new IllegalStateException("staging reached")).when(download).prepare();
            var staged = scheduler.enqueue("/library", hash, Duration.ofMinutes(1), Duration.ofSeconds(1), download);
            assertThatThrownBy(() -> staged.get(2, java.util.concurrent.TimeUnit.SECONDS)).hasMessageContaining("staging reached");
            var resumed = new java.util.concurrent.CountDownLatch(1);
            scheduler.enqueueManualRecovery("series:new", state, resumed::countDown);
            assertThat(resumed.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> scheduler.reserveOriginalResume("series:old")).hasMessageContaining("替换任务");
            scheduler.completeOrganizationRecovery("series:new", directory, hash);
            assertThat(scheduler.alternativeReleaseAvailable("/library", "other")).isFalse();
            scheduler.reserveOriginalResume("series:old");
            assertThat(scheduler.isolatedPredecessor(state.replacementTarget())).isNull();
        }
    }

    @Test void isolatedSeriesRefusesDuplicateBeforeSubmission() throws Exception {
        journal.organize("series", "old", plan, 1, 0, 1, 1, 1, "hash", evidence);
        when(db.unfinished()).thenReturn(List.of(new Row("series", "old", row.get().payload(),
                "VERIFY", "ISOLATED", 1, "retired", 0, 1, "EMBY_SERIES_IDENTITY_CONFLICT")));
        try (var scheduler = new OfflineIngestScheduler(openList)) {
            new OrganizationRecoveryJournal(db, json, scheduler, openList, files, acceptance).startupGuardInstalled();
            var download = mock(OfflineIngestScheduler.Download.class);
            var result = scheduler.enqueue("/library", "hash", Duration.ofMinutes(5), Duration.ofSeconds(1), download);
            assertThatThrownBy(() -> result.get(2, java.util.concurrent.TimeUnit.SECONDS))
                    .hasCauseInstanceOf(IllegalStateException.class).hasMessageContaining("已隔离");
            verify(download).failed(any());
            verify(download, never()).prepare();
            verify(download, never()).submit();
            assertThat(scheduler.alternativeReleaseAvailable("/library", "other")).isFalse();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"REFRESH,WAITING", "VERIFY,WAITING", "VERIFY,ISOLATED", "REFRESH,ISOLATED"})
    void startupAndDispatchKeepFinalFilesWithoutReclaimingParentAndFenceForeignOwner(String phase, String status) throws Exception {
        var pat = patFiles();
        journal.organize("anime", "id", plan, 1, 0, 1, 1, 1, "hash", evidence);
        Row previous = row.get();
        row.set(new Row("anime", "id", previous.payload(), phase, status, previous.version(), "foreign-owner", 0, 0, null));
        when(db.unfinished()).thenAnswer(call -> List.of(row.get()));
        when(db.due(anyLong(), anyString(), anyString())).thenAnswer(call -> List.of(row.get()));
        clearInvocations(db, acceptance, pat, files);
        var schedulerClient = mock(OpenListClient.class);
        when(schedulerClient.offlineDirectoryForPath(anyString())).thenAnswer(call ->
                new OpenListClient.OfflineDirectory("account", "root", call.getArgument(0)));
        try (var scheduler = new OfflineIngestScheduler(schedulerClient)) {
            var recovering = new OrganizationRecoveryJournal(db, json, scheduler, openList, files, acceptance);
            ReflectionTestUtils.setField(recovering, "patOrganizer", pat);
            recovering.startupGuardInstalled();
            assertThat(scheduler.alternativeReleaseAvailable("/library/temp-1", "hash-1")).isTrue();
            assertThat(scheduler.alternativeReleaseAvailable("/library/video.mkv", "hash-1")).isFalse();
            assertThat(scheduler.alternativeReleaseAvailable("/other", "hash")).isFalse();
            recovering.dispatch();
            verify(pat, never()).verifyFiles(any());
            verify(files, never()).verifyFiles(any());
            assertThat(scheduler.alternativeReleaseAvailable("/library/temp-2", "hash-2")).isTrue();
            assertThat(scheduler.alternativeReleaseAvailable("/library/video.mkv", "hash-2")).isFalse();
            verify(db, never()).claim(any(), anyString());
            verify(db, never()).checkpoint(any(), anyString(), anyString(), anyString(), anyLong(), anyInt(), nullable(String.class));
            verify(acceptance, never()).refresh(anyString(), anyString());
            verify(pat, never()).resume(any(), anyMap(), any());
        }
    }

    @Test void finalFileClaimsUseCapturedMappingAndNormalizeBothPathSpaces() {
        patFiles();
        var mappedPlan = new LibraryOrganizationPlan("/mount//show/season/", List.of(), List.of(), List.of(), Set.of("E11.mkv"), Set.of());
        var captured = new Snapshot(mappedPlan, "mapping", Map.of(),
                List.of(new FileEvidence("/mount/show/season/temp/E11.mkv", "/mount/show/season/temp/E11.mkv",
                        "/mount//show/season/E11.mkv", "official", "", 100)), AUTOMATIC_PROVIDER, Map.of(), "account:root");
        when(files.captureAutomatic(mappedPlan)).thenReturn(captured);
        var directory = new OpenListClient.OfflineDirectory("account", "root", "/cloud//season/");
        when(openList.offlineDirectoryForPath(mappedPlan.targetDirectory())).thenReturn(directory);
        journal.organize("anime", "id", mappedPlan, 1, 0, 1, 1, 1, "hash", evidence);
        verify(lane).narrowOrganizationRecovery("anime:id", directory, "hash",
                List.of(new OpenListClient.OfflineDirectory("account", "root", "/cloud/season/E11.mkv", "/mount/show/season/E11.mkv")));
    }

    @Test void movieAndLegacyCd2KeepParentClaimsAfterFiles() throws Exception {
        organize();
        existingJournal("anime", "CD2", "REFRESH", Map.of());
        when(db.unfinished()).thenReturn(List.of(row.get()));
        journal.startupGuardInstalled();
        verify(lane).retainOrganizationRecovery(eq("anime:id"), any(OpenListClient.OfflineDirectory.class), eq("hash"));
        verify(lane, never()).narrowOrganizationRecovery(anyString(), any(), anyString(), anyCollection());
    }
    @Test void elevenAnimeCd2EpisodesFinishFilesWhileEveryEmbyVerificationStaysPending() throws Exception {
        var pat = patFiles();
        when(openList.offlineDirectoryForPath(anyString())).thenAnswer(call ->
                new OpenListClient.OfflineDirectory("account", "root", call.getArgument(0)));
        when(openList.offlineTaskInfo(anyString())).thenAnswer(call ->
                new com.medianexus.orchestrator.integration.openlist.OpenListOfflineTaskInfo(call.getArgument(0), 2, "done", 100, 100L, null));
        when(acceptance.refresh(anyString(), anyString())).thenReturn(AutoSymlinkRefreshService.RefreshOutcome.submitted("accepted"));
        doThrow(new OrganizationVerificationException("EMBY_INDEX_PENDING", false)).when(acceptance).verify(anyString(), any());
        when(acceptance.prepareAnimeLibraryDiscovery(any())).thenReturn(() -> {});
        try (var scheduler = new OfflineIngestScheduler(openList)) {
            var durable = new OrganizationRecoveryJournal(db, json, scheduler, openList, files, acceptance);
            ReflectionTestUtils.setField(durable, "patOrganizer", pat);
            for (int episode = 1; episode <= 11; episode++) {
                String id = "episode-" + episode;
                String hash = "hash-" + episode;
                String name = "E" + episode + ".mkv";
                var episodePlan = new LibraryOrganizationPlan("/library", List.of(), List.of(), List.of(), Set.of(name), Set.of());
                String path = "/library/" + name;
                when(files.captureAutomatic(episodePlan)).thenReturn(new Snapshot(episodePlan, "mapping", Map.of(),
                        List.of(new FileEvidence(path, path, path, "file-" + episode, "", 100)), AUTOMATIC_PROVIDER, Map.of(), "account:root"));
                try (var context = IngestStageTiming.task("anime", id)) {
                    scheduler.enqueue("/library/temp-" + episode, hash, Duration.ofSeconds(5), Duration.ofMillis(5),
                            new OfflineIngestScheduler.Download() {
                                public void prepare() { }
                                public String submit() { return id; }
                                public void submitted(String upstream) { }
                                public void progress(com.medianexus.orchestrator.integration.openlist.OpenListOfflineTaskInfo info) { }
                                public void organize(String upstream) {
                                    durable.organize("anime", id, episodePlan, 1, 0, 1, 1, 1, hash, evidence);
                                    durable.refreshAfterOrganization("anime", id);
                                }
                                public void failed(RuntimeException failure) { throw failure; }
                                public void stage(String message) { }
                            }).get(2, java.util.concurrent.TimeUnit.SECONDS);
                }
                assertThat(row.get().phase()).isEqualTo("VERIFY");
                assertThat(row.get().status()).isEqualTo("WAITING");
                assertThat(scheduler.alternativeReleaseAvailable("/other", "hash-" + episode)).isFalse();
                assertThat(scheduler.alternativeReleaseAvailable(path, "other")).isFalse();
            }
            clearInvocations(db, pat, files);
            assertThatThrownBy(() -> durable.organize("anime", "duplicate", plan, 1, 0, 1, 1, 1, "hash-1", evidence))
                    .isInstanceOf(java.util.concurrent.RejectedExecutionException.class);
            var duplicateTarget = new LibraryOrganizationPlan("/library", List.of(), List.of(), List.of(), Set.of("E1.mkv"), Set.of());
            assertThatThrownBy(() -> durable.organize("anime", "same-target", duplicateTarget, 1, 0, 1, 1, 1, "new-hash", evidence))
                    .isInstanceOf(java.util.concurrent.RejectedExecutionException.class);
            verify(db, never()).insert(anyString(), anyString(), anyString(), anyString());
            verify(pat, never()).resume(any(), anyMap(), any());
            verify(files, never()).resume(any(), anyMap(), any());
            verify(acceptance, times(11)).verify(eq("anime"), any());
            verify(acceptance, never()).recordCompletion(anyString(), anyString(), any());
        }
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
        patFiles();
        var events = mock(IngestTaskEvents.class);
        org.springframework.test.util.ReflectionTestUtils.setField(journal, "events", events);
        var file = new FileEvidence("/library/old.mkv", "/library/video.mkv", "/library/video.mkv", "official", "", 100);
        when(files.captureAutomatic(plan)).thenReturn(new Snapshot(plan, "mapping", snapshot.cloudPaths(), List.of(file), AUTOMATIC_PROVIDER, Map.of("/library", "target"), "account:/"));
        doAnswer(c -> { Checkpoint checkpoint = c.getArgument(2);
            checkpoint.save("/library/old.mkv -> /library/video.mkv", ActionState.SENT);
            checkpoint.save("/library/old.mkv -> /library/video.mkv", ActionState.DONE);
            return null;
        }).when(files).resume(any(), anyMap(), any());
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
        patFiles();
        var events = mock(IngestTaskEvents.class);
        org.springframework.test.util.ReflectionTestUtils.setField(journal, "events", events);
        doReturn(0).when(db).checkpoint(any(), contains("\"SENT\""), anyString(), anyString(), anyLong(), anyInt(), nullable(String.class));
        doAnswer(c -> { Checkpoint checkpoint = c.getArgument(2);
            checkpoint.save("/library/video.mkv -> /library/new.mkv", ActionState.SENT);
            throw new AssertionError("uncommitted checkpoint must not authorize cloud write");
        }).when(files).resume(any(), anyMap(), any());
        organize();
        verify(events, never()).debug(anyString(), anyString(), eq("organization.action"), anyMap());
        assertThat(row.get().payload()).doesNotContain("SENT");
        assertThat(row.get().status()).isEqualTo("WAITING");
    }

    @Test void diagnosticCollectorFailureDoesNotInterruptCommittedFileActions() {
        patFiles();
        var events = mock(IngestTaskEvents.class);
        org.springframework.test.util.ReflectionTestUtils.setField(journal, "events", events);
        doThrow(new IllegalStateException("log down")).when(events).debug(anyString(), anyString(), anyString(), anyMap());
        var file = new FileEvidence("/library/video.mkv", "/library/new.mkv", "/library/new.mkv", "official", "", 100);
        when(files.captureAutomatic(plan)).thenReturn(new Snapshot(plan, "mapping", snapshot.cloudPaths(), List.of(file),
                AUTOMATIC_PROVIDER, Map.of("/library", "target"), "account:/"));
        doAnswer(c -> { Checkpoint checkpoint = c.getArgument(2);
            checkpoint.save("/library/video.mkv -> /library/new.mkv", ActionState.SENT);
            checkpoint.save("/library/video.mkv -> /library/new.mkv", ActionState.DONE);
            return null;
        }).when(files).resume(any(), anyMap(), any());
        organize();
        assertThat(row.get().phase()).isEqualTo("REFRESH");
        verify(events, times(2)).debug(eq("movie"), eq("id"), eq("organization.action"), anyMap());
    }

    @Test void legacyJournalOnNewPatRouteKeepsProtectionAndCannotRefreshOrChangeProvider() throws Exception {
        existingJournal("movie", "CD2", "REFRESH", Map.of());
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
        when(files.captureAutomatic(changes)).thenReturn(snapshot);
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
    class AnimeDiscoveryFixture {
        final EmbyClient emby = mock(EmbyClient.class);
        final LocalStrmDeletion links = mock(LocalStrmDeletion.class);
        final MountedVideoMetadata mountedVideos = mock(MountedVideoMetadata.class);
        final AutoSymlinkRefreshService refresh = mock(AutoSymlinkRefreshService.class);
        final OrganizationRecoveryJournal discoveryJournal;
        final String directory = "/library/Show/Season 01";
        final String local = "/strm/Show/Season 01/video.strm";

        AnimeDiscoveryFixture() {
            var targets = mock(IngestTargetRegistry.class);
            when(targets.bindingForPath("ANIME", directory)).thenReturn(Optional.of(
                    new IngestTargetRegistry.CategoryBinding("mediaB", "B", "ANIME", "/library", "uuid", "{}", "/strm", "5273")));
            when(targets.cloudMediaPaths(anyString(), anyString())).thenReturn(source -> "/cloud/video.mkv");
            when(targets.ownsMediaSourcePath(anyString(), anyString())).thenReturn(true);
            var properties = new CloudDrive2Properties();
            properties.setMediaSourcePathPrefix("/source");
            properties.setCloudDrivePathPrefix("/cloud");
            var realAcceptance = new OrganizationRecoveryAcceptance(emby, targets, links, properties, refresh,
                    new MovieSeriesFileRenameService());
            ReflectionTestUtils.setField(realAcceptance, "mountedVideos", mountedVideos);
            ReflectionTestUtils.setField(realAcceptance, "animeTasks",
                    mock(com.medianexus.orchestrator.mapper.AnimeMagnetIngestTaskMapper.class));
            discoveryJournal = new OrganizationRecoveryJournal(db, json, lane, openList, files, realAcceptance);
            var animePlan = new LibraryOrganizationPlan(directory, List.of(), List.of(), List.of(), Set.of("video.mkv"), Set.of());
            var animeSnapshot = new Snapshot(animePlan, "mapping", Map.of(directory + "/video.mkv", "/cloud/video.mkv"),
                    List.of(new FileEvidence(directory + "/video.mkv", directory + "/video.mkv", directory + "/video.mkv",
                            "official", "a".repeat(40), 100)), AUTOMATIC_PROVIDER, Map.of(), null);
            when(targets.organizationPaths(eq(directory), any())).thenReturn(
                    new IngestTargetRegistry.OrganizationPaths(directory, "/source", "/cloud"));
            when(files.captureAutomatic(animePlan)).thenReturn(animeSnapshot);
            when(refresh.submitOrganizationRefresh("ANIME", directory))
                    .thenReturn(AutoSymlinkRefreshService.RefreshOutcome.submitted("accepted"));
            when(links.strmFiles(Path.of("/strm/Show/Season 01"))).thenReturn(List.of());
            when(links.resolveOwnedMediaSourcePath(local)).thenReturn("/source/video.mkv");
            when(emby.requirePhysicalFolderId("5273", "/strm")).thenReturn("physical-root");
            discoveryJournal.organize("anime", "id", animePlan, 1, 0, 1, 42, 1, "hash", evidence);
            // Simulate the deployed aggregate refresh; it must not suppress the corrected physical operation.
            try {
                Row previous = row.get();
                ObjectNode persisted = (ObjectNode) json.readTree(previous.payload());
                persisted.put("animeLibraryDiscoverySent", true);
                persisted.remove("animePhysicalDiscoverySent");
                row.set(new Row(previous.taskType(), previous.taskId(), persisted.toString(), previous.phase(), previous.status(),
                        previous.version(), previous.ownerToken(), previous.nextCheck(), previous.attempt(), previous.lastError()));
            } catch (java.io.IOException invalid) { throw new AssertionError(invalid); }
            clearInvocations(emby); // Admission performs its existing identity conflict check.
        }

        void ready() { when(links.strmFiles(Path.of("/strm/Show/Season 01"))).thenReturn(List.of(local)); }
        boolean marked() throws Exception { return json.readTree(row.get().payload()).path("animePhysicalDiscoverySent").asBoolean(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void animeDiscoveryWaitsForReadableStrmAndSendsOnceEvenWhenResponseUnknown(boolean unknown) throws Exception {
        var f = new AnimeDiscoveryFixture();
        f.discoveryJournal.refreshAfterOrganization("anime", "id");
        assertThat(row.get().phase()).isEqualTo("VERIFY");
        assertThat(f.marked()).isFalse();
        verifyNoInteractions(f.emby);
        f.ready();
        doAnswer(call -> {
            assertThat(f.marked()).isTrue();
            assertThat(row.get().phase()).isEqualTo("VERIFY");
            if (unknown) throw new com.medianexus.orchestrator.integration.emby.EmbyClientException("unknown refresh response");
            return null;
        }).when(f.emby).refreshLibrary("physical-root");
        f.discoveryJournal.refreshAfterOrganization("anime", "id");
        assertThat(f.marked()).isTrue();
        f.discoveryJournal.refreshAfterOrganization("anime", "id");
        assertThat(f.marked()).isTrue();
        verifyNoInteractions(f.mountedVideos);
        verify(f.emby, times(1)).refreshLibrary("physical-root");
        verify(f.emby, never()).refreshLibrary("5273");
        verify(f.emby).requirePhysicalFolderId("5273", "/strm");
        assertThat(json.readTree(row.get().payload()).path("animeLibraryDiscoverySent").asBoolean()).isTrue();
        verify(f.emby, atLeastOnce()).requireOrganizationPathUnconflicted("5273", "/strm/Show/Season 01", 42, 1);
        verify(f.refresh, times(1)).submitOrganizationRefresh("ANIME", f.directory);
        verify(files, times(1)).resume(any(), anyMap(), any());
        assertThat(row.get().status()).isEqualTo("WAITING");
    }

    @Test void animeDiscoveryCheckpointFailureAuthorizesNoWrite() throws Exception {
        var f = new AnimeDiscoveryFixture();
        f.discoveryJournal.refreshAfterOrganization("anime", "id");
        f.ready();
        doAnswer(call -> {
            if (json.readTree(call.getArgument(1, String.class)).path("animePhysicalDiscoverySent").asBoolean())
                throw new IllegalStateException("database unavailable");
            Row previous = call.getArgument(0);
            row.set(new Row(previous.taskType(), previous.taskId(), call.getArgument(1), call.getArgument(2), call.getArgument(3),
                    previous.version() + 1, previous.ownerToken(), call.getArgument(4), call.getArgument(5), call.getArgument(6)));
            return 1;
        }).when(db).checkpoint(any(), anyString(), anyString(), anyString(), anyLong(), anyInt(), nullable(String.class));
        f.discoveryJournal.refreshAfterOrganization("anime", "id");
        assertThat(f.marked()).isFalse();
        verify(f.emby, never()).refreshLibrary(anyString());
    }

    @Test void animePhysicalResolutionFailureLeavesIntentUnsetAndIssuesNoRefresh() throws Exception {
        var f = new AnimeDiscoveryFixture();
        f.ready();
        when(f.emby.requirePhysicalFolderId("5273", "/strm"))
                .thenThrow(new com.medianexus.orchestrator.integration.emby.EmbyClientException("exact root absent"));
        f.discoveryJournal.refreshAfterOrganization("anime", "id");
        assertThat(f.marked()).isFalse();
        assertThat(json.readTree(row.get().payload()).path("animeLibraryDiscoverySent").asBoolean()).isTrue();
        verify(f.emby, never()).refreshLibrary(anyString());
    }

    @Test void oldPayloadDefaultsDiscoveryFalseAndMutatorsPreserveMarker() throws Exception {
        organize();
        ObjectNode old = (ObjectNode) json.readTree(row.get().payload());
        old.remove("animeLibraryDiscoverySent");
        old.remove("animePhysicalDiscoverySent");
        var payload = json.treeToValue(old, OrganizationRecoveryJournal.Payload.class);
        assertThat(payload.animeLibraryDiscoverySent()).isFalse();
        assertThat(payload.animePhysicalDiscoverySent()).isFalse();
        var marked = payload.withAnimePhysicalDiscoverySent().withAnimeLibraryDiscoverySent().withRefreshSent(true).withIdentityRepair(null).observing();
        assertThat(marked.animePhysicalDiscoverySent()).isTrue();
        assertThat(marked.animeLibraryDiscoverySent()).isTrue();
        assertThat(json.readValue(json.writeValueAsString(marked), OrganizationRecoveryJournal.Payload.class)
                .animeLibraryDiscoverySent()).isTrue();
        assertThat(json.readValue(json.writeValueAsString(marked), OrganizationRecoveryJournal.Payload.class)
                .animePhysicalDiscoverySent()).isTrue();
        assertThat(new OrganizationRecoveryJournal.Payload(payload.snapshot(), payload.actions(), payload.hash(), payload.directory(),
                1, 0, 1, 42, 1, false, null).animeLibraryDiscoverySent()).isFalse();
        assertThat(new OrganizationRecoveryJournal.Payload(payload.snapshot(), payload.actions(), payload.hash(), payload.directory(),
                1, 0, 1, 42, 1, false, null, null).animeLibraryDiscoverySent()).isFalse();
        assertThat(new OrganizationRecoveryJournal.Payload(payload.snapshot(), payload.actions(), payload.hash(), payload.directory(),
                1, 0, 1, 42, 1, false, null, null, 123).animeLibraryDiscoverySent()).isFalse();
        var aggregateOnly = new OrganizationRecoveryJournal.Payload(payload.snapshot(), payload.actions(), payload.hash(), payload.directory(),
                1, 0, 1, 42, 1, false, null, null, 123, true);
        assertThat(aggregateOnly.animePhysicalDiscoverySent()).isFalse();
        assertThat(aggregateOnly.animeLibraryDiscoverySent()).isTrue();
    }


    /** Real configuration/alias preflight through the legacy client seam; only network I/O is mocked. */
    class SmartAnimeFixture implements AutoCloseable {
        final String uuid = "b3da792f-c45e-427c-852b-3c18b0cf627a";
        final SmartStrmClient client = mock(SmartStrmClient.class);
        final SmartStrmGeneration generation;
        final Path output;
        final Path alias;
        final AtomicReference<AutoSymlinkRefreshService.RefreshOutcome> outcome = new AtomicReference<>();

        SmartAnimeFixture() throws Exception {
            Path root = temporary.toRealPath();
            output = Files.createDirectory(root.resolve("Anime"));
            alias = Files.createDirectories(root.resolve("SmartStrm")).resolve(uuid);
            Files.createDirectory(alias); // Production failure: an ordinary directory instead of the required symlink.
            var properties = new SmartStrmProperties();
            properties.setPermittedOutputRoot(root.toString());
            properties.setOutputAliasRoot(alias.getParent().toString());
            properties.setCompletionTimeout(Duration.ofSeconds(2));
            properties.setPollInterval(Duration.ofHours(1));
            var outputs = new SmartStrmOutputs(properties);
            var accounts = new SmartStrmAccountClient(client, outputs, json);
            ObjectNode form = json.createObjectNode().put("media_dir", "/mount/Anime").put("symlink_dir", output.toString())
                    .put("symlink_mode", "strm").put("strm_mode", "local").put("symlink_creator", true)
                    .put("symlink_ext", ".mkv").put("symlink_size", "0");
            ObjectNode tasks = json.createObjectNode();
            tasks.putObject(uuid).put("running", false).set("config", accounts.taskConfiguration(uuid, form));
            when(client.tasks()).thenReturn(tasks);
            when(client.storages()).thenReturn(json.createArrayNode().add(accounts.storageConfiguration(uuid, form)));
            when(client.taskLog(uuid)).thenReturn("");
            when(client.isEnabled()).thenReturn(true);
            generation = new SmartStrmGeneration(client, accounts, outputs, properties, mock(EmbyClient.class));
            var legacyProperties = new AutoSymlinkProperties();
            legacyProperties.setTimeout(Duration.ofSeconds(1));
            var legacy = new AutoSymlinkClient(legacyProperties, json);
            ReflectionTestUtils.setField(legacy, "smartStrm", generation);
            var targets = mock(IngestTargetRegistry.class);
            when(targets.bindingForPath("ANIME", "/library")).thenReturn(Optional.of(
                    new IngestTargetRegistry.CategoryBinding("anime", "anime", "ANIME", "/library", uuid,
                            form.toString(), output.toString(), "anime-library")));
            var service = new AutoSymlinkRefreshService(legacyProperties, legacy, json, targets);
            ReflectionTestUtils.setField(service, "cloudDrive", mock(CloudDriveAccountClient.class));
            ReflectionTestUtils.setField(service, "cloudDriveProperties", new CloudDrive2Properties());
            when(acceptance.refresh("anime", "/library")).thenAnswer(call -> {
                assertThat(json.readTree(row.get().payload()).path("refreshSent").asBoolean()).isTrue();
                var result = service.submitOrganizationRefresh("ANIME", "/library");
                outcome.set(result);
                return result;
            });
            doThrow(new OrganizationVerificationException("STRM_PENDING", false)).when(acceptance).verify(eq("anime"), any());
            journal.organize("anime", "id", plan, 1, 0, 1, 1, 1, "hash", evidence);
        }

        void validAlias() throws Exception {
            Files.delete(alias);
            Files.createSymbolicLink(alias, output);
        }

        @Override public void close() { generation.close(); }
    }

    @Test void smartAnimeBadAliasPreflightIsSkippedAndClearsRefreshSent() throws Exception {
        try (var f = new SmartAnimeFixture()) {
            journal.refreshAfterOrganization("anime", "id");
            assertThat(f.outcome.get().status()).isEqualTo(AutoSymlinkRefreshService.Status.SKIPPED);
            assertThat(row.get().phase()).isEqualTo("REFRESH");
            assertThat(json.readTree(row.get().payload()).path("refreshSent").asBoolean()).isFalse();
            verify(f.client, never()).run(any(ObjectNode.class));
            assertThat(Files.isDirectory(f.alias)).isTrue();
            assertThat(Files.isSymbolicLink(f.alias)).isFalse();
            // A known-unsent preflight may be attempted after the configuration is repaired.
            f.validAlias();
            journal.refreshAfterOrganization("anime", "id");
            assertThat(f.outcome.get().status()).isEqualTo(AutoSymlinkRefreshService.Status.SUBMITTED);
            assertThat(row.get().phase()).isEqualTo("VERIFY");
            assertThat(json.readTree(row.get().payload()).path("refreshSent").asBoolean()).isTrue();
            verify(f.client, times(1)).run(any(ObjectNode.class));
        }
    }

    @Test void smartAnimeUnknownRunIsFailedAndNeverReplayed() throws Exception {
        try (var f = new SmartAnimeFixture()) {
            f.validAlias();
            doThrow(new AutoSymlinkClientException("unknown run response")).when(f.client).run(any(ObjectNode.class));
            journal.refreshAfterOrganization("anime", "id");
            assertThat(f.outcome.get().status()).isEqualTo(AutoSymlinkRefreshService.Status.FAILED);
            assertThat(row.get().phase()).isEqualTo("VERIFY");
            assertThat(json.readTree(row.get().payload()).path("refreshSent").asBoolean()).isTrue();
            journal.refreshAfterOrganization("anime", "id");
            verify(f.client, times(1)).run(any(ObjectNode.class));
            verify(acceptance, times(1)).refresh("anime", "/library");
        }
    }

    @Test void smartAnimeFailureAfterRunIsFailedAndNeverReplayed() throws Exception {
        try (var f = new SmartAnimeFixture()) {
            f.validAlias();
            f.generation.close(); // Scheduling completion fails after run returns successfully.
            journal.refreshAfterOrganization("anime", "id");
            assertThat(f.outcome.get().status()).isEqualTo(AutoSymlinkRefreshService.Status.FAILED);
            assertThat(row.get().phase()).isEqualTo("VERIFY");
            assertThat(json.readTree(row.get().payload()).path("refreshSent").asBoolean()).isTrue();
            journal.refreshAfterOrganization("anime", "id");
            verify(f.client, times(1)).run(any(ObjectNode.class));
            verify(acceptance, times(1)).refresh("anime", "/library");
        }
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

    @Test void retirementRequiresDrainAndBothRemoteQueuesQuietForLegacyCd2() throws Exception {
        existingJournal("movie", "CD2", "REFRESH", Map.of());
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

    @Test void onlyParkedReadOnlyInspectionCanTransferOnExplicitRecheck() {
        var manual = mock(ManualOrganization.class);
        org.springframework.test.util.ReflectionTestUtils.setField(journal, "manual", manual);
        var pending = new Row("series", "id", "snapshot", "MANUAL", "WAITING", 5,
                "other-namespace:1:previous", Long.MAX_VALUE, 0, null);
        row.set(pending);
        var state = new ManualOrganization.State();
        state.phase = "REVIEW";
        state.step = ManualOrganization.Step.INSPECT;
        state.decision = new ManualIngestPlanner.Decision(plan, List.of(), "PASS");
        when(manual.read(pending)).thenReturn(state);
        when(manual.status(pending)).thenReturn(new OrganizationRecoveryJournal.ManualStatus(state.decision,
                "REVIEW", "暂存待核查", List.of("RECHECK"), 5, List.of(), Map.of(), null));
        state.actions.put("publish", ActionState.SENT);
        assertThat(journal.manualStatus("series","id").actions()).isEmpty();
        state.actions.clear();
        state.step = ManualOrganization.Step.PUBLISH;
        assertThat(journal.manualStatus("series","id").actions()).isEmpty();
        state.step = ManualOrganization.Step.INSPECT;
        assertThat(journal.manualStatus("series","id").actions()).containsExactly("RECHECK");
        verify(db, never()).claim(any(), anyString());
        doThrow(new com.medianexus.orchestrator.integration.clouddrive.CloudDrive2ClientException("busy"))
                .doNothing().when(files).requireRecoveryWritersQuiet();
        assertThatThrownBy(() -> journal.decide("series","id","RECHECK",5)).hasMessageContaining("未接管");
        verify(db, never()).claim(any(), anyString());
        when(db.claim(eq(pending),anyString())).thenAnswer(call -> {
            row.set(new Row("series","id","snapshot","MANUAL","WAITING",6,call.getArgument(1),Long.MAX_VALUE,0,null));
            return 1;
        });
        journal.decide("series","id","RECHECK",5);
        verify(manual).decide(row.get(),"RECHECK",6);
        assertThatThrownBy(() -> journal.decide("series","id","RECHECK",5)).isInstanceOf(IllegalStateException.class);
        verify(db).claim(eq(pending),anyString());
    }
}
