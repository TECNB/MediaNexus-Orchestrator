package com.medianexus.orchestrator.service;

import com.medianexus.orchestrator.integration.clouddrive.CloudDrive2LibraryOrganizer;
import com.medianexus.orchestrator.integration.emby.EmbyClient;
import com.medianexus.orchestrator.integration.emby.EmbyMovieIdentitySnapshot;
import com.medianexus.orchestrator.integration.emby.EmbyRemoteSearchCandidate;
import com.medianexus.orchestrator.integration.emby.EmbyClientException;
import com.medianexus.orchestrator.service.settings.targets.IngestTargetRegistry;
import com.medianexus.orchestrator.config.CloudDrive2Properties;
import java.nio.file.Path;
import java.util.*;
import org.springframework.stereotype.Component;

/** Read-only acceptance requires provider identity, season and complete STRM-to-cloud correspondence. */
@Component
public class OrganizationRecoveryAcceptance {
    private final EmbyClient emby;
    private final IngestTargetRegistry targets;
    private final LocalStrmDeletion strm;
    private final CloudDrive2Properties properties;
    private final AutoSymlinkRefreshService refresh;
    private final MovieSeriesFileRenameService names;

    public OrganizationRecoveryAcceptance(EmbyClient emby, IngestTargetRegistry targets, LocalStrmDeletion strm,
            CloudDrive2Properties properties, AutoSymlinkRefreshService refresh, MovieSeriesFileRenameService names) {
        this.emby = emby; this.targets = targets; this.strm = strm; this.properties = properties;
        this.refresh = refresh; this.names = names;
    }

    public AutoSymlinkRefreshService.RefreshOutcome refresh(String type, String path) {
        return refresh.submitOrganizationRefresh(category(type, path), path);
    }

    public void validateAdoptionTarget(String type, String path, int tmdbId, Integer season) {
        var binding = targets.bindingForPath(category(type, path), path)
                .orElseThrow(() -> new IllegalStateException("接管需要已登记媒体库映射"));
        String local = binding.strmRootPath() + path.substring(binding.rootPath().length());
        if (!type.equals("movie")) emby.requireOrganizationPathUnconflicted(binding.embyLibraryId(), local, tmdbId, season);
    }

    private String category(String type, String path) {
        if (type.equals("movie")) return "MOVIE";
        if (type.equals("anime")) return "ANIME";
        return isAnimePath(path) ? "ANIME" : "TV";
    }
    public boolean isAnimeTarget(OrganizationRecoveryJournal.Payload payload) {
        return isAnimePath(payload.snapshot().plan().targetDirectory());
    }
    private boolean isAnimePath(String path) {
        return targets.ownsCategoryPath("ANIME", path);
    }
    @org.springframework.beans.factory.annotation.Autowired
    private com.medianexus.orchestrator.mapper.AnimeMagnetIngestTaskMapper animeTasks;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.context.ApplicationEventPublisher events;

    @org.springframework.beans.factory.annotation.Autowired
    private com.medianexus.orchestrator.mapper.MovieMagnetIngestTaskLogMapper movieLogs;
    @org.springframework.beans.factory.annotation.Autowired
    private com.medianexus.orchestrator.mapper.SeriesMagnetIngestTaskLogMapper seriesLogs;

    @org.springframework.beans.factory.annotation.Autowired
    private com.medianexus.orchestrator.mapper.MovieMagnetIngestTaskMapper movieTasks;
    @org.springframework.beans.factory.annotation.Autowired
    private com.medianexus.orchestrator.mapper.SeriesMagnetIngestTaskMapper seriesTasks;
    @org.springframework.beans.factory.annotation.Autowired
    private IngestTaskNotifier notifier;

    @org.springframework.beans.factory.annotation.Autowired
    private MountedVideoMetadata mountedVideos;

    void startEpisodeDelivery(String id) {
        animeTasks.startEpisodeDelivery(id);
    }

