package com.medianexus.orchestrator.service;

import com.medianexus.orchestrator.config.CloudDrive2Properties;
import com.medianexus.orchestrator.integration.clouddrive.ForumMover;
import com.medianexus.orchestrator.integration.emby.EmbyClient;
import com.medianexus.orchestrator.integration.openlist.Ed2kFileLink;
import com.medianexus.orchestrator.integration.pikpak.PikPakPatClient;
import com.medianexus.orchestrator.integration.pikpak.PikPakPatClient.FileEntry;
import com.medianexus.orchestrator.integration.smartstrm.SmartStrmGeneration;
import com.medianexus.orchestrator.service.settings.targets.IngestTargetRegistry;
import org.springframework.stereotype.Component;

import java.nio.file.*;
import java.util.*;

@Component
class ForumDelivery {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AdultPlaybackMount adultPlayback;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ForumTaskLedger taskLedger;

    static final String ROOT="/Media/Adult/Other/色花堂/";
    static final String TEMP="/MediaNexus-Forum95/";
    private final ForumStore store;
    private final ForumSizeIndex index;
    private final ForumReader reader;
    private final PikPakPatClient pat;
    private final ForumMover mover;
    private final CloudDrive2Properties cloud;
    private final IngestTargetRegistry targets;
    private final SmartStrmGeneration smart;
    private final LocalStrmDeletion pointers;
    private final EmbyClient emby;
    private final SehuatangMetadata metadata;
    private final AdultArtworkQueue artwork;
    ForumDelivery(ForumStore store, ForumSizeIndex index, ForumReader reader, PikPakPatClient pat, ForumMover mover,
                  CloudDrive2Properties cloud, IngestTargetRegistry targets, SmartStrmGeneration smart,
                  LocalStrmDeletion pointers, EmbyClient emby, SehuatangMetadata metadata,AdultArtworkQueue artwork){
        this.store=store;this.index=index;this.reader=reader;this.pat=pat;this.mover=mover;this.cloud=cloud;
        this.targets=targets;this.smart=smart;this.pointers=pointers;this.emby=emby;
        this.metadata=metadata;this.artwork=artwork;
    }

