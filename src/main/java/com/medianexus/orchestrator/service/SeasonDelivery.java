package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import com.medianexus.orchestrator.integration.emby.EmbyClient;
import com.medianexus.orchestrator.integration.openlist.OpenListClient;
import com.medianexus.orchestrator.integration.pikpak.PikPakPatClient;
import com.medianexus.orchestrator.mapper.OrganizationJournalMapper;
import com.medianexus.orchestrator.service.settings.targets.IngestTargetRegistry;
import jakarta.validation.constraints.*;
import java.io.IOException;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/** 合并库存用于防重复，只有绑定目录内指向同一正片的入口才算本次交付。 */
@Service
public class SeasonDelivery {
    public record Target(@Positive int tmdb, @Positive int season, @NotNull @jakarta.validation.constraints.Pattern(regexp="TV|ANIME") String category,
                         @NotBlank @Size(max=300) String title, @Size(max=300) String original) {}
    public record Episode(int number, boolean cloud, boolean pointer, boolean indexed, boolean merged, String state) {}
    public record Stock(String checked, String blocked, String owner, List<Episode> episodes) {
        public String reason(int number) {
            if (blocked != null) return blocked;
            return episodes.stream().filter(e -> e.number() == number).map(Episode::state).findFirst().orElse(null);
        }
    }
    private record File(int number, Path source, Path pointer, long bytes) {}
    private record Inspection(Stock stock, List<File> files, Path outputRoot) {}
    private final MagnetIngestService ingest;
    private final IngestTargetRegistry targets;
    private final OpenListClient client;
    private final PikPakPatClient cloud;
    private final OfflineIngestScheduler scheduler;
    private final EmbyClient emby;
    private final AnimeEpisodeRenameService names;
    private final LocalStrmDeletion pointers;
    private final MountedVideoMetadata mountedVideos;
    private final ObjectMapper json;
    private final OrganizationJournalMapper journal;

    SeasonDelivery(@org.springframework.context.annotation.Lazy MagnetIngestService ingest, IngestTargetRegistry targets,
                   OpenListClient client, PikPakPatClient cloud, OfflineIngestScheduler scheduler, EmbyClient emby,
                   AnimeEpisodeRenameService names, LocalStrmDeletion pointers, MountedVideoMetadata mountedVideos,
                   ObjectMapper json, OrganizationJournalMapper journal) {
        this.ingest = ingest; this.targets = targets; this.client = client; this.cloud = cloud;
        this.scheduler = scheduler; this.emby = emby; this.names = names; this.pointers = pointers;
        this.mountedVideos = mountedVideos; this.json = json; this.journal = journal;
    }

    private static final Pattern NUMBER = Pattern.compile("(?i)S(\\d{1,3})E(\\d{1,4})(?!\\d)");
    static int number(String name, int season) {
        var match = NUMBER.matcher(name);
        if (!match.find() || Integer.parseInt(match.group(1)) != season) return -1;
        int n = Integer.parseInt(match.group(2));
        return name.substring(match.end())
                .matches("(?i)^[-~]E?\\d+.*") || match.find() ? -1 : n;
    }

    public Stock check(Target target) {
        return checkDirectory(target, ingest.seasonDirectory(target.category(), target.title(), target.original(), target.season()));
    }

    Stock checkDirectory(Target target, String directory) {
        try { return inspect(target, directory).stock(); }
        catch (RuntimeException | IOException unavailable) {
            return new Stock(Instant.now().toString(), "三层库存未核实，请稍后重查", null, List.of());
        }
    }

    private String occupancyReason(OfflineIngestScheduler.Occupant occupant) throws IOException {
        if (occupant == null) return null;
        if (occupant.isolated()) return "历史整理已隔离，保护整个季度目录";
        String[] owner = occupant.owner().split(":", 2);
        if (owner.length == 2) {
            var row = journal.get(owner[0], owner[1]);
            if (row != null && "MANUAL".equals(row.phase()) && "WAITING".equals(row.status())) {
                return switch (json.readTree(row.payload()).path("phase").asText()) {
                    case "REVIEW" -> "原任务已暂停，等待核查，仍占用本季目录";
                    case "DELIVERY_FAILED" -> "原任务交付失败，等待续接，仍占用本季目录";
                    case "IDENTITY_CONFIRM", "REPLACE_CONFIRM", "MISSING_CONFIRM" -> "原任务等待确认，仍占用本季目录";
                    default -> "原任务仍占用本季目录";
                };
            }
        }
        return "季度目录有在途任务";
    }

