package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.config.SmartStrmProperties;
import com.medianexus.orchestrator.integration.emby.EmbyClient;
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

/** 持久交付只写一次生成/通知请求；结果未知时只读观察，不重下、不移动、不补全库扫描。 */
@Service
public class StrmDeliveryService {
    public record Video(String path, long bytes) {}
    public record Completion(String type, String taskId, String terminalStatus, int organized, int skipped) {}
    public record Delivered(Completion completion) {}
    public record Failed(Completion completion, String reason) {}

    record Manifest(String category, String directory, List<Video> videos, Completion completion,
                    String targetId, String ingestRoot, String sourceRoot, String outputRoot, String libraryId,
                    AdultRclonePilot.Route pilot) {}
    record Payload(Manifest manifest, List<String> paths, int notified, int unknownEnd) {}
    private record Expected(String source, long bytes, Path parent) {}
    private static final int MAX_VIDEOS = 10_000;
    private static final int MAX_ENTRIES = 20_000;
    private final StrmDeliveryMapper mapper;
    private final ObjectMapper json;
    private final IngestTargetRegistry targets;
    private final LocalStrmDeletion strm;
    private final OrganizationMediaReadability readability;
    private final AutoSymlinkRefreshService refresh;
    private final EmbyClient emby;
    private final SmartStrmProperties properties;
    private final ApplicationEventPublisher events;
    @org.springframework.beans.factory.annotation.Autowired
    private AdultRclonePilot adultPilot;
    @org.springframework.beans.factory.annotation.Autowired
    private com.medianexus.orchestrator.integration.smartstrm.SmartStrmGeneration smart;
    private final AtomicBoolean busy = new AtomicBoolean();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "strm-delivery"); thread.setDaemon(true); return thread;
    });

    public StrmDeliveryService(StrmDeliveryMapper mapper, ObjectMapper json, IngestTargetRegistry targets,
            LocalStrmDeletion strm, OrganizationMediaReadability readability, AutoSymlinkRefreshService refresh,
            EmbyClient emby, SmartStrmProperties properties, ApplicationEventPublisher events) {
        this.mapper = mapper; this.json = json; this.targets = targets; this.strm = strm;
        this.readability = readability; this.refresh = refresh; this.emby = emby;
        this.properties = properties; this.events = events;
    }

    @PostConstruct public void initialize() { mapper.createTable(); }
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
                mapper.insert(completion.type(), completion.taskId(), encode(new Payload(manifest, List.of(), 0, 0)), deadline);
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

    void resumeSaved(String type, String id) {
        Row row = mapper.get(type, id);
        if (row == null || !Set.of("FAILED", "COMPLETE").contains(row.phase())) return;
        Payload saved = decode(row);
        String phase = saved.manifest().pilot() != null && saved.paths().size() < saved.manifest().videos().size()
                ? (saved.unknownEnd() > saved.paths().size() ? "PILOT_GENERATING" : "PILOT_NEXT")
                : saved.paths().isEmpty() ? "GENERATING"
                : saved.unknownEnd() > saved.notified() ? "NOTIFY_UNKNOWN"
                : saved.notified() == saved.paths().size() ? "VERIFY" : "NOTIFY";
        if (mapper.resume(row, phase, System.currentTimeMillis() + properties.getCompletionTimeout().toMillis()) != 1)
            throw new IllegalStateException("DELIVERY_RECOVERY_CONFLICT");
    }

    /** 单次只读验收；缺任何一个最终视频都失败，既不生成也不发送通知。 */
    public List<String> verifiedStrmPaths(String category, String directory, List<Video> videos) {
        return verifyOutputs(manifest(category, directory, videos, null, null));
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
        if (!busy.compareAndSet(false, true)) return;
        try {
            worker.execute(() -> {
                try { runDue(); }
                catch (RuntimeException unavailable) { /* 下次轮询恢复；不记录外部响应或受保护配置。 */ }
                finally { busy.set(false); }
            });
        } catch (java.util.concurrent.RejectedExecutionException stopped) { busy.set(false); }
    }

    // Package-visible deterministic entry for focused tests; production uses only the dedicated worker.
    void pollOnce() {
        if (!busy.compareAndSet(false, true)) return;
        try { runDue(); } finally { busy.set(false); }
    }

    private void runDue() {
        for (Row row : mapper.due(System.currentTimeMillis())) {
            long lease = System.currentTimeMillis() + 60_000;
            if (mapper.claim(row, lease) != 1) continue;
            Row claimed = new Row(row.taskType(), row.taskId(), row.payload(), row.phase(), row.deadline(),
                    row.version() + 1, lease, row.lastError());
            try { advance(claimed); }
            catch (RuntimeException unavailable) {
                // A successful checkpoint may already have consumed this version: CAS must not overwrite it.
                String reason = unavailable.getMessage();
                if (reason == null || !reason.matches("DELIVERY_[A-Z_]+")) reason = "DELIVERY_CHECK_PENDING";
                mapper.checkpoint(claimed, claimed.payload(), claimed.phase(), nextCheck(), reason);
            }
        }
    }

    private void advance(Row row) {
        Payload payload = decode(row);
        if ("FAILING".equals(row.phase())) {
            events.publishEvent(new Failed(payload.manifest().completion(), "DELIVERY_DEADLINE_EXCEEDED"));
            checkpoint(row, payload, "FAILED", "DELIVERY_DEADLINE_EXCEEDED");
            return;
        }
        if (System.currentTimeMillis() >= row.deadline()) {
            checkpoint(row, payload, "FAILING", "DELIVERY_DEADLINE_EXCEEDED"); return;
        }
        Manifest m = payload.manifest();
        if (m.pilot() != null) adultPilot.validate(m.directory(), m.pilot());
        if (!m.equals(manifest(m.category(), m.directory(), m.videos(), m.completion(), m.pilot())))
            throw new IllegalStateException("DELIVERY_BINDING_CHANGED");
        switch (row.phase()) {
            case "PREPARE" -> {
                requireSources(m);
                if (m.pilot() != null) { checkpoint(row, payload, "PILOT_NEXT", null); return; }
                List<String> existing;
                try { existing = verifyOutputs(m); }
                catch (IllegalStateException notReady) {
                    if (!Set.of("DELIVERY_OUTPUT_PENDING", "DELIVERY_OUTPUT_INCOMPLETE").contains(notReady.getMessage())) throw notReady;
                    checkpoint(row, payload, "GENERATE", null); return;
                }
                checkpoint(row, new Payload(m, existing, 0, 0), "NOTIFY", null);
            }
            case "GENERATE" -> {
                // The existing bounded source probe establishes mount visibility before submitting any write.
                requireSources(m);
                Row generating = checkpoint(row, payload, "GENERATING", null);
                if (generating == null) return;
                var outcome = refresh.submitDeliveryRefresh(m.category(), m.directory());
                // SKIPPED proves no submission. FAILED/exception is unknown and must never be resubmitted.
                if (outcome.status() == AutoSymlinkRefreshService.Status.SKIPPED)
                    checkpoint(generating, payload, "GENERATE", "DELIVERY_GENERATION_NOT_SUBMITTED");
            }
            case "GENERATING" -> checkpoint(row, new Payload(m, verifyOutputs(m), 0, 0), "NOTIFY", null);
            case "PILOT_NEXT" -> submitPilotFile(row, payload);
            case "PILOT_GENERATING" -> verifyPilotFile(row, payload);
            case "NOTIFY" -> notifyNext(row, payload);
            case "NOTIFY_UNKNOWN" -> {
                requireFrozenOutputs(payload);
                if (exact(m, payload.paths().subList(payload.notified(), payload.unknownEnd()))) {
                    Payload observed = new Payload(m, payload.paths(), payload.unknownEnd(), payload.unknownEnd());
                    checkpoint(row, observed, observed.notified() == observed.paths().size() ? "VERIFY" : "NOTIFY", null);
                } else checkpoint(row, payload, "NOTIFY_UNKNOWN", "DELIVERY_NOTIFICATION_UNKNOWN");
            }
            case "VERIFY" -> {
                requireFrozenOutputs(payload);
                if (!exact(m, payload.paths())) throw new IllegalStateException("DELIVERY_EMBY_PENDING");
                // Synchronous listeners own idempotent task completion. Never COMPLETE before they return.
                events.publishEvent(new Delivered(m.completion()));
                checkpoint(row, payload, "COMPLETE", null);
            }
            default -> throw new IllegalStateException("DELIVERY_PHASE_INVALID");
        }
    }

    private void submitPilotFile(Row row, Payload payload) {
        Manifest m = payload.manifest();
        int index = payload.paths().size();
        if (index == m.videos().size()) {
            checkpoint(row, new Payload(m, verifyOutputs(m), 0, 0), "NOTIFY", null);
            return;
        }
        Expected candidate = expected(m).get(index);
        readability.requireReadable(candidate.source(), candidate.bytes());
        smart.requirePublishedSources(m.pilot().smartTask(), Map.of(candidate.source(), candidate.bytes()));
        if (candidate.source().equals(strm.resolveOwnedMediaSourcePath(pilotOutput(candidate).toString()))) {
            verifyPilotFile(row, payload);
            return;
        }
        Row sent = checkpoint(row, new Payload(m, payload.paths(), 0, index + 1), "PILOT_GENERATING", null);
        if (sent == null) return;
        try {
            smart.submitPilotFile(m.pilot().smartTask(), m.sourceRoot(), m.outputRoot(), Path.of(candidate.source()));
        } catch (com.medianexus.orchestrator.integration.autosymlink.AutoSymlinkClientException.NotSubmitted unsent) {
            checkpoint(sent, payload, "PILOT_NEXT", "DELIVERY_GENERATION_NOT_SUBMITTED");
        }
    }

    private void verifyPilotFile(Row row, Payload payload) {
        Manifest m = payload.manifest();
        Expected candidate = expected(m).get(payload.paths().size());
        Path output = pilotOutput(candidate);
        if (!candidate.source().equals(strm.resolveOwnedMediaSourcePath(output.toString())))
            throw new IllegalStateException("DELIVERY_OUTPUT_PENDING");
        List<String> paths = new ArrayList<>(payload.paths());
        paths.add(output.toString());
        checkpoint(row, new Payload(m, List.copyOf(paths), 0, 0), "PILOT_NEXT", null);
    }

    private static Path pilotOutput(Expected candidate) {
        String source = Path.of(candidate.source()).getFileName().toString();
        return candidate.parent().resolve(source.substring(0, source.lastIndexOf('.')) + ".strm");
    }

    private void notifyNext(Row row, Payload payload) {
        requireFrozenOutputs(payload);
        if (exact(payload.manifest(), payload.paths())) { checkpoint(row, payload, "VERIFY", null); return; }
        int end = Math.min(payload.paths().size(), payload.notified() + 200);
        Payload unknown = new Payload(payload.manifest(), payload.paths(), payload.notified(), end);
        Row saved = checkpoint(row, unknown, "NOTIFY_UNKNOWN", null);
        if (saved == null) return;
        emby.notifyMediaCreated(payload.paths().subList(payload.notified(), end));
        Payload notified = new Payload(payload.manifest(), payload.paths(), end, end);
        checkpoint(saved, notified, end == payload.paths().size() ? "VERIFY" : "NOTIFY", null);
    }

    private boolean exact(Manifest manifest, List<String> paths) {
        if (paths.isEmpty()) return false;
        Set<String> ids = new HashSet<>();
        for (String path : paths) {
            var items = manifest.pilot() == null ? emby.findVideoItemsByPath(path)
                    : emby.findLibraryVideoItemsByPath(manifest.libraryId(), path);
            if (items.size() != 1 || !path.equals(items.get(0).path()) || items.get(0).id() == null
                    || items.get(0).id().isBlank() || !ids.add(items.get(0).id())) return false;
        }
        return true;
    }

    private void requireFrozenOutputs(Payload payload) {
        if (payload.paths().isEmpty() || !verifyOutputs(payload.manifest()).equals(payload.paths()))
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

    private void requireSources(Manifest manifest) {
        for (Expected e : expected(manifest)) readability.requireReadable(e.source(), e.bytes());
        Map<String, Long> files = new LinkedHashMap<>();
        for (Expected e : expected(manifest)) files.put(e.source(), e.bytes());
        if (manifest.pilot() == null) refresh.requireDeliverySources(manifest.category(), manifest.directory(), files);
        else smart.requirePublishedSources(manifest.pilot().smartTask(), files);
    }

    private List<String> verifyOutputs(Manifest m) {
        List<Expected> expected = expected(m);
        Map<String, Expected> sources = new HashMap<>();
        Set<Path> parents = new LinkedHashSet<>();
        for (Expected e : expected) { sources.put(e.source(), e); parents.add(e.parent()); }
        Map<String, String> covered = new HashMap<>();
        int entries = 0;
        try {
            Path root = Path.of(m.outputRoot());
            if (!Files.isDirectory(root)) throw new IllegalStateException("DELIVERY_OUTPUT_PENDING");
            Path realRoot = root.toRealPath();
            for (Path parent : parents) {
                if (!Files.isDirectory(parent) || !parent.toRealPath().startsWith(realRoot))
                    throw new IllegalStateException("DELIVERY_OUTPUT_PENDING");
                safePath(parent.toRealPath().toString());
                // Direct children only: temporary descendants can never satisfy the final manifest.
                try (var children = Files.newDirectoryStream(parent)) {
                    for (Path child : children) {
                        if (++entries > MAX_ENTRIES) throw new IllegalStateException("DELIVERY_SCAN_LIMIT");
                        if (!child.toString().endsWith(".strm") || !Files.isRegularFile(child, LinkOption.NOFOLLOW_LINKS)) continue;
                        safePath(child.toString());
                        safePath(child.toRealPath().toString());
                        String source = strm.resolveOwnedMediaSourcePath(child.toString());
                        Expected e = sources.get(source);
                        if (e == null || !e.parent().equals(parent)) continue;
                        if (covered.putIfAbsent(source, child.toString()) != null)
                            throw new IllegalStateException("DELIVERY_OUTPUT_AMBIGUOUS");
                    }
                }
            }
        } catch (IOException unavailable) { throw new IllegalStateException("DELIVERY_OUTPUT_PENDING"); }
        if (!covered.keySet().equals(sources.keySet()) || covered.isEmpty())
            throw new IllegalStateException("DELIVERY_OUTPUT_INCOMPLETE");
        for (Expected e : expected) readability.requireReadable(e.source(), e.bytes());
        return covered.values().stream().sorted().toList();
    }

    private Row checkpoint(Row row, Payload payload, String phase, String error) {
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
        try { return json.readValue(row.payload(), Payload.class); }
        catch (JsonProcessingException invalid) { throw new IllegalStateException("DELIVERY_PAYLOAD_INVALID"); }
    }
}
