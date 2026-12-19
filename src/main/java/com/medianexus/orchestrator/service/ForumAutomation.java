package com.medianexus.orchestrator.service;

import jakarta.annotation.*;
import java.time.*;
import java.util.concurrent.*;
import org.springframework.stereotype.Component;

@Component
class ForumAutomation {
    private final ForumStore store;
    private final ForumReader reader;
    private final ForumDelivery delivery;
    private final ScheduledExecutorService workers=Executors.newScheduledThreadPool(3);
    private LocalDateTime previous;
    ForumAutomation(ForumStore store, ForumReader reader, ForumDelivery delivery){
        this.store=store;this.reader=reader;this.delivery=delivery;
    }
    @PostConstruct void start(){
        previous=LocalDateTime.now(ForumStore.ZONE);
        store.db.update("UPDATE forum_windows SET state='QUEUED' WHERE state='SCANNING'");
        run(this::scan,10);
        run(()->{if(!store.paused())delivery.tick(false);},2);
        run(()->delivery.tick(true),5);
    }
    private void run(Runnable job,int seconds){
        workers.scheduleWithFixedDelay(()->{
            try{job.run();}catch(RuntimeException e){
                org.slf4j.LoggerFactory.getLogger(getClass()).warn("论坛后台任务异常 {}",e.getClass().getSimpleName());
            }
        },15,seconds,TimeUnit.SECONDS);
    }
    @PreDestroy void shutdown(){workers.shutdownNow();}
    private void scan(){
        var cfg=store.settings();
        var now=LocalDateTime.now(ForumStore.ZONE);
        var time=now.toLocalDate().atTime(LocalTime.parse(cfg.time()));
        if(cfg.enabled() && previous.isBefore(time) && !now.isBefore(time)){
            var day=now.toLocalDate().minusDays(1);
            store.create(day,day,cfg.quota(),false);
        }
        previous=now;
        if(store.paused())return;
        var windows=store.windows();
        for(var w:windows)if("READY".equals(w.state()) && w.quota()>0)store.fill(w);
        var queued=windows.stream().filter(w->w.state().equals("QUEUED")).reduce((a,b)->b);
        if(queued.isEmpty())return;
        var w=queued.get();
        try {
            var posts=reader.collect(LocalDate.parse(w.first()),LocalDate.parse(w.last()),page->{
                if(store.paused())throw new ForumReader.SessionRequired();
                store.db.update("UPDATE forum_windows SET state='SCANNING',detail=? WHERE id=?","正在读取第 "+page+" 页",w.id());
            });
            store.snapshot(w,ForumRanking.rank(posts,w.history(),cfg.minimum(),cfg.maximum()));
        }catch(ForumReader.SessionRequired expired){
            store.db.update("UPDATE forum_settings SET paused=1 WHERE id=1");
            store.db.update("UPDATE forum_windows SET state='QUEUED',detail='等待论坛验证' WHERE id=?",w.id());
        }catch(RuntimeException e){
            store.db.update("UPDATE forum_windows SET state='FAILED',detail=CONCAT(LEFT(detail,60),'，读取或排名失败，请重试') WHERE id=?",w.id());
        }
    }
}
