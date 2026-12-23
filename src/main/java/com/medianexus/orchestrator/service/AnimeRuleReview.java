package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.config.AutoBangumiBridgeConfig.Binding;
import com.medianexus.orchestrator.integration.autobangumi.AutoBangumiClient;
import com.medianexus.orchestrator.integration.bangumi.BangumiClient;
import com.medianexus.orchestrator.integration.tmdb.TmdbClient;
import com.medianexus.orchestrator.service.AutoBangumiBindingRegistry.Intent;
import com.medianexus.orchestrator.service.AnimeFollowRssChanges.Change;
import java.time.*;
import java.util.*;
import java.util.stream.IntStream;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** 对已有绑定做可回读的复核。暂停规则只接受管理员单次请求，不改变启停状态。 */
@Service
public class AnimeRuleReview {
    private final AnimeFollowService follow;
    private final AutoBangumiBindingRegistry bindings;
    private final AnimeFollowRssChanges changes;
    private final AutoBangumiClient ab;
    private final TmdbClient tmdb;
    private final BangumiClient bgm;
    private final AnimeSeasonInventory inventory;
    private final SeasonDelivery delivery;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final AuthService auth;
    private final AutoBangumiReleaseService releases;
    private final AnimeBackfillBatches batches;

    AnimeRuleReview(AnimeFollowService follow, AutoBangumiBindingRegistry bindings, AnimeFollowRssChanges changes,
            AutoBangumiClient ab, TmdbClient tmdb, BangumiClient bgm, AnimeSeasonInventory inventory,
            SeasonDelivery delivery, JdbcTemplate jdbc, ObjectMapper json, AuthService auth,
            AutoBangumiReleaseService releases, AnimeBackfillBatches batches) {
        this.follow=follow; this.bindings=bindings; this.changes=changes; this.ab=ab; this.tmdb=tmdb;
        this.bgm=bgm; this.inventory=inventory; this.delivery=delivery; this.jdbc=jdbc; this.json=json;
        this.auth=auth; this.releases=releases; this.batches=batches;
    }

    boolean inspect(int id, Intent intent, JsonNode rule) {
        if (rule.path("deleted").asBoolean(true) || rule.path("archived").asBoolean(true)) return false;
        if (intent.season()==1 && intent.episodeOffset()==0 && !rule.path("needs_review").asBoolean()) return false;
        return !"UNCHANGED".equals(review(id,intent,rule));
    }

    public String reviewOnce(int id) {
        long owner=auth.requireAdminUser().getId();
        var rule=bindings.inspectRule(id);
        var intent=bindings.registered(id,rule);
        if (intent==null || intent.owner()!=owner) return "OWNER_CONFLICT";
        return review(id,intent,rule);
    }