    /** Original success commits before journal COMPLETE/claim release. Re-entry is idempotent after a lost journal checkpoint. */
    @org.springframework.transaction.annotation.Transactional
    public void recordCompletion(String type, String id, OrganizationRecoveryJournal.Payload payload) {
        if (type.equals("anime")) {
            var task = animeTasks.selectById(id);
            if (task == null || (!"AUTOBANGUMI".equals(task.getSourceType())
                    && (payload.taskEvidence() == null || !"ORGANIZING".equals(payload.taskEvidence().originalStatus())
                        || !Set.of("ORGANIZING", "INTERRUPTED", "SUCCEEDED").contains(task.getStatus()))))
                throw new IllegalStateException("动漫原任务不存在或状态已变化");
            events.publishEvent(new StrmDeliveryService.Delivered(new StrmDeliveryService.Completion(
                    "anime", id, "SUCCEEDED", payload.organized(), payload.skipped())));
            return;
        }
        boolean normal = payload.taskEvidence() != null && "ORGANIZING".equals(payload.taskEvidence().originalStatus());
        if (type.equals("movie")) {
            var task = movieTasks.selectById(id);
            if (normal && (task == null || !Set.of("ORGANIZING", "INTERRUPTED", "SUCCEEDED").contains(task.getStatus())))
                throw new IllegalStateException("原正常任务状态已变化，保留历史并停止完成检查点");
            if (normal && task != null && Set.of("ORGANIZING", "INTERRUPTED").contains(task.getStatus())) {
                int changed = movieTasks.update(new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<com.medianexus.orchestrator.model.MovieMagnetIngestTask>()
                        .eq(com.medianexus.orchestrator.model.MovieMagnetIngestTask::getId, id)
                        .eq(com.medianexus.orchestrator.model.MovieMagnetIngestTask::getStatus, task.getStatus())
                        .set(com.medianexus.orchestrator.model.MovieMagnetIngestTask::getStatus, "SUCCEEDED")
                        .set(com.medianexus.orchestrator.model.MovieMagnetIngestTask::getStage, "succeeded")
                        .set(com.medianexus.orchestrator.model.MovieMagnetIngestTask::getOrganizedCount, payload.organized())
                        .set(com.medianexus.orchestrator.model.MovieMagnetIngestTask::getSkippedCount, payload.skipped())
                        .set(com.medianexus.orchestrator.model.MovieMagnetIngestTask::getErrorMessage, null)
                        .set(com.medianexus.orchestrator.model.MovieMagnetIngestTask::getFinishedAt, java.time.LocalDateTime.now()));
                if (changed != 1) throw new IllegalStateException("原任务完成检查点发生并发变化");
                afterCommit(() -> notifier.movieCompleted(task));
            }
            if (movieLogs.selectCount(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<com.medianexus.orchestrator.model.MovieMagnetIngestTaskLog>()
                    .eq(com.medianexus.orchestrator.model.MovieMagnetIngestTaskLog::getTaskId, id)
                    .eq(com.medianexus.orchestrator.model.MovieMagnetIngestTaskLog::getStage, normal ? "succeeded" : "organization_recovery_complete")) == 0) {
                var log = new com.medianexus.orchestrator.model.MovieMagnetIngestTaskLog();
                log.setTaskId(id); log.setLevel("INFO"); log.setStage(normal ? "succeeded" : "organization_recovery_complete");
                log.setMessage(normal ? "整理与交付验收完成" : "持久整理已严格验收；保留原失败历史");
                log.setCreatedAt(java.time.LocalDateTime.now()); movieLogs.insert(log);
            }
        } else {
            var task = seriesTasks.selectById(id);
            if (normal && (task == null || !Set.of("ORGANIZING", "INTERRUPTED", "SUCCEEDED").contains(task.getStatus())))
                throw new IllegalStateException("原正常任务状态已变化，保留历史并停止完成检查点");
            if (normal && task != null && Set.of("ORGANIZING", "INTERRUPTED").contains(task.getStatus())) {
                int changed = seriesTasks.update(new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<com.medianexus.orchestrator.model.SeriesMagnetIngestTask>()
                        .eq(com.medianexus.orchestrator.model.SeriesMagnetIngestTask::getId, id)
                        .eq(com.medianexus.orchestrator.model.SeriesMagnetIngestTask::getStatus, task.getStatus())
                        .set(com.medianexus.orchestrator.model.SeriesMagnetIngestTask::getStatus, "SUCCEEDED")
                        .set(com.medianexus.orchestrator.model.SeriesMagnetIngestTask::getStage, "succeeded")
                        .set(com.medianexus.orchestrator.model.SeriesMagnetIngestTask::getOrganizedCount, payload.organized())
                        .set(com.medianexus.orchestrator.model.SeriesMagnetIngestTask::getSkippedCount, payload.skipped())
                        .set(com.medianexus.orchestrator.model.SeriesMagnetIngestTask::getErrorMessage, null)
                        .set(com.medianexus.orchestrator.model.SeriesMagnetIngestTask::getFinishedAt, java.time.LocalDateTime.now()));
                if (changed != 1) throw new IllegalStateException("原任务完成检查点发生并发变化");
                afterCommit(() -> notifier.seriesCompleted(task));
            }
            if (seriesLogs.selectCount(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<com.medianexus.orchestrator.model.SeriesMagnetIngestTaskLog>()
                    .eq(com.medianexus.orchestrator.model.SeriesMagnetIngestTaskLog::getTaskId, id)
                    .eq(com.medianexus.orchestrator.model.SeriesMagnetIngestTaskLog::getStage, normal ? "succeeded" : "organization_recovery_complete")) == 0) {
                var log = new com.medianexus.orchestrator.model.SeriesMagnetIngestTaskLog();
                log.setTaskId(id); log.setLevel("INFO"); log.setStage(normal ? "succeeded" : "organization_recovery_complete");
                log.setMessage(normal ? "整理与交付验收完成" : "持久整理已严格验收；保留原失败历史");
                log.setCreatedAt(java.time.LocalDateTime.now()); seriesLogs.insert(log);
            }
        }
    }