    record Job(long tid, String batch, boolean manual, String title,String day,double rating,String badge,Plan plan){}
    static class Plan {
        public List<Source> sources=new ArrayList<>();
        public List<Video> videos=new ArrayList<>();
        public String directory,title,stage="",sourceTicket;
        public int polls, cd2Errors;
        public boolean registered,published,notified;
        public Set<String> ids=new LinkedHashSet<>();
    }
    static class Source {
        public String key,name,task,extract;
        public long bytes;
        public boolean finished;
        public List<Long> sizes=new ArrayList<>();
    }
    record Video(String path,String id,long bytes,String gcid,String name){}
    static boolean video(String name){
        return name.matches("(?is).+\\.(mp4|mov|mkv|m4v|avi|ts|m2ts|wmv|webm|flv|mpg|mpeg)");
    }
    static String clean(String title){
        return ForumTitle.clean(title);
    }
    private String remote(String path){return cloud.getIngestPathPrefix()+path;}
    private String mounted(String path){return cloud.getMediaSourcePathPrefix()+path;}
    private String pointer(String path){
        return cloud.getStrmPathPrefix()+"/Adult/Sehuatang/"+path.substring(ROOT.length()).replaceFirst("\\.[^.]+$",".strm");
    }
    private void save(Job j,String state,String reason,int delay){
        store.db.update("UPDATE forum_jobs SET state=?,stage=?,detail=?,payload=?,due=TIMESTAMPADD(SECOND,?,NOW()) WHERE tid=?",
                state,j.plan.stage,reason,store.write(j.plan),delay,j.tid);
        if (taskLedger != null) {
            try {
                taskLedger.sync(j.tid, j.batch, j.manual, j.day, j.title, state, j.plan.stage, reason, j.plan);
            } catch (RuntimeException failure) {
                org.slf4j.LoggerFactory.getLogger(getClass()).warn("色花堂任务同步任务中心失败 tid={}", j.tid, failure);
            }
        }
    }
    private void stage(Job j,String stage){
        if(!stage.equals(j.plan.stage)){j.plan.stage=stage;j.plan.polls=0;}
    }
    private void again(Job j,int delay){
        boolean art=!j.plan.ids.isEmpty();
        if(++j.plan.polls> (art?40:360))save(j,art?"ART_FAILED":"FAILED","等待超时，可核对后重试",0);
        else save(j,art?"ART":"WORK","",delay);
    }
    void tick(boolean art){
        var jobs=store.db.query("""
          SELECT j.tid,j.batch,j.is_manual AS `manual`,r.title,r.post_day,r.rating,r.badge,j.payload FROM forum_jobs j
          JOIN forum_ranks r ON j.batch=r.batch AND j.tid=r.tid
          WHERE j.due<=NOW() AND j.state IN ("""+(art?"'ART'":"'QUEUED','WORK'")+") ORDER BY j.due,r.position_no LIMIT 1",
          (r,i)->new Job(r.getLong(1),r.getString(2),r.getBoolean(3),r.getString(4),r.getString(5),r.getDouble(6),r.getString(7),
                  store.decode(r.getString(8),Plan.class)));
        if(jobs.isEmpty())return;
        var j=jobs.get(0);
        try {
            if(art)finish(j);
            else advance(j);
        }catch(ForumReader.AttachmentUnavailable e){
            stage(j,"读取 TXT 附件");
            save(j,"FAILED",e.getMessage(),0);
        }catch(ForumReader.SessionRequired e){
            store.db.update("UPDATE forum_settings SET paused=1 WHERE id=1");
            save(j,"QUEUED","等待论坛验证",0);
        }catch(Exception failure){
            // Discard partial in-memory changes when a database transaction has rolled back.
            String stage=j.plan.stage;
            Throwable cause=failure;
            while(cause.getCause()!=null && cause.getCause()!=cause)cause=cause.getCause();
            org.slf4j.LoggerFactory.getLogger(getClass()).warn("论坛交付阶段异常 stage={} type={} code={} line={}",stage,
                    cause.getClass().getSimpleName(),
                    cause instanceof io.grpc.StatusRuntimeException grpc ? grpc.getStatus().getCode() : "NONE",
                    Arrays.stream(cause.getStackTrace())
                    .filter(frame->frame.getClassName().startsWith(ForumDelivery.class.getPackageName()+".Forum"))
                    .map(StackTraceElement::getLineNumber).findFirst().orElse(-1));
            var persisted=store.decode(store.db.queryForObject("SELECT payload FROM forum_jobs WHERE tid=?",String.class,j.tid),Plan.class);
            j=new Job(j.tid,j.batch,j.manual,j.title,j.day,j.rating,j.badge,persisted);
            j.plan.stage=stage;
            j.plan.polls=0;
            String reason=failure instanceof java.util.concurrent.CompletionException && "跨库查重".equals(stage)
                    ? "媒体库索引读取失败，未完成查重，请稍后重试" : "阶段未通过，请核对后重试";
            save(j,art?"ART_FAILED":"FAILED",reason,0);
        }
    }
    private boolean claim(long tid,String key){
        store.db.update("INSERT IGNORE INTO forum_files(identity_key,tid) VALUES(?,?)",key,tid);
        return store.db.queryForObject("SELECT tid FROM forum_files WHERE identity_key=?",Long.class,key)==tid;
    }
    private Map<String,String> links(long tid){
        Map<String,String> raw=new LinkedHashMap<>();
        for(String link:reader.links(tid))Ed2kFileLink.parse(link).ifPresent(f->raw.putIfAbsent(f.downloadKey(),link));
        return raw;
    }
    private void advance(Job j) throws Exception {
        var p=j.plan;
        if(p.sources.isEmpty()){
            stage(j,"主楼资源识别");
            p.title=clean(j.title);
            Map<String,String> raw;
            if (p.sourceTicket == null) raw=links(j.tid);
            else {
                String link=store.takeSource(p.sourceTicket);
                if (link == null) {
                    store.db.update("""
                            UPDATE forum_jobs SET state='MANUAL',payload='{}',stage=?,detail='本机来源已失效，请重新补充'
                            WHERE tid=? AND batch=? AND state='QUEUED' AND is_manual=0
                            """,ForumDailyRecovery.WAITING,j.tid,j.batch);
                    return;
                }
                p.sourceTicket=null;
                raw=Map.of(Ed2kFileLink.parse(link).orElseThrow().downloadKey(),link);
            }
            if(raw.isEmpty()){save(j,"FAILED","主楼未找到有效 ED2K，不自动购买附件",0);return;}
            if(!j.manual && raw.size()>1){save(j,"MANUAL",ForumRanking.MULTI,0);return;}
            for(var link:raw.values()){
                var f=Ed2kFileLink.parse(link).orElseThrow();
                if(!video(f.filename()) && !f.filename().toLowerCase(Locale.ROOT).endsWith(".zip")){
                    if(!j.manual){save(j,"MANUAL","格式需人工核对",0);return;}
                    continue;
                }
                if(!j.manual && video(f.filename()) && !eligible(f.sizeBytes())){
                    save(j,"MANUAL","实际容量超出自动范围",0);return;
                }
                if(!claim(j.tid,f.downloadKey()))continue;
                var s=new Source();
                s.key=f.downloadKey();s.name=f.filename();s.bytes=f.sizeBytes();p.sources.add(s);
            }
            if(p.sources.isEmpty()){save(j,"SKIPPED","重复或没有支持的文件",0);return;}
            save(j,"WORK","",0);
            var first=p.sources.get(0);
            submit(j,first,raw.get(first.key));
            return;
        }
        for(Source s:p.sources)if(!s.finished){source(j,s);return;}
        if(!p.registered){register(j);return;}
        deliver(j);
    }
    private void submit(Job j,Source s,String url){
        String path=remote(TEMP+j.tid+"/"+s.key.substring(5));
        if(!pat.usesAdultAccount(path) || Ed2kFileLink.parse(url).orElseThrow().sizeBytes()!=s.bytes)
            throw new IllegalStateException();
        stage(j,"云端离线 "+(j.plan.sources.indexOf(s)+1)+"/"+j.plan.sources.size());
        s.task="?";
        save(j,"WORK","提交结果待核对",20);
        s.task=Objects.requireNonNull(pat.submit(path,url));
        again(j,5);
    }
    private void source(Job j,Source s){
        String dir=TEMP+j.tid+"/"+s.key.substring(5);
        String path=remote(dir);
        if(!pat.usesAdultAccount(path))throw new IllegalStateException();
        if(s.extract==null)stage(j,"云端离线 "+(j.plan.sources.indexOf(s)+1)+"/"+j.plan.sources.size());
        if(s.task==null){
            submit(j,s,links(j.tid).get(s.key));return;
        }
        if(!s.task.equals("?")){
            var task=pat.task(s.task);
            if(task!=null && Objects.equals(task.state(),7)){
                if(pat.directoryId(path)==null || pat.children(path).isEmpty()){
                    s.task=null;save(j,"FAILED","已确认离线失败，重试会重新提交",0);return;
                }
            }
            if(task!=null && Objects.equals(task.state(),1)){again(j,15);return;}
        }
        if(pat.directoryId(path)==null){again(j,15);return;}
        var matches=pat.children(path).stream().filter(f->!f.directory() && f.completed() && f.bytes()==s.bytes).toList();
        if(matches.isEmpty()){again(j,15);return;}
        if(matches.size()!=1)throw new IllegalStateException();
        var file=pat.fileById(path,matches.get(0).id());
        if(file==null || !file.name().equals(matches.get(0).name()))throw new IllegalStateException();
        var found=new ArrayList<Video>();
        if(video(file.name()))found.add(item(dir,file));
        else if(file.name().matches("(?i).+\\.zip")){
            String phase="云端解压 "+(j.plan.sources.indexOf(s)+1);
            if(s.extract==null){
                stage(j,"ZIP 清单");
                var entries=pat.archiveFiles(path,file);
                if(entries.stream().anyMatch(v->v.path("filename").asText().matches("(?i).+\\.(zip|rar|7z|001|z01|tar|gz)"))){
                    save(j,"SKIPPED","含嵌套或分卷压缩包",0);return;
                }
                var videos=entries.stream().filter(v->video(v.path("filename").asText())).toList();
                if(videos.isEmpty()){save(j,"SKIPPED","压缩包没有视频",0);return;}
                if(!j.manual && (videos.size()>1 || entries.stream().anyMatch(v->v.path("filename").asText().matches("(?i).+\\.(jpe?g|png|webp|gif)")))){
                    save(j,"MANUAL","压缩包含多视频或图片",0);return;
                }
                s.sizes=videos.stream().map(v->v.path("filesize").asLong()).sorted().toList();
                if(s.sizes.get(0)<=0)throw new IllegalStateException();
                if(!j.manual && !eligible(s.sizes.get(0))){save(j,"MANUAL","实际容量超出自动范围",0);return;}
                stage(j,phase);s.extract="?";save(j,"WORK","解压结果待核对",20);
                s.extract=pat.extractVideos(path,file,videos);
                again(j,8);return;
            }
            j.plan.stage=phase;
            if(!s.extract.equals("?")){
                String progress=pat.extractionPhase(path,s.extract);
                if(progress.endsWith("ERROR") || progress.endsWith("FAILED")){if(pat.children(path).stream().noneMatch(FileEntry::directory))s.extract=null;
                    save(j,"FAILED","云端解压失败，保留原包",0);return;}
                if(!progress.endsWith("COMPLETE")){again(j,15);return;}
            }
            scan(dir,found,0);
            if(!s.sizes.equals(found.stream().map(Video::bytes).sorted().toList())){again(j,15);return;}
        }else {save(j,"SKIPPED","暂不支持该文件类型",0);return;}
        j.plan.videos.addAll(found);s.finished=true;j.plan.polls=0;again(j,0);
    }
    private boolean eligible(long bytes){
        var cfg=store.settings();
        return bytes>=cfg.minimum()*1000000L && bytes<=cfg.maximum()*1000000L;
    }
    private Video item(String dir,FileEntry f){
        if(f.name().contains("/") || f.name().contains("\\") || f.gcid()==null || f.gcid().isBlank()
                || f.bytes()<=0 || !f.completed())throw new IllegalStateException();
        return new Video(dir+"/"+f.name(),f.id(),f.bytes(),f.gcid().toLowerCase(Locale.ROOT),null);
    }
    private void scan(String dir,List<Video> found,int depth){
        if(depth>16)throw new IllegalStateException();
        for(var f:pat.children(remote(dir))){
            if(f.name().contains("/") || f.name().equals(".") || f.name().equals(".."))throw new IllegalStateException();
            if(f.directory())scan(dir+"/"+f.name(),found,depth+1);
            else if(video(f.name()) && f.completed())found.add(item(dir,pat.fileById(remote(dir),f.id())));
        }
    }
    private Set<String> existing(List<Video> videos, Map<Long,List<String>> sizes) {
        Set<String> known=new HashSet<>();
        try(var round=pat.readRound()){
            for(long size:videos.stream().map(Video::bytes).distinct().toList()){
                for(String path:sizes.getOrDefault(size,List.of())){
                    var f=pat.fileAtPath(path);
                    if(f==null || f.gcid()==null || f.gcid().isBlank())throw new IllegalStateException();
                    known.add(f.gcid().toLowerCase(Locale.ROOT));
                }
            }
        }
        return known;
    }
    private void register(Job j) throws Exception {
        Plan p=j.plan;
        stage(j,"跨库查重");
        if(!j.manual && (p.videos.size()!=1 || !eligible(p.videos.get(0).bytes))){
            save(j,"MANUAL","实际数量或大小需手动确认",0);return;
        }
        var snapshot=index.snapshot();
        if(snapshot.isEmpty()){
            save(j,"WORK",index.progress(),5);
            return;
        }
        var known=existing(p.videos,snapshot.get());
        List<Video> fresh=new ArrayList<>();
        for(var v:p.videos)if(known.add(v.gcid) && claim(j.tid,"gcid:"+v.gcid))fresh.add(v);
        if(fresh.isEmpty()){save(j,"SKIPPED","视频已存在或已在其他任务登记",0);return;}
        boolean group=fresh.size()>1;
        String directory=ROOT+j.day+(group?"/"+p.title:"");
        stage(j,"目标检查");
        targets.bindingForPath("ADULT",remote(directory)).orElseThrow();
        if(group && pat.fileAtPath(remote(directory))!=null)throw new IllegalStateException();
        List<Video> named=new ArrayList<>();
        for(var f:fresh){
            String name=(group?String.format(Locale.ROOT,"%02d · ",named.size()+1):"")+p.title+
                    f.path.substring(f.path.lastIndexOf('.')).toLowerCase(Locale.ROOT);
            if(pat.fileAtPath(remote(directory+"/"+name))!=null)throw new IllegalStateException();
            named.add(new Video(f.path,f.id,f.bytes,f.gcid,name));
        }
        String base=mounted(directory);
        String key=group?base:base+"/"+named.get(0).name;
        store.tx.executeWithoutResult(tx->{
            store.db.update("INSERT INTO sehuatang_scores(tid,source_path,rating,featured) VALUES(?,?,?,?)",
                    j.tid,key,j.rating,"热门精选".equals(j.badge));
            store.db.update("INSERT INTO sehuatang_posts(tid,title) VALUES(?,?)",j.tid,p.title);
            if("当日最佳".equals(j.badge))store.db.update("INSERT IGNORE INTO sehuatang_daily_best VALUES(?,?)",j.day,j.tid);
            if(group)for(Video v:named)store.db.update("INSERT INTO sehuatang_members VALUES(?,?,?)",j.tid,
                    base+"/"+v.name,v.name.substring(0,v.name.lastIndexOf('.')));
            p.directory=directory;p.videos=named;p.registered=true;
            for (Video v : named) index.record(v.bytes, remote(directory + "/" + v.name));
            again(j,0);
        });
    }
    private boolean matches(Video v,FileEntry f){
        return f!=null && f.completed() && !f.directory() && v.id.equals(f.id()) && f.bytes()==v.bytes && v.gcid.equalsIgnoreCase(f.gcid());
    }
    private void deliver(Job j) throws Exception {
        Plan p=j.plan;
        var binding=targets.bindingForPath("ADULT",remote(p.directory)).orElseThrow();
        Map<String,Long> expected=new LinkedHashMap<>();
        List<String> paths=new ArrayList<>();
        try(var round=pat.readRound()){
            // Phase 1: Rename all unrenamed temp videos first (matching unified organizer wave order)
            // so rename and move never interleave on the same CD2 directory.
            int pendingRename = 0;
            for (var v : p.videos) {
                String dest = p.directory + "/" + v.name;
                if (pat.fileAtPath(remote(dest)) != null) continue;
                String renamed = v.path.substring(0, v.path.lastIndexOf('/') + 1) + v.name;
                if (matches(v, pat.fileAtPath(remote(renamed)))) continue;
                if (matches(v, pat.fileAtPath(remote(v.path)))) {
                    stage(j, "CD2 整理 " + (paths.size() + 1) + "/" + p.videos.size());
                    try {
                        mover.advance(v.path, dest, v.bytes);
                        j.plan.cd2Errors = 0;
                    } catch (RuntimeException failure) {
                        handleTransientCd2(j, failure);
                        return;
                    }
                    again(j, 3);
                    return;
                }
                pendingRename++;
            }
            for(var v:p.videos){
                String dest=p.directory+"/"+v.name;
                var hit=pat.fileAtPath(remote(dest));
                if(hit==null){
                    stage(j,"CD2 整理 "+(paths.size()+1)+"/"+p.videos.size());
                    String renamed=v.path.substring(0,v.path.lastIndexOf('/')+1)+v.name;
                    try {
                        if(matches(v,pat.fileAtPath(remote(renamed))))mover.advance(renamed,dest,v.bytes);
                        else if(matches(v,pat.fileAtPath(remote(v.path))))mover.advance(v.path,dest,v.bytes);
                        j.plan.cd2Errors = 0;
                    } catch (RuntimeException failure) {
                        handleTransientCd2(j, failure);
                        return;
                    }
                    again(j,5);return;
                }
                if(!matches(v,hit))throw new IllegalStateException();
                expected.put(mounted(dest),v.bytes);paths.add(pointer(dest));
            }
        }
        if (adultPlayback != null) {
            try {
                adultPlayback.requireReady();
                for (var entry : expected.entrySet()) {
                    Path read = adultPlayback.resolve(entry.getKey());
                    if (!Files.isRegularFile(read, LinkOption.NOFOLLOW_LINKS) || Files.size(read) != entry.getValue())
                        throw new IllegalStateException();
                }
            } catch (java.io.IOException | RuntimeException unavailable) {
                stage(j,"等待 Adult 只读挂载"); again(j,10); return;
            }
        }
        if(!p.published){
            stage(j,"生成 STRM");
            if (adultPlayback == null) for(var e:expected.entrySet()){
                if(!Files.isRegularFile(Path.of(e.getKey())) || Files.size(Path.of(e.getKey()))!=e.getValue()){
                    if(p.polls==0 || p.polls==3 || p.polls==10) {
                        try {mover.refreshDirectory(p.directory);}
                        catch(RuntimeException unavailable){ /* next poll checks the mount again */ }
                    }
                    again(j,10);return;
                }
            }
            try {smart.requirePublishedSources(binding.asUuid(),expected);}
            catch(RuntimeException notVisible){again(j,12);return;}
            p.published=true;save(j,"WORK","等待生成结果",15);
            smart.submitPublished(binding.asUuid(),store.json.createObjectNode().put("media_dir",mounted(p.directory)));
            again(j,10);return;
        }
        int index=0;
        for(String path:paths){
            if(!Files.isRegularFile(Path.of(path))){stage(j,"等待 STRM");again(j,10);return;}
            String source=pointers.resolveOwnedMediaSourcePath(path);
            if(!mounted(p.directory+"/"+p.videos.get(index++).name).equals(source) || !source.equals(pointers.resolveMediaSourcePath(path)))throw new IllegalStateException();
        }
        stage(j,"Emby 收录");
        if(!p.notified){
            emby.notifyMediaCreated(paths);
            p.notified=true;again(j,12);return;
        }
        Set<String> ids=new LinkedHashSet<>();
        for(String path:paths){
            var items=emby.findLibraryVideoItemsByPath(binding.embyLibraryId(),path);
            if(items.isEmpty()){
                if(p.polls==4)emby.refreshLibrary(binding.embyLibraryId());
                again(j,15);return;
            }
            if(items.size()!=1 || !path.equals(items.get(0).path()) || !ids.add(items.get(0).id()))throw new IllegalStateException();
        }
        ids.forEach(artwork::enqueue);
        p.ids=ids;stage(j,"封面与评分");again(j,45);
    }
    private void finish(Job j){
        var results=metadata.inspect(j.plan.ids,(i,n)->{});
        if(results.size()==j.plan.ids.size() && results.stream().allMatch(r->Set.of("OK","FIXED").contains(r.status())))
            save(j,"DONE","已核对 "+results.size()+" 个视频",0);
        else again(j,60);
    }