    private String review(int id, Intent i, JsonNode rule) {
        if (!bindings.matches(i,rule) || i.owner()<=0 || i.seasonOffset()!=0 || i.groupName().isBlank()
                || changes.pending(id)!=null) return "UNVERIFIED";
        JsonNode series=tmdb.getTvDetails(i.tmdbId(),"zh-CN");
        if (series.path("id").asInt()!=i.tmdbId() || !i.originalTitle().equals(series.path("original_name").asText()))
            return "IDENTITY_CONFLICT";
        boolean warning=rule.path("needs_review").asBoolean();
        int prior=AnimeFollowService.priorEpisodes(series,i.season());
        if (combinedCatalog(series,i.season())) {
            if (!warning && i.episodeOffset()<0 && historyConfirmsOffset(id,i)) return "UNCHANGED";
            if (warning && i.season()==2 && seasonWarning(rule,2,rule.path("suggested_episode_offset").asInt()))
                prior=rule.path("suggested_episode_offset").asInt();
        }
        if (!warning && i.episodeOffset()!=0 && prior>0 && i.episodeOffset()==-prior
                && historyConfirmsOffset(id,i)) return "UNCHANGED";
        if (!warning && i.episodeOffset()==0 && prior==0) return "UNCHANGED";
        if (warning && !seasonWarning(rule,i.season(),prior)) return "REVIEW_REQUIRED";
        var evidence=follow.episodeEvidence(rule);
        if (evidence.size()<3) return warning || i.episodeOffset()!=0 && i.episodeOffset()!=-prior
                ? "INSUFFICIENT_FEED" : "UNCHANGED";
        if (!warning && i.episodeOffset()==0 && evidence.containsKey(1)) return "UNCHANGED";
        var stock=inventory.check(i.tmdbId(),i.season());
        if (!"VERIFIED".equals(stock.status())) return "UNKNOWN_STOCK";
        var target=new SeasonDelivery.Target(i.tmdbId(),i.season(),"ANIME",i.title(),i.originalTitle());
        var paths=delivery.check(target);
        if (paths.blocked()!=null || paths.episodes().stream().anyMatch(e -> !e.cloud() || !e.pointer() || !e.indexed())
                || !stock.episodes().equals(paths.episodes().stream().map(SeasonDelivery.Episode::number).sorted().toList()))
            return "STOCK_CONFLICT";
        if (follow.enabledConflict(ab.rules(),i,id)!=null) return "DUPLICATE_SEASON";
        if (warning) return continuity(id,i,rule,evidence,stock.episodes(),target,series);
        var schedule=AnimeSeasonSchedule.from(tmdb.getTvSeasonDetails(i.tmdbId(),i.season(),"zh-CN"),series,i.season(),today());
        var offset=inferOffset(schedule,evidence,prior);
        int previousCount=prior;
        if (offset==null) return i.episodeOffset()==0 && evidence.keySet().stream().allMatch(schedule.expectedEpisodes()::contains)
                || i.episodeOffset()==-prior && prior>0 && evidence.keySet().stream().allMatch(e -> schedule.expectedEpisodes().contains(e-previousCount))
                ? "UNCHANGED" : "AMBIGUOUS_OFFSET";
        if (offset==i.episodeOffset()) return "UNCHANGED";
        // An existing file without an original receipt cannot prove its raw episode.
        if (!historyMatches(id,i,offset,stock.episodes())) return "HISTORY_CONFLICT";
        return change(id,i,rule,offset) ? "CORRECTED" : "PENDING";
    }

    static boolean seasonWarning(JsonNode rule,int season,int prior) {
        return season>1 && prior>0 && rule.path("episode_offset").asInt()==0
                && rule.path("suggested_season_offset").asInt()==-1
                && rule.path("suggested_episode_offset").asInt()==prior
                && rule.path("needs_review_reason").asText().equals("RSS显示S"+season+"，但TMDB只有"+(season-1)
                    +"季（检测到第"+season+"部分从第"+(prior+1)+"集开始，建议集数偏移+"+prior+"）");
    }

    static Integer inferOffset(AnimeSeasonSchedule schedule,Map<Integer,LocalDate> rows,int prior) {
        if (!schedule.fullCatalog() || rows.size()<3) return null;
        List<Integer> valid=new ArrayList<>();
        for (int offset : prior>0 ? List.of(0,-prior) : List.of(0)) {
            if (!rows.containsKey(1-offset)) continue;
            if (rows.entrySet().stream().allMatch(r -> {
                String date=schedule.dates().get(r.getKey()+offset);
                if (date==null || r.getValue()==null) return false;
                var air=LocalDate.parse(date);
                return !r.getValue().isBefore(air) && !r.getValue().isAfter(air.plusDays(6));
            })) valid.add(offset);
        }
        return valid.size()==1 ? valid.get(0) : null;
    }

    static boolean combinedCatalog(JsonNode series,int season) {
        if (season<=1 || !series.path("seasons").isArray()) return false;
        int count=0;
        for (var entry:series.path("seasons")) {
            int number=entry.path("season_number").asInt(-1);
            if (number==0) continue;
            if (number!=1 || entry.path("episode_count").asInt()<1) return false;
            count++;
        }
        return count==1;
    }

    AnimeSeasonSchedule migratedSchedule(int id,Intent i,JsonNode series) {
        if (!combinedCatalog(series,i.season()) || i.episodeOffset()>=0 || !historyConfirmsOffset(id,i)) return null;
        int length=0;
        for (var row:ab.read("plugins/medianexus-bridge/legacy")) {
            if (row.path("rule_id").asInt()!=id) continue;
            if (length!=0 || row.path("tmdb_id").asInt()!=i.tmdbId()
                    || row.path("season").asInt()!=i.season()) return null;
            length=row.path("total_episodes").asInt();
        }
        if (length<1 || length>500) return null;
        var combined=AnimeSeasonSchedule.from(tmdb.getTvSeasonDetails(i.tmdbId(),1,"zh-CN"),series,1,today());
        return project(combined,-i.episodeOffset(),length,today());
    }