    private Inspection inspect(Target target, String directory) throws IOException {
        var binding = targets.bindingForPath(target.category(), directory).orElseThrow();
        Path root = Path.of(binding.rootPath()), dir = Path.of(directory);
        if (directory.chars().anyMatch(Character::isISOControl) || !dir.startsWith(root) || !dir.equals(dir.normalize()) || dir.equals(root)) throw new IOException();
        Path relative = root.relativize(dir);
        Path outputRoot = Path.of(binding.strmRootPath());
        Path output = outputRoot.resolve(relative);
        Path source = Path.of(json.readTree(binding.asRequestBodyJson()).required("media_dir").asText()).resolve(relative);
        if (!outputRoot.isAbsolute() || !outputRoot.normalize().equals(outputRoot) || !source.isAbsolute() || !source.equals(source.normalize()) || !Files.isDirectory(outputRoot)) throw new IOException();
        var identity = client.offlineDirectoryForPath(directory);
        if (identity == null || "unknown".equals(identity.account()) || identity.rootId().isBlank()
                || !identity.equals(cloud.offlineDirectory(directory))) throw new IOException();
        var occupant = scheduler.occupant(identity);
        String blocked = occupancyReason(occupant);
        var files = new TreeMap<Integer, List<File>>();
        try (var round = cloud.readRound()) {
            if (cloud.directoryId(root.toString()) == null) throw new IOException();
            if (cloud.directoryId(directory) != null) for (var file : cloud.children(directory)) {
                if (file.directory() || !names.isVideo(file.name())) continue;
                int n = number(file.name(), target.season());
                if (n < 1 || file.name().chars().anyMatch(Character::isISOControl) || !file.completed() || file.bytes() <= 0 || file.name().contains("/") || file.name().contains("\\")) {
                    blocked = "存在集号不明或未完成的云端文件，请核查";
                    continue;
                }
                String stem = file.name().substring(0, file.name().lastIndexOf('.'));
                files.computeIfAbsent(n, key -> new ArrayList<>()).add(new File(n, source.resolve(file.name()),
                        output.resolve(stem + ".strm"), file.bytes()));
            }
        }
        var paths = emby.seasonPaths(target.tmdb(), target.season());
        Map<Integer,List<Path>> entries = new TreeMap<>();
        if (!Files.notExists(output)) {
            if (!output.toRealPath().equals(outputRoot.toRealPath().resolve(relative))) throw new IOException();
            try (var children = Files.newDirectoryStream(output, "*.strm")) {
                for (Path path : children) {
                    int n = number(path.getFileName().toString(), target.season());
                    if (n > 0) entries.computeIfAbsent(n, key -> new ArrayList<>()).add(path);
                    else blocked = "存在无法确定集号的播放入口";
                }
            }
        }
        var numbers = new TreeSet<>(files.keySet());
        numbers.addAll(paths.keySet());
        numbers.addAll(entries.keySet());
        List<Episode> rows = new ArrayList<>();
        List<File> unique = new ArrayList<>();
        for (int n : numbers) {
            var videos = files.getOrDefault(n, List.of());
            var links = entries.getOrDefault(n, List.of());
            var indexed = paths.getOrDefault(n, Set.of());
            File video = videos.size() == 1 ? videos.get(0) : null;
            if (video != null) unique.add(video);
            boolean valid = !videos.isEmpty() && videos.size() == links.size()
                    && videos.stream().map(File::pointer).distinct().count() == videos.size()
                    && videos.stream().allMatch(v -> links.contains(v.pointer())
                    && v.source().toString().equals(pointers.resolveOwnedMediaSourcePath(v.pointer().toString())));
            boolean exact = valid && videos.stream().allMatch(v -> indexed.contains(v.pointer().toString()));
            String state = videos.size() > 1 && !exact || !links.isEmpty() && !valid ? "文件或入口冲突"
                    : exact ? "已收录" : !indexed.isEmpty() ? "合并库存已有，当前目录未闭环"
                    : valid ? "等待收录" : "缺少播放入口";
            rows.add(new Episode(n, !videos.isEmpty(), valid, exact, !indexed.isEmpty(), state));
        }
        return new Inspection(new Stock(Instant.now().toString(), blocked, occupant == null ? null : occupant.owner(),
                List.copyOf(rows)), unique, outputRoot);
    }

    public synchronized Stock repair(Target target, int episode) {
        String directory = ingest.seasonDirectory(target.category(), target.title(), target.original(), target.season());
        try {
            var observed = inspect(target, directory);
            String reason = observed.stock().reason(episode);
            if (!"缺少播放入口".equals(reason) && !"等待收录".equals(reason)) throw new IOException();
            File video = observed.files().stream().filter(f -> f.number() == episode).findFirst().orElseThrow();
            mountedVideos.requireRegularFile(video.source().toString(), video.bytes());
            Path pointer = video.pointer();
            if (!pointer.getParent().toRealPath().equals(observed.outputRoot().toRealPath()
                    .resolve(observed.outputRoot().relativize(pointer.getParent())))
                    || scheduler.occupant(client.offlineDirectoryForPath(directory)) != null) throw new IOException();
            if ("缺少播放入口".equals(reason)) {
                if (observed.stock().episodes().stream().noneMatch(Episode::indexed))
                    throw new BusinessException(ErrorCode.CONFLICT, "同季缺少已核实的收录样本，无法安全补建入口", HttpStatus.CONFLICT);
                var fresh = inspect(target, directory);
                if (!"缺少播放入口".equals(fresh.stock().reason(episode)) || !fresh.files().contains(video)
                        || fresh.stock().episodes().stream().noneMatch(Episode::indexed)) throw new IOException();
                Files.writeString(pointer, video.source().toString(), StandardOpenOption.CREATE_NEW);
            }
            if (!video.source().toString().equals(pointers.resolveOwnedMediaSourcePath(pointer.toString()))) throw new IOException();
            emby.notifyMediaCreated(List.of(pointer.toString()));
            return checkDirectory(target, directory);
        } catch (BusinessException conflict) { throw conflict; }
        catch (IOException | RuntimeException unavailable) {
            throw new BusinessException(ErrorCode.CONFLICT, "入口、目标或收录未核实，请重新核查。未下载或覆盖正片。", HttpStatus.CONFLICT);
        }
    }
}
