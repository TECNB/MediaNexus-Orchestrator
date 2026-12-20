package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.medianexus.orchestrator.config.SmartStrmProperties;
import com.medianexus.orchestrator.integration.emby.EmbyClient;
import com.medianexus.orchestrator.integration.emby.EmbyItem;
import com.medianexus.orchestrator.integration.smartstrm.SubtitleLinkService;
import com.medianexus.orchestrator.mapper.StrmDeliveryMapper;
import com.medianexus.orchestrator.mapper.StrmDeliveryMapper.Row;
import com.medianexus.orchestrator.service.settings.targets.IngestTargetRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 持久交付只写一次生成/通知请求；结果未知时只读观察，不重下、不移动、不补全库扫描。 */
@Service
public class StrmDeliveryService {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AdultPlaybackMount adultPlayback;

    public record Video(String path, long bytes, Integer group, ManualReplacement.Pointer previous) {
        public Video(String path, long bytes) { this(path, bytes, null, null); }
    }
    public record Completion(String type, String taskId, String terminalStatus, int organized, int skipped) {}
    public record VerifiedWork(String id, String title, Integer season) {}
    public record Delivered(Completion completion, VerifiedWork work) {
        public Delivered(Completion completion) { this(completion, null); }
    }
    public record Failed(Completion completion, String reason) {}

    record Manifest(String category, String directory, List<Video> videos, Completion completion,
                    String targetId, String ingestRoot, String sourceRoot, String outputRoot, String libraryId,
                    AdultRclonePilot.Route pilot) {
        // Only ordinary ingest can rely on the published manifest. Keep manual, replacement and pilot safeguards.
        boolean ordinaryIngest() {
            return pilot == null && completion != null
                    && Set.of("adult", "movie", "series", "anime").contains(completion.type());
        }
    }
    public record FileStatus(String path, String mount, String strm, String emby, String mountIssue, String pointerName) {
        public FileStatus(String path, String mount, String strm, String emby) {
            this(path, mount, strm, emby, null, null);
        }
    }
    public record Evidence(String phase, String error, List<FileStatus> files, Map<String, Long> milestones,
                           Map<String, Long> observations) {
        public Evidence(String phase, String error, List<FileStatus> files, Map<String, Long> milestones) {
            this(phase, error, files, milestones, Map.of());
        }
    }

    record Payload(Manifest manifest, List<String> paths, int notified, int unknownEnd, Progress progress) {
        Payload withPaths(List<String> outputs) { return new Payload(manifest, outputs, 0, 0, progress); }
        Payload range(int start, int end) { return new Payload(manifest, paths, start, end, progress); }
    }

    /** 本轮读到的部分结果也随原行 CAS 落库。files 和 pointers 按清单顺序，paths 保留历史通知顺序。 */
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties("verifiedStreams")
    static final class Progress {
        public String phase;
        public String failedStep;
        public String failure;
        public List<FileStatus> files;
        public List<String> pointers;
        public Map<String, Long> milestones = new LinkedHashMap<>();

        public Map<String, List<String>> subtitleOriginals = new HashMap<>();
        public Map<String, Long> observations = new LinkedHashMap<>();

