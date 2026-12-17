package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.mapper.*;
import com.medianexus.orchestrator.mapper.SubtitleFollowupMapper.Job;
import com.medianexus.orchestrator.model.*;
import com.medianexus.orchestrator.dto.subtitle.LocalSubtitles.Work;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SubtitleFollowupTest {
    final SubtitleFollowupMapper jobs = mock(SubtitleFollowupMapper.class);
    final SeriesMagnetIngestTaskMapper series = mock(SeriesMagnetIngestTaskMapper.class);
    final StrmDeliveryService delivery = mock(StrmDeliveryService.class);
    final UserMapper users = mock(UserMapper.class);
    final SubtitleLibrary library = mock(SubtitleLibrary.class);
    final LocalSubtitleFiles files = mock(LocalSubtitleFiles.class);
    final LocalSubtitleImport imports = mock(LocalSubtitleImport.class);
    final SubhdSubtitles sources = mock(SubhdSubtitles.class);
    final SubtitleFollowup service = new SubtitleFollowup(jobs, null, series, null, delivery, users, library, files, imports, sources);

    @Test void releaseTitleNeverSubstitutesForExternalInspection() {
        var task = new SeriesMagnetIngestTask();
        task.setTitle("剧");
        task.setCreatedByUserId(5L);
        when(series.selectById("id")).thenReturn(task);
        var event = new StrmDeliveryService.Delivered(new StrmDeliveryService.Completion("manual_series","id","SUCCEEDED",1,0));
        for (String title : List.of("Show.CHS-ENG", "Show.中文字幕", "Show.简繁", "Show.zh-CN")) {
            task.setReleaseTitle(title);
            service.delivered(event);
        }
        task.setReleaseTitle(null);
        service.delivered(event);
        verify(jobs, times(5)).enqueue(argThat(j -> j.kind().equals("series") && j.owner() == 5));
        clearInvocations(jobs);
        task.setSourceType("AUTOBANGUMI");
        service.delivered(event);
        verifyNoInteractions(jobs);
        task.setSourceType("PROWLARR_RELEASE");
        task.setReleaseTitle("Show.English");
        doThrow(new IllegalStateException()).when(jobs).enqueue(any());
        assertDoesNotThrow(() -> service.delivered(event));
        verify(jobs).enqueue(argThat(j -> j.kind().equals("series") && j.owner() == 5));
        verifyNoInteractions(sources);
    }

    @Test void externalOnlyAndReportNoCandidates() throws Exception {
        var job = new Job("series","id",5,"剧",1,"WAITING","",null,null,null);
        var running = new Job("series","id",5,"剧",1,"RUNNING","",null,null,null);
        when(jobs.transition(eq(job), eq("RUNNING"), anyString(), isNull())).thenReturn(1);
        when(jobs.get("series","id")).thenReturn(running);
        when(jobs.transition(eq(running),eq("RUNNING"),anyString(),eq("22"))).thenReturn(1);
        User user = new User();
        when(users.selectById(5L)).thenReturn(user);
        var paths = List.of("/show/E01.strm");
        when(delivery.completedPaths("manual_series","id")).thenReturn(paths);
        when(library.deliveredWork(user,"tv",paths,null)).thenReturn(new SubtitleLibrary.DeliverySelection(
                new Work("22","tv","剧","","","",""), List.of()));
        var item = new ObjectMapper().createObjectNode();
        item.putArray("MediaStreams").addObject().put("Type","Subtitle").put("Language","chi");
        var video = new SubtitleLibrary.VideoSource("v",Path.of(paths.get(0)),Path.of(paths.get(0)),1,1,item);
        when(files.inspect(any())).thenReturn(List.of(new LocalSubtitleFiles.Target(video,"v",List.of(),List.of(),List.of())));
        var track = (com.fasterxml.jackson.databind.node.ObjectNode) item.path("MediaStreams").get(0);
        track.put("IsExternal", true);
        service.process(job);
        verifyNoInteractions(sources);
        verify(jobs).transition(eq(running),eq("DONE"),contains("中文外挂"),eq("22"));
        track.put("IsExternal", false);
        service.process(job);
        verify(sources).primaryCards(eq(5L),any());
        item.remove("MediaStreams");
        service.process(job);
        verify(jobs,times(2)).transition(eq(running),eq("MANUAL"),contains("没有匹配"),eq("22"));
        verify(sources,never()).primaryPackage(any(),any());
        var hit = card("Show S01");
        when(library.deliveredWork(user,"tv",paths,null)).thenReturn(new SubtitleLibrary.DeliverySelection(
                new Work("22","tv","Show","","","",""), List.of()));
        when(sources.primaryCards(eq(5L),any())).thenReturn(List.of(hit));
        var pack = new SubhdSubtitles.Download("subs.zip", new byte[1]);
        when(sources.primaryPackage(5L,hit)).thenReturn(pack);
        when(imports.fillMissing(eq(user),any(),eq(java.util.Set.of("v")),eq(hit),eq(pack)))
                .thenReturn(new com.medianexus.orchestrator.dto.subtitle.LocalSubtitles.Outcome(1,List.of()));
        service.process(job);
        verify(jobs).transition(running,"DONE","已补充 1/1","22");
        when(jobs.transition(eq(job), eq("RUNNING"), anyString(), isNull())).thenReturn(0);
        service.process(job);
        verify(sources,times(1)).primaryPackage(any(),any());
    }

    @Test void automaticMatchRequiresTitleAndIdentity() {
        var series = new SubhdSubtitles.Query("悬案解码", "Dept. Q", "2025", 1, "WEB-DL", false);
        var movie = new SubhdSubtitles.Query("迷雾", "The Mist", "2007", -1, "", false);
        assertTrue(AssrtSubtitles.automaticMatch(series, card("悬案解码 第一季 (2025)")));
        assertTrue(AssrtSubtitles.automaticMatch(series, card("Dept.Q.S01.1080p")));
        assertFalse(AssrtSubtitles.automaticMatch(series, card("悬案解码外传 S01")));
        assertFalse(AssrtSubtitles.automaticMatch(series, card("悬案解码 第二季")));
        assertFalse(AssrtSubtitles.automaticMatch(movie, card("迷雾 2025")));
        assertTrue(AssrtSubtitles.automaticMatch(movie, card("The.Mist.2007.1080p")));
    }

    private SubhdSubtitles.Card card(String title) {
        return new SubhdSubtitles.Card("12345", "", title, "简体", "0");
    }

    @Test void htmlSearchAndSingleDetail() {
        var q = new SubhdSubtitles.Query("剧名","Show","2025",1,"Show.WEB-DL",false);
        var cards = AssrtSubtitles.rank(q, AssrtWeb.parse("""
          <div class="subitem"><a class="introtitle">剧名 第一季</a><span id="sublangchs"></span>
          <a id="downsubbtn" href="#" onclick="javascript:location.href='/download/12345/Show.S01.zip';return false;"></a></div>
          """));
        assertEquals("12345", cards.get(0).id());
        assertEquals(1, AssrtSubtitles.rank(q, AssrtWeb.parse("""
          <h1>剧名</h1><span class="subdes_th">字幕语种：</span><span class="subdes_td">简</span>
          <a id="btn_download" href="/download/12345/Show.S01.zip"></a>
          """)).size());
        assertTrue(AssrtWeb.parse("<a id='btn_download' href='https://example.com/download/12345/test.zip'>").isEmpty());
    }

    @Test void manualSelectionReusesMovieIdAndRecoversSeriesDelivery() {
        service.manualSelection(new Job("movie", "m", 5, "电影", null, "MANUAL", "", "9", null, null), "movies");
        verifyNoInteractions(delivery);
        verify(library).manualSelection("movies", "电影", "9", List.of());
        when(delivery.completedPaths("manual_series", "s")).thenReturn(List.of("/anime/show/1.strm"));
        service.manualSelection(new Job("series", "s", 5, "标题", 1, "MANUAL", "", null, null, "ANIME"), "anime");
        verify(library).manualSelection("anime", "标题", null, List.of("/anime/show/1.strm"));
        verify(delivery, never()).completedPaths("series", "s");
    }

    @Test void animeDeliveryCarriesWorkIntoAutomaticSearch() throws Exception {
        var task = new SeriesMagnetIngestTask();
        task.setTaskProductType("ANIME");
        task.setTitle("任务长标题");
        task.setSeasonNumber(1);
        task.setCreatedByUserId(5L);
        when(series.selectById("id")).thenReturn(task);
        service.delivered(new StrmDeliveryService.Delivered(
                new StrmDeliveryService.Completion("manual_series", "id", "SUCCEEDED", 1, 0),
                new StrmDeliveryService.VerifiedWork("22", "库名", 1)));
        var queued = new Job("series","id",5,"库名",1,"WAITING","等待搜寻字幕","22",null,"ANIME");
        verify(jobs).enqueue(queued);
        assertTrue(TaskReminders.subtitlePath(queued).startsWith("/subtitles?type=anime&"));
        var running = new Job("series","id",5,"库名",1,"RUNNING","","22",null,"ANIME");
        when(jobs.transition(any(),eq("RUNNING"),anyString(),eq("22"))).thenReturn(1);
        when(jobs.get("series","id")).thenReturn(running);
        var user = new User();
        when(users.selectById(5L)).thenReturn(user);
        var path = Path.of("/anime/show/E01.strm");
        var paths = List.of(path.toString());
        when(delivery.completedPaths("manual_series","id")).thenReturn(paths);
        var work = new Work("22","anime","库名","原名","2019","","");
        var video = new SubtitleLibrary.VideoSource("episode",path,path,1,1,new ObjectMapper().createObjectNode());
        when(library.deliveredWork(user,"anime",paths,"22")).thenReturn(
                new SubtitleLibrary.DeliverySelection(work, List.of(video)));
        when(files.inspect(List.of(video))).thenReturn(List.of(new LocalSubtitleFiles.Target(video,"v",List.of(),List.of(),List.of())));
        service.process(queued);
        verify(sources).primaryCards(5L, new SubhdSubtitles.Query("库名","原名","2019",1,"E01.strm",true));
        verify(jobs).transition(eq(running), eq("MANUAL"), contains("没有匹配"), eq("22"));
        verifyNoInteractions(imports);
    }
}
