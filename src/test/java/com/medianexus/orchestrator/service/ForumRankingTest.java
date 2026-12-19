package com.medianexus.orchestrator.service;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ForumRankingTest {
    @Test void fullRankingPrecedesEligibility(){
        var a=new ForumRanking.Post(2,"2026-12-01","合集 3V 1GB",12,5);
        var b=new ForumRanking.Post(3,"2026-12-01","单片 1V 1GB",10,5);
        var c=new ForumRanking.Post(4,"2026-12-01","回复奖励",50,12);
        var rows=ForumRanking.rank(List.of(b,a,c,b),false,100,10000);
        assertEquals(3,rows.size());
        assertEquals("当日最佳",rows.get(0).badge());
        assertEquals(ForumRanking.MULTI,rows.get(0).reason());
        assertEquals("",rows.get(1).reason());
        assertEquals("",rows.get(1).badge());
        assertEquals(0,rows.get(2).position());
        assertEquals("热门精选",ForumRanking.rank(List.of(a,b),true,100,10000).get(0).badge());
    }
    @Test void titleAndBounds(){
        assertEquals("测试作品", ForumDelivery.clean("【ED2K】测试作品 [1V 100MB]"));
        assertEquals("",ForumRanking.reason("作品 1V 100MB",100,10000));
        assertEquals("",ForumRanking.reason("作品 1V 10GB",100,10000));
        for(String spec:List.of("1V 99MB","1V 11GB","1V 10P 1GB","11V 1GB","1V"))
            assertFalse(ForumRanking.reason(spec,100,10000).isEmpty());
    }
}
