package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.config.AdultRclonePilotProperties;
import com.medianexus.orchestrator.integration.pikpak.AdultPatPublication;
import com.medianexus.orchestrator.integration.pikpak.PikPakPatClient;
import com.medianexus.orchestrator.integration.smartstrm.SmartStrmGeneration;
import com.medianexus.orchestrator.mapper.AdultRclonePilotMapper;
import com.medianexus.orchestrator.mapper.AdultRclonePilotMapper.Item;
import com.medianexus.orchestrator.service.settings.targets.IngestTargetRegistry;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/** A checkpoint preceding a remote side effect is not permission to retry that effect. */
@Component
public class AdultRclonePilot {
    static final String SOURCE = "ADULT_RCLONE_PILOT";
    record Route(String account, String root, String source, String output, String smartTask, String library) {}
    record Download(String key, String staging, String upstreamId, AdultPatPublication.Progress publication) {}

    private final AdultRclonePilotProperties properties;
    private final PikPakPatClient pat;
    private final SmartStrmGeneration smart;
    private final IngestTargetRegistry targets;
    private final AdultPatPublication publication;
    private final AdultRclonePilotMapper mapper;
    private final ObjectMapper json;

    public AdultRclonePilot(AdultRclonePilotProperties properties, PikPakPatClient pat, SmartStrmGeneration smart,
            IngestTargetRegistry targets, AdultPatPublication publication, AdultRclonePilotMapper mapper, ObjectMapper json) {
        this.properties = properties;
        this.pat = pat;
        this.smart = smart;
        this.targets = targets;
        this.publication = publication;
        this.mapper = mapper;
        this.json = json;
    }

    void initialize() { mapper.createTable(); }
    void deleteUnscheduled(String id) { mapper.deleteUnscheduled(id); }
    boolean enabled() { return properties.enabled(); }

    boolean allows(List<String> keys) {
        List<String> allowed = properties.downloadKeys();
        if (allowed == null || allowed.size() != 5) return false;
        Set<String> canonical = allowed.stream().map(String::strip).map(PikPakPatClient::canonicalBtih)
                .filter(key -> key.matches("[0-9a-f]{40}|ed2k:[0-9a-f]{32}")).collect(Collectors.toSet());
        return canonical.size() == 5 && keys.size() == 5
                && canonical.equals(keys.stream().map(PikPakPatClient::canonicalBtih).collect(Collectors.toSet()));
    }

    Route prepare(String directory) {
        if (!pat.usesAdultAccount(directory) || !smart.isEnabled()) throw new IllegalStateException("ADULT_PILOT_CONFIG_REQUIRED");
        var binding = targets.bindingForPath("ADULT", directory).orElseThrow();
        Path src = Path.of(properties.mountRoot());
        Path cloud = Path.of("/srv/media/CloudNAS");
        if (!src.isAbsolute() || !src.normalize().equals(src) || !src.startsWith(cloud) || src.equals(cloud)
                || !java.nio.file.Files.isDirectory(src) || properties.smartTaskId().isBlank()
                || binding.embyLibraryId() == null || binding.embyLibraryId().isBlank())
            throw new IllegalStateException("ADULT_PILOT_RCLONE_MOUNT_REQUIRED");
        var account = pat.offlineDirectory(directory);
        Route route = new Route(account.account(), binding.rootPath(), src.toString(), binding.strmRootPath(),
                properties.smartTaskId(), binding.embyLibraryId());
        validate(directory, route);
        return route;
    }

    private static void verifyNativeMount(Path source) {
        // A regular empty bind directory is not proof of a working mount.
        try (var lines = java.nio.file.Files.lines(Path.of("/proc/self/mountinfo"))) {
            if (lines.noneMatch(line -> {
                String[] parts = line.split(" - ", 2);
                if (parts.length != 2 || !parts[1].startsWith("fuse.rclone ")) return false;
                String[] fields = parts[0].split(" ");
                Path mount = Path.of(fields[4].replace("\\040", " "));
                return source.startsWith(mount) && List.of(fields[5].split(",")).contains("ro");
            })) throw new IllegalStateException("ADULT_PILOT_RCLONE_MOUNT_REQUIRED");
        } catch (java.io.IOException unavailable) { throw new IllegalStateException("ADULT_PILOT_RCLONE_MOUNT_REQUIRED"); }
    }

