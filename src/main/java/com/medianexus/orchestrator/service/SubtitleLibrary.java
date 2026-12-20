package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import com.medianexus.orchestrator.config.CloudDrive2Properties;
import com.medianexus.orchestrator.dto.subtitle.LocalSubtitles.Page;
import com.medianexus.orchestrator.dto.subtitle.LocalSubtitles.Work;
import com.medianexus.orchestrator.integration.emby.EmbyClient;
import com.medianexus.orchestrator.integration.emby.EmbyLibrary;
import com.medianexus.orchestrator.integration.emby.EmbyPrimaryImage;
import com.medianexus.orchestrator.model.User;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
public class SubtitleLibrary {
    private static final List<AdminMediaLibraryScope> TYPES = List.of(AdminMediaLibraryScope.MOVIES,
            AdminMediaLibraryScope.TV, AdminMediaLibraryScope.ANIME);
    private static final String FIELDS = "OriginalTitle,ProductionYear,DateCreated,ImageTags,Path,ProviderIds";
    private final SeriesReleaseAliases series;
    private final MovieReleaseAliases movies;
    private final AuthService auth;
    private final EmbyClient emby;
    private final CloudDrive2Properties paths;
    private final Map<String, Long> posters = Collections.synchronizedMap(new LinkedHashMap<>() {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) { return size() > 2048; }
    });

    public SubtitleLibrary(AuthService auth, EmbyClient emby, CloudDrive2Properties paths,
                           SeriesReleaseAliases series, MovieReleaseAliases movies) {
        this.series = series;
        this.movies = movies;
        this.auth = auth;
        this.emby = emby;
        this.paths = paths;
    }

    private record Entry(Work work, String added, EmbyLibrary library, String path) {
        List<String> titleKey() {
            return List.of(work.library(), work.title(), work.year());
        }

        Work distinguish() {
            String root = library.locations().stream().filter(dir -> path.startsWith(dir + "/"))
                    .map(dir -> Path.of(dir).getFileName().toString()).findFirst().orElse("媒体库");
            return new Work(work.id(), work.library(), work.title(), work.original(), work.year(), work.poster(),
                    root + " · #" + work.id(), work.tmdbId());
        }
    }

    record VideoSource(String id, Path path, Path embyPath, int season, int episode, JsonNode source) {
        String indexedPath(Path file) {
            return embyPath.resolveSibling(file.getFileName()).toString();
        }
    }

    private String viewer(User user) {
        if ("ADMIN".equalsIgnoreCase(user.getRole())) return null;
        if (user.getEmbyUserId() == null || user.getEmbyUserId().isBlank())
            throw new BusinessException(ErrorCode.FORBIDDEN, "请先绑定 Emby 账号再浏览字幕", HttpStatus.FORBIDDEN);
        return user.getEmbyUserId();
    }

    private List<Entry> catalog(String type, String viewer) {
        var scopes = TYPES.stream().filter(s -> "all".equals(type) || s.requestValue().equals(type)).toList();
        if (scopes.isEmpty()) throw new BusinessException(ErrorCode.BAD_REQUEST, "不支持的字幕媒体库");
        List<Entry> rows = new ArrayList<>();
        var libraries = emby.listLibraries();
        for (var scope : scopes) {
            for (var library : libraries) {
                if (!scope.embyName().equalsIgnoreCase(library.name())) continue;
                for (var item : emby.subtitleItems(viewer, library.id(), scope.itemType(), FIELDS)) {
                    if (!scope.itemType().equals(item.path("Type").asText())) continue;
                    int tmdb = item.path("ProviderIds").path("Tmdb").asInt(0);
                    Work work = new Work(item.path("Id").asText(), scope.requestValue(), item.path("Name").asText(),
                            item.path("OriginalTitle").asText(""), item.path("ProductionYear").asText(""),
                            item.path("ImageTags").path("Primary").asText(""), "", tmdb > 0 ? tmdb : null);
                    rows.add(new Entry(work, item.path("DateCreated").asText(""), library, item.path("Path").asText("")));
                }
            }
        }
        return rows;
    }

    public Page list(String type, String query, int page) {
        return list(type, query, page, "");
    }

    public Page list(String type, String query, int page, String exactId) {
        String viewer = viewer(auth.requireCurrentUser());
        return page(catalog(type, viewer), viewer, query, page, exactId);
    }

    public record ManualSelection(Page page, String workId) {}

    ManualSelection manualSelection(String type, String title, String workId, List<String> paths) {
        String viewer = viewer(auth.requireCurrentUser());
        var entries = catalog(type, viewer);
        String id = "";
        if (workId != null && !workId.isBlank() && entries.stream().anyMatch(e -> e.work().id().equals(workId))) {
            id = workId;
        } else if (!paths.isEmpty()) {
            var matches = deliveredEntries(entries, type, paths);
            if (matches.size() == 1) id = matches.get(0).work().id();
        }
        return new ManualSelection(page(entries, viewer, title, 1, id), id);
    }

    private Page page(List<Entry> entries, String viewer, String query, int page, String exactId) {
        String term = query.strip().toLowerCase(Locale.ROOT);
        var counts = entries.stream().collect(java.util.stream.Collectors.groupingBy(Entry::titleKey,
                java.util.stream.Collectors.counting()));
        var matches = entries.stream().filter(row -> {
            Work w = row.work();
            if (!exactId.isBlank()) return w.id().equals(exactId);
            return (w.title() + " " + w.original() + " " + w.year()).toLowerCase(Locale.ROOT).contains(term);
        }).sorted(Comparator.comparing(Entry::added).reversed().thenComparing(e -> e.work().id())).toList();
        var works = matches.stream().skip((page - 1L) * 24).limit(24)
                .map(entry -> counts.get(entry.titleKey()) > 1 ? entry.distinguish() : entry.work()).toList();
        // 只允许领取当前可见列表下发的海报，避免逐张重复拉取整库。
        for (Work w : works) posters.put(viewer + ":" + w.id(), System.currentTimeMillis() + 300_000);
        return new Page(works, matches.size(), viewer == null);
    }

    public EmbyPrimaryImage poster(String id) {
        String viewer = viewer(auth.requireCurrentUser());
        if (posters.getOrDefault(viewer + ":" + id, 0L) < System.currentTimeMillis())
            throw new BusinessException(ErrorCode.NOT_FOUND, "请重新加载媒体列表", HttpStatus.NOT_FOUND);
        return emby.subtitlePoster(id);
    }

    List<String> aliases(Work work, int season) {
        if (work.tmdbId() == null) return List.of();
        Integer year = work.year().matches("[0-9]{4}") ? Integer.valueOf(work.year()) : null;
        var names = List.of(work.title(), work.original());
        var base = new ReleaseTarget(names, year, season < 0 ? null : season, "");
        var verified = season < 0 ? movies.enrich(work.tmdbId(), base) : series.enrich(work.tmdbId(), base);
        if (year != null && verified.firstAirYear() != null && !year.equals(verified.firstAirYear())) return List.of();
        return verified.titles().stream().filter(n -> !names.contains(n) && !n.isBlank()).distinct().toList();
    }

    Work work(String type, String id) {
        return entry(type, id, viewer(auth.requireCurrentUser())).work();
    }

    private Entry entry(String type, String id, String viewer) {
        var works = catalog(type, viewer).stream().filter(x -> x.work().id().equals(id)
                && x.work().library().equals(type)).toList();
        if (works.size() != 1) throw new BusinessException(ErrorCode.NOT_FOUND, "当前片库中找不到该作品", HttpStatus.NOT_FOUND);
        return works.get(0);
    }

    List<VideoSource> videos(String type, String id) {
        return videos(auth.requireCurrentUser(), type, id);
    }

    record DeliverySelection(Work work, List<VideoSource> videos) {}

    DeliverySelection deliveredWork(User owner, String type, List<String> delivered, String workId) {
        String viewer = viewer(owner);
        var matches = deliveredEntries(catalog(type, viewer), type, delivered);
        if (workId != null && !workId.isBlank()) {
            matches = matches.stream().filter(e -> workId.equals(e.work().id())).toList();
        }
        if (matches.size() != 1) throw new BusinessException(ErrorCode.CONFLICT, "无法唯一定位本次交付作品");
        var selected = matches.get(0);
        return new DeliverySelection(selected.work(), videos(viewer, selected));
    }

    private List<Entry> deliveredEntries(List<Entry> entries, String type, List<String> delivered) {
        return entries.stream().filter(e -> !e.path().isBlank()
                && delivered.stream().allMatch(path -> "movies".equals(type)
                ? e.path().equals(path) : Path.of(path).startsWith(Path.of(e.path())))).toList();
    }

    List<VideoSource> videos(User ownerUser, String type, String id) {
        String viewer = viewer(ownerUser);
        return videos(viewer, entry(type, id, viewer));
    }

    private List<VideoSource> videos(String viewer, Entry selected) {
        String type = selected.work().library();
        String id = selected.work().id();
        var library = selected.library();
        boolean movie = "movies".equals(type);
        var videos = movie ? List.of(emby.subtitleMovie(viewer, id))
                : emby.subtitleItems(viewer, id, "Episode", "Path,MediaSources,MediaStreams");
        List<VideoSource> result = new ArrayList<>();
        for (JsonNode video : videos) {
            // Emby 可能在一个 ParentId 下返回同名剧的所有版本，按实际 SeriesId 和路径收窄。
            if (!movie && !id.equals(video.path("SeriesId").asText())) continue;
            int season = movie ? 0 : video.path("ParentIndexNumber").asInt(-1);
            int episode = movie ? 0 : video.path("IndexNumber").asInt(-1);
            if (season < 0 || episode < 0) continue;
            String videoId = video.path("Id").asText();
            for (JsonNode source : video.path("MediaSources")) {
                String sourceId = source.path("Id").asText();
                String path = source.path("Path").asText("");
                String owner = sourceId.replaceFirst("^mediasource_", "");
                // STRM 播放源常指向云盘，仅使用本地入口。多版本需逐一还原各自的 STRM。
                if (!path.endsWith(".strm") || !path.startsWith(paths.getStrmPathPrefix() + "/")) {
                    if (video.path("MediaSources").size() == 1 || owner.equals(videoId))
                        path = video.path("Path").asText("");
                    else if (movie && owner.matches("[0-9]+"))
                        path = emby.subtitleMovie(viewer, owner).path("Path").asText("");
                }
                if (!path.startsWith("/") || !path.endsWith(".strm")) continue;
                if (!movie && (selected.path().isBlank() || !Path.of(path).startsWith(Path.of(selected.path())))) continue;
                Path local = localVideo(Path.of(path), library);
                if (local == null) continue;
                if (result.stream().anyMatch(v -> v.path().equals(local))) continue;
                result.add(new VideoSource(videoId, local, Path.of(path), season, episode, source));
            }
        }
        if (result.isEmpty()) throw new BusinessException(ErrorCode.CONFLICT, "当前作品没有可访问的本地 STRM 视频", HttpStatus.CONFLICT);
        result.sort(Comparator.comparingInt(VideoSource::season).thenComparingInt(VideoSource::episode)
                .thenComparing(v -> v.path().toString()));
        return result;
    }

    // Emby 登记的账号根可能是别名。解析该根后只访问其物理目录，根以下不再跟随符号链接。
    private Path localVideo(Path path, EmbyLibrary library) {
        try {
            Path root = Path.of(paths.getStrmPathPrefix()).normalize();
            if (!path.startsWith(root) || !path.normalize().equals(path)) return null;
            for (String location : library.locations()) {
                Path base = Path.of(location);
                if (!base.startsWith(root) || !path.startsWith(base) || !base.normalize().equals(base)) continue;
                Path realBase = base.toRealPath();
                if (!realBase.startsWith(root.toRealPath())) continue;
                Path local = realBase.resolve(base.relativize(path));
                if (Files.isRegularFile(local) && local.toRealPath().equals(local)) return local;
            }
        } catch (IOException missing) {
            return null;
        }
        return null;
    }
}
