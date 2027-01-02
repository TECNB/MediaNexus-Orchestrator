package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.common.exception.*;
import com.medianexus.orchestrator.dto.bgm.BgmWishlistContract.Identity;
import com.medianexus.orchestrator.dto.resources.request.*;
import com.medianexus.orchestrator.dto.resources.response.*;
import com.medianexus.orchestrator.integration.tmdb.TmdbClient;
import com.medianexus.orchestrator.mapper.TvFollowMapper;
import com.medianexus.orchestrator.mapper.TvFollowMapper.Row;
import com.medianexus.orchestrator.mapper.UserMapper;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.annotation.PreDestroy;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
public class TvFollow {
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final Pattern SUBS = Pattern.compile("中英双字|中英字幕|中字|中文字幕|简繁|简中|繁中|双语字幕");
    private final TvFollowMapper rows;
    private final UserMapper users;
    private final ObjectMapper json;
    private final TmdbClient tmdb;
    private final SeasonDelivery delivery;
    private final ReleaseCandidateComparison search;
    private final ProwlarrReleaseIngestService ingest;
    private final BgmWishlistTaskGateway tasks;
    private final BgmWishlistSessionLocks locks;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final AtomicBoolean running = new AtomicBoolean();

    TvFollow(TvFollowMapper rows, UserMapper users, ObjectMapper json, TmdbClient tmdb,
             SeasonDelivery delivery, ReleaseCandidateComparison search, ProwlarrReleaseIngestService ingest,
             BgmWishlistTaskGateway tasks, BgmWishlistSessionLocks locks) {
        this.rows=rows; this.users=users; this.json=json; this.tmdb=tmdb; this.delivery=delivery;
        this.search=search; this.ingest=ingest; this.tasks=tasks; this.locks=locks;
    }

    @Schema(description="单季追更，日期为 TMDB 目录日期，检查时间为 Unix 毫秒")
    public record View(int tmdb, int season, String title, int total, List<Integer> aired, List<Integer> collected,
                       @Schema(nullable=true, description="没有已公布的下集日期时为空") String nextAir,
                       long checked, @Schema(nullable=true,description="已收齐或已停止时为空") Long nextCheck,
                       String message, @Schema(nullable=true,description="未关联入库任务时为空") String taskId) {}
    private record Season(SeasonDelivery.Target target,int total,List<Integer> aired,String nextAir) {}
    record Pick(ProwlarrReleaseItemResponse item, Map<String,Integer> files) {}

    private Season season(int id,int number) {
        var series = tmdb.getTvDetails(id,"zh-CN");
        var season = tmdb.getTvSeasonDetails(id,number,"zh-CN");
        var title = series.path("name").asText("");
        var original = series.path("original_name").asText(title);
        var clock = Clock.system(ZONE);
        var progress = CatalogSeasonProgress.inspect(series,season,new Identity("SERIES",id,number,title,original,null),clock);
        if (title.isBlank() || progress.totalEpisodes()==null || "CONFLICT".equals(progress.seasonStatus()))
            throw new BusinessException(ErrorCode.BAD_REQUEST,"无法确认目标季度和播出计划",HttpStatus.BAD_REQUEST);
        List<Integer> aired = new ArrayList<>();
        LocalDate next = null;
        for (var ep : season.path("episodes")) {
            if (!ep.path("air_date").isTextual()) continue;
            LocalDate day = LocalDate.parse(ep.path("air_date").asText());
            if (day.isBefore(LocalDate.now(clock))) aired.add(ep.path("episode_number").asInt());
            else if (next==null || day.isBefore(next)) next=day;
        }
        Collections.sort(aired);
        return new Season(new SeasonDelivery.Target(id,number,"TV",title,original),progress.totalEpisodes(),
                aired,next==null ? null : next.toString());
    }