    /** Idempotent terminal isolation; original historical states and per-work exclusions are preserved. */
    @org.springframework.transaction.annotation.Transactional
    public void recordIsolation(String type, String id, String reason) {
        if (type.equals("anime")) {
            animeTasks.update(new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<com.medianexus.orchestrator.model.AnimeMagnetIngestTask>()
                    .eq(com.medianexus.orchestrator.model.AnimeMagnetIngestTask::getId, id)
                    .in(com.medianexus.orchestrator.model.AnimeMagnetIngestTask::getStatus, java.util.List.of("ORGANIZING", "INTERRUPTED"))
                    .set(com.medianexus.orchestrator.model.AnimeMagnetIngestTask::getStatus, "FAILED")
                    .set(com.medianexus.orchestrator.model.AnimeMagnetIngestTask::getStage, "identity_isolated")
                    .set(com.medianexus.orchestrator.model.AnimeMagnetIngestTask::getErrorMessage, reason));
            return;
        }
        if (type.equals("movie")) {
            if (movieLogs.selectCount(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<com.medianexus.orchestrator.model.MovieMagnetIngestTaskLog>()
                    .eq(com.medianexus.orchestrator.model.MovieMagnetIngestTaskLog::getTaskId, id)
                    .eq(com.medianexus.orchestrator.model.MovieMagnetIngestTaskLog::getStage, "organization_identity_isolated")) > 0) return;
            var task = movieTasks.selectById(id);
            if (task == null) throw new IllegalStateException("隔离原任务不存在");
            if ("ORGANIZING".equals(task.getStatus()) && movieTasks.update(new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<com.medianexus.orchestrator.model.MovieMagnetIngestTask>()
                    .eq(com.medianexus.orchestrator.model.MovieMagnetIngestTask::getId, id)
                    .eq(com.medianexus.orchestrator.model.MovieMagnetIngestTask::getStatus, "ORGANIZING")
                    .set(com.medianexus.orchestrator.model.MovieMagnetIngestTask::getStatus, "FAILED")
                    .set(com.medianexus.orchestrator.model.MovieMagnetIngestTask::getStage, "identity_isolated")
                    .set(com.medianexus.orchestrator.model.MovieMagnetIngestTask::getErrorMessage, reason)) != 1)
                throw new IllegalStateException("隔离原任务状态已变化");
            var log = new com.medianexus.orchestrator.model.MovieMagnetIngestTaskLog();
            log.setTaskId(id); log.setLevel("WARN"); log.setStage("organization_identity_isolated");
            log.setMessage("媒体身份验收已隔离；未重下或覆盖文件"); log.setDetail(reason);
            log.setCreatedAt(java.time.LocalDateTime.now()); movieLogs.insert(log);
            afterCommit(() -> notifier.failed("movie", id, task.getCreatedByUserId(), task.getTitle(), "identity_isolated", reason));
        } else {
            if (seriesLogs.selectCount(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<com.medianexus.orchestrator.model.SeriesMagnetIngestTaskLog>()
                    .eq(com.medianexus.orchestrator.model.SeriesMagnetIngestTaskLog::getTaskId, id)
                    .eq(com.medianexus.orchestrator.model.SeriesMagnetIngestTaskLog::getStage, "organization_identity_isolated")) > 0) return;
            var task = seriesTasks.selectById(id);
            if (task == null) throw new IllegalStateException("隔离原任务不存在");
            if ("ORGANIZING".equals(task.getStatus()) && seriesTasks.update(new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<com.medianexus.orchestrator.model.SeriesMagnetIngestTask>()
                    .eq(com.medianexus.orchestrator.model.SeriesMagnetIngestTask::getId, id)
                    .eq(com.medianexus.orchestrator.model.SeriesMagnetIngestTask::getStatus, "ORGANIZING")
                    .set(com.medianexus.orchestrator.model.SeriesMagnetIngestTask::getStatus, "FAILED")
                    .set(com.medianexus.orchestrator.model.SeriesMagnetIngestTask::getStage, "identity_isolated")
                    .set(com.medianexus.orchestrator.model.SeriesMagnetIngestTask::getErrorMessage, reason)) != 1)
                throw new IllegalStateException("隔离原任务状态已变化");
            var log = new com.medianexus.orchestrator.model.SeriesMagnetIngestTaskLog();
            log.setTaskId(id); log.setLevel("WARN"); log.setStage("organization_identity_isolated");
            log.setMessage("媒体身份验收已隔离；未重下或覆盖文件"); log.setDetail(reason);
            log.setCreatedAt(java.time.LocalDateTime.now()); seriesLogs.insert(log);
            afterCommit(() -> notifier.failed("series", id, task.getCreatedByUserId(), task.getTitle(), "identity_isolated", reason));
        }
    }