    static AnimeSeasonSchedule project(AnimeSeasonSchedule combined,int offset,int length,LocalDate today) {
        if (offset<1 || length<1 || !combined.fullCatalog() || combined.onBreak()
                || (long)offset+length>combined.expectedEpisodes().size()) return null;
        var expected=IntStream.rangeClosed(1,length).boxed().toList();
        var dates=new HashMap<Integer,String>();
        for (int n:expected) {
            String date=combined.dates().get(n+offset);
            if (date==null) return null;
            dates.put(n,date);
        }
        var aired=expected.stream().filter(n -> LocalDate.parse(dates.get(n)).isBefore(today)).toList();
        var upcoming=expected.stream().filter(n -> !aired.contains(n)).toList();
        return new AnimeSeasonSchedule(expected,aired,upcoming,Map.copyOf(dates),null,false,true,false);
    }

    static AnimeSeasonSchedule projectFromCombined(AnimeSeasonSchedule combined,int offset,Integer knownLength,LocalDate today) {
        if (combined==null || offset<1 || combined.expectedEpisodes().isEmpty()) return null;
        int maxSeasonEpisode=knownLength!=null && knownLength>0
                ? knownLength
                : combined.expectedEpisodes().stream().mapToInt(Integer::intValue).max().orElse(0)-offset;
        if (maxSeasonEpisode<1) return null;
        List<Integer> expected=new ArrayList<>();
        List<Integer> aired=new ArrayList<>();
        List<Integer> upcoming=new ArrayList<>();
        Map<Integer,String> dates=new LinkedHashMap<>();
        LocalDate nextAir=null;
        for (int n=1; n<=maxSeasonEpisode; n++) {
            int combinedNumber=n+offset;
            if (!combined.expectedEpisodes().contains(combinedNumber)) continue;
            expected.add(n);
            String date=combined.dates().get(combinedNumber);
            if (date!=null) {
                dates.put(n,date);
                LocalDate air=LocalDate.parse(date);
                if (air.isBefore(today)) {
                    aired.add(n);
                } else {
                    upcoming.add(n);
                    if (nextAir==null || air.isBefore(nextAir)) nextAir=air;
                }
            }
        }
        if (expected.isEmpty()) return null;
        boolean fullCatalog=knownLength!=null && knownLength>0
                ? expected.size()==knownLength
                : combined.fullCatalog();
        boolean ended=combined.ended() && upcoming.isEmpty() && !aired.isEmpty()
                && (knownLength==null || knownLength<=0 || aired.size()==knownLength);
        return new AnimeSeasonSchedule(List.copyOf(expected),List.copyOf(aired),List.copyOf(upcoming),
                Map.copyOf(dates),nextAir,ended,fullCatalog,combined.onBreak());
    }

    private boolean historyConfirmsOffset(int id,Intent i) {
        Integer count=jdbc.queryForObject("""
            SELECT COUNT(*) FROM autobangumi_release_receipts r JOIN anime_magnet_ingest_tasks t ON r.task_id=t.id
            WHERE r.rule_id=? AND r.tmdb_id=? AND r.season_number=? AND r.instance_id='oracle-ab'
              AND r.episode_offset=? AND r.raw_episode+r.episode_offset=r.expected_episode AND t.status='SUCCEEDED'
            """,Integer.class,String.valueOf(id),i.tmdbId(),i.season(),i.episodeOffset());
        return count!=null && count>=2;
    }

    private boolean historyMatches(int id,Intent i,int offset,List<Integer> stock) {
        var rows=jdbc.query("""
            SELECT r.raw_episode,r.expected_episode,t.status,r.rule_id,t.release_title
            FROM autobangumi_release_receipts r LEFT JOIN anime_magnet_ingest_tasks t ON t.id=r.task_id
            WHERE r.instance_id='oracle-ab' AND r.tmdb_id=? AND r.season_number=? ORDER BY r.expected_episode
            """,(rs,n)-> rs.getInt(1)+offset==rs.getInt(2) && "SUCCEEDED".equals(rs.getString(3))
                && String.valueOf(id).equals(rs.getString(4)) && rs.getString(5)!=null
                && rs.getString(5).contains("["+i.groupName()+"]") ? rs.getInt(2) : -1,i.tmdbId(),i.season());
        return rows.equals(stock);
    }