        public Progress() {}
        Progress(Manifest manifest, String phase, String initial) {
            this.phase = phase;
            files = new ArrayList<>();
            String mount = manifest.ordinaryIngest() && "PENDING".equals(initial) ? "SKIPPED" : initial;
            for (Video video : manifest.videos()) files.add(new FileStatus(video.path(), mount, initial, initial));
        }
        void mark(String key) { milestones.putIfAbsent(key, System.currentTimeMillis()); }
        void mount(int index, String status, String issue) {
            FileStatus f = files.get(index);
            files.set(index, new FileStatus(f.path(), status, f.strm(), f.emby(), issue, f.pointerName()));
        }
        void pointer(int index, String status) { pointer(index, status, null); }
        void pointer(int index, String status, String name) {
            FileStatus f = files.get(index);
            files.set(index, new FileStatus(f.path(), f.mount(), status, f.emby(), f.mountIssue(), name));
        }
        void indexed(int index, String status) {
            FileStatus f = files.get(index);
            files.set(index, new FileStatus(f.path(), f.mount(), f.strm(), status, f.mountIssue(), f.pointerName()));
        }
    }
    private record Expected(String source, long bytes, Path parent) {}
    private static final int MAX_VIDEOS = 10_000;
    private static final int MAX_ENTRIES = 20_000;
    private final StrmDeliveryMapper mapper;
    private final ObjectMapper json;
    private final IngestTargetRegistry targets;
    private final LocalStrmDeletion strm;
    private final MountedVideoMetadata mountedVideos;
    private final AutoSymlinkRefreshService refresh;
    private final EmbyClient emby;
    private final SmartStrmProperties properties;
    private final ApplicationEventPublisher events;
    @org.springframework.beans.factory.annotation.Autowired
    private AdultRclonePilot adultPilot;
    @org.springframework.beans.factory.annotation.Autowired
    private com.medianexus.orchestrator.integration.smartstrm.SmartStrmGeneration smart;
    @org.springframework.beans.factory.annotation.Autowired
    private ManualReplacementArchive versionArchive;
    private final AtomicBoolean queued = new AtomicBoolean();
    private volatile boolean initialized;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "strm-delivery"); thread.setDaemon(true); return thread;
    });

    public StrmDeliveryService(StrmDeliveryMapper mapper, ObjectMapper json, IngestTargetRegistry targets,
            LocalStrmDeletion strm, MountedVideoMetadata mountedVideos, AutoSymlinkRefreshService refresh,
            EmbyClient emby, SmartStrmProperties properties, ApplicationEventPublisher events) {
        this.mapper = mapper; this.json = json; this.targets = targets; this.strm = strm;
        this.mountedVideos = mountedVideos; this.refresh = refresh; this.emby = emby;
        this.properties = properties; this.events = events;
    }

    @PostConstruct public void initialize() { mapper.createTable(); initialized = true; }
    @PreDestroy public void close() { worker.shutdownNow(); }

    @org.springframework.transaction.annotation.Transactional
    public void enqueueAndCheckpoint(String category, String directory, List<Video> videos,
            Completion completion, Runnable waitingCheckpoint) {
        waitingCheckpoint.run();
        enqueue(category, directory, videos, completion);
    }

    public void enqueue(String category, String directory, List<Video> videos, Completion completion) {
        enqueueManifest(manifest(category, directory, videos, completion, null));
    }

    @org.springframework.transaction.annotation.Transactional
    public void enqueueAdultPilot(String directory, List<Video> videos, Completion completion,
            AdultRclonePilot.Route route, Runnable waitingCheckpoint) {
        waitingCheckpoint.run();
        enqueueManifest(manifest("ADULT", directory, videos, completion, route));
    }

    private void enqueueManifest(Manifest manifest) {
        Completion completion = manifest.completion();
        if (completion == null || completion.type() == null || !completion.type().matches("[A-Za-z0-9_-]{1,32}")
                || completion.taskId() == null || !completion.taskId().matches("[A-Za-z0-9_-]{1,64}")
                || completion.terminalStatus() == null || completion.terminalStatus().isBlank()
                || completion.organized() < 0 || completion.skipped() < 0)
            throw new IllegalArgumentException("DELIVERY_COMPLETION_INVALID");
        Row existing = mapper.get(completion.type(), completion.taskId());
        if (existing == null) {
            long deadline = Math.addExact(System.currentTimeMillis(), properties.getCompletionTimeout().toMillis());
            try {
                mapper.insert(completion.type(), completion.taskId(), encode(new Payload(manifest, List.of(), 0, 0,
                        new Progress(manifest, displayPhase("PREPARE", manifest), "PENDING"))), deadline);
                wakeAfterCommit();
                return;
            } catch (DuplicateKeyException raced) { existing = mapper.get(completion.type(), completion.taskId()); }
        }
        if (existing == null || !decode(existing).manifest().equals(manifest))
            throw new IllegalStateException("DELIVERY_MANIFEST_CONFLICT");
    }

    @org.springframework.transaction.annotation.Transactional
    public void resume(String category, String directory, List<Video> videos, Completion completion) {
        enqueue(category, directory, videos, completion);
        resumeSaved(completion.type(), completion.taskId());
    }

    /** 与手动整理断点在同一事务 CAS。只重开已完整通知且在验收阶段超时的原清单。 */
    void reverifyAddition(String directory, List<Video> videos, Completion completion) {
        Row row = mapper.get(completion.type(), completion.taskId());
        if (row == null || !"FAILED".equals(row.phase()) || !"DELIVERY_DEADLINE_EXCEEDED".equals(row.lastError()))
            throw new IllegalStateException("原交付状态变化");
        Payload saved = decode(row);
        if (!saved.manifest().equals(manifest("TV", directory, videos, completion, null))
                || !"VERIFY".equals(saved.progress().failedStep) || !"DELIVERY_EMBY_PENDING".equals(saved.progress().failure)
                || saved.paths().size() != videos.size() || saved.notified() != videos.size() || saved.unknownEnd() != videos.size()
                || saved.progress().pointers == null || saved.progress().pointers.size() != videos.size())
            throw new IllegalStateException("原交付清单或验收断点不匹配");
        requireFrozenOutputs(saved);
        verifyMount(saved.manifest(), saved.progress());
        if (mapper.resume(row, "REVERIFY", System.currentTimeMillis() + properties.getCompletionTimeout().toMillis()) != 1)
            throw new IllegalStateException("DELIVERY_RECOVERY_CONFLICT");
        wakeAfterCommit();
    }

    void resumeSaved(String type, String id) {
        Row row = mapper.get(type, id);
        if (row == null || !Set.of("FAILED", "COMPLETE").contains(row.phase())) return;
        Payload saved = decode(row);
        String phase = "COMPLETE".equals(row.phase()) ? "VERIFY"
                : saved.progress().failedStep != null ? saved.progress().failedStep
                : saved.manifest().pilot() != null && saved.paths().size() < saved.manifest().videos().size()
                ? (saved.unknownEnd() > saved.paths().size() ? "PILOT_GENERATING" : "PILOT_NEXT")
                : saved.paths().isEmpty() ? "GENERATING"
                : saved.unknownEnd() > saved.notified() ? "NOTIFY_UNKNOWN"
                : saved.notified() == saved.paths().size() ? "VERIFY" : "NOTIFY";
        if (mapper.resume(row, phase, System.currentTimeMillis() + properties.getCompletionTimeout().toMillis()) != 1)
            throw new IllegalStateException("DELIVERY_RECOVERY_CONFLICT");
        wakeAfterCommit();
    }

    private void wakeAfterCommit() {
        if (!initialized) return;
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            schedulePoll();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() { schedulePoll(); }
        });
    }

    /** 单次只读验收；缺任何一个最终视频都失败，既不生成也不发送通知。 */
    public List<String> verifiedStrmPaths(String category, String directory, List<Video> videos) {
        Manifest m = manifest(category, directory, videos, null, null);
        Progress progress = new Progress(m, "MOUNT", "PENDING");
        List<String> outputs = verifyOutputs(m, progress);
        verifyMount(m, progress);
        return outputs;
    }

    /** Reuse immutable delivery evidence without resuming or rewriting the parent task. */
    boolean acceptsMetadata(String taskId, String output, String libraryId) {
        Row row = mapper.get("adult", taskId);
        if (row == null) return false;
        Manifest manifest = decode(row).manifest();
        if (!"ADULT".equals(manifest.category()) || !libraryId.equals(manifest.libraryId())) return false;
        String source = strm.resolveOwnedMediaSourcePath(output);
        if (source == null) return false;
        String file = Path.of(source).getFileName().toString();
        int dot = file.lastIndexOf('.');
        if (dot <= 0 || !Path.of(output).getFileName().toString().equals(file.substring(0, dot) + ".strm"))
            return false;
        List<Expected> matches = expected(manifest).stream()
                .filter(e -> e.source().equals(source) && e.parent().equals(Path.of(output).getParent())).toList();
        if (matches.size() != 1) return false;
        if (playbackCheck(manifest)) {
            adultPlayback.requireReady();
            mountedVideos.requireRegularFile(adultPlayback.resolve(source).toString(), matches.get(0).bytes());
        } else if (!manifest.ordinaryIngest() || !"COMPLETE".equals(row.phase()))
            mountedVideos.requireRegularFile(source, matches.get(0).bytes());
        return true;
    }

    /** Reconcile a legacy metadata claim only. Never rewrite the delivery manifest or parent status. */
    String legacyJavEvidence(String taskId, String output, String library, String id, String source) throws IOException {
        Row saved = mapper.get("adult", taskId);
        var matches = emby.findLibraryVideoItemsByPath(library, output);
        if (matches.size() != 1 || !id.equals(matches.get(0).id()) || !output.equals(matches.get(0).path()))
            return "当前媒体库没有唯一对应的影片，请核对收录位置";
        if (!source.equals(strm.resolveOwnedMediaSourcePath(output)) || !VideoFileExtensions.isVideo(source))
            return "播放入口已变化，未修改原资料";
        Path file = Path.of(source);
        String stem = file.getFileName().toString();
        if (!Path.of(output).getFileName().toString().equals(stem.substring(0, stem.lastIndexOf('.')) + ".strm"))
            return "播放入口与源文件名称不同，需核对文件归属";
        if (saved != null) {
            Manifest m = decode(saved).manifest();
            if (!"ADULT".equals(m.category()) || library.equals(m.libraryId())
                    || emby.listLibraries().stream().noneMatch(l -> l.id().equals(m.libraryId())
                    && AdminMediaLibraryScope.ADULT_OTHER.matchesName(l.name())))
                return "交付记录与实际播放文件不符，已停止写入";
            var exact = expected(m).stream().filter(e -> source.equals(e.source())
                    && Path.of(output).getParent().equals(e.parent())).toList();
            if (exact.size() != 1) return "历史登记的源文件与当前播放入口不符，需核对文件归属";
            mountedVideos.requireRegularFile(source, exact.get(0).bytes());
        } else {
            String directory = mapper.javDirectory(taskId);
            if (directory == null) return "缺少历史交付记录，无法确定原入库目录";
            var binding = targets.bindingForPath("ADULT", directory).orElse(null);
            if (binding == null) return "原入库目录未登记，无法确认文件归属";
            Path root = safePath(json.readTree(binding.asRequestBodyJson()).path("media_dir").asText());
            Path relative = safePath(binding.rootPath()).relativize(safePath(directory));
            Path sourceDirectory = root.resolve(relative);
            Path outputDirectory = safePath(binding.strmRootPath()).resolve(relative);
            Path nested = sourceDirectory.relativize(file.getParent());
            // Older imports may use a per-film folder beneath the task's dated directory.
            if (relative.startsWith("..") || relative.toString().isBlank()
                    || !file.getParent().startsWith(sourceDirectory) || nested.getNameCount() > 1
                    || !outputDirectory.resolve(nested).equals(Path.of(output).getParent())
                    || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
                return "缺少历史交付记录，当前文件与原入库目录无法对应";
            mountedVideos.requireRegularFile(source, Files.size(file));
        }
        return "VERIFIED";
    }

    List<String> completedPaths(String type, String taskId) {
        Row row = mapper.get(type, taskId);
        if (row == null || !"COMPLETE".equals(row.phase())) return List.of();
        var payload = decode(row);
        return List.copyOf(payload.paths());
    }

    public Evidence evidence(String type, String taskId) {
        Row row = mapper.get(type, taskId);
        if (row == null) return null;
        Payload payload = decode(row);
        Progress progress = payload.progress();
        String error = Set.of("FAILING", "FAILED").contains(row.phase()) && progress.failure != null
                ? progress.failure : row.lastError();
        String phase = "DELIVERY_ADMIN_RESUMED".equals(error) ? displayPhase(row.phase(), payload.manifest()) : progress.phase;
        return new Evidence(phase, "DELIVERY_ADMIN_RESUMED".equals(error) ? null : error,
                List.copyOf(progress.files), Map.copyOf(progress.milestones), Map.copyOf(progress.observations));
    }

    public long pendingCount() { return mapper.pendingCount(); }
    public boolean pending(String type, String taskId) {
        String phase = status(type, taskId);
        return phase != null && !Set.of("COMPLETE", "FAILED").contains(phase);
    }
    public String status(String type, String taskId) {
        Row row = mapper.get(type, taskId); return row == null ? null : row.phase();
    }

    @Scheduled(fixedDelayString = "#{@smartStrmProperties.pollInterval.toMillis()}")
    public void schedulePoll() {
        if (!queued.compareAndSet(false, true)) return;
        try {
            worker.execute(() -> {
                queued.set(false); // 单线程执行，运行中新增任务最多再排一次。
                try { runDue(); }
                catch (RuntimeException unavailable) { /* 下次轮询恢复；不记录外部响应或受保护配置。 */ }
            });
        } catch (java.util.concurrent.RejectedExecutionException stopped) { queued.set(false); }
    }

    // Package-visible deterministic entry for focused tests; production uses only the dedicated worker.
    void pollOnce() { runDue(); }

    private void runDue() {
        for (Row due : mapper.due(System.currentTimeMillis())) {
            Row row = due;
            // 每次只沿已提交的成功断点前进。分批通知或逐文件任务让出线程，避免独占队列。
            for (int step = 0; row != null && step < 8; step++) {
                if (Thread.currentThread().isInterrupted()) return;
                long lease = System.currentTimeMillis() + 60_000;
                if (mapper.claim(row, lease) != 1) break;
                Row claimed = new Row(row.taskType(), row.taskId(), row.payload(), row.phase(), row.deadline(),
                        row.version() + 1, lease, row.lastError());
                Payload payload = null;
                try {
                    payload = decode(claimed);
                    row = advance(claimed, payload);
                } catch (RuntimeException unavailable) {
                    // CAS 不允许旧版本覆盖已提交的外部写入意图。
                    String reason = unavailable.getMessage();
                    if (reason == null || !reason.matches("DELIVERY_[A-Z_]+")) reason = "DELIVERY_CHECK_PENDING";
                    // 只读等待由下一轮调度复核，避免再加一个完整周期而错过下一轮。
                    long next = switch (reason) {
                        case "DELIVERY_OUTPUT_PENDING", "DELIVERY_OUTPUT_INCOMPLETE", "DELIVERY_EMBY_PENDING" ->
                                System.currentTimeMillis();
                        default -> nextCheck();
                    };
                    mapper.checkpoint(claimed, payload == null ? claimed.payload() : encode(payload), claimed.phase(), next, reason);
                    break;
                }
            }
        }
    }

    private boolean playbackCheck(Manifest manifest) {
        return adultPlayback != null && "ADULT".equals(manifest.category()) && manifest.pilot() == null;
    }

    private Row advance(Row row, Payload payload) {
        Progress progress = payload.progress();
        if ("FAILING".equals(row.phase())) {
            events.publishEvent(new Failed(payload.manifest().completion(), "DELIVERY_DEADLINE_EXCEEDED"));
            checkpoint(row, payload, "FAILED", "DELIVERY_DEADLINE_EXCEEDED");
            return null;
        }
        if (System.currentTimeMillis() >= row.deadline()) {
            progress.failedStep = row.phase();
            progress.failure = row.lastError() == null || "DELIVERY_ADMIN_RESUMED".equals(row.lastError())
                    ? "DELIVERY_DEADLINE_EXCEEDED" : row.lastError();
            checkpoint(row, payload, "FAILING", "DELIVERY_DEADLINE_EXCEEDED"); return null;
        }
        Manifest m = payload.manifest();
        if (m.pilot() != null) adultPilot.validate(m.directory(), m.pilot());
        if (!m.equals(manifest(m.category(), m.directory(), m.videos(), m.completion(), m.pilot())))
            throw new IllegalStateException("DELIVERY_BINDING_CHANGED");
        // A resumed pre-upgrade row may still show the old failed mount check.
        if (!playbackCheck(m) && m.ordinaryIngest() && !progress.files.isEmpty() && !"SKIPPED".equals(progress.files.get(0).mount())) {
            for (int i = 0; i < progress.files.size(); i++) progress.mount(i, "SKIPPED", null);
        }
        switch (row.phase()) {
            case "PREPARE", "GENERATE" -> {
                if (playbackCheck(m) || !m.ordinaryIngest()) requireSources(m, progress);
                if (m.pilot() != null) { return checkpoint(row, payload, "PILOT_NEXT", null); }
                try {
                    List<String> existing = verifyOutputs(m, progress);
                    progress.observations.put("existing", System.currentTimeMillis());
                    return prepareNotification(row, payload, existing);
                } catch (IllegalStateException notReady) {
                    if (!Set.of("DELIVERY_OUTPUT_PENDING", "DELIVERY_OUTPUT_INCOMPLETE").contains(notReady.getMessage())) throw notReady;
                    // Sources were checked in this pass. Persist the unknown write before submitting.
                }
                Row generating = checkpoint(row, payload, "GENERATING", "DELIVERY_GENERATION_UNKNOWN");
                if (generating == null) return null;
                var outcome = refresh.submitDeliveryRefresh(m.category(), m.directory());
                // SKIPPED proves no submission. FAILED/exception is unknown and must never be resubmitted.
                if (outcome.status() == AutoSymlinkRefreshService.Status.SKIPPED) {
                    checkpoint(generating, payload, "GENERATE", "DELIVERY_GENERATION_NOT_SUBMITTED");
                } else if (outcome.status() == AutoSymlinkRefreshService.Status.SUBMITTED) {
                    progress.mark("T6");
                    return checkpoint(generating, payload, "GENERATING", null);
                }
            }
            case "GENERATING" -> {
                List<String> outputs = verifyOutputs(m, progress);
                return prepareNotification(row, payload, outputs);
            }
            case "PILOT_NEXT" -> { return submitPilotFile(row, payload); }
            case "PILOT_GENERATING" -> { return verifyPilotFile(row, payload); }
            case "REVERIFY" -> {
                requireFrozenOutputs(payload);
                verifyMount(m, progress);
                try {
                    for (String path : payload.paths()) {
                        Path pointer = Path.of(path);
                        var tracks = SubtitleLinkService.expected(pointer);
                        var originals = tracks.stream().map(t -> t.original().toString()).toList();
                        if (tracks.isEmpty() || !originals.containsAll(progress.subtitleOriginals.getOrDefault(path, List.of())))
                            throw new IOException("历史共享字幕缺失");
                        progress.subtitleOriginals.put(path, originals);
                    }
                    for (String path : payload.paths()) SubtitleLinkService.restoreLinks(Path.of(m.outputRoot()), Path.of(path));
                } catch (IOException unavailable) { throw new IllegalStateException("DELIVERY_SUBTITLE_PENDING", unavailable); }
                return checkpoint(row, payload.withPaths(payload.paths()), "NOTIFY", null);
            }
            case "NOTIFY" -> { return notifyNext(row, payload); }
            case "NOTIFY_UNKNOWN" -> {
                requireFrozenOutputs(payload);
                if (!exactItems(payload, payload.paths().subList(payload.notified(), payload.unknownEnd())).isEmpty()) {
                    Payload observed = payload.range(payload.unknownEnd(), payload.unknownEnd());
                    return checkpoint(row, observed, observed.notified() == observed.paths().size() ? "VERIFY" : "NOTIFY", null);
                } else checkpoint(row, payload, "NOTIFY_UNKNOWN", "DELIVERY_NOTIFICATION_UNKNOWN");
            }
            case "VERIFY" -> {
                requireFrozenOutputs(payload);
                var items = exactItems(payload, payload.paths());
                if (items.isEmpty()) throw new IllegalStateException("DELIVERY_EMBY_PENDING");
                if (playbackCheck(m) || !m.ordinaryIngest()) verifyMount(m, progress);
                progress.phase = "EMBY";
                Row verified = checkpoint(row, payload, "VERIFY", null);
                if (verified == null) return null;
                // Synchronous listeners own idempotent task completion. Never COMPLETE before they return.
                try { events.publishEvent(new Delivered(m.completion(), verifiedWork(m.category(), items))); }
                catch (RuntimeException unavailable) {
                    checkpoint(verified, payload, "VERIFY", "DELIVERY_COMPLETION_PENDING"); return null;
                }
                progress.phase = "COMPLETE";
                checkpoint(verified, payload, "COMPLETE", null);
            }
            default -> throw new IllegalStateException("DELIVERY_PHASE_INVALID");
        }
        return null;
    }

    private Row submitPilotFile(Row row, Payload payload) {
        Manifest m = payload.manifest();
        int index = payload.paths().size();
        if (index == m.videos().size()) {
            List<String> outputs = verifyOutputs(m, payload.progress());
            verifyMount(m, payload.progress());
            return prepareNotification(row, payload, outputs);
        }
        Expected candidate = expected(m).get(index);
        if (!verifyMountedFile(candidate, index, payload.progress())) throw new IllegalStateException("DELIVERY_MOUNT_PENDING");
        payload.progress().phase = "STRM";
        smart.requirePublishedSources(m.pilot().smartTask(), Map.of(candidate.source(), candidate.bytes()));
        if (candidate.source().equals(strm.resolveOwnedMediaSourcePath(pilotOutput(candidate).toString()))) {
            return verifyPilotFile(row, payload);
        }
        Row sent = checkpoint(row, payload.range(0, index + 1), "PILOT_GENERATING", "DELIVERY_GENERATION_UNKNOWN");
        if (sent == null) return null;
        try {
            smart.submitPilotFile(m.pilot().smartTask(), m.sourceRoot(), m.outputRoot(), Path.of(candidate.source()));
            payload.progress().mark("T6");
            return checkpoint(sent, payload.range(0, index + 1), "PILOT_GENERATING", null);
        } catch (com.medianexus.orchestrator.integration.autosymlink.AutoSymlinkClientException.NotSubmitted unsent) {
            checkpoint(sent, payload, "PILOT_NEXT", "DELIVERY_GENERATION_NOT_SUBMITTED");
            return null;
        }
    }

    private Row verifyPilotFile(Row row, Payload payload) {
        Manifest m = payload.manifest();
        Expected candidate = expected(m).get(payload.paths().size());
        Path output = pilotOutput(candidate);
        payload.progress().phase = "STRM";
        boolean verified = candidate.source().equals(strm.resolveOwnedMediaSourcePath(output.toString()));
        payload.progress().pointer(payload.paths().size(), verified ? "VERIFIED" : "PENDING");
        if (!verified) throw new IllegalStateException("DELIVERY_OUTPUT_PENDING");
        List<String> paths = new ArrayList<>(payload.paths());
        paths.add(output.toString());
        return checkpoint(row, payload.withPaths(List.copyOf(paths)), "PILOT_NEXT", null);
    }

    private static Path pilotOutput(Expected candidate) {
        String source = Path.of(candidate.source()).getFileName().toString();
        return candidate.parent().resolve(source.substring(0, source.lastIndexOf('.')) + ".strm");
    }

    private Row notifyNext(Row row, Payload payload) {
        requireFrozenOutputs(payload);
        if (payload.manifest().videos().get(0).group() == null && !exactItems(payload, payload.paths()).isEmpty()) {
            if (payload.notified() == 0) payload.progress().observations.put("indexed", System.currentTimeMillis());
            return checkpoint(row, payload, "VERIFY", null);
        }
        if (playbackCheck(payload.manifest()) || !payload.manifest().ordinaryIngest()) verifyMount(payload.manifest(), payload.progress());
        int end = Math.min(payload.paths().size(), payload.notified() + 200);
        Payload unknown = payload.range(payload.notified(), end);
        Row saved = checkpoint(row, unknown, "NOTIFY_UNKNOWN", "DELIVERY_NOTIFICATION_UNKNOWN");
        if (saved == null) return null;
        emby.notifyMediaCreated(payload.paths().subList(payload.notified(), end));
        payload.progress().observations.put("notified", System.currentTimeMillis());
        Payload notified = payload.range(end, end);
        return checkpoint(saved, notified, end == payload.paths().size() ? "VERIFY" : "NOTIFY", null);
    }

    // 只复用整批一致的作品。单集 Id 和 ParentId（季）均不能用于剧集定位。
    static VerifiedWork verifiedWork(String category, List<EmbyItem> items) {
        if ("MOVIE".equals(category) && items.size() == 1 && "Movie".equals(items.get(0).type())) {
            var movie = items.get(0);
            return new VerifiedWork(movie.id(), movie.name(), null);
        }
        if (!"TV".equals(category) && !"ANIME".equals(category)) return null;
        VerifiedWork work = null;
        for (var item : items) {
            if (!"Episode".equals(item.type()) || item.seriesId() == null || item.seriesId().isBlank()
                    || item.seriesId().equals(item.id()) || item.season() == null || item.season() < 0) return null;
            var current = new VerifiedWork(item.seriesId(), item.seriesName(), item.season());
            if (work != null && !work.equals(current)) return null;
            work = current;
        }
        return work;
    }

    private Row prepareNotification(Row row, Payload payload, List<String> outputs) {
        Manifest m = payload.manifest();
        if (m.videos().get(0).group() != null) {
            for (var video : m.videos()) {
                var prior = video.previous();
                if (prior == null || outputs.contains(prior.path())) continue;
                if (outputs.stream().noneMatch(path -> safePath(path).getParent().equals(safePath(prior.path()).getParent())))
                    throw new IllegalStateException("DELIVERY_POINTER_SCOPE_CHANGED");
                versionArchive.retirePointer(prior, m.completion().taskId());
            }
        }
        if (Set.of("MOVIE", "TV", "ANIME").contains(m.category())) {
            var expected = SubtitleLinkService.reconcileExpected(Path.of(m.outputRoot()), outputs);
            for (var path : outputs) {
                var tracks = expected.get(Path.of(path));
                if (tracks != null) payload.progress().subtitleOriginals.put(path,
                        tracks.stream().map(t -> t.original().toString()).toList());
            }
        }
        var deleted = m.videos().stream().map(Video::previous).filter(Objects::nonNull)
                .map(ManualReplacement.Pointer::path).filter(p -> !outputs.contains(p)).toList();
        Row saved = checkpoint(row, payload.withPaths(outputs), "NOTIFY", null);
        if (saved != null && !deleted.isEmpty()) emby.notifyMediaDeleted(deleted);
        return saved;
    }

    private static boolean episodeMatches(JsonNode detail, EmbyItem item, int episode) {
        return "Episode".equals(detail.path("Type").asText()) && item.id().equals(detail.path("Id").asText())
                && item.seriesId() != null && !item.seriesId().isBlank() && item.seriesId().equals(detail.path("SeriesId").asText())
                && item.season() != null && item.season() == detail.path("ParentIndexNumber").asInt(-1)
                && detail.path("IndexNumber").asInt(-1) == episode
                && (!detail.hasNonNull("IndexNumberEnd") || detail.path("IndexNumberEnd").asInt(-1) == episode);
    }

    private List<EmbyItem> versionItems(Payload payload, List<String> paths) {
        var m = payload.manifest();
        var progress = payload.progress();
        var files = expected(m);
        var groups = new TreeMap<Integer, List<Integer>>();
        for (int i = 0; i < m.videos().size(); i++)
            groups.computeIfAbsent(m.videos().get(i).group(), key -> new ArrayList<>()).add(i);
        var result = new ArrayList<EmbyItem>();
        var seen = new HashSet<String>();
        var viewer = emby.listUsers().stream().filter(u -> u.administrator() && !u.disabled()
                && u.id() != null && !u.id().isBlank()).findFirst().orElseThrow();
        List<JsonNode> episodes = null;
        String seasonId = null;
        for (var group : groups.entrySet()) {
            var indices = group.getValue();
            if (indices.stream().noneMatch(i -> paths.contains(progress.pointers.get(i)))) continue;
            var candidates = new LinkedHashMap<String, EmbyItem>();
            String type = group.getKey() == 0 ? "Movie" : "Episode";
            for (int index : indices) {
                String pointer = progress.pointers.get(index);
                var matches = emby.findVideoItemsByPath(pointer);
                if (matches.size() > 1) return List.of();
                if (matches.isEmpty()) continue;
                var candidate = matches.get(0);
                if (!pointer.equals(candidate.path()) || !type.equals(candidate.type())
                        || candidate.id() == null || candidate.id().isBlank() || !seen.add(candidate.id())) return List.of();
                candidates.put(candidate.id(), candidate);
                if (group.getKey() == 0) continue;
                var detail = emby.subtitleMovie(null, candidate.id());
                String parent = detail.path("ParentId").asText("");
                if (parent.isBlank() || !pointer.equals(detail.path("Path").asText())
                        || !episodeMatches(detail, candidate, group.getKey())) return List.of();
                if (seasonId == null) {
                    seasonId = parent;
                    episodes = emby.subtitleItems(viewer.id(), parent, "Episode", "Path,ParentId");
                }
                if (!seasonId.equals(parent)) return List.of();
            }
            if (candidates.isEmpty()) return List.of();
            EmbyItem item;
            if (group.getKey() != 0) {
                var visible = episodes.stream().filter(e -> e.path("IndexNumber").asInt(-1) == group.getKey()).toList();
                if (visible.size() != 1) return List.of();
                var row = visible.get(0);
                item = candidates.get(row.path("Id").asText());
                if (item == null || !episodeMatches(row, item, group.getKey())
                        || !seasonId.equals(row.path("ParentId").asText()) || !item.path().equals(row.path("Path").asText())
                        || candidates.values().stream().anyMatch(c -> !item.seriesId().equals(c.seriesId())
                            || !item.season().equals(c.season()))) return List.of();
            } else {
                item = candidates.values().iterator().next();
                var movie = emby.subtitleMovie(viewer.id(), item.id());
                if (!type.equals(movie.path("Type").asText()) || !item.path().equals(movie.path("Path").asText())) return List.of();
            }
            var playback = emby.playbackSources(viewer.id(), item.id());
            if (playback.size() != indices.size()) return List.of();
            var sources = new HashSet<String>();
            for (int index : indices) {
                String path = progress.pointers.get(index);
                var file = files.get(index);
                var hits = new ArrayList<com.fasterxml.jackson.databind.JsonNode>();
                for (var source : playback) {
                    String actual = source.path("Path").asText();
                    if (path.equals(actual) || file.source().equals(actual)) hits.add(source);
                }
                if (hits.size() != 1) return List.of();
                String sourceId = hits.get(0).path("Id").asText("");
                if (sourceId.isBlank() || !sources.add(sourceId)) return List.of();
                try {
                    var tracks = SubtitleLinkService.expected(Path.of(path));
                    var originals = tracks.stream().map(t -> t.original().toString()).toList();
                    if (!originals.containsAll(progress.subtitleOriginals.getOrDefault(path, List.of())))
                        throw new IOException("同步时记录的共享字幕缺失");
                    if (!tracks.isEmpty()) emby.verifyLinkedSubtitles(item.id(), hits.get(0), tracks, file.source());
                } catch (IOException | RuntimeException unavailable) {
                    throw new IllegalStateException("DELIVERY_SUBTITLE_PENDING", unavailable);
                }
                progress.indexed(index, "VERIFIED");
            }
            result.add(item);
        }
        progress.observations.put("emby", System.currentTimeMillis());
        if (paths.size() == payload.paths().size()) progress.mark("T8");
        return result;
    }

    private List<EmbyItem> exactItems(Payload payload, List<String> paths) {
        Manifest manifest = payload.manifest();
        Progress progress = payload.progress();
        progress.phase = "EMBY";
        if (manifest.videos().get(0).group() != null) {
            if ("DELIVERY_SUBTITLE_PENDING".equals(progress.failure)) {
                try {
                    for (String path : paths) SubtitleLinkService.restoreLinks(Path.of(manifest.outputRoot()), Path.of(path));
                } catch (IOException unreadable) { throw new IllegalStateException("DELIVERY_SUBTITLE_PENDING", unreadable); }
            }
            return versionItems(payload, paths);
        }
        Map<String, Integer> indices = new HashMap<>();
        for (int i = 0; i < progress.pointers.size(); i++) indices.put(progress.pointers.get(i), i);
        Map<String, Integer> ids = new HashMap<>();
        List<EmbyItem> verified = new ArrayList<>(paths.size());
        boolean unavailable = false;
        for (String path : paths) {
            int index = indices.get(path);
            List<EmbyItem> items;
            String indexedPath = path;
            try {
                boolean forum = "ADULT".equals(manifest.category()) && path.startsWith(manifest.outputRoot() + "/Other/色花堂/");
                if (forum) indexedPath = strm.embyPath(path);
                items = manifest.pilot() == null && !forum ? emby.findVideoItemsByPath(path)
                        : emby.findLibraryVideoItemsByPath(manifest.libraryId(), indexedPath);
            } catch (RuntimeException failure) {
                progress.indexed(index, "UNKNOWN");
                unavailable = true;
                continue;
            }
            if (items.size() != 1 || !indexedPath.equals(items.get(0).path()) || items.get(0).id() == null
                    || items.get(0).id().isBlank()) {
                progress.indexed(index, items.isEmpty() ? "PENDING" : "FAILED");
                continue;
            }
            verified.add(items.get(0));
            Integer duplicate = ids.putIfAbsent(items.get(0).id(), index);
            if (duplicate != null) progress.indexed(duplicate, "FAILED");
            progress.indexed(index, duplicate == null ? "VERIFIED" : "FAILED");
        }
        progress.observations.put("emby", System.currentTimeMillis());
        if (unavailable) throw new IllegalStateException("DELIVERY_EMBY_UNAVAILABLE");
        if (paths.isEmpty() || ids.size() != paths.size()) return List.of();
        if (paths.size() == payload.paths().size()) progress.mark("T8");
        return verified;
    }

    private void requireFrozenOutputs(Payload payload) {
        if (payload.paths().isEmpty() || !verifyOutputs(payload.manifest(), payload.progress()).equals(payload.paths()))
            throw new IllegalStateException("DELIVERY_OUTPUT_CHANGED");
    }

    private Manifest manifest(String category, String directory, List<Video> videos, Completion completion,
            AdultRclonePilot.Route pilot) {
        Path dir = safePath(directory);
        var binding = targets.bindingForPath(category, directory)
                .orElseThrow(() -> new IllegalStateException("DELIVERY_REGISTERED_BINDING_REQUIRED"));
        Path root = safePath(binding.rootPath());
        Path output = safePath(binding.strmRootPath());
        if (!dir.startsWith(root) || dir.equals(root) || videos == null || videos.isEmpty() || videos.size() > MAX_VIDEOS)
            throw new IllegalArgumentException("DELIVERY_MANIFEST_INVALID");
        String source;
        try { source = json.readTree(binding.asRequestBodyJson()).path("media_dir").asText(); }
        catch (JsonProcessingException | NullPointerException invalid) { throw new IllegalStateException("DELIVERY_SOURCE_BINDING_INVALID"); }
        if (pilot != null) source = pilot.source();
        safePath(source);
        Set<String> unique = new HashSet<>();
        for (Video video : videos) {
            if (video == null || video.bytes() <= 0) throw new IllegalArgumentException("DELIVERY_VIDEO_INVALID");
            Path path = safePath(video.path());
            if (!path.startsWith(dir) || path.equals(dir) || !unique.add(video.path()))
                throw new IllegalArgumentException("DELIVERY_VIDEO_INVALID");
        }
        List<Video> ordered = videos.stream().sorted(Comparator.comparing(Video::path)).toList();
        return new Manifest(category, directory, ordered, completion, binding.targetId(), root.toString(), source,
                output.toString(), pilot == null ? binding.embyLibraryId() : pilot.library(), pilot);
    }

    private static Path safePath(String value) {
        if (value == null || value.isBlank() || value.indexOf('\\') >= 0)
            throw new IllegalArgumentException("DELIVERY_PATH_INVALID");
        Path path = Path.of(value);
        if (!path.isAbsolute() || !path.normalize().equals(path) || !path.toString().equals(value))
            throw new IllegalArgumentException("DELIVERY_PATH_INVALID");
        for (Path component : path) {
            String name = component.toString();
            if (name.startsWith("adult-task") || name.startsWith("__ltx_replace__"))
                throw new IllegalArgumentException("DELIVERY_TEMPORARY_PATH");
        }
        return path;
    }

    private List<Expected> expected(Manifest m) {
        Path root = Path.of(m.ingestRoot());
        return m.videos().stream().map(video -> {
            Path relative = root.relativize(Path.of(video.path()));
            return new Expected(Path.of(m.sourceRoot()).resolve(relative).toString(), video.bytes(),
                    Path.of(m.outputRoot()).resolve(relative).getParent());
        }).toList();
    }

    private boolean verifyMountedFile(Expected file, int index, Progress progress) {
        progress.phase = "MOUNT";
        try {
            mountedVideos.requireRegularFile(file.source(), file.bytes());
            progress.mount(index, "VERIFIED", null);
            return true;
        } catch (RuntimeException unavailable) {
            progress.mount(index, "FAILED", unavailable instanceof MountedVideoMetadata.SizeMismatch
                    ? "挂载文件大小与发布清单不符" : "挂载文件类型、大小或可用性未通过核验");
            return false;
        }
    }

    private void verifyMount(Manifest m, Progress progress) {
        List<Expected> files = expected(m);
        if (playbackCheck(m)) {
            progress.phase = "MOUNT";
            adultPlayback.requireReady();
            files = files.stream().map(file -> new Expected(adultPlayback.resolve(file.source()).toString(),
                    file.bytes(), file.parent())).toList();
        }
        boolean complete = true;
        for (int i = 0; i < files.size(); i++) {
            if (!verifyMountedFile(files.get(i), i, progress)) complete = false;
            if (Thread.currentThread().isInterrupted()) throw new IllegalStateException("DELIVERY_MOUNT_INTERRUPTED");
        }
        progress.observations.put("mount", System.currentTimeMillis());
        if (!complete) throw new IllegalStateException("DELIVERY_MOUNT_PENDING");
        progress.mark("T5");
    }

    private void requireSources(Manifest manifest, Progress progress) {
        verifyMount(manifest, progress);
        progress.phase = "STRM";
        Map<String, Long> files = new LinkedHashMap<>();
        for (Expected e : expected(manifest)) files.put(e.source(), e.bytes());
        try {
            if (manifest.pilot() == null) refresh.requireDeliverySources(manifest.category(), manifest.directory(), files);
            else smart.requirePublishedSources(manifest.pilot().smartTask(), files);
        } catch (RuntimeException unavailable) { throw new IllegalStateException("DELIVERY_SOURCE_VIEW_PENDING"); }
    }

    private List<String> verifyOutputs(Manifest m, Progress progress) {
        progress.phase = "STRM";
        List<Expected> files = expected(m);
        Map<String, Integer> indices = new HashMap<>();
        Set<Path> parents = new LinkedHashSet<>();
        for (int i = 0; i < files.size(); i++) {
            indices.put(files.get(i).source(), i);
            parents.add(files.get(i).parent());
        }
        List<String> covered = new ArrayList<>(Collections.nCopies(files.size(), null));
        int entries = 0;
        String conflict = null;
        Map<Integer, String> conflicts = new HashMap<>();
        progress.observations.put("scan", System.currentTimeMillis());
        try {
            Path root = Path.of(m.outputRoot());
            if (!Files.isDirectory(root)) throw new IllegalStateException("DELIVERY_OUTPUT_PENDING");
            Path realRoot = root.toRealPath();
            for (Path parent : parents) {
                if (!Files.isDirectory(parent)) continue;
                Path actual = parent.toRealPath();
                if (!actual.startsWith(realRoot)) throw new IllegalStateException("DELIVERY_OUTPUT_OUTSIDE_ROOT");
                safePath(actual.toString());
                // Direct children only: temporary descendants can never satisfy the final manifest.
                try (var children = Files.newDirectoryStream(parent)) {
                    for (Path child : children) {
                        if (++entries > MAX_ENTRIES) throw new IllegalStateException("DELIVERY_SCAN_LIMIT");
                        if (!child.toString().endsWith(".strm") || !Files.isRegularFile(child, LinkOption.NOFOLLOW_LINKS)) continue;
                        safePath(child.toString());
                        safePath(child.toRealPath().toString());
                        Integer index = indices.get(strm.resolveOwnedMediaSourcePath(child.toString()));
                        if (index == null || !files.get(index).parent().equals(parent)) continue;
                        String previous = covered.set(index, child.toString());
                        if (previous != null) {
                            conflicts.put(index, Path.of(previous).getFileName() + " · " + child.getFileName());
                            conflict = "DELIVERY_OUTPUT_AMBIGUOUS";
                        } else if (progress.pointers != null && !child.toString().equals(progress.pointers.get(index))) {
                            conflicts.put(index, child.getFileName().toString());
                            conflict = "DELIVERY_OUTPUT_CHANGED";
                        }
                    }
                }
            }
        } catch (IOException unavailable) { throw new IllegalStateException("DELIVERY_OUTPUT_PENDING"); }
        // 扫描中断时不能用先遇到的入口证明唯一性。
        for (int i = 0; i < covered.size(); i++) {
            if (conflicts.containsKey(i)) progress.pointer(i, "FAILED", conflicts.get(i));
            else if (covered.get(i) == null) progress.pointer(i, "PENDING");
            else progress.pointer(i, "VERIFIED", Path.of(covered.get(i)).getFileName().toString());
        }
        progress.observations.put("strm", System.currentTimeMillis());
        if (conflict != null) throw new IllegalStateException(conflict);
        if (covered.contains(null)) throw new IllegalStateException("DELIVERY_OUTPUT_INCOMPLETE");
        progress.pointers = covered;
        progress.mark("T7");
        return covered.stream().sorted().toList();
    }

    private static String displayPhase(String step, Manifest manifest) {
        return switch (step) {
            case "PREPARE" -> manifest.ordinaryIngest() ? "STRM" : "MOUNT";
            case "GENERATE", "GENERATING", "PILOT_NEXT", "PILOT_GENERATING" -> "STRM";
            case "REVERIFY", "NOTIFY", "NOTIFY_UNKNOWN", "VERIFY" -> "EMBY";
            case "COMPLETE" -> "COMPLETE";
            default -> "UNKNOWN";
        };
    }

    private Row checkpoint(Row row, Payload payload, String phase, String error) {
        if (!Set.of("FAILED", "FAILING").contains(phase)) payload.progress().phase = displayPhase(phase, payload.manifest());
        String encoded = encode(payload);
        long next = nextCheck();
        if (mapper.checkpoint(row, encoded, phase, next, error) != 1) return null;
        return new Row(row.taskType(), row.taskId(), encoded, phase, row.deadline(), row.version()+1, next, error);
    }
    private long nextCheck() { return System.currentTimeMillis() + properties.getPollInterval().toMillis(); }
    private String encode(Payload payload) {
        try { return json.writeValueAsString(payload); }
        catch (JsonProcessingException invalid) { throw new IllegalStateException("DELIVERY_PAYLOAD_INVALID"); }
    }
    private Payload decode(Row row) {
        try {
            Payload saved = json.readValue(row.payload(), Payload.class);
            if (saved.progress() != null) return saved;
            // 历史行只有批次游标，不能反推每个视频的核验结果或时间。
            return new Payload(saved.manifest(), saved.paths(), saved.notified(), saved.unknownEnd(),
                    new Progress(saved.manifest(), displayPhase(row.phase(), saved.manifest()), "UNKNOWN"));
        } catch (JsonProcessingException invalid) { throw new IllegalStateException("DELIVERY_PAYLOAD_INVALID"); }
    }
}
