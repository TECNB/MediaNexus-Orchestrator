package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.dto.resources.response.*;
import com.medianexus.orchestrator.dto.resources.request.SeriesReleaseOpenListIngestRequest;
import com.medianexus.orchestrator.integration.tmdb.TmdbClient;
import com.medianexus.orchestrator.mapper.TvFollowMapper;
import com.medianexus.orchestrator.mapper.UserMapper;
import com.medianexus.orchestrator.model.User;
import com.medianexus.orchestrator.dto.magnet.response.SeriesMagnetIngestTaskResponse;
import java.util.*;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import org.mockito.ArgumentCaptor;

class TvFollowTest {
    final ObjectMapper json=new ObjectMapper();
    final TmdbClient tmdb=mock(TmdbClient.class);
    final TvFollowMapper rows=mock(TvFollowMapper.class);
    final SeasonDelivery delivery=mock(SeasonDelivery.class);
    final BgmWishlistTaskGateway tasks=mock(BgmWishlistTaskGateway.class);
    final ReleaseCandidateComparison search=mock(ReleaseCandidateComparison.class);
    final ProwlarrReleaseIngestService ingest=mock(ProwlarrReleaseIngestService.class);
    final UserMapper users=mock(UserMapper.class);
    final BgmWishlistSessionLocks locks=mock(BgmWishlistSessionLocks.class);
    final TvFollow follow=new TvFollow(rows,users,json,tmdb,delivery,search,ingest,tasks,locks);
    final User admin=new User();
    final SeasonDelivery.Episode ep1=new SeasonDelivery.Episode(1,true,true,true,true,"已收录");

    @BeforeEach void setup() throws Exception {
        admin.setId(7L);admin.setRole("ADMIN");
        when(users.selectById(7L)).thenReturn(admin);
        when(tmdb.getTvDetails(12,"zh-CN")).thenReturn(json.readTree("""
            {"id":12,"name":"测试剧","original_name":"Test","seasons":[{"season_number":1,"episode_count":3}]}
            """));
        when(tmdb.getTvSeasonDetails(12,1,"zh-CN")).thenReturn(json.readTree("""
            {"id":100,"season_number":1,"episodes":[{"episode_number":1,"air_date":"2020-01-01"},
            {"episode_number":2,"air_date":"2020-01-02"},{"episode_number":3,"air_date":"2099-01-03"}]}
            """));
        when(delivery.check(any())).thenReturn(new SeasonDelivery.Stock("",null,null,List.of(ep1)));
        when(locks.withLock(anyString(),any(),any())).thenAnswer(i->i.getArgument(2,java.util.function.Supplier.class).get());
    }
    @AfterEach void close() { follow.close(); }
    TvFollowMapper.Row saved() {
        var cap=ArgumentCaptor.forClass(TvFollowMapper.Row.class);
        verify(rows).add(cap.capture());
        return cap.getValue();
    }
    ProwlarrReleaseItemResponse pack(boolean conflict) {
        var files=List.of(file(1),file(2),file(3));
        var inventory=new ReleaseFileEvidence.Inventory(3,List.of("Test"),files,false,conflict);
        var evidence=new ReleaseFileEvidence("NEEDS_PROCESSING","",300L,300L,3,false,false,inventory);
        return new ProwlarrReleaseItemResponse("Test",300L,null,null,null,"source",null,null,"ref",
                List.of("1080p"),List.of(),List.of(),null,null,List.of(),evidence);
    }
    ReleaseFileEvidence.File file(int n) {
        return new ReleaseFileEvidence.File("Test.S01E0"+n+".1080p.中英双字.mp4",100,"VIDEO",n,"","key"+n);
    }
    @Test void supplementAfterRestartOnlySelectsAiredGap() {
        var view=follow.add(12,1,7);
        assertEquals(List.of(1,2),view.aired());
        assertEquals(List.of(1),view.collected());
        when(search.followSeason(any(),eq(7L))).thenReturn(new ProwlarrReleaseSearchResponse("test",List.of(pack(true),pack(false))));
        var accepted=mock(SeriesMagnetIngestTaskResponse.class);
        when(accepted.id()).thenReturn("task");
        when(ingest.followEpisodes(any(),eq(admin))).thenReturn(accepted);
        var resumed=new TvFollow(rows,users,json,tmdb,delivery,search,ingest,tasks,locks);
        try { resumed.refresh(saved()); } finally { resumed.close(); }
        var capture=ArgumentCaptor.forClass(SeriesReleaseOpenListIngestRequest.class);
        verify(ingest).followEpisodes(capture.capture(),eq(admin));
        assertEquals(Map.of("key2",2),capture.getValue().selection().files());
        assertNull(capture.getValue().replacementVersion());
        assertFalse(capture.getValue().selection().overrideIdentity());
        assertNull(TvFollow.choose(List.of(pack(true)),Set.of(2),3));
    }
    @Test void occupiedAndUnverifiedInventoryNeverDownload() {
        follow.add(12,1,7);
        var row=saved();
        when(tasks.activeTask(any())).thenReturn(new BgmWishlistTaskGateway.ActiveTask("SERIES","existing","DOWNLOADING"));
        follow.refresh(row);
        reset(tasks);
        when(delivery.check(any())).thenReturn(new SeasonDelivery.Stock("","unknown",null,List.of()));
        follow.refresh(row);
        verifyNoInteractions(search,ingest);
    }
    @Test void verifiedCompleteSeasonStopsAndDuplicateAddIsIdempotent() throws Exception {
        when(delivery.check(any())).thenReturn(new SeasonDelivery.Stock("",null,null,List.of(ep1,
            new SeasonDelivery.Episode(2,true,true,true,true,"已收录"),new SeasonDelivery.Episode(3,true,true,true,true,"已收录"))));
        var episodes=tmdb.getTvSeasonDetails(12,1,"zh-CN").path("episodes");
        ((com.fasterxml.jackson.databind.node.ObjectNode)episodes.get(2)).put("air_date","2020-01-03");
        var complete=follow.add(12,1,7);
        assertNull(complete.nextCheck());
        var before=saved(); when(rows.all()).thenReturn(List.of(before));
        assertEquals(complete,follow.add(12,1,7));
        verify(rows,times(1)).add(any());
        verifyNoInteractions(search,ingest);
    }
}