    private static LocalDate today() { return LocalDate.now(ZoneId.of("Asia/Shanghai")); }

    private String continuity(int id,Intent i,JsonNode rule,Map<Integer,LocalDate> feed,List<Integer> stock,
            SeasonDelivery.Target target,JsonNode series) {
        int next=stock.size()+1;
        if (next<5 || !stock.equals(IntStream.range(1,next).boxed().toList())
                || !historyMatches(id,i,0,stock) || !feed.keySet().containsAll(stock)
                || !feed.containsKey(next) || feed.get(next)==null || feed.get(next).isAfter(today()))
            return "INCOMPLETE_CONTINUITY";
        if (combinedCatalog(series,i.season())) {
            var full=AnimeSeasonSchedule.from(tmdb.getTvSeasonDetails(i.tmdbId(),1,"zh-CN"),series,1,today());
            var local=project(full,rule.path("suggested_episode_offset").asInt(),next,today());
            if (local==null || !local.airedEpisodes().contains(next) || !corroborated(local,feed)) return "CATALOG_CONFLICT";
        }
        for (var season:series.path("seasons")) {
            if (season.path("season_number").asInt()!=i.season()) continue;
            if (season.path("episode_count").asInt()<next) return "CATALOG_CONFLICT";
            var schedule=AnimeSeasonSchedule.from(tmdb.getTvSeasonDetails(i.tmdbId(),i.season(),"zh-CN"),series,i.season(),today());
            if (!schedule.airedEpisodes().contains(next)) return "AIR_DATE_UNVERIFIED";
        }
        // Bangumi sometimes has only the original production. An explicit season match must not contradict the feed.
        var titles=bgm.searchAnime(i.originalTitle());
        int matches=0;
        for (var title:titles) {
            String name=title.path("name").asText("").replaceAll("[\\s　]","");
            String original=i.originalTitle().replaceAll("[\\s　]","");
            if (!name.equals(original+"第"+i.season()+"期") && !name.equals(original+"第"+i.season()+"季")) continue;
            int total=title.path("eps").asInt();
            if (++matches>1 || total>0 && total<next) return "BANGUMI_CONFLICT";
        }
        var row=nextRelease(id,i,next);
        if (row==null || releases.existingEpisode(i.tmdbId(),i.season(),next)!=null
                || !batches.otherTasks(i.tmdbId(),i.season(),List.of(next)).isEmpty()) return "NO_VERIFIED_RELEASE";
        if (!change(id,i,rule,0)) return "PENDING";
        boolean paused=rule.path("archived").asBoolean();
        Binding binding=paused ? bindings.resolvePaused(id) : bindings.resolve("oracle-ab",String.valueOf(id));
        var fresh=inventory.check(i.tmdbId(),i.season());
        if (!"VERIFIED".equals(fresh.status()) || !stock.equals(fresh.episodes())
                || delivery.check(target).reason(next)!=null || !row.equals(nextRelease(id,i,next))
                || !batches.otherTasks(i.tmdbId(),i.season(),List.of(next)).isEmpty()
                || !bindings.matches(i,bindings.inspectRule(id))) return "REVIEWED_ONLY";
        var request=new AutoBangumiReleaseService.Request("oracle-ab",String.valueOf(id),
                "magnet:?xt=urn:btih:"+row.path("btih").asText(),row.path("title").asText(),next);
        String operation=UUID.randomUUID().toString();
        var result=paused ? releases.pausedBackfill(request,binding,i.groupName(),operation,null)
                : releases.acceptBackfill(request,binding,i.groupName(),operation);
        return result.disposition();
    }

