package com.medianexus.orchestrator.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.config.OpenListProperties;
import com.medianexus.orchestrator.config.SubtitleUploadProperties;
import com.medianexus.orchestrator.controller.SubtitleUploadController;
import com.medianexus.orchestrator.dto.subtitle.SubtitleCommitRequest;
import com.medianexus.orchestrator.dto.subtitle.SubtitleCommitRequest.Selection;
import com.medianexus.orchestrator.integration.openlist.OpenListClient;
import com.medianexus.orchestrator.integration.openlist.OpenListFileInfo;
import com.medianexus.orchestrator.mapper.SubtitleUploadMapper;
import com.medianexus.orchestrator.mapper.SubtitleUploadLogMapper;
import com.medianexus.orchestrator.model.SubtitleUpload;
import com.medianexus.orchestrator.model.User;
import com.medianexus.orchestrator.support.IngestTargetFixtures;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.TimeUnit;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class SubtitlePreparationServiceTest {
    private final OpenListClient openList = mock(OpenListClient.class);
    private final SubtitleUploadMapper uploads = mock(SubtitleUploadMapper.class);
    private final AuthService auth = mock(AuthService.class);
    private final AutoSymlinkRefreshService as = mock(AutoSymlinkRefreshService.class);
    private final MovieSeriesFileRenameService rename = mock(MovieSeriesFileRenameService.class);
    private final SubtitleArchiveExtractor extractor = new SubtitleArchiveExtractor(new SubtitleUploadProperties());
    private final QueueExecutor executor = new QueueExecutor();
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final OpenListProperties properties = new OpenListProperties();
    private final SubtitleUploadService service = new SubtitleUploadService(uploads, mock(SubtitleUploadLogMapper.class), openList,
            properties, rename, auth, extractor, new SubtitleFilenamePlanner(), json, as, executor, new IngestTargetFixtures().registry);
    private final SubtitleUploadController controller = new SubtitleUploadController(service);
    private final User owner = new User();
    private List<OpenListFileInfo> remote;
    private static final String MOVIE = "/movies/Movie (2024)";

    @BeforeEach
    void setup() {
        org.springframework.test.util.ReflectionTestUtils.setField(service, "replacementCheck", mock(SubtitleReplacementCheck.class));
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), SubtitleUpload.class);
        owner.setId(1L);
        owner.setRole("USER");
        when(auth.requireCurrentUser()).thenReturn(owner);
        properties.setMovieRootPath("/movies");
        properties.setTvRootPath("/tv");
        when(openList.normalizePath(anyString())).thenAnswer(call -> call.getArgument(0));
        when(openList.joinPath(anyString(), anyString())).thenAnswer(call -> call.getArgument(0) + "/" + call.getArgument(1));
        when(openList.pathExists(anyString())).thenReturn(true);
        when(rename.movieFolderName("Movie", 2024)).thenReturn("Movie (2024)");
        when(rename.seriesFolderName("Show")).thenReturn("Show");
        when(rename.seasonFolderName(1)).thenReturn("Season 01");
        when(rename.isVideo(anyString())).thenAnswer(call -> ((String) call.getArgument(0)).endsWith(".mkv"));
        when(rename.episodeNumber(anyString(), anyInt())).thenAnswer(call -> {
            String name = call.getArgument(0);
            return name.contains("S01E01") ? Optional.of(1) : Optional.empty();
        });
        remote = new ArrayList<>(List.of(video("Actual.mkv", 100L)));
        when(openList.listFiles(anyString(), eq(true))).thenAnswer(call -> List.copyOf(remote));
        when(as.refreshAfterSubtitleUpload(anyString(), anyString())).thenReturn(
                new AutoSymlinkRefreshService.RefreshOutcome(AutoSymlinkRefreshService.Status.SUBMITTED, "AS 已提交", null));
    }

    @org.junit.jupiter.api.AfterEach
    void cleanup() throws Exception {
        var field = SubtitleUploadService.class.getDeclaredField("preparations");
        field.setAccessible(true);
        @SuppressWarnings("unchecked") Map<String, Object> pending = (Map<String, Object>) field.get(service);
        for (String id : List.copyOf(pending.keySet())) expire(id);
    }

    @Test
    void controllerPreviewCommitAndCheckActuallyWriteOnlySelectedFileAndCleanLocal() throws Exception {
        byte[] zip = SubtitleArchiveExtractorTest.zip(Map.of("简体/01.srt", SubtitleArchiveExtractorTest.SRT,
                "繁体/01.srt", SubtitleArchiveExtractorTest.SRT), StandardCharsets.UTF_8);
        var preview = controller.prepare(SubtitleArchiveExtractorTest.upload("original.zip", zip), "movie", "Movie", null, 2024, null, null, "unknown").data();
        assertThat(preview.files()).hasSize(2).allMatch(file -> file.status().equals("READY"));
        verifyNoInteractions(uploads, as);
        String serialized = json.writeValueAsString(preview);
        assertThat(serialized).contains("expires_at", "target_path", "language_source", "episode_number", "skipped_entries");
        assertThat(json.readTree(serialized).path("expires_at").isTextual()).isTrue();
        var selected = preview.files().stream().filter(file -> file.language().equals("chs")).findFirst().orElseThrow();
        var response = controller.commit(preview.id(), new SubtitleCommitRequest(List.of(new Selection(selected.id(), null, null)), false)).data();
        assertThat(response.files()).extracting(file -> file.finalName()).containsExactly("Actual.zh-CN.srt");
        assertThat(response.sourceFileName()).isEqualTo("original.zip");
        verify(openList, never()).uploadFile(any(), anyString(), anyBoolean());
        executor.runNext();
        var local = org.mockito.ArgumentCaptor.forClass(Path.class);
        verify(openList).uploadFile(local.capture(), eq(MOVIE + "/Actual.zh-CN.srt"), eq(false));
        assertThat(Files.exists(local.getValue().getParent())).isFalse();
        verify(as).refreshAfterSubtitleUpload("MOVIE", MOVIE);
        assertThatThrownBy(() -> service.commit(preview.id(), new SubtitleCommitRequest(List.of(new Selection(selected.id(), null, null)), false)))
                .isInstanceOf(BusinessException.class);
        var saved = org.mockito.ArgumentCaptor.forClass(SubtitleUpload.class);
        verify(uploads).insert(saved.capture());
        when(uploads.selectById(response.id())).thenReturn(saved.getValue());
        remote.add(new OpenListFileInfo("Actual.zh-CN.srt", (long) SubtitleArchiveExtractorTest.SRT.length, false, null));
        assertThat(controller.check(response.id()).data().status()).isEqualTo("COMPLETE");
        assertThat(service.checkUpload(response.id()).output().status()).isEqualTo("UNAVAILABLE");
        remote.set(1, new OpenListFileInfo("Actual.zh-CN.srt", null, false, null));
        assertThat(service.checkUpload(response.id()).status()).isEqualTo("PENDING");
    }

    @Test
    void rejectsOwnerMismatchDuplicateForgedIdUnsafeVideoAndEmptySelection() {
        var preview = prepare();
        User other = new User(); other.setId(2L);
        when(auth.requireCurrentUser()).thenReturn(other);
        assertThatThrownBy(() -> service.commit(preview.id(), request("0", null, false))).isInstanceOf(BusinessException.class);
        when(auth.requireCurrentUser()).thenReturn(owner);
        assertThatThrownBy(() -> service.commit(preview.id(), new SubtitleCommitRequest(List.of(), false))).hasMessageContaining("至少");
        assertThatThrownBy(() -> service.commit(preview.id(), new SubtitleCommitRequest(List.of(new Selection("0", null, null), new Selection("0", null, null)), false)))
                .hasMessageContaining("重复");
        assertThatThrownBy(() -> service.commit(preview.id(), request("../0", null, false))).hasMessageContaining("ID 无效");
        assertThatThrownBy(() -> service.commit(preview.id(), request("0", "../Actual.mkv", false))).hasMessageContaining("实际视频");
        verifyNoInteractions(uploads);
    }

    @Test
    void requiresExplicitVideoForMultipleMoviesAndAllowsLanguageOverride() {
        remote.add(video("Other.mkv", 900L));
        var preview = prepare();
        assertThat(preview.files().get(0).status()).isEqualTo("AMBIGUOUS");
        assertThatThrownBy(() -> service.commit(preview.id(), request("0", null, false))).hasMessageContaining("实际视频");
        var response = service.commit(preview.id(), new SubtitleCommitRequest(List.of(new Selection("0", "cht", "Actual.mkv")), false));
        assertThat(response.files().get(0).finalName()).isEqualTo("Actual.zh-TW.srt");
        executor.runNext();
    }

    @Test
    void duplicateEpisodeIsAmbiguousAndNumeric00StaysUnmatched() throws Exception {
        remote = new ArrayList<>(List.of(video("Show.S01E01.mkv", 100L), video("Show.S01E01.alt.mkv", 900L)));
        var preview = service.prepare(SubtitleArchiveExtractorTest.upload("season.zip", SubtitleArchiveExtractorTest.zip(
                Map.of("01.srt", SubtitleArchiveExtractorTest.SRT, "00.srt", SubtitleArchiveExtractorTest.SRT), StandardCharsets.UTF_8)),
                "series", "Show", null, null, 1, null, "unknown");
        assertThat(preview.files().stream().filter(file -> file.originalName().equals("01.srt")).findFirst().orElseThrow().status()).isEqualTo("AMBIGUOUS");
        var zero = preview.files().stream().filter(file -> file.originalName().equals("00.srt")).findFirst().orElseThrow();
        assertThat(zero.status()).isEqualTo("UNMATCHED");
        assertThat(zero.episodeNumber()).isNull();
        expire(preview.id());
    }

    @Test
    void stalePreviewCannotOverwriteNewFileEvenWithOverwriteTrue() {
        var preview = prepare();
        remote.add(new OpenListFileInfo("Actual.zh-CN.srt", 44L, false, null));
        assertConflict(() -> service.commit(preview.id(), request("0", null, true)));
        verifyNoInteractions(uploads);
    }

    @Test
    void videoChangeAndConcurrentReplayAreRejectedAndExpiryCleans() throws Exception {
        var preview = prepare();
        remote.set(0, video("Actual.mkv", 999L));
        assertConflict(() -> service.commit(preview.id(), request("0", null, false)));
        remote.set(0, video("Actual.mkv", 100L));
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var calls = pool.invokeAll(List.<java.util.concurrent.Callable<Boolean>>of(() -> tryCommit(preview.id()), () -> tryCommit(preview.id())));
            assertThat(calls.stream().filter(call -> { try { return call.get(); } catch (Exception exception) { throw new RuntimeException(exception); } }).count()).isEqualTo(1);
        } finally { pool.shutdownNow(); }
        executor.runNext();
        var expires = prepare();
        expire(expires.id());
        assertThatThrownBy(() -> service.commit(expires.id(), request("0", null, false))).hasMessageContaining("过期");
    }

    @Test
    void previewCommitRefusesOverwriteWhenRemoteVersionCannotBeVerified() {
        remote.add(new OpenListFileInfo("Actual.zh-CN.srt", 44L, false, null));
        var preview = prepare();
        assertThat(preview.files().get(0).conflictReason()).isEqualTo("REMOTE_EXISTS");
        assertConflict(() -> service.commit(preview.id(), request("0", null, false)));
        assertConflict(() -> service.commit(preview.id(), request("0", null, true)));
        verify(openList, never()).uploadFile(any(), anyString(), anyBoolean());
        verify(openList, never()).remove(anyString(), anyList());
    }

    @Test
    void crossFormatReplacementRequiresExplicitOldCandidateAndWritesNewExtension() throws Exception {
        remote.add(new OpenListFileInfo("Actual.zh-CN.ass", 44L, false, MOVIE, "old-ass"));
        var preview = prepare();
        var file = json.readTree(json.writeValueAsString(preview)).path("files").get(0);
        assertThat(file.path("replacement_candidates").toString()).isEqualTo("[\"Actual.zh-CN.ass\"]");
        assertThat(file.path("status").asText()).isEqualTo("CONFLICT");
        var request = json.readValue("{\"files\":[{\"id\":\"0\",\"overwrite\":true,\"replace_name\":\"Actual.zh-CN.ass\"}]}", SubtitleCommitRequest.class);
        var response = service.commit(preview.id(), request);
        assertThat(response.files().get(0).finalName()).isEqualTo("Actual.zh-CN.srt");
        executor.runNext();
        verify(openList).replaceSubtitle(any(), eq(MOVIE + "/Actual.zh-CN.srt"), eq(MOVIE + "/Actual.zh-CN.ass"), eq("old-ass"));
        verify(openList, never()).uploadFile(any(), anyString(), anyBoolean());
    }

    @Test
    void crossFormatRejectsStaleOldObjectAndOccupiedNewName() throws Exception {
        remote.add(new OpenListFileInfo("Actual.zh-CN.ass", 44L, false, MOVIE, "old-ass"));
        var preview = prepare();
        var request = json.readValue("{\"files\":[{\"id\":\"0\",\"overwrite\":true,\"replace_name\":\"Actual.zh-CN.ass\"}]}", SubtitleCommitRequest.class);
        remote.set(1, new OpenListFileInfo("Actual.zh-CN.ass", 44L, false, MOVIE, "other-id"));
        String staleId = preview.id();
        assertConflict(() -> service.commit(staleId, request));
        expire(staleId);
        remote.add(new OpenListFileInfo("Actual.zh-CN.srt", 44L, false, MOVIE, "existing-srt"));
        var occupied = prepare();
        assertConflict(() -> service.commit(occupied.id(), request));
        var forged = json.readValue("{\"files\":[{\"id\":\"0\",\"overwrite\":true,\"replace_name\":\"../other.ass\"}]}", SubtitleCommitRequest.class);
        assertConflict(() -> service.commit(occupied.id(), forged));
        verifyNoInteractions(uploads);
    }

    @Test
    void sameNameSameSizeVideoWithDifferentIdentityRequiresNewPreview() {
        remote.set(0, new OpenListFileInfo("Actual.mkv", 100L, false, MOVIE, "video-old"));
        var preview = prepare();
        remote.set(0, new OpenListFileInfo("Actual.mkv", 100L, false, MOVIE, "video-new"));
        assertConflict(() -> service.commit(preview.id(), request("0", null, false)));
        verifyNoInteractions(uploads);
    }

    @Test
    void perFileReplacementRejectsSameNameSameSizeIdentityDrift() throws Exception {
        remote.add(new OpenListFileInfo("Actual.zh-CN.srt", 44L, false, MOVIE, "old-id"));
        var preview = prepare();
        var request = json.readValue("{\"files\":[{\"id\":\"0\",\"overwrite\":true}]}", SubtitleCommitRequest.class);
        remote.set(1, new OpenListFileInfo("Actual.zh-CN.srt", 44L, false, MOVIE, "other-id"));
        assertConflict(() -> service.commit(preview.id(), request));
        verifyNoInteractions(uploads);
    }

    @Test
    void perFileReplacementUploadsOnlyAuthorizedConflict() throws Exception {
        remote.add(new OpenListFileInfo("Actual.zh-CN.srt", 44L, false, MOVIE, "old-id"));
        var preview = service.prepare(SubtitleArchiveExtractorTest.upload("mixed.zip", SubtitleArchiveExtractorTest.zip(
                Map.of("a.chs.srt", SubtitleArchiveExtractorTest.SRT, "b.cht.srt", SubtitleArchiveExtractorTest.SRT), StandardCharsets.UTF_8)),
                "movie", "Movie", null, 2024, null, null, "unknown");
        var existing = preview.files().stream().filter(file -> file.language().equals("chs")).findFirst().orElseThrow();
        var fresh = preview.files().stream().filter(file -> file.language().equals("cht")).findFirst().orElseThrow();
        var request = json.readValue("{\"files\":[{\"id\":\"" + existing.id() + "\",\"overwrite\":true},{\"id\":\"" + fresh.id() + "\"}]}", SubtitleCommitRequest.class);
        var response = service.commit(preview.id(), request);
        assertThat(response.overwriteEnabled()).isTrue();
        executor.runNext();
        verify(openList).replaceFile(any(), eq(MOVIE + "/Actual.zh-CN.srt"), eq("old-id"));
        verify(openList).uploadFile(any(), eq(MOVIE + "/Actual.zh-TW.srt"), eq(false));
        verify(openList, never()).uploadFile(any(), anyString(), eq(true));
    }

    @Test
    void replacementAuthorizationCannotMoveToAnotherLanguageOrNewFile() {
        var ready = prepare();
        assertConflict(() -> service.commit(ready.id(), new SubtitleCommitRequest(List.of(new Selection("0", null, null, true)), false)));
        remote.add(new OpenListFileInfo("Actual.zh-CN.srt", 44L, false, MOVIE, "old-id"));
        var preview = prepare();
        assertConflict(() -> service.commit(preview.id(), new SubtitleCommitRequest(List.of(new Selection("0", "cht", null, true)), false)));
        verifyNoInteractions(uploads);
    }

    @Test
    void queuedReplacementRefusesObjectChangeBeforeAnyUpload() {
        remote.add(new OpenListFileInfo("Actual.zh-CN.srt", 44L, false, MOVIE, "old-id"));
        var preview = prepare();
        service.commit(preview.id(), new SubtitleCommitRequest(List.of(new Selection("0", null, null, true)), false));
        remote.set(1, new OpenListFileInfo("Actual.zh-CN.srt", 44L, false, MOVIE, "other-id"));
        executor.runNext();
        verify(openList, never()).replaceFile(any(), anyString(), anyString());
        verify(openList, never()).uploadFile(any(), anyString(), anyBoolean());
    }

    @Test
    void perFileReplacementRefusesMissingIdentityDirectoryAndDuplicateObjects() throws Exception {
        for (var existing : List.of(
                new OpenListFileInfo("Actual.zh-CN.srt", 44L, false, MOVIE),
                new OpenListFileInfo("Actual.zh-CN.srt", 44L, true, MOVIE, "directory"))) {
            remote = new ArrayList<>(List.of(video("Actual.mkv", 100L), existing));
            var preview = prepare();
            assertConflict(() -> service.commit(preview.id(), new SubtitleCommitRequest(List.of(new Selection("0", null, null, true)), false)));
            expire(preview.id());
        }
        remote = new ArrayList<>(List.of(video("Actual.mkv", 100L),
                new OpenListFileInfo("Actual.zh-CN.srt", 44L, false, MOVIE, "one"),
                new OpenListFileInfo("Actual.zh-CN.srt", 44L, false, MOVIE, "two")));
        var preview = prepare();
        assertConflict(() -> service.commit(preview.id(), new SubtitleCommitRequest(List.of(new Selection("0", null, null, true)), false)));
        verifyNoInteractions(uploads);
    }

    @Test
    void sameTargetNamesCannotBeCommittedTogetherAndCapacityIsBounded() throws Exception {
        var preview = service.prepare(SubtitleArchiveExtractorTest.upload("duplicates.zip", SubtitleArchiveExtractorTest.zip(
                Map.of("a.chs.srt", SubtitleArchiveExtractorTest.SRT, "b.chs.srt", SubtitleArchiveExtractorTest.SRT), StandardCharsets.UTF_8)),
                "movie", "Movie", null, 2024, null, null, "unknown");
        assertThat(preview.files()).allMatch(file -> file.status().equals("CONFLICT"));
        assertThatThrownBy(() -> service.commit(preview.id(), new SubtitleCommitRequest(
                List.of(new Selection("0", null, null), new Selection("1", null, null)), false))).hasMessageContaining("重复");
        assertThat(preview.files()).allMatch(file -> "DUPLICATE_CANDIDATE".equals(file.conflictReason()));
        service.commit(preview.id(), request("0", null, false));
        executor.runNext();
        List<String> ids = new ArrayList<>();
        for (int index = 0; index < 8; index++) ids.add(prepare().id());
        assertConflict(this::prepare);
        for (String id : ids) expire(id);
    }
    @Test
    void legacyUploadDoesNotAutoMatchZeroButAcceptsNumericPositiveEpisode() {
        remote = new ArrayList<>(List.of(video("Show.S01E01.mkv", 100L)));
        when(openList.listFiles(anyString())).thenAnswer(call -> List.copyOf(remote));
        service.uploadSubtitle(SubtitleArchiveExtractorTest.upload("00.chs.srt", SubtitleArchiveExtractorTest.SRT),
                "series", "Show", null, null, 1, false, null);
        executor.runNext();
        verify(openList, never()).uploadFile(any(), anyString(), anyBoolean());
        service.uploadSubtitle(SubtitleArchiveExtractorTest.upload("01.chs.srt", SubtitleArchiveExtractorTest.SRT),
                "series", "Show", null, null, 1, false, null);
        executor.runNext();
        verify(openList).uploadFile(any(), eq("/tv/Show/Season 01/Show.S01E01.zh-CN.srt"), eq(false));
    }


    @Test
    void failedCleanupDoesNotSkipRemainingUploadedFiles() throws Exception {
        byte[] zip = SubtitleArchiveExtractorTest.zip(Map.of(
                "a.chs.srt", SubtitleArchiveExtractorTest.SRT,
                "b.cht.srt", SubtitleArchiveExtractorTest.SRT,
                "c.eng.srt", SubtitleArchiveExtractorTest.SRT,
                "d.jpn.srt", SubtitleArchiveExtractorTest.SRT), StandardCharsets.UTF_8);
        var preview = service.prepare(SubtitleArchiveExtractorTest.upload("batch.zip", zip),
                "movie", "Movie", null, 2024, null, null, "unknown");
        remote.addAll(List.of(video("B.mkv", 100L), video("C.mkv", 100L), video("D.mkv", 100L)));
        expire(preview.id());
        preview = service.prepare(SubtitleArchiveExtractorTest.upload("batch.zip", zip),
                "movie", "Movie", null, 2024, null, null, "unknown");
        var selections = new ArrayList<Selection>();
        for (int i = 0; i < preview.files().size(); i++)
            selections.add(new Selection(preview.files().get(i).id(), "chs", remote.get(i).name()));
        service.commit(preview.id(), new SubtitleCommitRequest(selections, false));
        var written = new ArrayList<String>();
        doAnswer(call -> {
            if (written.size() == 3) throw new IllegalStateException("fourth upload refused");
            written.add(call.getArgument(1));
            return null;
        }).when(openList).uploadFile(any(), anyString(), eq(false));
        var cleaned = new ArrayList<String>();
        when(openList.cleanupUploadedFile(anyString())).thenAnswer(call -> {
            cleaned.add(call.getArgument(0));
            if (cleaned.size() == 1) throw new IllegalStateException("first cleanup refused");
            return true;
        });
        executor.runNext();
        assertThat(written).hasSize(3);
        assertThat(cleaned).containsExactlyElementsOf(written);
    }

    private com.medianexus.orchestrator.dto.subtitle.response.SubtitlePreparationResponse prepare() {
        return service.prepare(SubtitleArchiveExtractorTest.upload("movie.chs.srt", SubtitleArchiveExtractorTest.SRT),
                "movie", "Movie", null, 2024, null, null, "unknown");
    }

    private boolean tryCommit(String id) {
        try { service.commit(id, request("0", null, false)); return true; }
        catch (BusinessException exception) { return false; }
    }

    private void expire(String id) throws Exception {
        var field = SubtitleUploadService.class.getDeclaredField("preparations");
        field.setAccessible(true);
        @SuppressWarnings("unchecked") Map<String, Object> map = (Map<String, Object>) field.get(service);
        Object preparation = map.get(id);
        var components = preparation.getClass().getRecordComponents();
        Object[] arguments = new Object[components.length];
        Class<?>[] types = new Class<?>[components.length];
        Path directory = null;
        for (int index = 0; index < components.length; index++) {
            var accessor = components[index].getAccessor(); accessor.setAccessible(true);
            arguments[index] = accessor.invoke(preparation);
            types[index] = components[index].getType();
            if (components[index].getName().equals("expiresAt")) arguments[index] = Instant.EPOCH;
            if (arguments[index] instanceof SubtitleArchiveExtractor.ExtractedSubtitlePackage extracted) directory = extracted.workDir();
        }
        var constructor = preparation.getClass().getDeclaredConstructor(types); constructor.setAccessible(true);
        map.put(id, constructor.newInstance(arguments));
        service.expirePreparations();
        assertThat(map).doesNotContainKey(id);
        assertThat(Files.exists(directory)).isFalse();
    }

    private SubtitleCommitRequest request(String id, String video, boolean overwrite) {
        return new SubtitleCommitRequest(List.of(new Selection(id, null, video)), overwrite);
    }
    private OpenListFileInfo video(String name, long size) { return new OpenListFileInfo(name, size, false, null); }
    private void assertConflict(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(BusinessException.class, exception -> assertThat(exception.getHttpStatus()).isEqualTo(HttpStatus.CONFLICT));
    }
    static class QueueExecutor extends AbstractExecutorService {
        final List<Runnable> commands = new ArrayList<>();
        public void execute(Runnable command) { commands.add(command); }
        void runNext() { commands.remove(0).run(); }
        public void shutdown() { }
        public List<Runnable> shutdownNow() { return List.of(); }
        public boolean isShutdown() { return false; }
        public boolean isTerminated() { return false; }
        public boolean awaitTermination(long timeout, TimeUnit unit) { return false; }
    }
}