    void validate(String directory, Route saved) {
        var binding = targets.bindingForPath("ADULT", directory).orElseThrow();
        if (!pat.usesAdultAccount(directory) || !saved.account().equals(pat.offlineDirectory(directory).account())
                || !saved.root().equals(binding.rootPath()) || !saved.output().equals(binding.strmRootPath())
                || !Objects.equals(saved.library(), binding.embyLibraryId()) || saved.smartTask().equals(binding.asUuid())
                || !saved.source().equals(properties.mountRoot()) || !saved.smartTask().equals(properties.smartTaskId()))
            throw new IllegalStateException("ADULT_PILOT_ROUTE_CHANGED");
        verifyNativeMount(Path.of(saved.source()));
        smart.requirePilotBinding(saved.smartTask(), saved.source(), saved.output());
    }

    void persistRoute(String taskId, Route route) { insert(taskId, 0, "ROUTE", route); }

    Route route(String taskId) {
        return decode(mapper.items(taskId).stream().filter(row -> row.itemIndex() == 0 && row.phase().equals("ROUTE"))
                .findFirst().orElseThrow(() -> new IllegalStateException("ADULT_PILOT_ROUTE_MISSING")).payload(), Route.class);
    }

    List<Item> items(String taskId) { return mapper.items(taskId).stream().filter(row -> row.itemIndex() > 0).toList(); }

    Download download(Item item) { return decode(item.payload(), Download.class); }

    Item newDownload(String taskId, int index, String key, String staging) {
        return insert(taskId, index, "QUEUED", new Download(key, staging, null, null));
    }

    Item checkpoint(String taskId, Item previous, String phase, Download download) {
        String payload = encode(download);
        if (mapper.checkpoint(taskId, previous, phase, payload) != 1)
            throw new IllegalStateException("ADULT_PILOT_CHECKPOINT_CONFLICT");
        return new Item(previous.itemIndex(), phase, payload);
    }

    void publish(String taskId, Item row, String target, Consumer<AdultPatPublication.Plan> published) {
        Download downloaded = download(row);
        Item[] current = {row};
        var progress = downloaded.publication();
        if (progress == null) {
            var plan = publication.capture(downloaded.staging(), target);
            progress = new AdultPatPublication.Progress(plan, 0, false);
            current[0] = checkpoint(taskId, row, "FILES", withProgress(downloaded, progress));
        }
        publication.resume(progress, saved -> current[0] = checkpoint(taskId, current[0], "FILES", withProgress(downloaded, saved)));
        checkpoint(taskId, current[0], "PUBLISHED", download(current[0]));
        published.accept(progress.plan());
    }

    private static Download withProgress(Download download, AdultPatPublication.Progress saved) {
        return new Download(download.key(), download.staging(), download.upstreamId(), saved);
    }

    private Item insert(String taskId, int index, String phase, Object value) {
        String payload = encode(value);
        if (mapper.insert(taskId, index, phase, payload) != 1) throw new IllegalStateException("ADULT_PILOT_CHECKPOINT_MISSING");
        return new Item(index, phase, payload);
    }

    private String encode(Object value) {
        try { return json.writeValueAsString(value); }
        catch (JsonProcessingException invalid) { throw new IllegalStateException("ADULT_PILOT_CHECKPOINT_INVALID", invalid); }
    }

    private <T> T decode(String payload, Class<T> type) {
        try { return json.readValue(payload, type); }
        catch (JsonProcessingException invalid) { throw new IllegalStateException("ADULT_PILOT_CHECKPOINT_INVALID", invalid); }
    }
}
