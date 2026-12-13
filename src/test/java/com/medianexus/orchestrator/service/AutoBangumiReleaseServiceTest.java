package com.medianexus.orchestrator.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.medianexus.orchestrator.config.AutoBangumiBridgeConfig;
import com.medianexus.orchestrator.config.AutoBangumiReceiptInitializer;
import com.medianexus.orchestrator.config.OpenListProperties;
import com.medianexus.orchestrator.mapper.*;
import com.medianexus.orchestrator.model.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.web.server.ResponseStatusException;

class AutoBangumiReleaseServiceTest {
    private final AutoBangumiBindingRegistry bindings = mock(AutoBangumiBindingRegistry.class);
    private final AutoBangumiReceiptInitializer schema = mock(AutoBangumiReceiptInitializer.class);
    private final AutoBangumiReceiptMapper receipts = mock(AutoBangumiReceiptMapper.class);
    private final AnimeMagnetIngestTaskMapper tasks = mock(AnimeMagnetIngestTaskMapper.class);
    private final UserMapper users = mock(UserMapper.class);
    private final AnimeMagnetIngestTaskService ingest = mock(AnimeMagnetIngestTaskService.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final AnimeEpisodeRenameService episodes = new AnimeEpisodeRenameService(new OpenListProperties());
    private final AutoBangumiReleaseService service = new AutoBangumiReleaseService(bindings, schema, receipts,
            tasks, users, ingest, transactions, episodes);
    private final String hash = "0123456789012345678901234567890123456789";
    private AutoBangumiReleaseService.Request request(int episode, String title) {
        return new AutoBangumiReleaseService.Request("oracle-ab", "109", "magnet:?xt=urn:btih:" + hash, title, episode);
    }
    @BeforeEach void ready() { when(schema.isAccepting()).thenReturn(true); }
    @Test void unknownReceiptIs404AndStartupIs503() {
        assertThatThrownBy(() -> service.get("missing")).isInstanceOfSatisfying(ResponseStatusException.class,
                error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));
        when(schema.isAccepting()).thenReturn(false);
        assertThatThrownBy(() -> service.accept(request(2, "Show - 02"))).isInstanceOfSatisfying(ResponseStatusException.class,
                error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
        verifyNoInteractions(bindings, ingest);
    }
    @Test void rejectsMismatchDecimalBatchAndSpecialBeforeReservation() {
        for (String title : new String[]{"Show - 03", "Show - 02.5", "Show - 02.1", "Show - 01-02", "Show SP - 02", "Show - 02 E03"})
            assertThatThrownBy(() -> service.accept(request(2, title))).isInstanceOf(ResponseStatusException.class);
        verifyNoInteractions(receipts, bindings, ingest, transactions);
    }
    @Test void acceptsInOneTransactionAndSchedulesOnlyAfterCommit() {
        var binding = new AutoBangumiBridgeConfig.Binding("oracle-ab", "109", "Show", "Original", 42, 1, -1, 7L);
        when(bindings.resolve("oracle-ab", "109")).thenReturn(binding);
        User user = new User(); user.setId(7L); user.setRole("ADMIN"); when(users.selectById(7L)).thenReturn(user);
        TransactionStatus status = mock(TransactionStatus.class); when(transactions.getTransaction(any())).thenReturn(status);
        when(ingest.persistEpisodeTask(anyString(), eq(user), eq(binding), anyString(), eq(hash), anyString()))
                .thenAnswer(call -> { var task = new AnimeMagnetIngestTask(); task.setId(call.getArgument(0)); task.setStatus("PENDING"); return task; });
        var result = service.accept(request(2, "[Group] Show - 02 [1080p]"));
        assertThat(result.disposition()).isEqualTo("ACCEPTED");
        var order = inOrder(receipts, ingest, transactions);
        order.verify(transactions).getTransaction(any());
        order.verify(receipts).insert(argThat(receipt -> receipt.rawEpisode() == 2 && receipt.expectedEpisode() == 1 && receipt.episodeOffset() == -1));
        order.verify(ingest).persistEpisodeTask(eq(result.taskId()), eq(user), eq(binding), anyString(), eq(hash), anyString());
        order.verify(transactions).commit(status);
        order.verify(ingest).scheduleEpisodeTask(result.taskId());
    }
    @Test void duplicateInterruptedTaskNeverResubmitsAndConflictingEpisodeNeverReplaces() {
        when(bindings.resolve("oracle-ab", "109")).thenReturn(new AutoBangumiBridgeConfig.Binding("oracle-ab", "109", "Show", "Show", 42, 1, 0, 7L));
        when(receipts.find(anyString())).thenAnswer(call -> new AutoBangumiReceiptMapper.Receipt(call.getArgument(0), "oracle-ab", "109", hash, 2, 0, 2, 42, 1));
        when(tasks.selectById(anyString())).thenAnswer(call -> { var task = new AnimeMagnetIngestTask(); task.setId(call.getArgument(0)); task.setStatus("INTERRUPTED"); return task; });
        assertThat(service.accept(request(2, "Show - 02")).disposition()).isEqualTo("DUPLICATE");
        assertThatThrownBy(() -> service.accept(request(3, "Show - 03"))).hasMessageContaining("another episode");
        verifyNoInteractions(ingest, transactions, users);
    }
    @Test void episodeReservationConflictRollsBackAndDoesNotSchedule() {
        var binding = new AutoBangumiBridgeConfig.Binding("oracle-ab", "109", "Show", "Show", 42, 1, 0, 7L);
        when(bindings.resolve(anyString(), anyString())).thenReturn(binding);
        User user = new User(); user.setId(7L); user.setRole("ADMIN"); when(users.selectById(7L)).thenReturn(user);
        var status = mock(TransactionStatus.class); when(transactions.getTransaction(any())).thenReturn(status);
        when(receipts.insert(any())).thenThrow(new org.springframework.dao.DuplicateKeyException("reserved"));
        assertThatThrownBy(() -> service.accept(request(2, "Show - 02"))).hasMessageContaining("already reserved");
        verify(transactions).rollback(status); verifyNoInteractions(ingest);
    }
    @Test void canonicalizesHexAndBase32BtihAndRejectsMultipleXt() {
        assertThat(AutoBangumiReleaseService.normalizeHash("magnet:?xt=urn:btih:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA")).isEqualTo("0".repeat(40));
        assertThat(AutoBangumiReleaseService.normalizeHash("magnet:?xt=urn:btih:" + "AB".repeat(20))).isEqualTo("ab".repeat(20));
        assertThatThrownBy(() -> AutoBangumiReleaseService.normalizeHash("magnet:?xt=urn:btih:" + hash + "&xt=urn:btih:" + hash)).isInstanceOf(ResponseStatusException.class);
    }
    @Test void backfillRetainsActualGroupAndBatchInsideReceiptTransaction() {
        var binding = new AutoBangumiBridgeConfig.Binding("oracle-ab", "109", "Show", "Show", 42, 1, 0, 7L);
        when(bindings.resolve("oracle-ab", "109")).thenReturn(binding);
        User user = new User(); user.setId(7L); user.setRole("ADMIN"); when(users.selectById(7L)).thenReturn(user);
        var status = mock(TransactionStatus.class); when(transactions.getTransaction(any())).thenReturn(status);
        when(ingest.persistEpisodeTask(anyString(), eq(user), eq(binding), anyString(), eq(hash), anyString()))
                .thenAnswer(call -> { var task = new AnimeMagnetIngestTask(); task.setId(call.getArgument(0)); task.setStatus("PENDING"); return task; });
        when(receipts.markBackfill(anyString(),anyString(),anyString())).thenReturn(1);
        var result = service.acceptBackfill(request(2, "[Group] Show - 02 [1080p]"), binding, "Group", "batch");
        var order = inOrder(receipts, transactions, ingest);
        order.verify(receipts).insert(any());
        order.verify(receipts).markBackfill(result.taskId(), "Group", "batch");
        order.verify(transactions).commit(status);
        order.verify(ingest).scheduleEpisodeTask(result.taskId());
        when(bindings.resolve(anyString(),anyString())).thenReturn(
                new AutoBangumiBridgeConfig.Binding("oracle-ab","109","Show","Show",42,2,0,7L));
        assertThatThrownBy(() -> service.acceptBackfill(request(2,"Show - 02"),binding,"Group","batch"))
                .isInstanceOf(ResponseStatusException.class);
        verify(receipts, times(1)).insert(any());
    }
    @Test void backfillOnlyResumesTheOriginalAttemptAndNeverReplacesAReceipt() {
        assertThat(service.existingEpisode(42,1,2)).isNull();
        when(receipts.episodeTask(42,1,2)).thenReturn("original");
        var original = new AnimeMagnetIngestTask();
        original.setId("original"); original.setStatus("SUCCEEDED");
        when(receipts.attempts("original")).thenReturn(java.util.List.of(original));
        assertThat(service.existingEpisode(42,1,2).disposition()).isEqualTo("VERIFY");
        original.setStatus("DOWNLOADING");
        assertThat(service.existingEpisode(42,1,2).disposition()).isEqualTo("SKIPPED");
        original.setStatus("INTERRUPTED");
        when(receipts.attempts("original")).thenReturn(java.util.List.of(original, original));
        assertThat(service.existingEpisode(42,1,2).disposition()).isEqualTo("VERIFY");
        verifyNoInteractions(ingest);
        when(receipts.attempts("original")).thenReturn(java.util.List.of(original));
        when(ingest.resumeQueuedEpisode("original")).thenReturn("original");
        assertThat(service.existingEpisode(42,1,2).disposition()).isEqualTo("RESUMED");
        verify(ingest).resumeQueuedEpisode("original");
        original.setOpenlistTaskId("remote");
        when(ingest.recoverEpisodeOrganization("original")).thenReturn(new OrganizationRecoveryJournal.RecoveryStatus(
                "anime","original","organization_recovery","QUEUED",0,0,null));
        assertThat(service.existingEpisode(42,1,2).disposition()).isEqualTo("RESUMED");
        verify(ingest).recoverEpisodeOrganization("original");
        verifyNoMoreInteractions(ingest);
        verify(receipts, never()).insert(any());
    }
}
