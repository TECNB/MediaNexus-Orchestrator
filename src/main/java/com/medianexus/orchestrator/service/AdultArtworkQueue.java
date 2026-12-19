package com.medianexus.orchestrator.service;

import com.medianexus.orchestrator.config.CloudDrive2Properties;
import com.medianexus.orchestrator.integration.emby.EmbyClient;
import jakarta.annotation.*;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
class AdultArtworkQueue {
    private final JdbcTemplate db;
    private final EmbyClient emby;
    private final AdultOtherLibraryAutomationRunner runner;
    private final MetadataCompletionService metadata;
    private final String root;
    private final ScheduledExecutorService worker=Executors.newSingleThreadScheduledExecutor();
    AdultArtworkQueue(JdbcTemplate db,EmbyClient emby,AdultOtherLibraryAutomationRunner runner,
                      MetadataCompletionService metadata,CloudDrive2Properties cloud) {
        this.db=db;this.emby=emby;this.runner=runner;this.metadata=metadata;
        root=cloud.getStrmPathPrefix()+"/Adult/";
    }
    @PostConstruct void start(){
        db.execute("""
          CREATE TABLE IF NOT EXISTS adult_artwork_queue(item_id VARCHAR(96) PRIMARY KEY,attempts INT DEFAULT 0,
          due DATETIME NOT NULL,version BIGINT DEFAULT 1,INDEX(due)) ENGINE=InnoDB""");
        worker.scheduleWithFixedDelay(()->{
            try {tick();} catch(RuntimeException e){
                org.slf4j.LoggerFactory.getLogger(getClass()).warn("补图队列暂不可用 {}",e.getClass().getSimpleName());
            }
        },20,10,TimeUnit.SECONDS);
    }
    @PreDestroy void stop(){worker.shutdownNow();}
    void enqueue(String id){
        if(id==null || id.isBlank())return;
        db.update("""
          INSERT INTO adult_artwork_queue(item_id,due) VALUES(?,NOW()+INTERVAL 30 SECOND)
          ON DUPLICATE KEY UPDATE version=version+1,attempts=0,due=LEAST(due,VALUES(due))""",id);
    }
    record Entry(String id,int attempts,long version){}
    void refreshMissing(Entry item) {
        if (item.attempts == 0) {
            emby.refreshMissingImage(item.id);
        } else if (item.attempts == 1 || item.attempts == 4 || item.attempts == 6) {
            // Recheck immediately before requesting image replacement. Never replace a ready poster.
            var states = emby.listItemStates(List.of(item.id));
            if (states.size() != 1) return;
            var live = states.get(0);
            if (item.id.equals(live.id()) && !live.hasPrimaryImage() && inScope(live.path()))
                emby.refreshItemImages(item.id);
        }
    }

    private boolean inScope(String path) {
        return path != null && (path.startsWith(root+"Other/电报/") || path.startsWith(root+"Sehuatang/"));
    }

    void tick(){
        var entries=db.query("""
          SELECT item_id,attempts,version FROM adult_artwork_queue WHERE due<=NOW() AND attempts<12
          ORDER BY due LIMIT 40""",(r,i)->new Entry(r.getString(1),r.getInt(2),r.getLong(3)));
        if(entries.isEmpty())return;
        Map<String,Entry> pending=new LinkedHashMap<>();
        for(var e:entries){
            pending.put(e.id,e);
            db.update("UPDATE adult_artwork_queue SET attempts=attempts+1,due=TIMESTAMPADD(SECOND,?,NOW()) WHERE item_id=? AND version=?",
                    Math.min(900,30<<Math.min(e.attempts,5)),e.id,e.version);
        }
        Set<String> ready=new LinkedHashSet<>();
        for(var item:emby.listItemStates(pending.keySet())){
            Entry e=pending.get(item.id());
            if(e==null)continue;
            if(inScope(item.path()) && !item.hasPrimaryImage() && e.attempts<10){
                try {refreshMissing(e);} catch(RuntimeException ignored){ /* scheduled */ }
            } else ready.add(e.id);
        }
        if(ready.isEmpty())return;
        runner.processBatch(ready,false);
        metadata.onIngest(Set.copyOf(ready));
        for(String id:ready)db.update("DELETE FROM adult_artwork_queue WHERE item_id=? AND version=?",id,pending.get(id).version);
    }
}