    private void afterCommit(Runnable notification) {
        Runnable once = () -> {
            try { notification.run(); }
            catch (RuntimeException unavailable) { org.slf4j.LoggerFactory.getLogger(getClass()).warn("整理完成通知不可用；不重放成功检查点"); }
        };
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override public void afterCommit() { once.run(); }
                    });
        } else once.run();
    }

    private record VerificationPaths(IngestTargetRegistry.CategoryBinding binding, Path directory,
                                     Set<String> localPaths, Set<String> cloudPaths,
                                     java.util.function.Function<String, String> toCloud) {}

    private VerificationPaths verifiedPaths(String type, OrganizationRecoveryJournal.Payload payload) {
        String category = category(type, payload.snapshot().plan().targetDirectory());
        String directory = payload.snapshot().plan().targetDirectory();
        var binding = targets.bindingForPath(category, directory)
                .orElseThrow(() -> new IllegalStateException("严格验收需要已登记 STRM 与 Emby 映射"));
        if (directory.equals(binding.rootPath()) || !directory.startsWith(binding.rootPath() + "/"))
            throw new IllegalStateException("目标目录不属于冻结目标绑定");
        Path local = Path.of(binding.strmRootPath() + directory.substring(binding.rootPath().length())).normalize();
        Set<String> expected = new HashSet<>();
        for (var file : payload.snapshot().files()) {
            if (names.isVideo(com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.fileName(file.finalPath())))
                expected.add(payload.snapshot().cloudPaths().get(file.finalPath()));
        }
        if (expected.size() != payload.videos() || expected.isEmpty()) throw new IllegalStateException("冻结视频文件表不完整");
        // Both CD2 publication paths freeze the live mount; legacy snapshots retain the registered alias.
        String provider = payload.snapshot().provider();
        boolean liveMount = "CD2_STAGED".equals(provider) || CloudDrive2LibraryOrganizer.isAutomaticProvider(provider);
        java.util.function.Function<String, String> map = liveMount
                ? targets.organizationPaths(directory, properties)::fromMedia
                : targets.cloudMediaPaths(properties.getMediaSourcePathPrefix(), properties.getCloudDrivePathPrefix());
        Set<String> covered = new HashSet<>();
        Set<String> localPaths = new HashSet<>();
        for (String link : strm.strmFiles(local)) {
            String source = strm.resolveOwnedMediaSourcePath(link);
            String cloud = map.apply(source);
            if (expected.contains(cloud)) {
                if (!targets.ownsMediaSourcePath(source, properties.getMediaSourcePathPrefix()))
                    throw new IllegalStateException("MEDIA_READ_PATH_OUTSIDE_TARGET");
                if (!covered.add(cloud)) throw new IllegalStateException("STRM 文件重复映射");
                localPaths.add(link);
            }
        }
        if (!covered.equals(expected)) throw new OrganizationVerificationException("STRM_PENDING", false);
        return new VerificationPaths(binding, local, Set.copyOf(localPaths), Set.copyOf(expected), map);
    }

    void verifyReplacementSources(String type, OrganizationRecoveryJournal.Payload payload) {
        VerificationPaths paths = verifiedPaths(type, payload);
        Map<String, Long> expectedBytes = new HashMap<>();
        for (var file : payload.snapshot().files())
            expectedBytes.put(payload.snapshot().cloudPaths().get(file.finalPath()), file.bytes());
        for (String link : paths.localPaths()) {
            String source = strm.resolveOwnedMediaSourcePath(link);
            String cloud = paths.toCloud().apply(source);
            if (!targets.ownsMediaSourcePath(source, properties.getMediaSourcePathPrefix()))
                throw new IllegalStateException("MEDIA_READ_PATH_OUTSIDE_TARGET");
            mountedVideos.requireRegularFile(source, expectedBytes.get(cloud));
        }
    }

    /** Read-only preparation; the journal must commit discovery intent before invoking the returned write. */
    public Runnable prepareAnimeLibraryDiscovery(OrganizationRecoveryJournal.Payload payload) {
        VerificationPaths paths = verifiedPaths("anime", payload);
        String libraryId = paths.binding().embyLibraryId();
        if (libraryId == null || libraryId.isBlank()) throw new IllegalStateException("动漫目标缺少 Emby 媒体库映射");
        String physicalId = emby.requirePhysicalFolderId(libraryId, paths.binding().strmRootPath());
        return () -> emby.refreshLibrary(physicalId);
    }

    public void verify(String type, OrganizationRecoveryJournal.Payload payload) {
        VerificationPaths paths = verifiedPaths(type, payload);
        if (type.equals("movie")) {
            var items = emby.organizationMoviesAtPaths(paths.binding().embyLibraryId(), paths.localPaths());
            if (items.isEmpty()) throw new OrganizationVerificationException("EMBY_INDEX_PENDING", false);
            if (items.size() != 1 || !paths.localPaths().equals(Set.of(items.get(0).path())))
                throw new OrganizationVerificationException("EMBY_IDENTITY_AMBIGUOUS", true);
            var movie = items.get(0);
            requireMediaPaths(movie, paths);
            if (Integer.toString(payload.tmdbId()).equals(movie.tmdbId())) {
                emby.requireOrganizationIdentity(movie.itemId(), payload.tmdbId(), null);
                return;
            }
            if (movie.tmdbId() == null || movie.tmdbId().isBlank())
                throw new OrganizationVerificationException("EMBY_IDENTITY_UNVERIFIED", false);
            if (!movie.repairAllowed()) throw new OrganizationVerificationException("EMBY_IDENTITY_LOCKED_OR_INCOMPLETE", true);
            throw new OrganizationVerificationException("EMBY_IDENTITY_MISMATCH", false, movie, paths.localPaths());
        }
        try { emby.requireOrganizationPathUnconflicted(paths.binding().embyLibraryId(), paths.directory().toString(), payload.tmdbId(), payload.season()); }
        catch (EmbyClientException conflict) {
            throw seriesFailure(conflict);
        }
        Set<String> embyPaths = new HashSet<>();
        for (var series : emby.findSeriesByTmdbId(payload.tmdbId())) {
            for (var season : emby.listSeriesSeasons(series.id())) {
                if (!Objects.equals(season.indexNumber(), payload.season()) || !paths.directory().toString().equals(season.path())) continue;
                try { emby.requireOrganizationIdentity(season.id(), payload.tmdbId(), payload.season()); }
                catch (EmbyClientException conflict) { throw seriesFailure(conflict); }
                for (var episode : emby.listSeasonEpisodesForDeletion(season.id()))
                    if (paths.localPaths().contains(episode.path())) embyPaths.add(episode.path());
            }
        }
        if (!embyPaths.equals(paths.localPaths())) throw new OrganizationVerificationException("EMBY_SERIES_INDEX_OR_IDENTITY_PENDING", false);
    }

    private RuntimeException seriesFailure(EmbyClientException failure) {
        return switch (String.valueOf(failure.getMessage())) {
            case "剧集身份尚未写入", "缺少剧集父身份" ->
                    new OrganizationVerificationException("EMBY_SERIES_INDEX_OR_IDENTITY_PENDING", false);
            case "Emby 身份冲突；禁止自动覆盖", "季度身份冲突" ->
                    new OrganizationVerificationException("EMBY_SERIES_IDENTITY_CONFLICT", true);
            default -> failure;
        };
    }

    record SeriesRepair(String itemId, Runnable apply) {}

    SeriesRepair prepareSeriesRepair(OrganizationRecoveryJournal.Payload payload) {
        var evidence = payload.taskEvidence();
        if (evidence == null || evidence.tmdbId() != payload.tmdbId() || payload.season() == null
                || !payload.season().equals(evidence.season()) || evidence.releaseFileEvidence() == null
                || !evidence.releaseFileEvidence().startsWith("SELECTED_SERIES;"))
            throw new OrganizationVerificationException("EMBY_REPAIR_PROVENANCE_INCOMPLETE", true);
        var target = ReleaseTarget.of(evidence.title(), evidence.originalTitle(), null, evidence.year(), payload.season(), null);
        var paths = verifiedPaths("series", payload);
        Map<String, Integer> episodes = new HashMap<>();
        for (var entry : payload.snapshot().plan().publication().entries()) {
            if (!"VIDEO".equals(entry.kind())) continue;
            String file = Path.of(entry.sourcePath()).getFileName().toString();
            String name = entry.targetName();
            String link = paths.directory().resolve(name.substring(0, name.lastIndexOf('.')) + ".strm").toString();
            if (!target.matchesSeriesRelease(file) || entry.episode() == null || episodes.containsValue(entry.episode())
                    || names.seriesVideo(file, evidence.title(), payload.season()).filter(
                            video -> entry.episode().equals(video.episodeNumber())).isEmpty()
                    || !ManualIngestPlanner.assignedOriginal(evidence.releaseFileEvidence(), file, entry.bytes(), entry.episode())
                    || episodes.put(link, entry.episode()) != null)
                throw new OrganizationVerificationException("EMBY_REPAIR_PROVENANCE_INCOMPLETE", true);
        }
        var before = seriesSnapshot(paths, payload, episodes);
        var candidate = emby.findOrganizationSeriesCandidate(before.id(), payload.tmdbId(), evidence.title());
        return new SeriesRepair(before.id(), () -> {
            var current = verifiedPaths("series", payload);
            if (!paths.cloudPaths().equals(current.cloudPaths()) || !before.equals(seriesSnapshot(current, payload, episodes)))
                throw new OrganizationVerificationException("EMBY_REPAIR_ITEM_CHANGED", true);
            emby.applyRemoteMetadata(before.id(), candidate, false);
        });
    }

    void verifyRepairedSeries(OrganizationRecoveryJournal.Payload payload, String itemId) {
        var paths = verifiedPaths("series", payload);
        var root = paths.directory().getParent().toString();
        var matches = emby.findSeriesByTmdbId(payload.tmdbId()).stream()
                .filter(series -> root.equals(series.path())).toList();
        if (matches.size() != 1 || !itemId.equals(matches.get(0).id()))
            throw new OrganizationVerificationException("EMBY_REPAIR_ITEM_CHANGED", true);
    }

    private EmbyClient.SeriesIdentity seriesSnapshot(VerificationPaths paths, OrganizationRecoveryJournal.Payload payload,
                                                      Map<String, Integer> episodes) {
        if (!paths.directory().getParent().getParent().equals(Path.of(paths.binding().strmRootPath()))
                || !episodes.keySet().equals(paths.localPaths()) || !emby.findSeriesByTmdbId(payload.tmdbId()).isEmpty())
            throw new OrganizationVerificationException("EMBY_REPAIR_ITEM_CHANGED", true);
        var series = emby.organizationSeriesIdentity(paths.binding().embyLibraryId(), paths.directory().toString(),
                payload.season(), episodes);
        if (Integer.toString(payload.tmdbId()).equals(series.tmdb()))
            throw new OrganizationVerificationException("EMBY_REPAIR_ITEM_CHANGED", true);
        series.sources().forEach((link, source) -> {
            String expected = strm.resolveOwnedMediaSourcePath(link);
            if (!link.equals(source) && !expected.equals(source))
                throw new OrganizationVerificationException("EMBY_MEDIA_SOURCES_CONFLICT", true);
        });
        return series;
    }

    private void requireMediaPaths(EmbyMovieIdentitySnapshot movie, VerificationPaths paths) {
        Set<String> cloud = new HashSet<>();
        var map = paths.toCloud();
        for (String source : movie.mediaPaths()) {
            if (paths.localPaths().contains(source)) source = strm.resolveOwnedMediaSourcePath(source);
            if (!targets.ownsMediaSourcePath(source, properties.getMediaSourcePathPrefix()) || !cloud.add(map.apply(source)))
                throw new OrganizationVerificationException("EMBY_MEDIA_SOURCES_CONFLICT", true);
        }
        if (!cloud.equals(paths.cloudPaths())) throw new OrganizationVerificationException("EMBY_MEDIA_SOURCES_CONFLICT", true);
    }

    /** A historical movie may enter VERIFY, but never rename/move an already indexed conflicting item. */
    public void validateCapturedTarget(String type, OrganizationRecoveryJournal.Payload payload) {
        if (!type.equals("movie")) return;
        var plan = payload.snapshot().plan();
        var binding = targets.bindingForPath("MOVIE", plan.targetDirectory()).orElseThrow();
        String directory = binding.strmRootPath() + plan.targetDirectory().substring(binding.rootPath().length());
        if (!plan.renames().isEmpty() || !plan.moves().isEmpty() || !plan.deletions().isEmpty())
            emby.requireOrganizationPathUnconflicted(binding.embyLibraryId(), directory, payload.tmdbId(), null);
        Set<String> paths = plan.expectedTargetNames().stream().filter(names::isVideo)
                .map(name -> directory + "/" + name.substring(0, name.lastIndexOf('.')) + ".strm")
                .collect(java.util.stream.Collectors.toSet());
        var items = emby.organizationMoviesAtPaths(binding.embyLibraryId(), paths);
        if (!items.isEmpty() && (!plan.renames().isEmpty() || !plan.moves().isEmpty() || !plan.deletions().isEmpty()))
            throw new OrganizationVerificationException("EMBY_EXISTING_PATH_REQUIRES_VERIFY_ONLY", true);
    }

    public EmbyRemoteSearchCandidate movieRepairCandidate(OrganizationRecoveryJournal.Payload payload, EmbyMovieIdentitySnapshot movie) {
        var evidence = payload.taskEvidence();
        if (payload.season() != null || evidence == null || evidence.tmdbId() != payload.tmdbId()
                || evidence.year() == null || evidence.title() == null || evidence.title().isBlank()
                || evidence.releaseFileEvidence() == null || !evidence.releaseFileEvidence().contains("original_file="))
            throw new OrganizationVerificationException("EMBY_REPAIR_PROVENANCE_INCOMPLETE", true);
        try { return emby.findOrganizationMovieCandidate(movie.itemId(), payload.tmdbId(), evidence.title(), evidence.year()); }
        catch (EmbyClientException failure) {
            if (failure.getMessage() != null && failure.getMessage().startsWith("EMBY_REPAIR_CANDIDATE_"))
                throw new OrganizationVerificationException(failure.getMessage(), true);
            throw failure;
        }
    }

    public void applyMovieRepair(OrganizationRecoveryJournal.Payload payload, EmbyMovieIdentitySnapshot previous,
                                 Set<String> exactPaths, EmbyRemoteSearchCandidate candidate) {
        VerificationPaths paths = verifiedPaths("movie", payload);
        if (!paths.localPaths().equals(exactPaths)) throw new OrganizationVerificationException("EMBY_REPAIR_PATH_CHANGED", true);
        var occupants = emby.organizationMoviesAtPaths(paths.binding().embyLibraryId(), exactPaths);
        if (occupants.size() != 1 || !previous.equals(occupants.get(0)) || !previous.repairAllowed())
            throw new OrganizationVerificationException("EMBY_REPAIR_ITEM_CHANGED", true);
        requireMediaPaths(previous, paths);
        if (!previous.equals(emby.organizationMovieIdentity(previous.itemId())))
            throw new OrganizationVerificationException("EMBY_REPAIR_ITEM_CHANGED", true);
        emby.applyRemoteMetadata(previous.itemId(), candidate, false);
    }
}