    private void handleTransientCd2(Job j, RuntimeException failure) {
        var code = transientCd2Status(failure);
        if (code == null || j.plan.cd2Errors >= 20) throw failure;
        j.plan.cd2Errors++;
        int delay = j.plan.cd2Errors <= 4 ? 15 : 30;
        org.slf4j.LoggerFactory.getLogger(getClass()).warn(
                "论坛交付 CD2 整理瞬时异常，延迟复核 tid={} cd2Errors={} status={} delay={}s", j.tid, j.plan.cd2Errors, code, delay);
        if (taskLedger != null) {
            try {
                taskLedger.appendWarn(j.tid, j.plan.stage,
                        "CD2 整理遇到瞬时异常 (" + code + ")，" + delay + " 秒后自动复核（第 " + j.plan.cd2Errors + " 次）");
            } catch (RuntimeException ignored) { }
        }
        again(j, delay);
    }

    static io.grpc.Status.Code transientCd2Status(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            io.grpc.Status.Code code = null;
            if (current instanceof com.medianexus.orchestrator.integration.clouddrive.CloudDrive2ClientException cd2) {
                code = cd2.getStatusCode();
            } else if (current instanceof io.grpc.StatusRuntimeException grpc) {
                code = grpc.getStatus().getCode();
            }
            if (code == io.grpc.Status.Code.INTERNAL || code == io.grpc.Status.Code.UNKNOWN
                    || code == io.grpc.Status.Code.UNAVAILABLE || code == io.grpc.Status.Code.DEADLINE_EXCEEDED
                    || code == io.grpc.Status.Code.NOT_FOUND) {
                return code;
            }
        }
        return null;
    }
}
