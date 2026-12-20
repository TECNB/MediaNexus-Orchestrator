package com.medianexus.orchestrator.service;

import com.medianexus.orchestrator.integration.pikpak.PikPakPatClient;
import com.medianexus.orchestrator.mapper.AnimeMagnetIngestTaskMapper;
import com.medianexus.orchestrator.mapper.AutoBangumiReceiptMapper;
import com.medianexus.orchestrator.model.AnimeMagnetIngestTask;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** 只在定时巡检中结清超时的单集。重启、异常或证据变化后重新计时，保留原文件和失败历史。 */
@Component
final class AnimeDownloadExpiry {
    private static final Logger log = LoggerFactory.getLogger(AnimeDownloadExpiry.class);
    private final AnimeMagnetIngestTaskMapper tasks;
    private final AutoBangumiReceiptMapper receipts;
    private final PikPakPatClient pat;
    private final SeasonDelivery delivery;
    private final OfflineIngestScheduler scheduler;
    private final Map<String, Observation> observations = new HashMap<>();

    AnimeDownloadExpiry(AnimeMagnetIngestTaskMapper tasks, AutoBangumiReceiptMapper receipts, PikPakPatClient pat,
                        SeasonDelivery delivery, OfflineIngestScheduler scheduler) {
        this.tasks = tasks;
        this.receipts = receipts;
        this.pat = pat;
        this.delivery = delivery;
        this.scheduler = scheduler;
    }

    private record Evidence(AutoBangumiReceiptMapper.Receipt receipt, String upstream, String directory, String path) {}
    private record Observation(Evidence evidence, long at) {}

    void reconcile() {
        reconcile(System.nanoTime());
    }

    synchronized void reconcile(long now) {
        var previous = new HashMap<>(observations);
        observations.clear();
        for (var task : tasks.expiredEpisodes()) {
            try {
                Evidence current = observe(task);
                if (current == null) continue;
                var first = previous.get(task.getId());
                if (first == null || !current.equals(first.evidence())
                        || now - first.at() > Duration.ofHours(2).toNanos()) {
                    observations.put(task.getId(), new Observation(current, now));
                } else if (now - first.at() < Duration.ofMinutes(10).toNanos()) {
                    observations.put(task.getId(), first);
                } else if (tasks.confirmExpiredEpisode(task) == 1) {
                    scheduler.completeRestartClaim("anime:" + task.getId(), task.getMagnetHash());
                    log.info("已结清失效的动漫单集下载 task={}", task.getId());
                }
            } catch (RuntimeException unavailable) {
                log.warn("动漫单集下载状态未获核实，保留原认领 task={}", task.getId());
            }
        }
    }

    private Evidence observe(AnimeMagnetIngestTask task) {
        var receipt = receipts.find(task.getId());
        if (receipt == null || !"oracle-ab".equals(receipt.instanceId()) || !task.getId().equals(receipt.taskId())
                || !receipt.btih().equalsIgnoreCase(task.getMagnetHash()) || receipt.tmdbId() != task.getTmdbId()
                || receipt.seasonNumber() != task.getSeasonNumber() || receipt.expectedEpisode() <= 0
                || (long) receipt.rawEpisode() + receipt.episodeOffset() != receipt.expectedEpisode()
                || !(task.getSavePath() + "/autobangumi-" + UUID.fromString(task.getId())).equals(task.getTempPath()))
            return null;
        String directory = pat.missingEpisodeDirectory(task.getOpenlistTaskId(), task.getTempPath());
        if (directory == null) return null;
        var target = new SeasonDelivery.Target(receipt.tmdbId(), receipt.seasonNumber(), "ANIME", task.getTitle(), task.getName());
        var stock = delivery.checkDirectory(target, task.getSavePath());
        if (stock.reason(receipt.expectedEpisode()) != null) return null;
        return new Evidence(receipt, task.getOpenlistTaskId(), directory, task.getTempPath());
    }
}
