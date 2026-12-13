package com.medianexus.orchestrator.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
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
    private final ManualOrganization manual = new ManualOrganization(mapper, json, tx, paths, client, scheduler,
            planner, cd2, replacement, mock(IngestExceptionNotifier.class), mock(IngestTaskEvents.class), delivery, acceptance);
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
        when(mapper.insertManual(eq("movie"), eq("task"), anyString(), anyString())).thenAnswer(call -> {
            row = new Row("movie", "task", call.getArgument(2), "MANUAL", "RUNNING", 0, call.getArgument(3), 0, 0, null);
            return 1;
        });
        when(mapper.get("movie", "task")).thenAnswer(call -> row);
        when(mapper.checkpoint(any(), anyString(), eq("MANUAL"), anyString(), anyLong(), eq(0), isNull())).thenAnswer(call -> {
            assertThat((Row) call.getArgument(0)).isEqualTo(row);
            String payload = call.getArgument(1);
            if (json.readTree(payload).path("phase").asText().equals(failPhase)) {
                failPhase = null;
                return 0;
            }
            row = new Row("movie", "task", payload, "MANUAL", call.getArgument(3), row.version() + 1,
                    row.ownerToken(), call.getArgument(4), 0, null);
            return 1;
        });
        when(mapper.manualStage(eq("movie"), eq("task"), anyString(), anyString(), any())).thenReturn(1);
        doAnswer(call -> {
            call.<Consumer<TransactionStatus>>getArgument(0).accept(mock(TransactionStatus.class));
            return null;
        }).when(tx).executeWithoutResult(any());
        when(cd2.readStaging(temp)).thenReturn(List.of(new OpenListFileInfo("film.mkv", 123L, false, temp)));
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

    @Test void failedGateCheckpointsCannotAuthorizeIdentityOrReplacement() {
        failPhase = "IDENTITY_CONFIRM";
        start("CONFIRM");
        assertThat(manual.status(row).actions()).containsExactly("RECHECK");
        continueWith("RECHECK");
        assertThat(manual.status(row).phase()).isEqualTo("IDENTITY_CONFIRM");
        verifyNoInteractions(replacement);
        when(replacement.inspect("MOVIE", 42, null, plan)).thenReturn(new ManualReplacement.Existing(
                "old", target, "/backup", "proof", Map.of(), List.of(), List.of()));
        failPhase = "REPLACE_CONFIRM";
        continueWith("CONFIRM_IDENTITY");
        continueWith("RECHECK");
        assertThat(manual.status(row).phase()).isEqualTo("REPLACE_CONFIRM");
        verify(replacement, never()).backup(any(), any(), any());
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
        verify(scheduler).enqueueOrganizationRecovery(eq("movie:task"), eq("task"), eq(target), eq("hash"), work.capture());
        work.getValue().run();
        verify(cd2).readStaging(temp);
        verify(cd2).resume(any(), anyMap(), any());
        verify(delivery).enqueue(any(), any(), any(), any());
        verify(acceptance).recordCompletion(eq("movie"), eq("task"), any());
        assertThat(row.status()).isEqualTo("COMPLETE");
    }

    @Test void lostDeliveryReceiptChecksManifestAndWaitsForExplicitResume() {
        var snapshot = new Snapshot(plan, "proof", Map.of(), List.of(), "CD2_STAGED", Map.of(), "account");
        when(cd2.capture(plan)).thenReturn(snapshot);
        doThrow(new IllegalStateException("receipt lost")).doNothing().when(delivery).enqueue(any(), any(), any(), any());
        start("PASS");
        when(delivery.status("manual_movie", "task")).thenReturn("FAILED");
        continueWith("RECHECK");
        assertThat(manual.status(row).actions()).containsExactly("RESUME");
        verify(delivery, never()).resumeSaved(any(), any());
        when(delivery.status("manual_movie", "task")).thenReturn("FAILED", "COMPLETE");
        continueWith("RESUME");
        verify(delivery).resumeSaved("manual_movie", "task");
        verify(cd2).resume(eq(snapshot), anyMap(), any());
        verify(acceptance).recordCompletion(eq("movie"), eq("task"), any());
        assertThat(row.status()).isEqualTo("COMPLETE");
    }
}
