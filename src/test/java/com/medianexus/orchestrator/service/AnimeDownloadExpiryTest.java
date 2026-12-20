package com.medianexus.orchestrator.service;

import static org.mockito.Mockito.*;

import com.medianexus.orchestrator.integration.pikpak.PikPakPatClient;
import com.medianexus.orchestrator.mapper.AnimeMagnetIngestTaskMapper;
import com.medianexus.orchestrator.mapper.AutoBangumiReceiptMapper;
import com.medianexus.orchestrator.model.AnimeMagnetIngestTask;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class AnimeDownloadExpiryTest {
    private final AnimeMagnetIngestTaskMapper tasks = mock(AnimeMagnetIngestTaskMapper.class);
    private final AutoBangumiReceiptMapper receipts = mock(AutoBangumiReceiptMapper.class);
    private final PikPakPatClient pat = mock(PikPakPatClient.class);
    private final SeasonDelivery delivery = mock(SeasonDelivery.class);
    private final OfflineIngestScheduler scheduler = mock(OfflineIngestScheduler.class);
    private final AnimeDownloadExpiry expiry = new AnimeDownloadExpiry(tasks, receipts, pat, delivery, scheduler);
    private final AnimeMagnetIngestTask task = new AnimeMagnetIngestTask();
    private final long interval = TimeUnit.MINUTES.toNanos(30);
    private final SeasonDelivery.Stock absent = new SeasonDelivery.Stock("now", null, null, List.of());

    @BeforeEach void originalTask() {
        task.setId(UUID.randomUUID().toString());
        task.setTmdbId(100);
        task.setSeasonNumber(2);
        task.setTitle("Title");
        task.setSavePath("/show");
        task.setTempPath("/show/autobangumi-" + task.getId());
        task.setOpenlistTaskId("pat:media:id");
        task.setMagnetHash("a".repeat(40));
        when(tasks.expiredEpisodes()).thenReturn(List.of(task));
        when(tasks.confirmExpiredEpisode(task)).thenReturn(1);
        when(receipts.find(task.getId())).thenReturn(new AutoBangumiReceiptMapper.Receipt(
                task.getId(), "oracle-ab", "40", task.getMagnetHash(), 11, 0, 11, 100, 2));
        when(pat.missingEpisodeDirectory(task.getOpenlistTaskId(), task.getTempPath())).thenReturn("folder");
        when(delivery.checkDirectory(any(), eq("/show"))).thenReturn(absent);
    }

    @Test void requiresSeparateChecksAndPersistsBeforeRelease() {
        expiry.reconcile(0);
        expiry.reconcile(1);
        verify(tasks, never()).confirmExpiredEpisode(any());
        expiry.reconcile(interval);
        var order = inOrder(tasks, scheduler);
        order.verify(tasks).confirmExpiredEpisode(task);
        order.verify(scheduler).completeRestartClaim("anime:" + task.getId(), task.getMagnetHash());
    }

    @Test void interruptedEvidenceOrOccupiedLibraryRestartsTheWindow() {
        when(delivery.checkDirectory(any(), anyString())).thenReturn(absent,
                new SeasonDelivery.Stock("now", null, null, List.of(
                        new SeasonDelivery.Episode(11, true, false, false, false, "缺少播放入口"))), absent);
        expiry.reconcile(0);
        expiry.reconcile(interval);
        expiry.reconcile(2 * interval);
        when(pat.missingEpisodeDirectory(any(), any())).thenReturn(null, "folder", "changed");
        expiry.reconcile(3 * interval);
        expiry.reconcile(4 * interval);
        expiry.reconcile(5 * interval);
        verify(tasks, never()).confirmExpiredEpisode(any());
        verifyNoInteractions(scheduler);
    }

    @Test void doesNotReleaseAfterChangedCheckpointOrMismatchedReceipt() {
        when(tasks.confirmExpiredEpisode(task)).thenReturn(0);
        expiry.reconcile(0);
        expiry.reconcile(interval);
        task.setMagnetHash("b".repeat(40));
        expiry.reconcile(2 * interval);
        expiry.reconcile(3 * interval);
        verify(tasks, times(1)).confirmExpiredEpisode(task);
        verifyNoInteractions(scheduler);
    }
}