    static boolean corroborated(AnimeSeasonSchedule local,Map<Integer,LocalDate> feed) {
        int timely=0, advance=0;
        for (int n:local.airedEpisodes()) {
            var date=feed.get(n);
            if (date==null) continue;
            long days=date.toEpochDay()-LocalDate.parse(local.dates().get(n)).toEpochDay();
            if (days< -8) return false;
            if (days>=-1 && days<=6) timely++;
            if (days>=-8 && days<=-6) advance++;
        }
        // Only explicit season tags and an uninterrupted receipt chain reach this check.
        // Streaming can precede TV by one week. Require a consistent majority, never infer an offset from it.
        return timely>=3 && advance==0 || advance>=4 && advance*3>=local.airedEpisodes().size()*2;
    }

    private JsonNode nextRelease(int id,Intent i,int next) {
        var payload=ab.read("plugins/medianexus-bridge/rules/"+id+"/backfill?episodes="+next+"&allow_other=false");
        var rows=payload.path("choices");
        if (payload.path("rule_id").asInt()!=id || payload.path("season").asInt()!=i.season()
                || payload.path("episode_offset").asInt(-1)!=0 || rows.size()!=1) return null;
        var row=rows.path(0);
        String title=row.path("title").asText("");
        return "FOUND".equals(row.path("status").asText()) && "CURRENT".equals(row.path("source").asText())
                && row.path("episode").asInt()==next && i.groupName().equals(row.path("group").asText())
                && row.path("btih").asText().matches("[0-9a-f]{40}") && releases.matchesEpisode(title,next,0)
                && title.contains(String.format(Locale.ROOT,"S%02dE%02d",i.season(),next))
                && (title.contains(i.title()) || title.contains(i.originalTitle())) ? row : null;
    }

    private boolean change(int id,Intent old,JsonNode rule,int offset) {
        var updated=new Intent(old.origin(),old.rssUrl(),old.rawTitle(),old.groupName(),old.season(),old.sourceSeason(),
                old.rawSeason(),old.seasonOffset(),offset,old.downloaderId(),old.title(),old.originalTitle(),old.tmdbId(),old.owner());
        String operation=UUID.randomUUID().toString();
        var body=json.createObjectNode().put("operation_id",operation).put("reviewed_offset",offset);
        var expected=body.putObject("expected");
        expected.set("rule",rule);
        for (var feed:ab.read("rss")) if (old.rssUrl().equals(feed.path("url").asText())) {
            if (expected.has("rss")) return false;
            expected.set("rss",feed);
        }
        if (!expected.has("rss")) return false;
        var change=new Change(operation,id,old.owner(),body,old,updated,"SENDING");
        synchronized (follow) {
            if (!rule.equals(bindings.inspectRule(id)) || !old.equals(bindings.intentForRule(rule,old.owner()))) return false;
            changes.beginState(change,follow.seasonKey(old));
            try { return finish(change,ab.applyMappingReview(id,body)); }
            catch (AutoBangumiClient.ApiFailure error) {
                var receipt=ab.rssOperation(operation);
                if (receipt!=null) return finish(change,receipt);
                if ("AutoBangumi HTTP_409".equals(error.getMessage())) changes.cancelled(operation);
                return false;
            }
        }
    }

    void recover() {
        for (var id:jdbc.queryForList("""
            SELECT operation_id FROM anime_follow_rss_changes WHERE status='SENDING'
            AND JSON_EXTRACT(payload,'$.reviewed_offset') IS NOT NULL
            """,String.class)) {
            synchronized (follow) {
                var change=changes.get(id);
                if ("SENDING".equals(change.status())) finish(change,ab.rssOperation(id));
            }
        }
    }

    private boolean finish(Change change,JsonNode receipt) {
        if (receipt==null || !change.operationId().equals(receipt.path("operation_id").asText())
                || change.ruleId()!=receipt.path("rule_id").asInt() || !"APPLIED".equals(receipt.path("status").asText())
                || !change.payload().path("expected").path("rss").equals(receipt.path("rss"))) return false;
        var rule=bindings.inspectRule(change.ruleId());
        var before=change.payload().path("expected").path("rule");
        if (!bindings.matches(change.newIntent(),rule) || rule.path("needs_review").asBoolean(true)
                || !before.path("deleted").equals(rule.path("deleted")) || !before.path("archived").equals(rule.path("archived"))) return false;
        bindings.finishRssChange(change);
        changes.confirmed(change.operationId());
        return true;
    }
}