    static Pick choose(List<ProwlarrReleaseItemResponse> items, Set<Integer> missing,int total) {
        Pick best=null;
        for (var item:items) {
            var e=item.evidence();
            if (e==null || e.camera() || e.preview() || e.inventory()==null || e.inventory().identityConflict()
                    || e.inventory().confirmSeason() || !Objects.equals(e.inventory().expected(),total)
                    || !("RECOMMENDABLE".equals(e.status()) || "NEEDS_PROCESSING".equals(e.status()))
                    || item.downloadRef()==null || item.title()==null || ReleaseVersion.isPreview(item.title())
                    || ReleaseVersion.isCamera(item.title())
                    || item.indexerId()!=null && (item.seeders()==null || item.seeders()<=0)) continue;
            Map<String,Integer> files=new LinkedHashMap<>();
            boolean valid=true;
            for (var f:e.inventory().files()) {
                if ("UNKNOWN".equals(f.kind()) || "VIDEO".equals(f.kind()) && f.episode()==null) { valid=false; break; }
                if (!"VIDEO".equals(f.kind()) || f.episode()==null || !missing.contains(f.episode())) continue;
                String name=f.path().toLowerCase(Locale.ROOT);
                if (f.key()==null || f.key().isBlank() || files.containsValue(f.episode()) || files.containsKey(f.key())
                        || ReleaseVersion.isPreview(name) || !name.contains("1080p") || !SUBS.matcher(name+" "+item.title()).find()) {
                    valid=false; break;
                }
                files.put(f.key(),f.episode());
            }
            if (valid && !files.isEmpty() && (best==null || files.size()>best.files().size())) best=new Pick(item,files);
        }
        return best;
    }

    private View decode(Row row) {
        try { return json.readValue(row.snapshot(),View.class); }
        catch (JsonProcessingException invalid) { throw new IllegalStateException(invalid); }
    }
    private Row encode(View view,long owner) {
        try { return new Row(view.tmdb(),view.season(),owner,json.writeValueAsString(view),view.nextCheck()); }
        catch (JsonProcessingException invalid) { throw new IllegalStateException(invalid); }
    }
    private volatile boolean ready;
    private synchronized void init() {
        if (!ready) { rows.ensureTable(); ready=true; }
    }
    public List<View> list() {
        init();
        return rows.all().stream().map(this::decode).toList();
    }
    private String key(int id,int n) { return "tv-follow:"+id+":"+n; }
    private BusinessException busy() { return new BusinessException(ErrorCode.CONFLICT,"正在检查该季，请稍后再试",HttpStatus.CONFLICT); }
    public View add(int id,int n,long owner) {
        init();
        return locks.withLock(key(id,n),this::busy,()->{
            for (View v:list()) if (v.tmdb()==id && v.season()==n) return v;
            var s=season(id,n);
            var v=inspect(s,owner,null,false);
            rows.add(encode(v,owner));
            return v;
        });
    }
    public void remove(int id,int n) {
        init();
        locks.withLock(key(id,n),this::busy,()->{rows.remove(id,n);return true;});
    }

    static long nextCheck(ZonedDateTime now) {
        for (int hour:new int[]{12,18,22}) {
            var next=now.toLocalDate().atTime(hour,0).atZone(ZONE);
            if (next.isAfter(now)) return next.toInstant().toEpochMilli();
        }
        return now.toLocalDate().plusDays(1).atTime(12,0).atZone(ZONE).toInstant().toEpochMilli();
    }

