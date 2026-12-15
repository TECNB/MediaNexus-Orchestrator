package com.medianexus.orchestrator.service;

import com.medianexus.orchestrator.config.CloudDrive2Properties;
import com.medianexus.orchestrator.integration.emby.*;
import com.medianexus.orchestrator.integration.openlist.OpenListClient;
import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.*;
import com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan;
import com.medianexus.orchestrator.service.settings.targets.IngestTargetRegistry;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class OrganizationRecoveryAcceptanceTest {
    final EmbyClient emby = mock(EmbyClient.class);
    final IngestTargetRegistry targets = mock(IngestTargetRegistry.class);
    final LocalStrmDeletion links = mock(LocalStrmDeletion.class);
    final AutoSymlinkRefreshService refresh = mock(AutoSymlinkRefreshService.class);
    final OrganizationRecoveryAcceptance acceptance = new OrganizationRecoveryAcceptance(emby, targets, links,
            new CloudDrive2Properties(), refresh, new MovieSeriesFileRenameService());
    final MountedVideoMetadata mountedVideos = mock(MountedVideoMetadata.class);
    final OrganizationRecoveryJournal.Payload payload;
    OrganizationRecoveryAcceptanceTest() {
        org.springframework.test.util.ReflectionTestUtils.setField(acceptance, "mountedVideos", mountedVideos);
        when(targets.ownsMediaSourcePath(anyString(), anyString())).thenReturn(true);
        when(targets.bindingForPath("MOVIE", "/ingest/Movie")).thenReturn(Optional.of(new IngestTargetRegistry.CategoryBinding(
                "target", "B", "MOVIE", "/ingest", "uuid", "{}", "/strm", "library")));
        when(targets.cloudMediaPaths(anyString(), anyString())).thenReturn(path -> "/source/video.mkv".equals(path) ? "/cloud/video.mkv" : null);
        when(links.strmFiles(Path.of("/strm/Movie"))).thenReturn(List.of("/strm/Movie/video.strm"));
        when(links.resolveOwnedMediaSourcePath("/strm/Movie/video.strm")).thenReturn("/source/video.mkv");
        var plan = new LibraryOrganizationPlan("/ingest/Movie", List.of(), List.of(), List.of(), Set.of("video.mkv"), Set.of());
        var snapshot = new Snapshot(plan, "mapping", Map.of("/ingest/Movie/video.mkv", "/cloud/video.mkv"),
                List.of(new FileEvidence("/ingest/Movie/video.mkv", "/ingest/Movie/video.mkv", "/ingest/Movie/video.mkv", "official", "a".repeat(40), 100)));
        payload = new OrganizationRecoveryJournal.Payload(snapshot, Map.of(), "hash", new OpenListClient.OfflineDirectory("account", "root", "/Movie"),
                1, 0, 1, 1171145, null, true, null);
        when(emby.organizationMoviesAtPaths("library", Set.of("/strm/Movie/video.strm"))).thenReturn(List.of(
                new EmbyMovieIdentitySnapshot("id", "/strm/Movie/video.strm", "1171145", 2026,
                        Set.of("/source/video.mkv"), true, "revision")));
    }
    @Test void animeUsesOwnTargetAndEmitsExistingDeliveryCompletionOnlyFromJournalCallback() {
        when(targets.bindingForPath("ANIME", "/ingest/Show/Season 01")).thenReturn(Optional.of(
                new IngestTargetRegistry.CategoryBinding("target", "B", "ANIME", "/ingest", "uuid", "{}", "/strm", "anime-library")));
        acceptance.validateAdoptionTarget("anime", "/ingest/Show/Season 01", 42, 1);
        verify(emby).requireOrganizationPathUnconflicted("anime-library", "/strm/Show/Season 01", 42, 1);
        var tasks = mock(com.medianexus.orchestrator.mapper.AnimeMagnetIngestTaskMapper.class);
        var events = mock(org.springframework.context.ApplicationEventPublisher.class);
        org.springframework.test.util.ReflectionTestUtils.setField(acceptance, "animeTasks", tasks);
        org.springframework.test.util.ReflectionTestUtils.setField(acceptance, "events", events);
        var task = new com.medianexus.orchestrator.model.AnimeMagnetIngestTask();
        task.setId("anime-bridge"); task.setSourceType("AUTOBANGUMI"); task.setStage("strm_delivery"); task.setStatus("ORGANIZING");
        when(tasks.selectById("anime-bridge")).thenReturn(task);
        verifyNoInteractions(events);
        acceptance.recordCompletion("anime", "anime-bridge", payload);
        verify(events).publishEvent(new StrmDeliveryService.Delivered(new StrmDeliveryService.Completion("anime", "anime-bridge", "SUCCEEDED", 1, 0)));
        task.setSourceType("MANUAL");
        assertThatThrownBy(() -> acceptance.recordCompletion("anime", "anime-bridge", payload)).hasMessageContaining("不存在");
    }

    @Test void sharedSeriesTaskRefreshesAnimeBinding() {
        var target = new IngestTargetRegistry.CategoryBinding("target", "B", "ANIME", "/ingest", "uuid", "{}", "/strm", "anime-library");
        when(targets.ownsCategoryPath("ANIME", "/ingest/Show/Season 2")).thenReturn(true);
        when(targets.bindingForPath("ANIME", "/ingest/Show/Season 2")).thenReturn(Optional.of(target));
        acceptance.refresh("series", "/ingest/Show/Season 2");
        verify(refresh).submitOrganizationRefresh("ANIME", "/ingest/Show/Season 2");
    }
    @Test void mutatingPlanStillChecksOriginalDirectoryIdentityBeforeAnyAdmission() {
        var plan = new LibraryOrganizationPlan("/ingest/Movie", List.of(new LibraryOrganizationPlan.RenameOperation(
                "/ingest/Movie/old.mkv", "video.mkv")), List.of(), List.of(), Set.of("video.mkv"), Set.of());
        var snapshot = new Snapshot(plan, payload.snapshot().namespaceProof(), payload.snapshot().cloudPaths(), payload.snapshot().files());
        var changing = new OrganizationRecoveryJournal.Payload(snapshot, payload.actions(), payload.hash(), payload.directory(),
                1, 0, 1, payload.tmdbId(), null, false, null);
        doThrow(new EmbyClientException("Emby 身份冲突；禁止自动覆盖")).when(emby)
                .requireOrganizationPathUnconflicted("library", "/strm/Movie", 1171145, null);
        assertThatThrownBy(() -> acceptance.validateCapturedTarget("movie", changing)).isInstanceOf(EmbyClientException.class);
        verify(emby, never()).organizationMoviesAtPaths(anyString(), anySet());
    }

    @Test void requiresExactStrmContentAndProviderProof() {
        acceptance.verify("movie", payload);
        verify(emby).requireOrganizationIdentity("id", 1171145, null);
        when(links.resolveOwnedMediaSourcePath(anyString())).thenReturn("/source/unrelated.mkv");
        assertThatThrownBy(() -> acceptance.verify("movie", payload)).hasMessageContaining("STRM");
    }
    @Test void seriesRepairRechecksExactSnapshotBeforeApplyingOnlyOnce() {
        String dir = "/ingest/Show/Season 1";
        String file = "Show.S01E01.mkv";
        String link = "/strm/Show/Season 1/video.strm";
        when(targets.bindingForPath("TV", dir)).thenReturn(Optional.of(new IngestTargetRegistry.CategoryBinding(
                "target", "B", "TV", "/ingest", "uuid", "{}", "/strm", "library")));
        when(links.strmFiles(Path.of("/strm/Show/Season 1"))).thenReturn(List.of(link));
        when(links.resolveOwnedMediaSourcePath(link)).thenReturn("/source/video.mkv");
        var plan = LibraryOrganizationPlan.publish("/temp", dir, List.of(
                new LibraryOrganizationPlan.Entry(1, "/temp/" + file, "video.mkv", 100, 1, "VIDEO", "")));
        var snapshot = new Snapshot(plan, "mapping", Map.of(dir + "/video.mkv", "/cloud/video.mkv"),
                List.of(new FileEvidence("/temp/" + file, "/temp/video.mkv", dir + "/video.mkv", "official", "a".repeat(40), 100)));
        var evidence = new OrganizationRecoveryJournal.FrozenTaskEvidence("Show", "Show", null, 42, 1, "Show S01",
                "SELECTED_SERIES; root=Show S01\noriginal_file=" + file + "; bytes=100; preview=false; camera=false; assigned=1");
        var task = new OrganizationRecoveryJournal.Payload(snapshot, Map.of(), "hash", payload.directory(),
                1, 0, 1, 42, 1, true, evidence);
        var before = new EmbyClient.SeriesIdentity("7", "99", Map.of("7", "v1"), Map.of(link, "/source/video.mkv"));
        var changed = new EmbyClient.SeriesIdentity("7", "99", Map.of("7", "v2"), before.sources());
        when(emby.organizationSeriesIdentity("library", "/strm/Show/Season 1", 1, Map.of(link, 1)))
                .thenReturn(before, changed, before, before);
        var candidate = mock(EmbyRemoteSearchCandidate.class);
        when(emby.findOrganizationSeriesCandidate("7", 42, "Show")).thenReturn(candidate);
        var stale = acceptance.prepareSeriesRepair(task);
        assertThatThrownBy(stale.apply()::run).hasMessage("EMBY_REPAIR_ITEM_CHANGED");
        verify(emby, never()).applyRemoteMetadata(any(), any(), anyBoolean());
        acceptance.prepareSeriesRepair(task).apply().run();
        verify(emby).applyRemoteMetadata("7", candidate, false);
    }

    @Test void wrongEmbyIdentityCannotCompleteOrAutoOverride() {
        doThrow(new EmbyClientException("identity mismatch")).when(emby).requireOrganizationIdentity("id", 1171145, null);
        assertThatThrownBy(() -> acceptance.verify("movie", payload)).isInstanceOf(EmbyClientException.class);
        verify(emby, never()).refreshLibrary(anyString());
    }
    @Test void wrongExactPathIdentityIsClassifiedAndMixedSourcesAreIsolated() {
        var wrong = new EmbyMovieIdentitySnapshot("id", "/strm/Movie/video.strm", "210577", 2014,
                Set.of("/source/video.mkv"), true, "revision");
        when(emby.organizationMoviesAtPaths(anyString(), anySet())).thenReturn(List.of(wrong));
        assertThatThrownBy(() -> acceptance.verify("movie", payload)).isInstanceOf(OrganizationVerificationException.class)
                .hasMessage("EMBY_IDENTITY_MISMATCH");
        var mixed = new EmbyMovieIdentitySnapshot("id", wrong.path(), wrong.tmdbId(), wrong.year(),
                Set.of("/source/video.mkv", "/unrelated/other.mkv"), true, "revision");
        when(emby.organizationMoviesAtPaths(anyString(), anySet())).thenReturn(List.of(mixed));
        assertThatThrownBy(() -> acceptance.verify("movie", payload)).hasMessage("EMBY_MEDIA_SOURCES_CONFLICT");
        verify(emby, never()).applyRemoteMetadata(anyString(), any(), anyBoolean());
    }

    @Test void repairRefusesChangedEtagOrLockedItemBeforeApply() {
        var before = new EmbyMovieIdentitySnapshot("id", "/strm/Movie/video.strm", "210577", 2014,
                Set.of("/source/video.mkv"), true, "revision");
        when(emby.organizationMoviesAtPaths(anyString(), anySet())).thenReturn(List.of(before));
        when(emby.organizationMovieIdentity("id")).thenReturn(new EmbyMovieIdentitySnapshot("id", before.path(),
                before.tmdbId(), before.year(), before.mediaPaths(), false, "changed"));
        assertThatThrownBy(() -> acceptance.applyMovieRepair(payload, before, Set.of(before.path()), mock(EmbyRemoteSearchCandidate.class)))
                .hasMessage("EMBY_REPAIR_ITEM_CHANGED");
        verify(emby, never()).applyRemoteMetadata(anyString(), any(), anyBoolean());
    }

    @Test void absentIndexWaitsWhileLockedMismatchIsImmediatelyIsolated() {
        when(emby.organizationMoviesAtPaths(anyString(), anySet())).thenReturn(List.of());
        assertThatThrownBy(() -> acceptance.verify("movie", payload)).hasMessage("EMBY_INDEX_PENDING");
        when(emby.organizationMoviesAtPaths(anyString(), anySet())).thenReturn(List.of(new EmbyMovieIdentitySnapshot(
                "id", "/strm/Movie/video.strm", "999", 2014, Set.of("/source/video.mkv"), false, "revision")));
        assertThatThrownBy(() -> acceptance.verify("movie", payload)).hasMessage("EMBY_IDENTITY_LOCKED_OR_INCOMPLETE");
    }

    @Test void missingIdentityWaitsAndLaterIdentityCompletesWithoutMetadataWrites() {
        var pending = new EmbyMovieIdentitySnapshot("id", "/strm/Movie/video.strm", null, 2026,
                Set.of("/source/video.mkv"), true, "revision");
        when(emby.organizationMoviesAtPaths(anyString(), anySet())).thenReturn(List.of(pending));
        assertThatThrownBy(() -> acceptance.verify("movie", payload))
                .isInstanceOfSatisfying(OrganizationVerificationException.class, failure -> {
                    assertThat(failure.reason()).isEqualTo("EMBY_IDENTITY_UNVERIFIED");
                    assertThat(failure.isolated()).isFalse();
                });
        when(emby.organizationMoviesAtPaths(anyString(), anySet())).thenReturn(List.of(
                new EmbyMovieIdentitySnapshot("id", pending.path(), "1171145", 2026,
                        pending.mediaPaths(), true, "ready")));
        acceptance.verify("movie", payload);
        verify(emby).requireOrganizationIdentity("id", 1171145, null);
        verify(emby, never()).applyRemoteMetadata(anyString(), any(), anyBoolean());
    }

    @Test void ordinaryDeliverySkipsMountButReplacementStillRequiresIt() {
        doThrow(new IllegalStateException("MEDIA_METADATA_NOT_READY")).when(mountedVideos).requireRegularFile("/source/video.mkv", 100);
        acceptance.verify("movie", payload);
        verifyNoInteractions(mountedVideos);
        assertThatThrownBy(() -> acceptance.verifyReplacementSources("movie", payload)).hasMessage("MEDIA_METADATA_NOT_READY");
    }

    OrganizationRecoveryJournal.Payload provenance(String status) {
        var evidence = new OrganizationRecoveryJournal.FrozenTaskEvidence("Movie", "Movie", 2026, 1171145, null, "release", "table", status);
        return new OrganizationRecoveryJournal.Payload(payload.snapshot(), payload.actions(), payload.hash(), payload.directory(),
                1, 0, 1, 1171145, null, true, evidence);
    }

    @Test void normalCompletionCommitsOnceWhileHistoricalFailureRemainsUntouched() {
        com.baomidou.mybatisplus.core.MybatisConfiguration configuration = new com.baomidou.mybatisplus.core.MybatisConfiguration();
        for (Class<?> type : List.of(com.medianexus.orchestrator.model.MovieMagnetIngestTask.class,
                com.medianexus.orchestrator.model.MovieMagnetIngestTaskLog.class))
            com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(new org.apache.ibatis.builder.MapperBuilderAssistant(configuration, ""), type);
        var tasks = mock(com.medianexus.orchestrator.mapper.MovieMagnetIngestTaskMapper.class);
        var logs = mock(com.medianexus.orchestrator.mapper.MovieMagnetIngestTaskLogMapper.class);
        var notifier = mock(IngestTaskNotifier.class);
        org.springframework.test.util.ReflectionTestUtils.setField(acceptance, "movieTasks", tasks);
        org.springframework.test.util.ReflectionTestUtils.setField(acceptance, "movieLogs", logs);
        org.springframework.test.util.ReflectionTestUtils.setField(acceptance, "notifier", notifier);
        var task = new com.medianexus.orchestrator.model.MovieMagnetIngestTask(); task.setId("id"); task.setStatus("ORGANIZING");
        when(tasks.selectById("id")).thenReturn(task);
        when(tasks.update(any())).thenAnswer(call -> { task.setStatus("SUCCEEDED"); return 1; });
        acceptance.verify("movie", provenance("ORGANIZING"));
        acceptance.recordCompletion("movie", "id", provenance("ORGANIZING"));
        acceptance.recordCompletion("movie", "id", provenance("ORGANIZING"));
        verify(tasks, times(1)).update(any()); verify(notifier, times(1)).movieCompleted(task);
        task.setStatus("FAILED");
        acceptance.recordCompletion("movie", "id", provenance("FAILED"));
        assertThat(task.getStatus()).isEqualTo("FAILED");
        verify(tasks, times(1)).update(any()); verify(notifier, times(1)).movieCompleted(task);
    }

    @Test void isolationKeepsHistoricalFailureAndIsIdempotent() {
        var configuration = new com.baomidou.mybatisplus.core.MybatisConfiguration();
        for (Class<?> type : List.of(com.medianexus.orchestrator.model.MovieMagnetIngestTask.class,
                com.medianexus.orchestrator.model.MovieMagnetIngestTaskLog.class))
            com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(new org.apache.ibatis.builder.MapperBuilderAssistant(configuration, ""), type);
        var tasks = mock(com.medianexus.orchestrator.mapper.MovieMagnetIngestTaskMapper.class);
        var logs = mock(com.medianexus.orchestrator.mapper.MovieMagnetIngestTaskLogMapper.class);
        var notifier = mock(IngestTaskNotifier.class);
        org.springframework.test.util.ReflectionTestUtils.setField(acceptance, "movieTasks", tasks);
        org.springframework.test.util.ReflectionTestUtils.setField(acceptance, "movieLogs", logs);
        org.springframework.test.util.ReflectionTestUtils.setField(acceptance, "notifier", notifier);
        var task = new com.medianexus.orchestrator.model.MovieMagnetIngestTask();
        task.setId("id"); task.setStatus("FAILED"); task.setErrorMessage("historical failure");
        when(tasks.selectById("id")).thenReturn(task);
        when(logs.selectCount(any())).thenReturn(0L, 1L);
        acceptance.recordIsolation("movie", "id", "OBSERVATION_FAILED");
        acceptance.recordIsolation("movie", "id", "OBSERVATION_FAILED");
        assertThat(task.getStatus()).isEqualTo("FAILED");
        assertThat(task.getErrorMessage()).isEqualTo("historical failure");
        verify(tasks, never()).update(any());
        verify(logs, times(1)).insert(any(com.medianexus.orchestrator.model.MovieMagnetIngestTaskLog.class));
    }

    @Test void missingStrmAndWrongIdentityDoNotReachOriginalSuccessCheckpoint() {
        var tasks = mock(com.medianexus.orchestrator.mapper.MovieMagnetIngestTaskMapper.class);
        org.springframework.test.util.ReflectionTestUtils.setField(acceptance, "movieTasks", tasks);
        when(links.strmFiles(any())).thenReturn(List.of());
        assertThatThrownBy(() -> { acceptance.verify("movie", provenance("ORGANIZING"));
            acceptance.recordCompletion("movie", "id", provenance("ORGANIZING")); }).hasMessageContaining("STRM");
        verifyNoInteractions(tasks);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"CD2_STAGED", "CD2_AUTOMATIC", "CD2_MANIFEST"})
    void verifiesPublicationWithLiveMountInsteadOfRegisteredAlias(String provider) {
        var original = payload.snapshot();
        var staged = new Snapshot(original.plan(), "mapping", original.cloudPaths(), original.files(),
                provider, Map.of(), "account");
        var current = new OrganizationRecoveryJournal.Payload(staged, Map.of(), "hash", payload.directory(),
                1, 0, 1, 1171145, null, true, null);
        when(targets.cloudMediaPaths(anyString(), anyString())).thenReturn(path -> "/registered/video.mkv");
        when(targets.organizationPaths(eq("/ingest/Movie"), any())).thenReturn(
                new IngestTargetRegistry.OrganizationPaths("/ingest/Movie", "/source", "/cloud"));
        acceptance.verify("movie", current);
        when(links.resolveOwnedMediaSourcePath("/strm/Movie/video.strm")).thenReturn("/source/wrong.mkv");
        assertThatThrownBy(() -> acceptance.verify("movie", current)).hasMessageContaining("STRM");
    }
}
