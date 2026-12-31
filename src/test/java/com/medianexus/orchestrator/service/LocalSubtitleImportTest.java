package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import com.medianexus.orchestrator.config.CloudDrive2Properties;
import com.medianexus.orchestrator.config.SubtitleUploadProperties;
import com.medianexus.orchestrator.dto.subtitle.LocalSubtitles.*;
import com.medianexus.orchestrator.integration.emby.*;
import com.medianexus.orchestrator.model.User;
import java.nio.file.*;
import java.util.List;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LocalSubtitleImportTest {
    @TempDir Path dir;
    AuthService auth = mock(AuthService.class);
    EmbyClient emby = mock(EmbyClient.class);
    User admin = new User();
    SubtitleLibrary library;
    LocalSubtitleImport imports;
    Path first;
    String video;
    static final String SRT = "1\n00:00:01,000 --> 00:00:02,000\n你好\n";

    @BeforeEach void setup() throws Exception {
        dir = dir.toRealPath();
        first = Files.writeString(dir.resolve("Show.S01E01.strm"), "video");
        Files.writeString(dir.resolve("Show.S01E02.strm"), "video");
        admin.setId(5L);
        admin.setRole("ADMIN");
        when(auth.requireCurrentUser()).thenReturn(admin);
        when(auth.requireAdminUser()).thenReturn(admin);
        var json = new ObjectMapper();
        when(emby.listLibraries()).thenReturn(List.of(new EmbyLibrary("1","TV",List.of(dir.toString()))));
        when(emby.subtitleItems(isNull(),eq("1"),eq("Series"),anyString())).thenReturn(List.of(
                json.createObjectNode().put("Id","2").put("Name","剧").put("Type","Series").put("Path",dir.toString())));
        var episodes = json.createArrayNode();
        for (int ep : List.of(1,2)) {
            var item = episodes.addObject().put("SeriesId","2").put("Id","ep"+ep).put("ParentIndexNumber",1)
                    .put("IndexNumber",ep).put("Path",dir.resolve("Show.S01E0"+ep+".strm").toString());
            item.putArray("MediaSources").addObject().put("Id","s"+ep).put("Path","/cloud/video.mp4")
                    .putArray("MediaStreams").addObject().put("Type","Subtitle").put("IsExternal",true)
                    .put("Index",2).put("Path",dir.resolve("Show.S01E0"+ep+".zh-CN.srt").toString());
        }
        when(emby.subtitleItems(isNull(),eq("2"),eq("Episode"),anyString()))
                .thenReturn(List.of(episodes.get(0),episodes.get(1)));
        var props = new CloudDrive2Properties();
        props.setStrmPathPrefix(dir.toString());
        library = new SubtitleLibrary(auth, emby, props, mock(SeriesReleaseAliases.class), mock(MovieReleaseAliases.class));
        var limits = new SubtitleUploadProperties();
        imports = new LocalSubtitleImport(auth, library, new LocalSubtitleFiles(emby),
                new SubtitleArchiveExtractor(limits), limits, new MovieSeriesFileRenameService(),
                new SubtitleFilenamePlanner(), emby);
        video = imports.list("tv","2").get(0).id();
    }
    @AfterEach void cleanup() { if (imports != null) imports.close(); }
    private MockMultipartFile sub(String name) {
        return new MockMultipartFile("file",name,"application/octet-stream",SRT.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    @Test void batchReplace() throws Exception {
        Path old = Files.writeString(dir.resolve("Show.S01E01.chs.ass"), "existing");
        Path keep = Files.writeString(dir.resolve("Show.S01E01.cht.ass"), "keep");
        var p = imports.preview("tv","2",video,"","und", List.of(sub("E01.chs.srt"),sub("E02.chs.srt")));
        assertTrue(p.files().get(0).autoReplace());
        String id = p.files().get(0).replaceIds().get(0);
        assertThrows(BusinessException.class, () -> imports.commit(new Selection(p.id(), List.of(0))));
        assertThrows(BusinessException.class, () -> imports.commit(new Selection(p.id(), List.of(0),
                List.of(new Replacement(0, LocalSubtitleFiles.currentId(keep))))));
        var request = new Selection(p.id(), List.of(0,1), List.of(new Replacement(0,id)));
        assertEquals(2,imports.commit(request).completed());
        assertFalse(Files.exists(old));
        assertEquals("keep",Files.readString(keep));
        for (int i : List.of(1,2)) assertEquals(SRT, Files.readString(dir.resolve("Show.S01E0"+i+".zh-CN.srt")));
    }

    @Test void changedOptions() throws Exception {
        Path original = Files.writeString(dir.resolve("Show.S01E01.zh-CN.srt"), "original");
        var preview = imports.preview("tv","2",video,"","und",List.of(sub("E01.chs.srt")));
        assertTrue(preview.files().get(0).autoReplace());
        var request = new Selection(preview.id(), List.of(0),
                List.of(new Replacement(0,LocalSubtitleFiles.currentId(original))));
        Files.writeString(dir.resolve("Show.S01E01.chs.ass"), "another");
        assertThrows(BusinessException.class, () -> imports.commit(request));
        assertEquals("original",Files.readString(original));
        var ambiguous = imports.preview("tv","2",video,"","zh-CN",List.of(sub("E01.srt")));
        assertFalse(ambiguous.files().get(0).autoReplace());
    }

    @Test void estimatedCoverage() throws Exception {
        var q = new SubhdSubtitles.Query("剧", "", "2023", 1, "Show.WEB-DL.strm", false);
        var rows = new ObjectMapper().readTree("""
            [{"id":1,"filename":"剧 S01","lang":{"desc":"简"},"filelist":[{"f":"E01.chs.srt"},{"f":"E01.cht.srt"},{"f":"E01.en.srt"}]},
             {"id":2,"filename":"剧 S01 WEB-DL","lang":{"desc":"简"},"filelist":[{"f":"S01E01.srt"},{"f":"S01E02.srt"}]}]
            """);
        var cards = AssrtSubtitles.rank(q,rows);
        assertEquals("2",cards.get(0).id());
        assertTrue(cards.get(0).summary().contains("预计 2 集"));
        assertTrue(cards.get(1).summary().contains("预计 1 集"));
    }

    @Test void batchGuards() throws Exception {
        Path a = Files.writeString(dir.resolve("Show.S01E01.chs.ass"), "first");
        Path b = Files.writeString(dir.resolve("Show.S01E01.chs.srt"), "second");
        var p = imports.preview("tv","2",video,"","und", List.of(sub("E01.chs.srt")));
        assertFalse(p.files().get(0).autoReplace());
        assertEquals(2,p.files().get(0).replaceIds().size());
        String id = LocalSubtitleFiles.currentId(a);
        var selection = new Selection(p.id(), List.of(0), List.of(new Replacement(0,id)));
        var removal = new Removal(List.of(id,LocalSubtitleFiles.currentId(b)));
        Files.writeString(a,"changed");
        assertThrows(BusinessException.class, () -> imports.commit(selection));
        assertThrows(BusinessException.class, () -> imports.remove("tv","2",video,removal));
        assertEquals("second", Files.readString(b));
        when(auth.requireAdminUser()).thenThrow(new BusinessException(ErrorCode.BAD_REQUEST,"denied"));
        assertThrows(BusinessException.class, () -> imports.remove("tv","2",video,removal));
        assertThrows(BusinessException.class, () -> imports.commit(selection));
        verify(auth,times(4)).requireAdminUser();
    }

    @Test void batchRemove() throws Exception {
        Path a = Files.writeString(dir.resolve("Show.S01E01.chs.ass"), "first");
        Path b = Files.writeString(dir.resolve("Show.S01E02.chs.srt"), "second");
        Path keep = Files.writeString(dir.resolve("Show.S01E02.cht.srt"), "keep");
        var ids = List.of(LocalSubtitleFiles.currentId(a),LocalSubtitleFiles.currentId(b));
        assertThrows(BusinessException.class, () -> imports.remove("tv","2",video,new Removal(List.of(video))));
        assertEquals(2,imports.remove("tv","2",video,new Removal(ids)).completed());
        assertFalse(Files.exists(a) || Files.exists(b));
        assertTrue(Files.exists(keep) && Files.exists(first));
    }

    private List<Video> episodeVersions() throws Exception {
        var item = new ObjectMapper().createObjectNode().put("SeriesId","2").put("Id","ep1")
                .put("ParentIndexNumber",1).put("IndexNumber",1);
        var sources = item.putArray("MediaSources");
        for (String quality : List.of("1080p 2.2Mbps", "2160p 17.1Mbps HDR")) {
            Path path = Files.writeString(dir.resolve("Show - S01E01 - " + quality + ".strm"), "video");
            sources.addObject().put("Id",quality).put("Path",path.toString());
        }
        when(emby.subtitleItems(isNull(),eq("2"),eq("Episode"),anyString())).thenReturn(List.of(item));
        return imports.list("tv","2");
    }

    private List<Path> links() throws Exception {
        try (var paths = Files.list(dir)) { return paths.filter(Files::isSymbolicLink).toList(); }
    }

    @Test void sharedEpisode() throws Exception {
        var versions = episodeVersions();
        var preview = imports.preview("tv","2",versions.get(0).id(),"","und",
                List.of(sub("少年法庭.S01E01.第.1.集.簡中.srt"), sub("S02E01.srt")));
        assertEquals(3, preview.files().size());
        assertEquals(versions.stream().map(v -> v.id()).toList(),
                preview.files().stream().limit(2).map(c -> c.video()).toList());
        assertEquals("未匹配本季视频", preview.files().get(2).reason());
        assertEquals(2, imports.commit(new Selection(preview.id(), List.of(0,1))).completed());
        Path body = dir.resolve("Show - S01E01.zh-CN.srt");
        assertEquals(SRT, Files.readString(body));
        var before = links();
        assertEquals(2, before.size());
        for (var path : before) assertEquals(body.getFileName(), Files.readSymbolicLink(path));
        var listed = imports.list("tv","2");
        for (var v : listed) {
            assertEquals(1, v.files().size());
            assertEquals(body.toString(), v.files().get(0).path());
            assertEquals("zh-CN", v.files().get(0).language());
        }
        String id = versions.get(0).id();
        assertThrows(BusinessException.class, () -> imports.delete("tv","2",id,listed.get(0).files().get(0).id()));
        var replacement = imports.preview("tv","2",id,"","und",List.of(
                new MockMultipartFile("file","S01E01.chs.srt","text/plain",SRT.replace("你好","再见").getBytes())));
        var choices = replacement.files().stream().map(c -> new Replacement(c.index(), c.replaceIds().get(0))).toList();
        assertThrows(BusinessException.class, () -> imports.commit(new Selection(replacement.id(),List.of(0),choices.subList(0,1))));
        assertEquals(2, imports.commit(new Selection(replacement.id(),List.of(0,1),choices)).completed());
        assertEquals(2, links().size());
        assertTrue(java.util.Collections.disjoint(before, links()));
        for (var path : links()) assertTrue(Files.readString(path).contains("再见"));
        var ids = imports.list("tv","2").stream().map(v -> v.files().get(0).id()).toList();
        assertEquals(1, imports.remove("tv","2",id,new Removal(ids)).completed());
        assertTrue(links().isEmpty());
        assertFalse(Files.exists(body));
    }

    @Test void addSecondVersionLater() throws Exception {
        var versions = episodeVersions();
        var id = versions.get(0).id();
        var first = imports.preview("tv","2",id,"","und",List.of(sub("S01E01.chs.srt")));
        assertEquals(first.files().get(0).originalIndex(),first.files().get(1).originalIndex());
        assertEquals(1, imports.commit(new Selection(first.id(), List.of(0))).completed());
        assertEquals(1, links().size());
        Path body = dir.resolve("Show - S01E01.zh-CN.srt");
        String version = LocalSubtitleFiles.currentId(body);
        var second = imports.preview("tv","2",id,"","und",List.of(sub("S01E01.chs.srt")));
        assertFalse(second.files().get(0).reason().isEmpty());
        assertEquals(1, imports.commit(new Selection(second.id(), List.of(1))).completed());
        assertEquals(2, links().size());
        assertEquals(version,LocalSubtitleFiles.currentId(body));
    }

    @Test void automaticSharedEpisode() throws Exception {
        var versions = episodeVersions();
        var missing = java.util.Set.of(versions.get(0).id(),versions.get(1).id());
        var work = library.work("tv","2");
        var card = new SubhdSubtitles.Card("1","","剧","简体","0");
        assertEquals(2,imports.fillMissing(admin,work,missing,card,sub("S01E01.chs.srt")).completed());
        assertEquals(2, links().size());
        assertEquals(0,imports.fillMissing(admin,work,missing,card,sub("S01E01.chs.srt")).completed());
    }

    @Test void preserveIndependentVersion() throws Exception {
        var versions = episodeVersions();
        Path independent = Files.writeString(dir.resolve("Show - S01E01 - 1080p 2.2Mbps.zh-CN.srt"),"keep");
        var plan = imports.preview("tv","2",versions.get(0).id(),"","und",List.of(sub("S01E01.chs.srt")));
        assertFalse(plan.files().get(0).reason().isEmpty());
        assertEquals(1,imports.commit(new Selection(plan.id(),List.of(1))).completed());
        assertEquals("keep", Files.readString(independent));
        assertEquals(1,links().size());
        assertTrue(links().get(0).getFileName().toString().contains("2160p"));
    }

    @Test void season() throws Exception {
        Path original = Files.writeString(dir.resolve("Show.S01E01.chs.ass"), "existing");
        var p = imports.preview("tv","2",video,"","zh-CN",
                List.of(sub("S01E01.srt"),sub("02.srt"),sub("S02E02.srt")));
        assertFalse(p.files().get(0).reason().isEmpty());
        assertTrue(p.files().get(1).reason().isEmpty());
        assertFalse(p.files().get(2).reason().isEmpty());
        var request = new Selection(p.id(), List.of(1));
        assertEquals(1, imports.commit(request).completed());
        assertEquals(SRT,Files.readString(dir.resolve("Show.S01E02.zh-CN.srt")));
        assertEquals("existing",Files.readString(original));
        assertThrows(BusinessException.class, () -> imports.commit(request));
        assertFalse(imports.check("tv","2",video,false).get(1).files().get(0).readable());
        when(emby.matchesTrack(eq("ep2"),eq("s2"),eq(2),eq("srt"),any())).thenReturn(true);
        var checked = imports.check("tv","2",video,false).get(1).files().get(0);
        assertTrue(checked.readable());
        assertTrue(checked.events().size() >= 5);
    }

    @Test void pendingOnly() throws Exception {
        for (int ep : List.of(1, 2)) Files.writeString(dir.resolve("Show.S01E0"+ep+".zh-CN.srt"), SRT);
        when(emby.matchesTrack(eq("ep1"),any(),eq(2),eq("srt"),any())).thenReturn(true);
        when(emby.matchesTrack(eq("ep2"),any(),eq(2),eq("srt"),any())).thenReturn(false, true);
        assertFalse(imports.check("tv","2",video,true).get(1).files().get(0).readable());
        assertTrue(imports.check("tv","2",video,true).get(1).files().get(0).readable());
        imports.check("tv","2",video,true);
        verify(emby,times(1)).matchesTrack(eq("ep1"),any(),eq(2),eq("srt"),any());
        verify(emby,times(2)).matchesTrack(eq("ep2"),any(),eq(2),eq("srt"),any());
        imports.check("tv","2",video,false);
        verify(emby,times(2)).matchesTrack(eq("ep1"),any(),eq(2),eq("srt"),any());
    }

    @Test void episodeBeforeYear() throws Exception {
        String ass = "[Script Info]\n[V4+ Styles]\n[Events]\n"
                + "Dialogue: 0,0:01:46.69,0:01:48.90,Default,,0,0,0,,你好\\N안녕\n";
        var preview = imports.preview("tv", "2", video, "", "und", List.of(
                new MockMultipartFile("file", "DoctorX白色黑手党时代KR.E01.2026.NF.chs&kor.ass",
                        "application/octet-stream", ass.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                sub("Show.E02.2026.NF.cht&kor.srt"), sub("Show.S01E02.1999.chs.srt"),
                sub("Show.E01.5.2026.NF.srt"), sub("Show.E01.1250.NF.srt"),
                sub("Show.S02E01.2026.NF.srt"), sub("Show.E01.2026.SP.srt")));
        assertEquals("Show.S01E01.zh-CN.ass", preview.files().get(0).target());
        assertEquals("Show.S01E02.zh-TW.srt", preview.files().get(1).target());
        assertEquals("Show.S01E02.zh-CN.srt", preview.files().get(2).target());
        assertTrue(preview.files().stream().skip(3).allMatch(row -> row.video().isEmpty()));
    }

    @Test void subtitleSeasonLabels() throws Exception {
        var plan = imports.preview("tv", "2", video, "", "und", List.of(
                sub("01.th.zh-Hans.srt"), sub("02.zh-Hant.srt"),
                sub("三月的狮子第一季3gatsu no lion 1-02 NHKG 1280x720 x264 AAC MP4.简体&日文.srt"),
                sub("三月的狮子第二季 2-01 NHKG.srt"), sub("第一季 2-01.srt"),
                sub("第一季 1-01-02.srt"), sub("第一季 1-01.5.srt"), sub("第一季 1-01 SP.srt"),
                sub("第一季 1-01 1-02.srt"), sub("01-02.srt"), sub("第一季 01-02.srt"), sub("01.foo.zh-Hans.srt"),
                sub("第一季 1-01 E02.srt"), sub("第一季 1-01 第2集.srt")));
        assertEquals("Show.S01E01.zh-CN.srt", plan.files().get(0).target());
        assertEquals("Show.S01E02.zh-TW.srt", plan.files().get(1).target());
        assertEquals("Show.S01E02.zh-CN.srt", plan.files().get(2).target());
        assertTrue(plan.files().stream().skip(3).allMatch(row -> !row.reason().isEmpty()));
    }

    @Test void lionSecondSeason() {
        var parser = new MovieSeriesFileRenameService();
        for (int episode = 1; episode <= 22; episode++) {
            String file = "三月的狮子第二季3gatsu no lion 2-%02d NHKG 1280x720 x264 AAC MP4.简体&日文.ass".formatted(episode);
            assertEquals(episode, parser.episodeNumber(SubtitleEpisodeName.normalize(file, 2), 2).orElseThrow());
            assertEquals("", SubtitleEpisodeName.normalize(file, 1));
            assertEquals("%02d.srt".formatted(episode),
                    SubtitleEpisodeName.normalize("%02d.th.zh-Hans.srt".formatted(episode), 2));
        }
    }

    @Test void hashEpisodes() throws Exception {
        String ass = "[Script Info]\n[V4+ Styles]\n[Events]\n" +
                "Dialogue: 0,0:00:01.00,0:00:02.00,Dial_CH,,0,0,0,,这么说，还会再见吗？\n" +
                "Dialogue: 0,0:00:01.00,0:00:02.00,Dial_JP,,0,0,0,,また会える？\n";
        String name = "[AI-Raws] 葬送のフリーレン #01 (BD HEVC 1920×1080 FLAC 日本語字幕)[A80D1710].ass";
        var plan = imports.preview("tv", "2", video, "", "und", List.of(
                new MockMultipartFile("file", name, "application/octet-stream", ass.getBytes()),
                sub("Show #02.chs.srt"), sub("Show #01-02.srt"), sub("Show #01 #02.srt"),
                sub("Show S02E01 #01.srt"), sub("Show #01.5.srt"), sub("Show #1080.srt"),
                sub("Show #01 SP.srt"), sub("Show S02 #01.srt")));
        // Dial_CH 只能确认中文，不能由日本语文件名或 CH 标签推断简繁。
        assertEquals("Show.S01E01.zh.ass", plan.files().get(0).target());
        assertEquals("Show.S01E02.zh-CN.srt", plan.files().get(1).target());
        assertTrue(plan.files().stream().skip(2).allMatch(row -> !row.reason().isEmpty()));
    }

    @Test void mislabelledSsa() {
        var limits = new SubtitleUploadProperties();
        limits.setAllowedExtensions(List.of(".ass", ".srt", ".sup"));
        var extractor = new SubtitleArchiveExtractor(limits);
        var file = new MockMultipartFile("file", "CDRS.ass", "application/octet-stream",
                "\uFEFF[Script Info]\n[V4 Styles]\n[Events]\nDialogue: Marked=0,0:00:01.00,0:00:02.00,Default,,0,0,0,,你好".getBytes());
        var error = assertThrows(BusinessException.class, () -> extractor.extract(file));
        assertTrue(error.getMessage().contains("SSA"), error.getMessage());
    }

    @Test void targetedSubhd() throws Exception {
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/search", exchange -> {
            var query = new ObjectMapper().readTree(exchange.getRequestBody());
            assertEquals("剧", query.path("title").asText());
            assertEquals(1, query.path("season").asInt());
            byte[] cards = "[{\"id\":\"abc123\",\"name\":\"剧 第一季\",\"title\":\"剧 S01\",\"summary\":\"简体 SRT\"}]".getBytes();
            exchange.sendResponseHeaders(200, cards.length);
            try (var body = exchange.getResponseBody()) { body.write(cards); }
        });
        var downloads = new java.util.concurrent.atomic.AtomicInteger();
        server.createContext("/download", exchange -> {
            downloads.incrementAndGet();
            assertEquals("abc123", new ObjectMapper().readTree(exchange.getRequestBody()).path("id").asText());
            var bytes = new java.io.ByteArrayOutputStream();
            try (var zip = new java.util.zip.ZipOutputStream(bytes)) {
                for (String name : List.of("S01E01.chs.srt", "S01E02.chs.srt", "S02E01.chs.srt")) {
                    zip.putNextEntry(new java.util.zip.ZipEntry(name));
                    zip.write(SRT.getBytes());
                    zip.closeEntry();
                }
            }
            exchange.getResponseHeaders().add("X-Subtitle-Name", "Season.zip");
            exchange.sendResponseHeaders(200, bytes.size());
            try (var body = exchange.getResponseBody()) { bytes.writeTo(body); }
        });
        server.start();
        try {
            var subhd = new SubhdSubtitles(java.net.URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                    new ObjectMapper(), auth, library, imports, new SubtitleUploadProperties(), mock(AssrtSubtitles.class));
            var ref = subhd.search("tv", "2", video, false).get(0).id();
            assertThrows(BusinessException.class, () -> subhd.preview("tv", "2", "wrong", ref, false, true));
            assertThrows(BusinessException.class, () -> subhd.preview("tv", "2", video, ref, true, true));
            admin.setId(6L);
            assertThrows(BusinessException.class, () -> subhd.preview("tv", "2", video, ref, false, true));
            admin.setId(5L);
            assertThrows(BusinessException.class, () -> subhd.preview("tv", "2", video, ref, false, true));
            assertEquals(0, downloads.get());
            var initial = subhd.preview("tv", "2", video, ref, false, false);
            Files.writeString(dir.resolve("Show.S01E01.chs.ass"), "existing");
            var fresh = subhd.search("tv", "2", video, false).get(0).id();
            var preview = subhd.preview("tv", "2", video, fresh, false, false);
            assertNotEquals(initial.id(), preview.id());
            assertEquals(1, downloads.get());
            assertEquals(1, preview.files().stream().filter(f -> f.reason().isEmpty()).count());
            var second = dir.resolve("Show.S01E02.zh-CN.srt");
            assertFalse(Files.exists(second));
            assertEquals(1, imports.commit(new Selection(preview.id(), List.of(1))).completed());
            assertEquals(SRT, Files.readString(second));
            assertEquals("existing", Files.readString(dir.resolve("Show.S01E01.chs.ass")));
        } finally { server.stop(0); }
    }

    @Test void numberedPack() throws Exception {
        var bytes = new java.io.ByteArrayOutputStream();
        try (var zip = new java.util.zip.ZipOutputStream(bytes)) {
            for (String name : List.of("WD02.srt","WD01.srt")) {
                zip.putNextEntry(new java.util.zip.ZipEntry(name));
                zip.write(SRT.getBytes());
                zip.closeEntry();
            }
        }
        var preview = imports.preview("tv","2",video,"","zh-TW",
                List.of(new SubhdSubtitles.Download("Liberation.zip",bytes.toByteArray())));
        assertEquals(2,preview.files().size());
        for (var row : preview.files()) {
            assertEquals("Show.S01E" + row.original().substring(2,4) + ".zh-TW.srt",row.target());
        }
        for (var names : List.of(List.of("WD01.srt"),List.of("WD01.srt","WD03.srt"),
                List.of("WD01.srt","WD01.srt"),List.of("WD01.srt","XX02.srt"),List.of("SP01.srt","SP02.srt")))
            assertTrue(NumberedSubtitlePack.episodes(names).isEmpty());
        var rows = new ObjectMapper().readTree("""
                [{"id":5,"native_name":"我的出走日记 2022 全2集","filename":"Liberation.rar","lang":{"desc":"繁"},
                  "filelist":[{"f":"WD02.srt"},{"f":"WD01.srt"}]}]
                """);
        var query = new SubhdSubtitles.Query("我的出走日记","나의 해방일지","2022",1,"1080p",false);
        var hit = AssrtSubtitles.rank(query,rows).get(0);
        assertEquals(2,hit.episodeCount());
        assertFalse(AssrtSubtitles.automaticMatch(query,hit));
    }

    @Test void trustedAliases() throws Exception {
        var tmdb = mock(com.medianexus.orchestrator.integration.tmdb.TmdbClient.class);
        var json = new ObjectMapper();
        var details = json.readTree("""
                {"id":154887,"name":"我的解放日志","original_name":"나의 해방일지","first_air_date":"2022-04-09",
                 "seasons":[{"season_number":1,"episode_count":16}]}
                """);
        when(tmdb.getTvDetails(154887,"zh-CN")).thenReturn(details);
        when(tmdb.getTvDetails(154887,"en-US")).thenReturn(((com.fasterxml.jackson.databind.node.ObjectNode)details).deepCopy().put("name","My Liberation Notes"));
        when(tmdb.getTvAlternativeTitles(154887)).thenReturn(json.readTree("{\"id\":154887}"));
        var catalog = new SubtitleLibrary(auth,emby,new CloudDrive2Properties(),new SeriesReleaseAliases(tmdb),mock(MovieReleaseAliases.class));
        var work = new Work("2","tv","我的出走日记","나의 해방일지","2022","","",154887);
        var aliases = catalog.aliases(work,1);
        var query = new SubhdSubtitles.Query(work.title(),work.original(),work.year(),1,"1080p",false,aliases,"");
        assertEquals(List.of("我的出走日记","我的解放日志","나의 해방일지","My Liberation Notes"),query.terms());
        assertEquals("我的解放日志",json.valueToTree(query).path("terms").path(1).asText());
        assertTrue(catalog.aliases(work,2).isEmpty());
        var rows = json.readTree("""
                [{"id":1,"native_name":"我的解放日志 S01 2022","lang":{"desc":"简"}},
                 {"id":2,"native_name":"我的解放日志 S02","lang":{"desc":"简"}},
                 {"id":3,"native_name":"我的解放日志 S01 1980","lang":{"desc":"简"}}]
                """);
        var hits = AssrtSubtitles.rank(query,rows);
        assertEquals(1,hits.size());
        assertTrue(AssrtSubtitles.automaticMatch(query,hits.get(0)));
        assertNotEquals(AssrtSubtitles.searchKey(query), AssrtSubtitles.searchKey(
                new SubhdSubtitles.Query(work.title(),work.original(),work.year(),1,"1080p",false,aliases,"其他片名")));
    }

    @Test void assrtSeasonAndQuota() throws Exception {
        var q = new SubhdSubtitles.Query("葬送的芙莉莲", "葬送のフリーレン", "2023", 1, "show.strm", true);
        var rows = new ObjectMapper().readTree("""
                [ {"id":1,"filename":"葬送的芙莉莲 第二季.zip","lang":{"desc":"简"}},
                  {"id":2,"filename":"葬送的芙莉莲.rar","filelist":[{"f":"Frieren S2 - 01.ass"}],"lang":{"desc":"简"}},
                  {"id":3,"native_name":"葬送のフリーレン","filelist":[{"f":"01.ass"},{"f":"02.ass"}],"lang":{"desc":"简 日 双语"}},
                  {"id":4,"filename":"葬送的芙莉莲.zip","lang":{"desc":"日"}},
                  {"id":5,"filename":"另一部作品 S01.zip","lang":{"desc":"简"}} ]
                """);
        assertEquals(List.of("3"), AssrtSubtitles.rank(q, rows).stream().map(SubhdSubtitles.Card::id).toList());
        var tv = new SubhdSubtitles.Query("Doctor X：白色黑手党时代", "닥터X", "2026", 1, "S01E01.strm", false);
        var season = new ObjectMapper().readTree("""
                [{"id":669739,"filename":"DoctorX白色黑手党时代KR.2026.NF(中韩双语)全12.zip","lang":{"desc":"简 繁 韩 双语"},
                "filelist":[{"f":"DoctorX白色黑手党时代KR.E01.2026.NF.chs&kor.ass"}]}]
                """);
        assertEquals("669739", AssrtSubtitles.rank(tv, season).get(0).id());
        var service = new AssrtSubtitles("", null, new ObjectMapper());
        var now = java.time.Instant.EPOCH;
        for (int i = 0; i < 5; i++) service.reserve(now);
        assertEquals(429, assertThrows(BusinessException.class, () -> service.reserve(now.plusSeconds(59))).getHttpStatus().value());
        service.reserve(now.plusSeconds(60));
    }

    @Test void ambiguousChineseSubtitlesDoNotPublish() throws Exception {
        var data = new java.io.ByteArrayOutputStream();
        try (var zip = new java.util.zip.ZipOutputStream(data)) {
            for (String name : List.of("A.S01E01.chs.srt", "B.S01E01.chs.srt", "S01E01.cht.srt")) {
                zip.putNextEntry(new java.util.zip.ZipEntry(name));
                zip.write(SRT.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        var outcome = imports.fillMissing(admin, library.work("tv", "2"), java.util.Set.of(video),
                new SubhdSubtitles.Card("1","","剧","简体","0"), new SubhdSubtitles.Download("subs.zip", data.toByteArray()));
        assertEquals(0, outcome.completed());
        assertTrue(imports.list("tv","2").get(0).files().isEmpty());
    }

    @Test void automaticOnlyFillsDeliveredEpisode() throws Exception {
        var work = library.work("tv", "2");
        var streams = (com.fasterxml.jackson.databind.node.ArrayNode) library.videos("tv","2").get(1).source().path("MediaStreams");
        streams.addObject().put("Type","Subtitle").put("IsExternal",false).put("Language","chi");
        var second = imports.list("tv", "2").get(1).id();
        var data = new java.io.ByteArrayOutputStream();
        try (var zip = new java.util.zip.ZipOutputStream(data)) {
            for (String n : List.of("S01E01.chs.srt", "S01E02.chs.srt", "S01E02.cht.srt")) {
                zip.putNextEntry(new java.util.zip.ZipEntry(n));
                zip.write(SRT.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        var file = new SubhdSubtitles.Download("subs.zip", data.toByteArray());
        when(auth.requireCurrentUser()).thenThrow(new AssertionError("后台不得使用登录会话"));
        assertEquals(1, imports.fillMissing(admin, work, java.util.Set.of(second), new SubhdSubtitles.Card("1","","剧","简体","0"), file).completed());
        assertEquals(0, imports.fillMissing(admin, work, java.util.Set.of(second), new SubhdSubtitles.Card("1","","剧","简体","0"), file).completed());
        assertTrue(Files.exists(dir.resolve("Show.S01E02.zh-CN.srt")));
        assertFalse(Files.exists(dir.resolve("Show.S01E02.zh-TW.srt")));
        assertFalse(Files.exists(dir.resolve("Show.S01E01.zh-CN.srt")));
    }

    @Test void karmaUsesSameLanguageAsManualPreview() throws Exception {
        var card = new SubhdSubtitles.Card("1", "", "恶缘", "简体 · Subrip(srt) · 包内 6 个文件", "0");
        var data = new java.io.ByteArrayOutputStream();
        var episodes = new java.util.ArrayList<com.fasterxml.jackson.databind.JsonNode>();
        try (var zip = new java.util.zip.ZipOutputStream(data)) {
            for (int ep = 1; ep <= 6; ep++) {
                String name = "Karma.S01E0" + ep + ".2025.1080p.NF.WEB-DL.x264.DDP.5.1.Atmos-CMCTV";
                var path = Files.writeString(dir.resolve(name + ".strm"), "video");
                var item = new ObjectMapper().createObjectNode().put("SeriesId","2").put("Id","ep"+ep)
                        .put("ParentIndexNumber",1).put("IndexNumber",ep).put("Path",path.toString());
                item.putArray("MediaSources").addObject().put("Id","s"+ep).put("Path","/cloud/video.mp4");
                episodes.add(item);
                zip.putNextEntry(new java.util.zip.ZipEntry(name + ".srt"));
                zip.write(SRT.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        when(emby.subtitleItems(isNull(),eq("2"),eq("Episode"),anyString())).thenReturn(episodes);
        var ids = imports.list("tv","2").stream().map(v -> v.id()).collect(java.util.stream.Collectors.toSet());
        var pack = new SubhdSubtitles.Download("subs.zip", data.toByteArray());
        var provider = mock(AssrtSubtitles.class);
        when(provider.search(any())).thenReturn(List.of(card));
        when(provider.download(eq(card), anyLong())).thenReturn(pack);
        var service = new SubhdSubtitles(java.net.URI.create("http://127.0.0.1"), new ObjectMapper(), auth, library,
                imports, new SubtitleUploadProperties(), provider);
        var firstId = ids.iterator().next();
        var ref = service.search("tv","2",firstId,true).get(0).id();
        var preview = service.preview("tv","2",firstId,ref,true,true);
        assertEquals(6, preview.files().size());
        var work = library.work("tv","2");
        var mixed = new SubhdSubtitles.Card("2","","恶缘","简体 繁体","0");
        assertEquals(0, imports.fillMissing(admin, work, ids, mixed, pack).completed());
        assertEquals(6, imports.fillMissing(admin, work, ids, card, pack).completed());
        for (var row : preview.files()) {
            assertEquals("zh-CN", row.language());
            assertTrue(Files.exists(dir.resolve(row.target())));
        }
    }

    @Test void assrtSeasonReuse() throws Exception {
        var provider = mock(AssrtSubtitles.class);
        when(provider.search(any())).thenReturn(List.of(new SubhdSubtitles.Card("1", "", "剧 S01", "简体", "0")));
        var service = new SubhdSubtitles(java.net.URI.create("http://127.0.0.1"), new ObjectMapper(), auth, library,
                imports, new SubtitleUploadProperties(), provider);
        var other = imports.list("tv","2").get(1).id();
        var firstTicket = service.search("tv", "2", video, true).get(0).id();
        var secondTicket = service.search("tv", "2", other, true).get(0).id();
        verify(provider).search(any());
        assertNotEquals(firstTicket, secondTicket);
        assertThrows(BusinessException.class, () -> service.preview("tv", "2", other, firstTicket, true, true));
        verify(provider, never()).download(any(), anyLong());
        var hd = new SubhdSubtitles.Query("剧", "", "", 1, "S01E01.NF.1080p.WEB-DL", false);
        var next = new SubhdSubtitles.Query("剧", "", "", 1, "S01E02.nf.1080P.web-dl", false);
        var uhd = new SubhdSubtitles.Query("剧", "", "", 1, "S01E02.NF.2160p.WEB-DL", false);
        assertEquals(AssrtSubtitles.searchKey(hd), AssrtSubtitles.searchKey(next));
        assertNotEquals(AssrtSubtitles.searchKey(hd), AssrtSubtitles.searchKey(uhd));
    }

    @Test void assrtReuse() throws Exception {
        var provider = mock(AssrtSubtitles.class);
        var card = new SubhdSubtitles.Card("665789", "", "剧 S01", "简体 · SRT", "0");
        when(provider.search(any())).thenReturn(List.of(card));
        when(provider.download(eq(card), anyLong())).thenReturn(new SubhdSubtitles.Download("S01E02.chs.srt", SRT.getBytes()));
        var service = new SubhdSubtitles(java.net.URI.create("http://127.0.0.1"), new ObjectMapper(), auth, library,
                imports, new SubtitleUploadProperties(), provider);
        for (long owner : new long[]{5,5,6}) {
            admin.setId(owner);
            var ref = service.search("tv", "2", video, true).get(0).id();
            var result = service.preview("tv", "2", video, ref, true, true);
            assertEquals("Show.S01E02.zh-CN.srt", result.files().get(0).target());
        }
        verify(provider, times(2)).search(any());
        verify(provider, times(2)).download(eq(card), anyLong());
        assertFalse(Files.exists(dir.resolve("Show.S01E02.zh-CN.srt")));
    }

    @Test void replaceAndDelete() throws Exception {
        Path existing = Files.writeString(dir.resolve("Show.S01E01.chs.ass"), "before");
        Path other = Files.writeString(dir.resolve("Show.S01E01.en.srt"), "other");
        var file = imports.list("tv","2").get(0).files().get(0);
        var p = imports.preview("tv","2",video,file.id(),"und",List.of(sub("a.srt")));
        assertEquals(1, imports.commit(new Selection(p.id(),List.of(0))).completed());
        assertFalse(Files.exists(existing));
        var updated = imports.list("tv","2").get(0).files().get(0);
        assertEquals(SRT, Files.readString(Path.of(updated.path())));
        assertThrows(BusinessException.class, () -> imports.delete("tv","2",video,file.id()));
        imports.delete("tv","2",video,updated.id());
        assertFalse(Files.exists(Path.of(updated.path())));
        assertEquals("other", Files.readString(other));
        assertTrue(Files.exists(first));
    }

    @Test void staleOrUnauthorized() throws Exception {
        var p = imports.preview("tv","2",video,"","zh-CN",List.of(sub("01.srt")));
        Files.writeString(dir.resolve("Show.S01E01.chs.ass"),"late");
        assertThrows(BusinessException.class, () -> imports.commit(new Selection(p.id(),List.of(0))));
        assertFalse(Files.exists(dir.resolve("Show.S01E01.zh-CN.srt")));
        Files.createSymbolicLink(dir.resolve("Show.S01E01.en.srt"),first);
        assertEquals(1,imports.list("tv","2").get(0).files().size());
        admin.setRole("USER");
        when(auth.requireAdminUser()).thenThrow(new BusinessException(ErrorCode.FORBIDDEN));
        assertThrows(BusinessException.class, () -> imports.delete("tv","2",video,"id"));
        assertThrows(BusinessException.class, () -> library.list("all","",1));
        admin.setEmbyUserId("u");
        assertEquals(0, library.list("all","",1).total());
        verify(emby).subtitleItems(eq("u"),eq("1"),eq("Series"),anyString());
    }

    @Test void movieVersions() throws Exception {
        Files.writeString(dir.resolve("Movie.strm"), "a");
        Files.writeString(dir.resolve("Movie.4K.strm"), "b");
        Files.writeString(dir.resolve("Movie.4K.zh-CN.srt"), "existing");
        var json = new ObjectMapper();
        var film = json.createObjectNode().put("Name","影片").put("Id","3").put("Type","Movie")
                .put("ProductionYear",2001).put("OriginalTitle","Movie").put("Path",dir.resolve("Movie.strm").toString());
        var sources = film.putArray("MediaSources");
        sources.addObject().put("Id","3").put("Path","/cloud/Movie.mkv");
        sources.addObject().put("Id","4").put("Path",dir.resolve("Movie.4K.strm").toString());
        when(emby.listLibraries()).thenReturn(List.of(new EmbyLibrary("5","Movies",List.of(dir.toString()))));
        when(emby.subtitleItems(isNull(),eq("5"),eq("Movie"),anyString())).thenReturn(List.of(film));
        when(emby.subtitleMovie(null,"3")).thenReturn(film);
        assertEquals(1,library.list("all","movie",1).total());
        var versions = imports.list("movies","3");
        assertEquals(2,versions.size());
        var standard = versions.stream().filter(v -> v.name().equals("Movie.strm")).findFirst().orElseThrow();
        assertTrue(standard.files().isEmpty());
        var p = imports.preview("movies","3",standard.id(),"","zh-CN",List.of(sub("film.srt")));
        assertEquals(1,imports.commit(new Selection(p.id(),List.of(0))).completed());
        assertEquals("existing", Files.readString(dir.resolve("Movie.4K.zh-CN.srt")));
        assertEquals(SRT, Files.readString(dir.resolve("Movie.zh-CN.srt")));
    }

    @Test void registeredRootAlias() throws Exception {
        Path actual = Files.createDirectory(dir.resolve("media-b"));
        Path alias = Files.createSymbolicLink(dir.resolve("account-id"), actual);
        Path file = Files.writeString(actual.resolve("Film.strm"), "video");
        var json = new ObjectMapper();
        var film = json.createObjectNode().put("Name","影片").put("Id","3").put("Type","Movie")
                .put("Path",alias.resolve("Film.strm").toString());
        var source = film.putArray("MediaSources").addObject().put("Id","mediasource_3").put("Path","/cloud/file.mkv");
        source.putArray("MediaStreams").addObject().put("Type","Subtitle").put("IsExternal",true)
                .put("Index",2).put("Path",alias.resolve("Film.zh-CN.srt").toString());
        when(emby.listLibraries()).thenReturn(List.of(new EmbyLibrary("5","Movies",List.of(alias.toString()))));
        when(emby.subtitleItems(isNull(),eq("5"),eq("Movie"),anyString())).thenReturn(List.of(film));
        when(emby.subtitleMovie(null,"3")).thenReturn(film);
        var v = imports.list("movies","3").get(0);
        var p = imports.preview("movies","3",v.id(),"","zh-CN",List.of(sub("film.srt")));
        imports.commit(new Selection(p.id(),List.of(0)));
        assertEquals(SRT, Files.readString(actual.resolve("Film.zh-CN.srt")));
        verify(emby).notifyMediaCreated(List.of(alias.resolve("Film.zh-CN.srt").toString()));
        when(emby.matchesTrack(eq("3"),eq("mediasource_3"),eq(2),eq("srt"),any())).thenReturn(true);
        var subtitle = imports.check("movies","3",v.id(),false).get(0).files().get(0);
        assertTrue(subtitle.readable());
        imports.delete("movies","3",v.id(),subtitle.id());
        assertTrue(Files.exists(file));
        assertFalse(Files.exists(actual.resolve("Film.zh-CN.srt")));
        Files.createSymbolicLink(actual.resolve("child"),dir);
        film.put("Path",alias.resolve("child/Show.S01E01.strm").toString());
        assertThrows(BusinessException.class, () -> imports.list("movies","3"));
        Files.delete(alias);
        Files.createSymbolicLink(alias,dir.getParent());
        film.put("Path",alias.resolve(dir.getFileName()).resolve("Show.S01E01.strm").toString());
        assertThrows(BusinessException.class, () -> imports.list("movies","3"));
    }

    @Test void isolateDuplicateSeries() throws Exception {
        var json = new ObjectMapper();
        var a = json.createObjectNode().put("Id","11").put("Name","同名剧").put("Type","Series").put("Path",dir.toString());
        var b = a.deepCopy().put("Id","12");
        when(emby.subtitleItems(isNull(),eq("1"),eq("Series"),anyString())).thenReturn(List.of(a,b));
        var works = library.list("all","同名剧",1).items();
        assertNotEquals(works.get(0).source(),works.get(1).source());
        var one = json.createObjectNode().put("SeriesId","11").put("Id","a").put("ParentIndexNumber",1)
                .put("IndexNumber",1).put("Path",first.toString());
        one.putArray("MediaSources").addObject().put("Id","mediasource_a");
        var two = one.deepCopy().put("SeriesId","12").put("Id","b").put("Path",dir.resolve("Show.S01E02.strm").toString());
        when(emby.subtitleItems(isNull(),eq("11"),eq("Episode"),anyString())).thenReturn(List.of(one,two));
        var selected = imports.list("tv","11");
        assertEquals(1, selected.size());
        assertEquals(first.getFileName().toString(), selected.get(0).name());
        var p = imports.preview("tv","11",selected.get(0).id(),"","zh-CN",List.of(sub("01.srt")));
        assertTrue(p.files().get(0).reason().isEmpty());
    }

    @Test void manualSelectionUsesVisibleSeriesAndAllDeliveredPaths() {
        assertEquals("2", library.manualSelection("tv", "旧名", "2", List.of()).workId());
        var json = new ObjectMapper();
        when(emby.listLibraries()).thenReturn(List.of(new EmbyLibrary("7", "Anime", List.of("/anime"))));
        when(emby.subtitleItems(isNull(), eq("7"), eq("Series"), anyString())).thenReturn(List.of(
                json.createObjectNode().put("Id","12").put("Name","库名").put("Type","Series").put("Path","/anime/a"),
                json.createObjectNode().put("Id","13").put("Name","库名").put("Type","Series").put("Path","/anime/ab"),
                json.createObjectNode().put("Id","14").put("Name","季").put("Type","Season").put("Path","/anime/ab/S01")));
        var match = library.manualSelection("anime", "任务长标题", null, List.of("/anime/ab/S01/1.strm", "/anime/ab/S01/2.strm"));
        assertEquals("13", match.workId());
        assertEquals("库名", match.page().items().get(0).title());
        verify(emby, times(1)).subtitleItems(isNull(), eq("7"), eq("Series"), anyString());
        var conflict = library.manualSelection("anime", "库名", null, List.of("/anime/a/1.strm", "/anime/ab/2.strm"));
        assertEquals("", conflict.workId());
        assertEquals(2, conflict.page().total());
        assertEquals("", library.manualSelection("anime", "库名", "14", List.of()).workId());
    }

    @Test void deliveryChecksIdAndPathTogether() {
        var paths = List.of(first.toString());
        var selected = library.deliveredWork(admin, "tv", paths, "2");
        assertEquals("2", selected.work().id());
        assertEquals(2, selected.videos().size());
        assertThrows(BusinessException.class, () -> library.deliveredWork(admin, "tv", paths, "ep1"));
        assertThrows(BusinessException.class, () -> library.deliveredWork(admin, "tv", List.of("/other/v.strm"), "2"));
        assertEquals("2", library.deliveredWork(admin, "tv", paths, null).work().id());
    }
}