    private View inspect(Season s,long owner,String taskId,boolean submit) {
        var t=s.target();
        var stock=delivery.check(t);
        var collected=stock.episodes().stream().filter(SeasonDelivery.Episode::indexed).map(SeasonDelivery.Episode::number).toList();
        var missing=new TreeSet<>(s.aired());
        missing.removeAll(collected);
        long now=System.currentTimeMillis();
        Long next=nextCheck(ZonedDateTime.now(ZONE));
        String message;
        var target=new BgmWishlistTaskGateway.Target("SERIES",t.tmdb(),t.season(),t.title(),t.original(),null);
        var active=tasks.activeTask(target);
        if (active!=null) {
            message="正在入库"; taskId="SERIES".equals(active.taskType()) ? active.taskId() : null; next=now+300000;
        } else if (stock.blocked()!=null || stock.owner()!=null) {
            message="库存待核实，稍后复查"; next=now+600000;
        } else if (stock.episodes().stream().anyMatch(e->!e.indexed())) {
            message="部分集交付未完成，等待复核"; next=now+600000;
        } else if (missing.isEmpty()) {
            message="已追平，等待更新";
            if (s.aired().size()==s.total()) { message="本季已收齐"; next=null; }
        } else if (!submit) {
            message="等待搜索缺集"; next=now;
        } else {
            var user=users.selectById(owner);
            if (user==null || !"ADMIN".equalsIgnoreCase(user.getRole())) throw new IllegalStateException("owner");
            var result=search.followSeason(new SeriesReleaseSearchRequest(null,t.tmdb(),null,t.title(),t.original(),t.season(),"1080p"),owner);
            var pick=choose(result.items(),missing,s.total());
            if (pick==null) {
                message=result.comparison()!=null && !"COMPLETE".equals(result.comparison().status())
                        ? "搜索未完整，稍后重查" : "等待 1080p 中文字幕资源";
            } else {
                var x=pick.item();
                var request=new SeriesReleaseOpenListIngestRequest(t.title(),t.original(),t.season(),"SERIES",
                        x.title(),x.indexer(),x.size(),x.indexerId(),x.downloadRef(),x.resolutionTags(),x.dynamicRangeTags(),
                        t.tmdb(),false,null,new SeriesReleaseOpenListIngestRequest.Selection(pick.files(),false,false),null);
                taskId=locks.withLock("bgm-target:SERIES:"+t.tmdb()+":"+t.season(),this::busy,()->{
                    if (tasks.activeTask(target)!=null) throw busy();
                    var latestOwner=users.selectById(owner);
                    if (latestOwner==null || !"ADMIN".equalsIgnoreCase(latestOwner.getRole())) throw busy();
                    return ingest.followEpisodes(request,latestOwner).id();
                });
                message="已提交补集，等待收录"; next=System.currentTimeMillis()+300000;
            }
        }
        return new View(t.tmdb(),t.season(),t.title(),s.total(),s.aired(),collected,s.nextAir(),now,next,message,taskId);
    }

    @Scheduled(fixedDelay=60000,initialDelay=15000)
    public void tick() {
        if (!running.compareAndSet(false,true)) return;
        worker.execute(()->{
            try {
                init();
                for (Row row:rows.all()) {
                    if (row.nextCheck()==null || row.nextCheck()>System.currentTimeMillis()) continue;
                    try {
                        locks.withLock(key(row.tmdb(),row.season()),this::busy,()->{
                            if (rows.all().contains(row)) refresh(row);
                            return true;
                        });
                    } catch (RuntimeException error) {
                        LoggerFactory.getLogger(TvFollow.class).warn("追更等待重查 tmdb={} season={} type={}",row.tmdb(),row.season(),error.getClass().getSimpleName());
                    }
                }
            } finally { running.set(false); }
        });
    }

    void refresh(Row row) {
        View old=decode(row);
        View updated;
        try { updated=inspect(season(row.tmdb(),row.season()),row.ownerId(),old.taskId(),true); }
        catch (RuntimeException error) {
            LoggerFactory.getLogger(TvFollow.class).warn("追更检查失败 tmdb={} season={} type={}",row.tmdb(),row.season(),error.getClass().getSimpleName());
            updated=new View(old.tmdb(),old.season(),old.title(),old.total(),old.aired(),old.collected(),old.nextAir(),
                    old.checked(),nextCheck(ZonedDateTime.now(ZONE)),"检查失败，保留上次进度，稍后重试",old.taskId());
        }
        rows.save(encode(updated,row.ownerId()));
    }
    @PreDestroy public void close() { worker.shutdownNow(); }
}
