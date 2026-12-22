package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.medianexus.orchestrator.integration.autobangumi.AutoBangumiClient;
import com.medianexus.orchestrator.integration.tmdb.TmdbClient;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/** Performs conservative, read-verified anime subscription maintenance away from request threads. */
@Service
public class AnimeSubscriptionMaintenance implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(AnimeSubscriptionMaintenance.class);
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private final AutoBangumiClient ab;
    private final AutoBangumiBindingRegistry bindings;
    private final AnimeFollowRuleState states;
    private final AnimeSeasonInventory inventory;
    private final TmdbClient tmdb;
    private final AnimeRuleReview review;
    private final AnimeDownloadExpiry expiry;
    private final AnimeFollowBackfill backfill;
    private final SeasonDelivery delivery;
    private final AnimeFollowRssChanges changes;
    private final AnimeFollowService follow;
    private final AnimeBroadcastDates dates;
    private final AtomicBoolean running = new AtomicBoolean();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(new MaintenanceThreadFactory());

    public AnimeSubscriptionMaintenance(AutoBangumiClient ab, AutoBangumiBindingRegistry bindings,
            AnimeFollowRuleState states, AnimeSeasonInventory inventory, TmdbClient tmdb,
            AnimeRuleReview review, AnimeDownloadExpiry expiry, AnimeFollowBackfill backfill, SeasonDelivery delivery,
            AnimeFollowRssChanges changes, AnimeFollowService follow, AnimeBroadcastDates dates) {
        this.dates=dates;
        this.changes=changes;
        this.follow=follow;
        this.ab = ab;
        this.bindings = bindings;
        this.states = states;
        this.inventory = inventory;
        this.tmdb = tmdb;
        this.review = review;
        this.expiry = expiry;
        this.backfill = backfill;
        this.delivery = delivery;
    }

    @Scheduled(initialDelayString = "${medianexus.auto-bangumi.maintenance-initial}", fixedDelayString = "${medianexus.auto-bangumi.maintenance-interval}")
    public void schedule() {
        if (running.compareAndSet(false,true)) worker.execute(() -> {
            try { reconcile(); }
            catch (RuntimeException unavailable) { log.warn("动漫巡检数据不可用，等待下轮复核"); }
            finally { running.set(false); }
        });
    }

    void reconcile() {
        try { expiry.reconcile(); }
        catch (RuntimeException failure) { log.warn("动漫下载失效任务巡检失败，继续处理订阅"); }
        try { review.recover(); }
        catch (RuntimeException failure) { log.warn("动漫规则异常复核失败，继续处理订阅"); }
        JsonNode rules;
        try { rules = ab.rules(); }
        catch (RuntimeException failure) { log.warn("动漫订阅规则读取失败"); return; }
        if (rules == null || !rules.isArray()) return;
        Set<Integer> paused=changes.automaticPauses();
        JsonNode feeds=ab.read("rss");
        if (!feeds.isArray()) return;
        for (JsonNode rule : rules) {
            if (Thread.currentThread().isInterrupted()) return;
            try { inspect(rule,rules,feeds,paused); }
            catch (RuntimeException failure) {
                log.warn("动漫订阅维护跳过规则 {} ({})", rule.path("id").asText("?"), failure.getClass().getSimpleName());
            }
        }
    }

    private void inspect(JsonNode rule,JsonNode rules,JsonNode feeds,Set<Integer> paused) {
        int ruleId=rule.path("id").asInt();
        if (ruleId<=0 || !"episode".equals(rule.path("episode_type").asText("episode"))) return;
        boolean archived=rule.path("archived").asBoolean(true);
        if (archived!=rule.path("deleted").asBoolean(true)) return;
        var pending=changes.pending(ruleId);
        if (pending!=null) {
            if (pending.payload().path("automatic").asBoolean()) states.recoverPause(pending);
            return;
        }
        if (archived && !paused.contains(ruleId)) return;
        var intent=bindings.registered(ruleId,rule);
        if (intent==null) return;
        int matches=0;
        for (var feed:feeds) if (intent.rssUrl().equals(feed.path("url").asText())) {
            if (!feed.path("enabled").asBoolean() || feed.path("aggregate").asBoolean()) return;
            matches++;
        }
        if (matches!=1 || follow.enabledConflict(rules,intent,ruleId)!=null) return;
        if (review.inspect(ruleId,intent,rule) || rule.path("needs_review").asBoolean(true)) return;
        int season = intent.season(), tmdbId = intent.tmdbId();
        if (season <= 0 || tmdbId <= 0) return;
        JsonNode series = tmdb.getTvDetails(tmdbId, "zh-CN");
        boolean combined=AnimeRuleReview.combinedCatalog(series,season);
        JsonNode details=combined ? null : tmdb.getTvSeasonDetails(tmdbId,season,"zh-CN");
        var base=combined ? review.migratedSchedule(ruleId,intent,series)
                : AnimeSeasonSchedule.from(details,series,season,LocalDate.now(ZONE));
        if (base==null) return;
        var schedule=combined ? base : dates.supplement(intent.originalTitle(),season,details,series,LocalDate.now(ZONE));
        if (series.path("id").asInt()!=tmdbId || !intent.originalTitle().equals(series.path("original_name").asText())
                || schedule.onBreak() || !schedule.fullCatalog() || archived && !schedule.ended()) return;
        var stock = inventory.check(tmdbId, season);
        List<Integer> episodes = stock.episodes();
        if (!"VERIFIED".equals(stock.status()) || episodes == null) return;
        var target = new SeasonDelivery.Target(tmdbId, season, "ANIME", intent.title(), intent.originalTitle());
        // Inventory is the Emby layer. SeasonDelivery additionally verifies cloud, STRM pointer and index.
        var delivered = delivery.check(target);
        if (delivered.blocked() != null || delivered.episodes() == null) return;
        for (int episode : schedule.expectedEpisodes()) {
            if (episodes.contains(episode) && delivered.episodes().stream().noneMatch(item ->
                    item.number() == episode && item.cloud() && item.pointer() && item.indexed())) return;
        }
        List<Integer> wanted = schedule.airedEpisodes().stream()
                .filter(episode -> !episodes.contains(episode)).toList();
        if (!wanted.isEmpty()) {
            var binding=archived ? bindings.resolvePaused(ruleId) : bindings.resolve("oracle-ab",String.valueOf(ruleId));
            if (binding.tmdbId()!=tmdbId || binding.season()!=season || binding.userId()!=intent.owner()
                    || binding.episodeOffset()!=intent.episodeOffset()) return;
            var result=backfill.automatic(new AnimeFollowBackfill.Maintenance(binding,archived,base,schedule,combined),Set.copyOf(wanted));
            log.info("动漫补集巡检 rule={} checked={} submitted={}",ruleId,result.results().size(),
                    result.results().stream().filter(r -> "SUBMITTED".equals(r.status())).count());
            return;
        }
        if (archived || !base.ended() || !base.airedEpisodes().equals(base.expectedEpisodes()) || !schedule.ended() || !schedule.airedEpisodes().equals(schedule.expectedEpisodes())
                || !episodes.containsAll(schedule.expectedEpisodes())) return;
        log.info("动漫完结暂停 rule={} status={}",ruleId,states.automaticPause(ruleId,intent,rule).status());
    }

    @Override public void close() { worker.shutdownNow(); }

    private static final class MaintenanceThreadFactory implements ThreadFactory {
        private final AtomicInteger sequence = new AtomicInteger();
        @Override public Thread newThread(Runnable task) {
            Thread thread = new Thread(task, "anime-subscription-maintenance-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        }
    }
}
