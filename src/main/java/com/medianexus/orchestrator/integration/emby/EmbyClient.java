package com.medianexus.orchestrator.integration.emby;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.config.EmbyProperties;
import com.medianexus.orchestrator.integration.smartstrm.SubtitleLinkService;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Base64;
import java.util.Collection;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

@Component
public class EmbyClient {

    private final EmbyProperties properties;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final Map<String, PlaybackMetadataCache> playbackMetadata = new ConcurrentHashMap<>();

    public EmbyClient(EmbyProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(timeout())
                .build();
    }

    /** 仅查询当前视频会话和已有元数据；不触发 PlaybackInfo、扫描或媒体探测。 */
    public List<EmbyPlaybackSession> listPlaybackSessions() {
        JsonNode sessions = get("/Sessions", Map.of());
        if (sessions == null || !sessions.isArray()) {
            throw new EmbyClientException("Emby sessions response is incomplete");
        }
        Instant now = Instant.now();
        playbackMetadata.entrySet().removeIf(entry -> !entry.getValue().expiresAt().isAfter(now));
        List<EmbyPlaybackSession> result = new ArrayList<>();
        for (JsonNode session : sessions) {
            if (!session.isObject() || !session.path("Id").isTextual() || session.path("Id").asText().isBlank()) {
                throw new EmbyClientException("Emby session identity missing or invalid");
            }
            JsonNode playing = session.path("NowPlayingItem");
            if (playing.isMissingNode() || playing.isNull()) {
                continue;
            }
            // 缺类型或非对象不能当作非视频跳过，否则会把损坏响应误报为播放消失。
            if (!playing.isObject() || !playing.path("Type").isTextual() || playing.path("Type").asText().isBlank()) {
                throw new EmbyClientException("Emby now playing item is incomplete");
            }
            String type = playing.path("Type").asText();
            if (!Set.of("Movie", "Episode", "Video").contains(type)) {
                continue;
            }
            if (!playing.path("Id").isTextual() || playing.path("Id").asText().isBlank()
                    || !session.path("UserId").isTextual() || session.path("UserId").asText().isBlank()) {
                throw new EmbyClientException("Emby playback session identity missing");
            }
            String itemId = playing.path("Id").asText();
            String sessionId = session.path("Id").asText();
            PlaybackMetadataCache cached = playbackMetadata.computeIfAbsent(itemId, id -> {
                JsonNode metadata;
                try {
                    JsonNode items = get("/Items", Map.of("Ids", id, "Fields", "MediaSources", "Limit", "1")).path("Items");
                    metadata = items.isArray() && !items.isEmpty() && id.equals(items.get(0).path("Id").asText())
                            ? items.get(0) : objectMapper.createObjectNode();
                } catch (EmbyClientException exception) {
                    // 元数据不可用不抹掉真实会话；短暂缓存缺项，避免每轮重试。
                    return new PlaybackMetadataCache(objectMapper.createObjectNode(), now.plusSeconds(30));
                }
                return new PlaybackMetadataCache(metadata, now.plusSeconds(300));
            });
            JsonNode item = playing.deepCopy();
            if (cached.item().isObject()) {
                cached.item().fields().forEachRemaining(field -> {
                    if (!item.hasNonNull(field.getKey()) || (item.path(field.getKey()).isContainerNode() && item.path(field.getKey()).isEmpty())) {
                        ((com.fasterxml.jackson.databind.node.ObjectNode) item).set(field.getKey(), field.getValue());
                    }
                });
            }
            JsonNode state = session.path("PlayState");
            String sourceId = state.path("MediaSourceId").asText("");
            JsonNode activeSource = state.path("MediaSource");
            Double duration = sourceId.isBlank() || !activeSource.hasNonNull("Id") || sourceId.equals(activeSource.path("Id").asText())
                    ? playbackSeconds(activeSource.path("RunTimeTicks")) : null;
            if (duration == null && !sourceId.isBlank()) {
                for (JsonNode source : item.path("MediaSources")) {
                    if (sourceId.equals(source.path("Id").asText())) {
                        duration = playbackSeconds(source.path("RunTimeTicks"));
                        break;
                    }
                }
            }
            // 已指定版本时不能用其他版本或条目级时长冒充当前版本。
            if (duration == null && item.path("MediaSources").size() <= 1 && (sourceId.isBlank() || sourceId.equals(itemId))) {
                duration = playbackSeconds(item.path("RunTimeTicks"));
            }
            List<EmbyPlaybackSession.Poster> posters = new ArrayList<>();
            if ("Episode".equals(type)) {
                addPlaybackPoster(posters, item, "SeriesId", item.path("SeriesPrimaryImageTag"));
                addPlaybackPoster(posters, item, "SeasonId", item.path("SeasonPrimaryImageTag"));
            }
            addPlaybackPoster(posters, item, "Id", item.path("ImageTags").path("Primary"));
            result.add(new EmbyPlaybackSession(
                    sessionId, session.path("UserId").asText(), session.path("UserName").asText(null),
                    session.path("Client").asText(null), session.path("DeviceName").asText(null),
                    state.path("IsPaused").isBoolean() ? state.path("IsPaused").asBoolean() : null,
                    itemId, type, item.path("Name").asText(null), item.path("SeriesName").asText(null),
                    playbackNumber(item.path("ParentIndexNumber")), playbackNumber(item.path("IndexNumber")),
                    playbackNumber(item.path("IndexNumberEnd")), playbackSeconds(state.path("PositionTicks")),
                    duration, List.copyOf(posters)
            ));
        }
        return result;
    }

    private void addPlaybackPoster(List<EmbyPlaybackSession.Poster> posters, JsonNode item, String idField, JsonNode tag) {
        String id = item.path(idField).asText("");
        if (!id.isBlank()) {
            posters.add(new EmbyPlaybackSession.Poster(id, tag.asText(null)));
        }
    }

    private Double playbackSeconds(JsonNode ticks) {
        if (!ticks.canConvertToLong() || ticks.longValue() < 0) {
            return null;
        }
        return ticks.longValue() / 10_000_000.0;
    }

    private Integer playbackNumber(JsonNode number) {
        return number.canConvertToInt() && number.intValue() >= 0 ? number.intValue() : null;
    }

    private record PlaybackMetadataCache(JsonNode item, Instant expiresAt) {}

    public List<EmbyLibrary> listLibraries() {
        JsonNode root = get("/Library/VirtualFolders", Map.of());
        if (!root.isArray()) {
            return List.of();
        }

        List<EmbyLibrary> libraries = new ArrayList<>();
        for (JsonNode item : root) {
            List<String> locations = new ArrayList<>();
            JsonNode locationNodes = item.path("Locations");
            if (locationNodes.isArray()) {
                for (JsonNode locationNode : locationNodes) {
                    String location = locationNode.asText("");
                    if (StringUtils.hasText(location)) {
                        locations.add(location);
                    }
                }
            }

            libraries.add(new EmbyLibrary(
                    text(item, "ItemId", "Id"),
                    text(item, "Name"),
                    locations
            ));
        }
        return libraries;
    }

    public List<EmbyUserAccount> listUsers() {
        JsonNode root = get("/Users/Query", Map.of("Limit", "10000"));
        JsonNode users = root.path("Items");
        if (!users.isArray()) {
            throw new EmbyClientException("Emby users response is incomplete");
        }

        List<EmbyUserAccount> result = new ArrayList<>();
        for (JsonNode user : users) {
            JsonNode policy = user.path("Policy");
            result.add(new EmbyUserAccount(
                    text(user, "Id", "id"),
                    text(user, "Name", "name"),
                    policy.path("IsAdministrator").asBoolean(false),
                    policy.path("IsDisabled").asBoolean(false)
            ));
        }
        return result;
    }

    public EmbyUserAccount createUserFromTemplate(String username, String templateUserId) {
        JsonNode user = postJson("/Users/New", Map.of(), writeJson(Map.of(
                "Name", username,
                "CopyFromUserId", templateUserId,
                "UserCopyOptions", List.of("UserPolicy")
        )));
        String userId = text(user, "Id", "id");
        if (!StringUtils.hasText(userId)) {
            throw new EmbyClientException("Emby user id missing after create");
        }
        JsonNode policy = user.path("Policy");
        return new EmbyUserAccount(
                userId,
                text(user, "Name", "name"),
                policy.path("IsAdministrator").asBoolean(false),
                policy.path("IsDisabled").asBoolean(false)
        );
    }

    public void updateUserPassword(String userId, String password) {
        postJson("/Users/" + encodePath(userId) + "/Password", Map.of(), writeJson(Map.of(
                "Id", userId,
                "NewPw", password,
                "ResetPassword", false
        )));
    }

    public void deleteUser(String userId) {
        delete("/Users/" + encodePath(userId), Map.of());
    }

    /** 使用绑定用户的视图，管理员由调用方明确选择全局视图。 */
    public List<JsonNode> subtitleItems(String userId, String parentId, String kind, String fields) {
        String route = userId == null ? "/Items" : "/Users/" + encodePath(userId) + "/Items";
        List<JsonNode> rows = new ArrayList<>();
        while (true) {
            JsonNode page = get(route, Map.of("ParentId", parentId, "Recursive", "true",
                    "IncludeItemTypes", kind, "GroupItemsIntoCollections", "false",
                    "Fields", fields, "SortBy", "DateCreated", "SortOrder", "Descending",
                    "StartIndex", String.valueOf(rows.size()), "Limit", "300"));
            JsonNode items = page.path("Items");
            int total = page.path("TotalRecordCount").asInt(-1);
            if (!items.isArray() || total < 0 || items.isEmpty() && rows.size() < total)
                throw new EmbyClientException("Emby 媒体列表不完整");
            items.forEach(rows::add);
            if (rows.size() >= total) return rows;
        }
    }

    public JsonNode playbackSources(String userId, String itemId) {
        JsonNode response = get("/Users/" + encodePath(userId) + "/Items/" + encodePath(itemId),
                Map.of("Fields", "Path,MediaSources,MediaStreams"));
        if (!itemId.equals(response.path("Id").asText())) throw new EmbyClientException("Emby 条目身份不符");
        if (response.hasNonNull("ErrorCode") || !response.path("MediaSources").isArray())
            throw new EmbyClientException("Emby 用户播放源清单不完整");
        return response.path("MediaSources");
    }

    public JsonNode subtitleMovie(String userId, String itemId) {
        String route = userId == null ? "/Items" : "/Users/" + encodePath(userId) + "/Items";
        JsonNode items = get(route, Map.of("Ids", itemId, "Fields", "Path,ParentId,MediaSources,MediaStreams",
                "Recursive", "true")).path("Items");
        if (items.size() != 1 || !itemId.equals(items.get(0).path("Id").asText()))
            throw new EmbyClientException("Emby 电影已发生变化");
        return items.get(0);
    }

    public boolean matchesTrack(String item, String source, int index, String extension, SubtitleContent content) {
        return content.matches(readSubtitle(new ExternalSubtitleTrack(item, source, index, extension, "")));
    }

    public EmbyPrimaryImage subtitlePoster(String itemId) {
        return sendPrimaryImage(HttpRequest.newBuilder(uri("/Items/" + encodePath(itemId) + "/Images/Primary",
                Map.of("MaxWidth", "300", "Quality", "85"))).timeout(timeout())
                .header("X-Emby-Token", cleanConfigValue(properties.getApiKey())).GET().build());
    }

    public JsonNode subtitleMetadataItem(String videoPath) {
        JsonNode items = get("/Items", Map.of("Path", videoPath, "Recursive", "true",
                "Fields", "Path,MediaSources,MediaStreams,Chapters,ProviderIds", "Limit", "4")).path("Items");
        List<JsonNode> hits = new ArrayList<>();
        for (JsonNode item : items) if (videoPath.equals(item.path("Path").asText())) hits.add(item);
        if (hits.size() != 1 || hits.get(0).path("MediaSources").size() != 1)
            throw new EmbyClientException("字幕同步需要唯一影片及唯一媒体源");
        return hits.get(0);
    }

    /** Installed StrmAssistant admin API: import verified existing info and re-resolve external tracks. */
    public void syncSubtitleMetadata(String id, String videoPath, JsonNode bundles) {
        postJson("/Items/SyncMediaInfo", Map.of("Id", id, "Path", videoPath), writeJson(bundles));
    }

    public boolean isLibraryScanRunning() {
        JsonNode tasks = get("/ScheduledTasks", Map.of());
        if (!tasks.isArray()) throw new EmbyClientException("Emby task status unavailable");
        for (JsonNode task : tasks) {
            if ("RefreshLibrary".equals(task.path("Key").asText())
                    && "Running".equals(task.path("State").asText())) return true;
        }
        return false;
    }

    /** 跨格式替换完成后，旧路径不得仍登记为外部字幕。 */
    public boolean externalSubtitleAbsent(String videoPath, Set<String> subtitlePaths) {
        return externalSubtitleTrack(videoPath, subtitlePaths) == null;
    }

    /** Read-only legacy readability check; content acceptance uses externalSubtitleContentMatches. */
    public boolean externalSubtitleReadable(String videoPath, Set<String> subtitlePaths, String language) {
        var track = externalSubtitleTrack(videoPath, subtitlePaths);
        return track != null && subtitleLanguageMatches(language, track.language()) && readSubtitle(track).length > 0;
    }

    /** expected is built from the exact output bytes already verified against the batch manifest. */
    public boolean externalSubtitleContentMatches(String videoPath, Set<String> subtitlePaths, String language,
            SubtitleContent expected) {
        var track = externalSubtitleTrack(videoPath, subtitlePaths);
        return track != null && subtitleLanguageMatches(language, track.language()) && expected.matches(readSubtitle(track));
    }

    public void verifyExistingSubtitleContent(String videoPath, Set<String> subtitlePaths,
            java.nio.file.Path expectedContent, String language) {
        verifyExistingSubtitleContent(videoPath, subtitlePaths, language, expectedContent);
    }

    /** Before replacing a cloud file, reconcile an indexed external track with its local backup. */
    public void verifyExistingSubtitleContent(String videoPath, Set<String> subtitlePaths,
            String language, java.nio.file.Path expectedContent) {
        var track = externalSubtitleTrack(videoPath, subtitlePaths);
        if (track == null) return;
        if (!subtitleLanguageMatches(language, track.language()))
            throw new EmbyClientException("Emby 已索引旧字幕语言不匹配，未覆盖");
        try {
            var expected = SubtitleContent.fromBytes(expectedContent.toString(), SubtitleContent.read(expectedContent));
            if (!expected.matches(readSubtitle(track)))
                throw new EmbyClientException("Emby 已索引旧字幕正文或时间轴与备份不一致，未覆盖");
        } catch (IOException unreadable) {
            throw new EmbyClientException("旧字幕备份不可读，未覆盖", unreadable);
        }
    }

    private record ExternalSubtitleTrack(String itemId, String sourceId, int index, String extension, String language) {}

    private ExternalSubtitleTrack externalSubtitleTrack(String videoPath, Set<String> subtitlePaths) {
        JsonNode items = get("/Items", Map.of("Path", videoPath, "Recursive", "true",
                "Fields", "Path,MediaSources,MediaStreams", "Limit", "4")).path("Items");
        if (!items.isArray()) throw new EmbyClientException("Emby 字幕索引响应不完整");
        ExternalSubtitleTrack found = null;
        int videos = 0;
        for (JsonNode item : items) {
            if (!videoPath.equals(item.path("Path").asText())) continue;
            if (++videos > 1) throw new EmbyClientException("Emby 字幕影片路径不唯一");
            if (!item.path("MediaSources").isArray() || item.path("MediaSources").isEmpty())
                throw new EmbyClientException("Emby 字幕媒体源响应不完整，不能确认未索引");
            for (JsonNode source : item.path("MediaSources")) {
                if (!source.path("MediaStreams").isArray())
                    throw new EmbyClientException("Emby 字幕轨道响应不完整，不能确认未索引");
                for (JsonNode stream : source.path("MediaStreams")) {
                    if (!"Subtitle".equals(stream.path("Type").asText()) || !stream.path("IsExternal").asBoolean()
                            || !subtitlePaths.contains(stream.path("Path").asText())) continue;
                    String itemId = item.path("Id").asText(), sourceId = source.path("Id").asText();
                    if (itemId.isBlank() || sourceId.isBlank() || !stream.path("Index").canConvertToInt()
                            || stream.path("Index").asInt() < 0)
                        throw new EmbyClientException("Emby 已索引字幕缺少读取身份");
                    String subtitlePath = stream.path("Path").asText();
                    String extension = subtitlePath.substring(subtitlePath.lastIndexOf('.') + 1).toLowerCase(java.util.Locale.ROOT);
                    if (!Set.of("srt", "ass", "ssa", "vtt", "sup").contains(extension))
                        throw new EmbyClientException("Emby 字幕读取格式尚待确认");
                    if (found != null) throw new EmbyClientException("Emby 外部字幕路径不唯一");
                    found = new ExternalSubtitleTrack(itemId, sourceId, stream.path("Index").asInt(), extension,
                            stream.path("Language").asText(""));
                }
            }
        }
        return found;
    }

    public void verifyLinkedSubtitles(String item, JsonNode source, java.nio.file.Path pointer) throws IOException {
        verifyLinkedSubtitles(item, source, SubtitleLinkService.expected(pointer));
    }

    public void verifyLinkedSubtitles(String item, JsonNode source, List<SubtitleLinkService.Expected> tracks) throws IOException {
        verifyLinkedSubtitles(item, source, tracks, null);
    }

    public void verifyLinkedSubtitles(String item, JsonNode source, List<SubtitleLinkService.Expected> tracks,
                                      String mountedSource) throws IOException {
        for (var entry : tracks) {
            var pointer = entry.pointer();
            var file = entry.track();
            var original = entry.original();
            if (!file.equals(original) && !java.nio.file.Files.readSymbolicLink(file).equals(original.getFileName()))
                throw new IOException("版本字幕链接不一致");
            String id = source.path("Id").asText("");
            String path = source.path("Path").asText("");
            if (id.isBlank() || !(pointer.toString().equals(path) || path.equals(mountedSource)))
                throw new IOException("版本字幕源身份不一致");
            var expected = SubtitleContent.fromBytes(original.toString(), SubtitleContent.read(original));
            int count = 0;
            for (JsonNode stream : source.path("MediaStreams")) {
                if (!"Subtitle".equals(stream.path("Type").asText()) || !stream.path("IsExternal").asBoolean()
                        || !file.toString().equals(stream.path("Path").asText())) continue;
                String ext = file.toString().substring(file.toString().lastIndexOf('.') + 1);
                if (!stream.path("Index").isInt() || stream.path("Index").asInt() < 0
                        || !matchesTrack(item, id, stream.path("Index").asInt(), ext, expected))
                    throw new IOException("版本字幕内容不一致");
                count++;
            }
            if (count != 1) throw new IOException("版本字幕尚未唯一收录");
        }
    }

    private byte[] readSubtitle(ExternalSubtitleTrack track) {
        validateConfiguration();
        var request = HttpRequest.newBuilder(uri("/Videos/" + encodePath(track.itemId()) + "/" + encodePath(track.sourceId())
                + "/Subtitles/" + track.index() + "/Stream." + track.extension(), Map.of()))
                .timeout(Duration.ofSeconds(10)).header("X-Emby-Token", cleanConfigValue(properties.getApiKey())).GET().build();
        var body = new SubtitleBody();
        var response = httpClient.sendAsync(request, headers -> {
            if (headers.statusCode() < 200 || headers.statusCode() >= 300)
                body.fail(new EmbyClientException("Emby 外部字幕读取失败，内容待确认"));
            else if (headers.headers().firstValueAsLong("Content-Length").orElse(0) > SubtitleContent.MAX_BYTES)
                body.fail(new EmbyClientException("Emby 字幕超过 64 MiB 内容核验上限"));
            return body;
        });
        try {
            // ofInputStream completes at headers; this future completes only when the bounded body is complete.
            return response.get(10, java.util.concurrent.TimeUnit.SECONDS).body();
        } catch (java.util.concurrent.TimeoutException expired) {
            throw new EmbyClientException("Emby 字幕内容读取超过 10 秒，内容待确认", expired);
        } catch (java.util.concurrent.ExecutionException unreadable) {
            if (unreadable.getCause() instanceof EmbyClientException rejected) throw rejected;
            throw new EmbyClientException("Emby 外部字幕读取失败，内容待确认", unreadable.getCause());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new EmbyClientException("Emby 字幕读取中断，内容待确认", interrupted);
        } finally {
            body.close();
            response.cancel(true);
        }
    }

    /** Backpressure and cancellation keep both body lifetime and retained bytes bounded without reader threads. */
    private static final class SubtitleBody implements HttpResponse.BodySubscriber<byte[]> {
        private final java.util.concurrent.CompletableFuture<byte[]> content = new java.util.concurrent.CompletableFuture<>();
        private final java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        private java.util.concurrent.Flow.Subscription subscription;
        private boolean closed;

        @Override public java.util.concurrent.CompletionStage<byte[]> getBody() { return content; }

        @Override public synchronized void onSubscribe(java.util.concurrent.Flow.Subscription incoming) {
            if (closed || subscription != null) { incoming.cancel(); return; }
            subscription = incoming;
            incoming.request(1);
        }

        @Override public synchronized void onNext(List<java.nio.ByteBuffer> buffers) {
            if (closed) return;
            long received = buffers.stream().mapToLong(java.nio.ByteBuffer::remaining).sum();
            if (received > SubtitleContent.MAX_BYTES - bytes.size()) {
                fail(new EmbyClientException("Emby 字幕超过 64 MiB 内容核验上限"));
                return;
            }
            byte[] block = new byte[65536];
            for (var buffer : buffers) {
                while (buffer.hasRemaining()) {
                    int count = Math.min(buffer.remaining(), block.length);
                    buffer.get(block, 0, count);
                    bytes.write(block, 0, count);
                }
            }
            subscription.request(1);
        }

        @Override public synchronized void onError(Throwable failure) { fail(failure); }

        @Override public synchronized void onComplete() {
            if (closed) return;
            content.complete(bytes.toByteArray());
            close();
        }

        synchronized void fail(Throwable failure) {
            content.completeExceptionally(failure);
            close();
        }

        synchronized void close() {
            if (closed) return;
            closed = true;
            if (subscription != null) subscription.cancel();
            bytes.reset();
        }
    }

    private static boolean subtitleLanguageMatches(String expected, String actual) {
        String value = actual.toLowerCase(java.util.Locale.ROOT);
        return switch (expected) {
            case "zh-CN" -> Set.of("chi", "zho", "zh", "zh-cn", "chs", "zh-hans").contains(value);
            case "zh-TW" -> Set.of("chi", "zho", "zh", "zh-tw", "cht", "zh-hant").contains(value);
            case "und" -> value.isBlank() || "und".equals(value);
            default -> false;
        };
    }

    /** Exact path lookup for ingest completion; never use potentially polluted titles as identity. */
    public List<EmbyItem> findVideoItemsByPath(String path) {
        return items(Map.of("Path", path, "Recursive", "true", "Fields", "Path,ProviderIds",
                "IncludeItemTypes", "Movie,Video,Episode", "GroupItemsIntoCollections", "false", "Limit", "3"));
    }

    public List<EmbyItem> findLibraryVideoItemsByPath(String libraryId, String path) {
        return items(Map.of("ParentId", libraryId, "Path", path, "Recursive", "true", "Fields", "Path,ProviderIds",
                "IncludeItemTypes", "Movie,Video,Episode", "GroupItemsIntoCollections", "false", "Limit", "3"));
    }

    public List<EmbyItem> listLibraryVideoItems(String libraryId) {
        return items(Map.of(
                "ParentId", libraryId,
                "Recursive", "true",
                "Fields", "Path,ParentId,DateCreated,CommunityRating",
                "IncludeItemTypes", "Movie,Video,Episode",
                "GroupItemsIntoCollections", "false",
                "Limit", "10000"
        ));
    }

    public List<EmbyPlaylist> listPlaylists(String userId) {
        return items("/Users/" + encodePath(userId) + "/Items", Map.of(
                "IncludeItemTypes", "Playlist",
                "Recursive", "true",
                "Limit", "10000"
        )).stream()
                .map(item -> new EmbyPlaylist(item.id(), item.name()))
                .toList();
    }

    public List<EmbyItem> listPlaylistVideoItems(String playlistId, String userId) {
        return items("/Playlists/" + encodePath(playlistId) + "/Items", Map.of(
                "UserId", userId,
                "Limit", "10000"
        ));
    }

    public String createPlaylist(String name, String userId) {
        JsonNode root = post("/Playlists", Map.of(
                "Name", name,
                "UserId", userId,
                "MediaType", "Video"
        ));
        String id = text(root, "Id", "id");
        if (!StringUtils.hasText(id)) {
            throw new EmbyClientException("Emby playlist id missing after create");
        }
        return id;
    }

    public void renamePlaylist(String playlistId, String userId, String name) {
        JsonNode item = get("/Users/" + encodePath(userId) + "/Items/" + encodePath(playlistId), Map.of());
        if (!item.isObject()) {
            throw new EmbyClientException("Emby playlist response is incomplete");
        }
        ((com.fasterxml.jackson.databind.node.ObjectNode) item).put("Name", name);
        postJson("/Items/" + encodePath(playlistId), Map.of(), writeJson(item));
    }

    /** Webhook and single-item actions must not enumerate both libraries. */
    public List<JsonNode> metadataInventory(String libraryId, Set<String> ids) {
        if (ids == null) return metadataInventory(libraryId);
        var result = new ArrayList<JsonNode>();
        for (String id : ids) {
            var page = get("/Items", Map.of("Ids", id, "ParentId", libraryId, "Recursive", "true",
                    "Fields", "Path,DateCreated,ImageTags,ProviderIds,CommunityRating,LockData,BackdropImageTags,OriginalTitle,People,Genres,Studios,Tags,PremiereDate,ProductionYear",
                    "IncludeItemTypes", "Movie,Video", "GroupItemsIntoCollections", "false")).path("Items");
            if (page.size() != 1 || !id.equals(page.get(0).path("Id").asText())) continue;
            String path = page.get(0).path("Path").asText("");
            if (path.isBlank()) continue;
            var matches = findLibraryVideoItemsByPath(libraryId, path);
            if (matches.size() == 1 && id.equals(matches.get(0).id()) && path.equals(matches.get(0).path()))
                result.add(page.get(0));
        }
        return result;
    }

    public List<JsonNode> metadataInventory(String libraryId) {
        List<JsonNode> result = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        while (true) {
            JsonNode root = get("/Items", Map.of("ParentId", libraryId, "Recursive", "true",
                    "Fields", "Path,DateCreated,ImageTags,ProviderIds,CommunityRating,LockData,BackdropImageTags,OriginalTitle,People,Genres,Studios,Tags,PremiereDate,ProductionYear",
                    "IncludeItemTypes", "Movie,Video", "GroupItemsIntoCollections", "false",
                    "StartIndex", String.valueOf(result.size()), "Limit", "250", "SortBy", "SortName"));
            JsonNode page = root.path("Items");
            if (!page.isArray()) throw new EmbyClientException("媒体库返回不完整");
            for (JsonNode item : page) {
                if (!item.hasNonNull("Id") || !seen.add(item.path("Id").asText()))
                    throw new EmbyClientException("媒体库分页重复");
                result.add(item);
            }
            if (result.size() >= root.path("TotalRecordCount").asInt(Integer.MAX_VALUE)
                    || (!root.has("TotalRecordCount") && page.size() < 250)) return result;
            if (page.isEmpty()) throw new EmbyClientException("媒体库分页不完整");
        }
    }

    public void fillPostTitle(String id, String user, String path, String expected, String title) {
        String url = "/Users/" + encodePath(user) + "/Items/" + encodePath(id);
        JsonNode value = get(url, Map.of("Fields", "Path,CommunityRating,Settings,LockedFields,IsLocked,LockData"));
        if (!(value instanceof com.fasterxml.jackson.databind.node.ObjectNode item)
                || !id.equals(item.path("Id").asText()) || !path.equals(item.path("Path").asText())
                || !"Movie".equals(item.path("Type").asText()))
            throw new EmbyClientException("原帖标题目标不匹配");
        if (!expected.equals(item.path("Name").asText()) || item.path("LockData").asBoolean(true)
                || item.path("IsLocked").asBoolean() || !item.path("LockedFields").isArray()) return;
        for (var field : item.path("LockedFields")) if ("Name".equalsIgnoreCase(field.asText())) return;
        item.remove("UserData");
        item.put("Name", title);
        postJson("/Items/" + encodePath(id), Map.of(), writeJson(item));
    }

    public boolean collectionEditable(String id, String owner) {
        var value = get("/Users/" + encodePath(owner) + "/Items/" + encodePath(id),
                Map.of("Fields", "Settings,LockedFields,IsLocked,LockData"));
        return id.equals(value.path("Id").asText()) && "BoxSet".equals(value.path("Type").asText())
                && !value.path("LockData").asBoolean(true) && !value.path("IsLocked").asBoolean()
                && value.path("LockedFields").isArray() && value.path("LockedFields").isEmpty();
    }

    public boolean fillRating(String id, String user, String path, double score) {
        String url = "/Users/" + encodePath(user) + "/Items/" + encodePath(id);
        boolean submitted = false;
        for (int attempt = 0; attempt <= 2; attempt++) {
            JsonNode value = get(url, Map.of("Fields", "Path,CommunityRating"));
            if (!(value instanceof com.fasterxml.jackson.databind.node.ObjectNode item)
                    || !id.equals(item.path("Id").asText())
                    || (path != null ? !path.equals(item.path("Path").asText()) : !"BoxSet".equals(item.path("Type").asText())))
                throw new EmbyClientException("评分目标不匹配");
            if (item.hasNonNull("CommunityRating")) {
                if (submitted && Math.abs(item.path("CommunityRating").asDouble() - score) >= 0.05)
                    throw new EmbyClientException("评分读回不符");
                return submitted;
            }
            if (attempt == 2 || item.path("LockData").asBoolean()) break;
            item.remove("UserData");
            item.put("CommunityRating", score);
            postJson("/Items/" + encodePath(id), Map.of(), writeJson(item));
            submitted = true;
        }
        throw new EmbyClientException("评分锁定或读回为空");
    }

    public void refreshMissingImage(String id) {
        if (!hasPrimaryImage(id)) postJson("/Items/" + encodePath(id) + "/Refresh", Map.of(
                "Recursive", "false", "ImageRefreshMode", "Default", "MetadataRefreshMode", "Default",
                "ReplaceAllImages", "false", "ReplaceAllMetadata", "false"), "{}");
    }

    public void updateCommunityRating(String itemId, String userId, double communityRating) {
        JsonNode item = get("/Users/" + encodePath(userId) + "/Items/" + encodePath(itemId), Map.of());
        if (!item.isObject()) {
            throw new EmbyClientException("Emby item response is incomplete");
        }
        ((com.fasterxml.jackson.databind.node.ObjectNode) item).put("CommunityRating", communityRating);
        postJson("/Items/" + encodePath(itemId), Map.of(), writeJson(item));
    }

    public void addItemsToPlaylist(String playlistId, String userId, List<String> itemIds) {
        if (itemIds.isEmpty()) {
            return;
        }
        post("/Playlists/" + encodePath(playlistId) + "/Items", Map.of(
                "UserId", userId,
                "Ids", String.join(",", itemIds)
        ));
    }

    public List<EmbyDeletionItem> listLibraryMediaItemsForSync(String libraryId) {
        return deletionItems(Map.of(
                "ParentId", libraryId,
                "Recursive", "true",
                "Fields", "Path,MediaSources",
                "IncludeItemTypes", "Movie,Video,Episode",
                "GroupItemsIntoCollections", "false",
                "Limit", "10000"
        ));
    }

    /** Batch-reads indexed file sizes under a STRM root (e.g. /srv/media/STRM/Adult) without touching FUSE mounts. */
    public Map<String, Long> listMediaSizesUnderRoot(String strmRoot) {
        if (!StringUtils.hasText(strmRoot)) return Map.of();
        String normalizedRoot = strmRoot.endsWith("/") ? strmRoot.substring(0, strmRoot.length() - 1) : strmRoot;
        JsonNode folders = get("/Library/VirtualFolders", Map.of());
        if (!folders.isArray()) return Map.of();
        Map<String, Long> sizes = new HashMap<>();
        for (JsonNode folder : folders) {
            String libraryId = folder.path("ItemId").asText("");
            if (libraryId.isBlank()) continue;
            boolean matches = false;
            for (JsonNode loc : folder.path("Locations")) {
                String path = loc.asText("");
                if (path.equals(normalizedRoot) || path.startsWith(normalizedRoot + "/")) {
                    matches = true;
                    break;
                }
            }
            if (!matches) continue;
            JsonNode items = get("/Items", Map.of(
                    "ParentId", libraryId,
                    "Recursive", "true",
                    "IncludeItemTypes", "Movie,Video,Episode",
                    "Fields", "Path,MediaSources",
                    "GroupItemsIntoCollections", "false",
                    "Limit", "10000"
            )).path("Items");
            if (!items.isArray()) continue;
            for (JsonNode item : items) {
                String itemPath = item.path("Path").asText("");
                if (itemPath.isBlank()) continue;
                long size = 0;
                for (JsonNode source : item.path("MediaSources")) {
                    long candidate = source.path("Size").asLong(0);
                    if (candidate > 0) {
                        size = candidate;
                        if (itemPath.equals(source.path("Path").asText(""))) break;
                    }
                }
                if (size > 0) sizes.put(itemPath, size);
            }
        }
        return sizes;
    }

    /** Existing path occupants must agree before adopting a historical organization plan. Absence is not proof of completion. */
    public void requireOrganizationPathUnconflicted(String libraryId, String path, int tmdbId, Integer season) {
        for (var item : catalogItems(Map.of("ParentId", libraryId, "Recursive", "true", "Path", path,
                "IncludeItemTypes", season == null ? "Movie" : "Season", "Fields", "Path", "Limit", "10000"))) {
            if (item.path() == null || !(item.path().equals(path) || item.path().startsWith(path + "/"))) continue;
            requireOrganizationIdentity(item.id(), tmdbId, season);
        }
    }

    /** Read-only exact provider and season proof; never trusts a filtered search result alone. */
    public void requireOrganizationIdentity(String itemId, int tmdbId, Integer season) {
        JsonNode item = organizationItem(itemId);
        JsonNode identity = item;
        if (season != null) {
            if (!"Season".equals(item.path("Type").asText()) || !item.path("IndexNumber").isInt()
                    || item.path("IndexNumber").intValue() != season) throw new EmbyClientException("季度身份冲突");
            String parent = item.path("ParentId").asText("");
            if (parent.isBlank()) throw new EmbyClientException("缺少剧集父身份");
            identity = organizationItem(parent);
            if ("Series".equals(identity.path("Type").asText())
                    && identity.path("ProviderIds").path("Tmdb").asText("").isBlank())
                throw new EmbyClientException("剧集身份尚未写入");
        }
        if (!(season == null ? "Movie" : "Series").equals(identity.path("Type").asText())
                || !Integer.toString(tmdbId).equals(identity.path("ProviderIds").path("Tmdb").asText()))
            throw new EmbyClientException("Emby 身份冲突；禁止自动覆盖");
    }

    private JsonNode organizationItem(String id) {
        JsonNode items = get("/Items", Map.of("Ids", id, "Fields", "ProviderIds,Path,ParentId", "Limit", "2")).path("Items");
        if (!items.isArray() || items.size() != 1 || !id.equals(items.get(0).path("Id").asText()))
            throw new EmbyClientException("Emby 单项身份读取未唯一匹配");
        return items.get(0);
    }

    /** 完整库扫描只按准确路径选取；错误的现有 TMDB 身份仍须可观察。 */
    public List<EmbyMovieIdentitySnapshot> organizationMoviesAtPaths(String libraryId, Set<String> exactPaths) {
        if (!StringUtils.hasText(libraryId) || exactPaths == null
                || exactPaths.stream().anyMatch(path -> !StringUtils.hasText(path))) {
            throw new EmbyClientException("Emby 电影库或准确路径无效");
        }
        Set<String> paths = Set.copyOf(exactPaths);
        if (paths.isEmpty()) return List.of();
        Map<String, String> params = new LinkedHashMap<>(Map.of(
                "ParentId", libraryId, "Recursive", "true", "IncludeItemTypes", "Movie",
                "Fields", "Type,Path", "GroupItemsIntoCollections", "false",
                "SortBy", "Id", "SortOrder", "Ascending", "Limit", "1000"));
        Map<String, String> selected = new LinkedHashMap<>();
        Set<String> seenIds = new HashSet<>();
        Integer expectedTotal = null;
        int offset = 0;
        while (true) {
            params.put("StartIndex", Integer.toString(offset));
            JsonNode response = get("/Items", params);
            JsonNode items = response.path("Items");
            JsonNode total = response.path("TotalRecordCount");
            if (!items.isArray() || !total.isIntegralNumber() || !total.canConvertToInt()
                    || total.intValue() < 0 || (expectedTotal != null && expectedTotal != total.intValue())
                    || items.size() > 1000 || (long) offset + items.size() > total.intValue()
                    || (items.isEmpty() && offset < total.intValue())) {
                throw new EmbyClientException("Emby 电影库分页不完整或已变化");
            }
            expectedTotal = total.intValue();
            for (JsonNode item : items) {
                JsonNode id = item.path("Id");
                JsonNode path = item.path("Path");
                if (!id.isTextual() || id.asText().isBlank() || !seenIds.add(id.asText())
                        || !"Movie".equals(item.path("Type").asText())
                        || !path.isTextual() || path.asText().isBlank()) {
                    throw new EmbyClientException("Emby 电影库条目重复或身份、路径未知");
                }
                if (paths.contains(path.asText())) selected.put(id.asText(), path.asText());
            }
            offset += items.size();
            if (offset == expectedTotal) break;
        }
        List<EmbyMovieIdentitySnapshot> snapshots = new ArrayList<>();
        selected.forEach((id, path) -> {
            EmbyMovieIdentitySnapshot snapshot = organizationMovieIdentity(id);
            if (!path.equals(snapshot.path())) throw new EmbyClientException("Emby 电影路径在扫描后变化");
            snapshots.add(snapshot);
        });
        return List.copyOf(snapshots);
    }

    /** 精确单项只读快照；缺少锁、版本或媒体路径证明时仅允许观察，不授权修复。 */
    public EmbyMovieIdentitySnapshot organizationMovieIdentity(String itemId) {
        if (!StringUtils.hasText(itemId) || itemId.contains(",")) {
            throw new EmbyClientException("Emby 单项 ID 无效");
        }
        JsonNode response = get("/Items", Map.of("Ids", itemId,
                "Fields", "Type,ProviderIds,Path,MediaSources,Settings,IsLocked,LockData,LockedFields,DateLastSaved,Etag,ParentId,ProductionYear",
                "GroupItemsIntoCollections", "false", "Limit", "2"));
        JsonNode items = response.path("Items");
        JsonNode total = response.path("TotalRecordCount");
        if (!items.isArray() || items.size() != 1 || !items.get(0).path("Id").isTextual()
                || !itemId.equals(items.get(0).path("Id").asText())
                || (!total.isMissingNode() && (!total.isIntegralNumber() || !total.canConvertToInt() || total.intValue() != 1))) {
            throw new EmbyClientException("Emby 单项身份读取未唯一匹配");
        }
        JsonNode item = items.get(0);
        JsonNode path = item.path("Path");
        if (!"Movie".equals(item.path("Type").asText()) || !path.isTextual() || path.asText().isBlank()) {
            throw new EmbyClientException("Emby 电影类型或路径未知");
        }
        Set<String> mediaPaths = new HashSet<>();
        JsonNode sources = item.path("MediaSources");
        boolean completeSources = sources.isArray() && !sources.isEmpty();
        if (sources.isArray()) {
            for (JsonNode source : sources) {
                JsonNode sourcePath = source.path("Path");
                if (!sourcePath.isTextual() || sourcePath.asText().isBlank()) {
                    completeSources = false;
                } else {
                    mediaPaths.add(sourcePath.asText());
                }
            }
        }
        String tmdbId = organizationTmdbId(item.path("ProviderIds"));
        // 同时保留两种上游修订证据，避免 Etag 未变而 DateLastSaved 已变被遗漏。
        Map<String, String> revision = new LinkedHashMap<>();
        for (String field : List.of("Etag", "DateLastSaved")) {
            JsonNode evidence = item.path(field);
            if (evidence.isTextual() && !evidence.asText().isBlank()) revision.put(field, evidence.asText());
        }
        String revisionEvidence = revision.isEmpty() ? null : writeJson(revision);
        boolean repairAllowed = organizationUnlocked(item) && completeSources && tmdbId != null && revisionEvidence != null;
        JsonNode year = item.path("ProductionYear");
        return new EmbyMovieIdentitySnapshot(itemId, path.asText(), tmdbId,
                year.isIntegralNumber() && year.canConvertToInt() ? year.intValue() : null,
                mediaPaths, repairAllowed, revisionEvidence);
    }

    public record SeriesIdentity(String id, String tmdb, Map<String, String> revisions, Map<String, String> sources) {}

    /** Re-identifying a Series affects every child. Require an exhaustive single-season tree. */
    public SeriesIdentity organizationSeriesIdentity(String library, String directory, int season,
                                                       Map<String, Integer> episodes) {
        String root = directory.substring(0, directory.lastIndexOf('/'));
        String fields = "Path,ParentId,ProviderIds,Settings,LockedFields,LockData,IsLocked,Etag,MediaSources";
        JsonNode parents = get("/Items", Map.of("ParentId", library, "Recursive", "true", "Path", root,
                "IncludeItemTypes", "Series", "Fields", fields, "Limit", "2"));
        requireSeriesCount(parents, 1);
        JsonNode series = parents.path("Items").get(0);
        Map<String, String> revisions = new HashMap<>();
        String id = unlockedItem(series, revisions);
        String tmdb = organizationTmdbId(series.path("ProviderIds"));
        if (!"Series".equals(series.path("Type").asText()) || !root.equals(series.path("Path").asText())
                || tmdb == null || episodes.isEmpty())
            throw new EmbyClientException("剧集所属媒体库或身份不唯一");
        // Emby returns the physical Folder as parent even when queried via a CollectionFolder.
        String parent = series.path("ParentId").asText("");
        if (!parent.matches("[0-9]+")) throw new EmbyClientException("缺少剧集父目录");
        JsonNode folder = organizationItem(parent);
        if (!"Folder".equals(folder.path("Type").asText())
                || !root.substring(0, root.lastIndexOf('/')).equals(folder.path("Path").asText()))
            throw new EmbyClientException("剧集父目录与目标不符");
        JsonNode tree = get("/Items", Map.of("ParentId", id, "Recursive", "true", "Fields", fields,
                "GroupItemsIntoCollections", "false", "Limit", Integer.toString(episodes.size() + 2)));
        requireSeriesCount(tree, episodes.size() + 1);
        String seasonId = null;
        for (JsonNode child : tree.path("Items")) {
            if (!"Season".equals(child.path("Type").asText())) continue;
            if (seasonId != null || !directory.equals(child.path("Path").asText())
                    || !id.equals(child.path("ParentId").asText()) || child.path("IndexNumber").asInt(-1) != season)
                throw new EmbyClientException("季度身份冲突");
            seasonId = unlockedItem(child, revisions);
        }
        if (seasonId == null) throw new EmbyClientException("缺少剧集季度");
        Map<String, String> sources = new HashMap<>();
        for (JsonNode child : tree.path("Items")) {
            if (seasonId.equals(child.path("Id").asText()) && "Season".equals(child.path("Type").asText())) continue;
            unlockedItem(child, revisions);
            String path = child.path("Path").asText();
            JsonNode media = child.path("MediaSources");
            if (!"Episode".equals(child.path("Type").asText()) || !seasonId.equals(child.path("ParentId").asText())
                    || child.path("ParentIndexNumber").asInt(-1) != season || !episodes.containsKey(path)
                    || child.path("IndexNumber").asInt(-1) != episodes.get(path) || child.hasNonNull("IndexNumberEnd")
                    || !media.isArray() || media.size() != 1 || media.get(0).path("Path").asText("").isBlank()
                    || sources.put(path, media.get(0).path("Path").asText()) != null)
                throw new EmbyClientException("剧集文件与本次发布清单不一致");
        }
        return new SeriesIdentity(id, tmdb, Map.copyOf(revisions), Map.copyOf(sources));
    }

    private void requireSeriesCount(JsonNode page, int count) {
        if (!page.path("Items").isArray() || page.path("Items").size() != count
                || page.path("TotalRecordCount").asInt(-1) != count)
            throw new EmbyClientException("剧集范围不唯一或不完整");
    }

    private String unlockedItem(JsonNode item, Map<String, String> revisions) {
        String id = item.path("Id").asText("");
        String revision = item.path("Etag").asText("");
        if (!id.matches("[0-9]+") || revision.isBlank() || !organizationUnlocked(item)
                || revisions.put(id, revision) != null)
            throw new EmbyClientException("剧集条目已锁定或版本不完整");
        return id;
    }

    private boolean organizationUnlocked(JsonNode item) {
        JsonNode locked = item.path("IsLocked");
        JsonNode lockData = item.path("LockData");
        JsonNode lockedFields = item.path("LockedFields");
        // Settings 可返回 LockData；缺失不是 false，任一显式锁定或畸形值均拒绝。
        boolean explicitlyUnlocked = (locked.isBoolean() && !locked.booleanValue()
                || lockData.isBoolean() && !lockData.booleanValue())
                && (locked.isMissingNode() || locked.isBoolean() && !locked.booleanValue())
                && (lockData.isMissingNode() || lockData.isBoolean() && !lockData.booleanValue());
        return explicitlyUnlocked && lockedFields.isArray() && lockedFields.isEmpty();
    }

    private String organizationTmdbId(JsonNode providerIds) {
        JsonNode tmdb = providerIds.path("Tmdb");
        return organizationProviderIdsConsistent(providerIds) && tmdb.isTextual() && tmdb.asText().matches("[0-9]+")
                ? tmdb.asText() : null;
    }

    private boolean organizationProviderIdsConsistent(JsonNode providerIds) {
        if (!providerIds.isObject()) return false;
        Map<String, String> identities = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        var fields = providerIds.fields();
        while (fields.hasNext()) {
            var field = fields.next();
            if (!field.getValue().isTextual() || field.getValue().asText().isBlank()) return false;
            String previous = identities.put(field.getKey(), field.getValue().asText());
            if (previous != null && !previous.equals(field.getValue().asText())) return false;
        }
        return true;
    }

    public record ReplacementItem(String id, String path, Integer index, Integer end, List<String> sources) {}

    public List<ReplacementItem> replacementMovies(int tmdbId) {
        return replacementTitles("Movie", tmdbId);
    }

    public List<ReplacementItem> replacementSeries(int tmdbId) {
        return replacementTitles("Series", tmdbId);
    }

    private List<ReplacementItem> replacementTitles(String type, int tmdbId) {
        return replacementItems(type, Map.of("Recursive", "true", "AnyProviderIdEquals", "tmdb." + tmdbId), item -> {
            if (!Integer.toString(tmdbId).equals(organizationTmdbId(item.path("ProviderIds"))))
                throw new EmbyClientException("Emby 返回的 TMDB 身份与查询不符");
        });
    }

    public List<ReplacementItem> replacementSeasons(String seriesId) {
        return replacementSeasons(seriesId, Set.of(seriesId));
    }

    public List<ReplacementItem> replacementSeasons(String seriesId, Set<String> parents) {
        return replacementItems("Season", Map.of("ParentId", seriesId), item -> {
            String parent = item.path("ParentId").textValue();
            if (parent == null || !parents.contains(parent))
                throw new EmbyClientException("Emby 季度所属剧集不明");
        });
    }

    public List<ReplacementItem> replacementEpisodes(String seasonId, int season) {
        return replacementItems("Episode", Map.of("ParentId", seasonId, "Recursive", "true"), item -> {
            if (!seasonId.equals(item.path("ParentId").textValue())
                    || !item.path("ParentIndexNumber").isInt() || item.path("ParentIndexNumber").intValue() != season)
                throw new EmbyClientException("Emby 单集所属季度不明");
        });
    }

    /** 替换只接受完整的精确查询结果。缺失或截断不能证明未收录，也不能用于计算旧集号。 */
    private List<ReplacementItem> replacementItems(String type, Map<String, String> scope, Consumer<JsonNode> identity) {
        Map<String, String> params = new LinkedHashMap<>(scope);
        params.put("IncludeItemTypes", type);
        params.put("GroupItemsIntoCollections", "false");
        params.put("Fields", "ProviderIds,Path,ParentId,MediaSources");
        params.put("Limit", "10000");
        JsonNode response = get("/Items", params);
        JsonNode items = response.path("Items");
        JsonNode total = response.path("TotalRecordCount");
        if (!items.isArray() || !total.isInt() || items.size() != total.intValue())
            throw new EmbyClientException("Emby 替换查询清单不完整");
        Set<String> ids = new HashSet<>();
        List<ReplacementItem> matches = new ArrayList<>();
        for (JsonNode item : items) {
            String id = item.path("Id").textValue();
            String path = item.path("Path").textValue();
            if (!StringUtils.hasText(id) || id.contains(",") || !ids.add(id) || !type.equals(item.path("Type").textValue())
                    || !StringUtils.hasText(path)) throw new EmbyClientException("Emby 替换条目重复或身份、路径不明");
            identity.accept(item);
            Integer index = null;
            Integer end = null;
            if (type.equals("Season") || type.equals("Episode")) {
                JsonNode number = item.path("IndexNumber");
                if (!number.isInt() || number.intValue() < 0) throw new EmbyClientException("Emby 季集编号不明");
                index = number.intValue();
                if (type.equals("Episode") && item.hasNonNull("IndexNumberEnd")) {
                    JsonNode last = item.path("IndexNumberEnd");
                    if (!last.isInt() || last.intValue() < index || last.intValue() - index > 10000)
                        throw new EmbyClientException("Emby 多集文件范围不明");
                    end = last.intValue();
                }
            }
            List<String> sources = new ArrayList<>();
            if (type.equals("Movie") || type.equals("Episode")) {
                JsonNode versions = item.path("MediaSources");
                if (!versions.isArray() || versions.isEmpty()) throw new EmbyClientException("Emby 媒体版本清单缺失");
                for (JsonNode source : versions) {
                    String value = source.path("Path").textValue();
                    if (!StringUtils.hasText(value)) throw new EmbyClientException("Emby 媒体源路径缺失");
                    sources.add(value);
                }
            }
            matches.add(new ReplacementItem(id, path, index, end, List.copyOf(sources)));
        }
        return List.copyOf(matches);
    }

    public List<EmbyCatalogItem> findMoviesByTmdbId(int tmdbId) {
        return catalogItems(Map.of(
                "Recursive", "true",
                "IncludeItemTypes", "Movie",
                "Fields", "ProviderIds,Path",
                "AnyProviderIdEquals", "tmdb." + tmdbId,
                "GroupItemsIntoCollections", "false",
                "Limit", "20"
        ));
    }

    /** 每页复核返回总数和条目身份，防止上游忽略分页参数或扫描期间目录变化。 */
    public List<Integer> seasonInventory(int tmdbId, int season) {
        return List.copyOf(seasonPaths(tmdbId, season).keySet());
    }

    public Map<Integer, Set<String>> seasonPaths(int tmdbId, int season) {
        Map<Integer, Set<String>> numbers = new java.util.TreeMap<>();
        // Emby 的 ParentId 可能展开同作品在多个库中的条目，先核实完整的作品 ID 集合。
        Set<String> seriesIds = new HashSet<>();
        for (JsonNode series : inventoryItems("Series", Map.of("AnyProviderIdEquals", "tmdb." + tmdbId))) {
            if (!Integer.toString(tmdbId).equals(organizationTmdbId(series.path("ProviderIds"))))
                throw new AmbiguousInventory();
            seriesIds.add(series.path("Id").asText());
        }
        for (String seriesId : seriesIds) {
            for (JsonNode episode : inventoryItems("Episode", Map.of("ParentId", seriesId))) {
                if (episode.path("IsMissing").asBoolean() || episode.path("IsVirtualItem").asBoolean()
                        || "Virtual".equalsIgnoreCase(episode.path("LocationType").asText())) continue;
                if (!seriesIds.contains(episode.path("SeriesId").asText(seriesId))
                        || !episode.path("ParentIndexNumber").isIntegralNumber()) throw new AmbiguousInventory();
                if (episode.path("ParentIndexNumber").asInt() != season) continue;
                if (episode.path("Path").asText("").isBlank()) throw new AmbiguousInventory();
                int first = inventoryNumber(episode.path("IndexNumber"));
                int last = episode.hasNonNull("IndexNumberEnd") ? inventoryNumber(episode.path("IndexNumberEnd")) : first;
                if (last < first || last > 10000) throw new AmbiguousInventory();
                for (int number = first; number <= last; number++) {
                    var indexed = numbers.computeIfAbsent(number, ignored -> new HashSet<>());
                    indexed.add(episode.path("Path").asText());
                    for (var source : episode.path("MediaSources")) {
                        String path = source.path("Path").asText("");
                        if (path.endsWith(".strm")) indexed.add(path);
                    }
                }
            }
        }
        return numbers;
    }

    private int inventoryNumber(JsonNode value) {
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.asInt() < 1)
            throw new AmbiguousInventory();
        return value.asInt();
    }

    public static final class AmbiguousInventory extends EmbyClientException {
        private AmbiguousInventory() { super("Emby season identity is ambiguous"); }
    }

    private List<JsonNode> inventoryItems(String type, Map<String, String> scope) {
        Map<String, String> params = new HashMap<>(scope);
        params.put("IncludeItemTypes", type);
        params.put("Recursive", "true");
        params.put("GroupItemsIntoCollections", "false");
        params.put("Fields", "ProviderIds,Path,MediaSources");
        params.put("Limit", "500");
        Map<String, JsonNode> collected = new LinkedHashMap<>();
        int total = -1;
        for (int page = 0; page < 40; page++) {
            params.put("StartIndex", Integer.toString(collected.size()));
            JsonNode response = get("/Items", params);
            JsonNode items = response.path("Items");
            JsonNode count = response.path("TotalRecordCount");
            if (!items.isArray() || !count.isIntegralNumber() || !count.canConvertToInt() || count.asInt() < 0
                    || total >= 0 && total != count.asInt()) throw new EmbyClientException("Incomplete inventory page");
            total = count.asInt();
            for (JsonNode item : items) {
                String id = item.path("Id").asText("");
                if (id.isBlank() || !type.equals(item.path("Type").asText()) || collected.put(id, item) != null)
                    throw new AmbiguousInventory();
            }
            if (collected.size() == total) return List.copyOf(collected.values());
            if (items.isEmpty() || collected.size() > total) break;
        }
        throw new EmbyClientException("Incomplete inventory");
    }

    public List<EmbyCatalogItem> findSeriesByTmdbId(int tmdbId) {
        return catalogItems(Map.of(
                "Recursive", "true",
                "IncludeItemTypes", "Series",
                "Fields", "ProviderIds,Path",
                "AnyProviderIdEquals", "tmdb." + tmdbId,
                "Limit", "20"
        ));
    }

    public List<EmbyCatalogItem> listSeriesSeasons(String seriesId) {
        if (!StringUtils.hasText(seriesId)) {
            return List.of();
        }
        return catalogItems(Map.of(
                "ParentId", seriesId.trim(),
                "IncludeItemTypes", "Season",
                "Fields", "Path",
                "Limit", "100"
        ));
    }

    public List<EmbyDeletionItem> listSeriesSeasonsForDeletion(String seriesId) {
        return deletionItems(Map.of(
                "ParentId", seriesId,
                "IncludeItemTypes", "Season",
                "Fields", "Path,DateCreated",
                "SortBy", "IndexNumber",
                "SortOrder", "Ascending",
                "Limit", "100"
        ));
    }

    public List<EmbyDeletionItem> listSeasonEpisodesForDeletion(String seasonId) {
        return deletionItems(Map.of(
                "ParentId", seasonId,
                "Recursive", "true",
                "IncludeItemTypes", "Episode",
                "Fields", "Path,DateCreated,MediaSources",
                "Limit", "10000"
        ));
    }

    public List<EmbyDeletionItem> listCollectionItemsForDeletion(String collectionId) {
        return deletionItems(Map.of(
                "ParentId", collectionId,
                "Recursive", "true",
                "IncludeItemTypes", "Movie,Video,Episode",
                "Fields", "Path,DateCreated,MediaSources",
                "Limit", "10000"
        ));
    }

    public EmbyDeletionItem getMediaItemForDeletion(
            String libraryId,
            String itemType,
            String itemId
    ) {
        List<EmbyDeletionItem> matches = deletionItems(Map.of(
                "ParentId", libraryId,
                "Recursive", "true",
                "IncludeItemTypes", itemType,
                "Ids", itemId,
                "Fields", "Path,DateCreated,MediaSources",
                "Limit", "1"
        ));
        return matches.stream()
                .filter(item -> itemId.equals(item.id()) && itemType.equals(item.type()))
                .findFirst()
                .orElse(null);
    }

    public List<EmbyDeletionItem> listLibraryDeletionVideos(String libraryId, int offset, int limit) {
        return deletionItems(Map.of(
                "ParentId", libraryId, "Recursive", "true",
                "IncludeItemTypes", "Movie,Video,Episode",
                "GroupItemsIntoCollections", "false", "Fields", "Path,MediaSources",
                "SortBy", "Id", "StartIndex", String.valueOf(offset), "Limit", String.valueOf(limit)
        ));
    }

    public boolean itemExists(String itemId) {
        return deletionItems(Map.of("Ids", itemId, "Limit", "1")).stream()
                .anyMatch(item -> itemId.equals(item.id()));
    }

    /** SmartStrm 已实际生成的精确播放路径，不触发全库扫描。 */
    public void notifyMediaCreated(Collection<String> paths) {
        List<Map<String, String>> updates = paths.stream()
                .filter(StringUtils::hasText)
                .distinct()
                .map(path -> Map.of("Path", path, "UpdateType", "Created"))
                .toList();
        if (!updates.isEmpty()) {
            postJson("/Library/Media/Updated", Map.of(), writeJson(Map.of("Updates", updates)));
        }
    }

    public void notifyMediaDeleted(Collection<String> paths) {
        List<Map<String, String>> updates = paths.stream()
                .filter(StringUtils::hasText)
                .distinct()
                .map(path -> Map.of("Path", path, "UpdateType", "Deleted"))
                .toList();
        if (!updates.isEmpty()) {
            postJson("/Library/Media/Updated", Map.of(), writeJson(Map.of("Updates", updates)));
        }
    }

    public List<EmbyItem> listLibraryVideoItemsByDateCreated(
            String libraryId,
            int startIndex,
            int limit
    ) {
        return items(Map.of(
                "ParentId", libraryId,
                "Recursive", "true",
                "Fields", "Path,ParentId,DateCreated",
                "IncludeItemTypes", "Movie,Video,Episode",
                "GroupItemsIntoCollections", "false",
                "SortBy", "DateCreated",
                "SortOrder", "Descending",
                "StartIndex", String.valueOf(Math.max(0, startIndex)),
                "Limit", String.valueOf(Math.max(1, limit))
        ));
    }

    public EmbyMediaLibraryPage listTopLevelMediaItems(
            String libraryId,
            String itemType,
            int startIndex,
            int limit,
            String searchTerm
    ) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("ParentId", libraryId);
        params.put("Recursive", "true");
        params.put("IncludeItemTypes", itemType);
        params.put("Fields", "Path,DateCreated,ProductionYear,ImageTags,Size");
        params.put("GroupItemsIntoCollections", "false");
        params.put("SortBy", "DateCreated");
        params.put("SortOrder", "Descending");
        params.put("StartIndex", String.valueOf(startIndex));
        params.put("Limit", String.valueOf(limit));
        if (StringUtils.hasText(searchTerm)) {
            params.put("SearchTerm", searchTerm.trim());
        }
        return mediaLibraryPage(params);
    }

    /** Emby reports video sizes, while series and collections have no total of their own. */
    public Map<String, EmbyMediaSize> listSeriesStorageSizes(String libraryId) {
        Map<String, EmbyMediaSize> totals = new HashMap<>();
        visitSizedVideos(Map.of("ParentId", libraryId, "IncludeItemTypes", "Episode"), item -> {
            String seriesId = text(item, "SeriesId", "seriesId");
            if (StringUtils.hasText(seriesId)) {
                totals.merge(seriesId, new EmbyMediaSize(mediaBytes(item), false), EmbyMediaSize::plus);
            }
        });
        return totals;
    }

    public EmbyMediaSize collectionStorageSize(String collectionId) {
        List<EmbyMediaSize> sizes = new ArrayList<>();
        visitSizedVideos(Map.of("CollectionIds", collectionId, "IncludeItemTypes", "Movie,Video,Episode"),
                item -> sizes.add(new EmbyMediaSize(mediaBytes(item), false)));
        return sizes.stream().reduce(EmbyMediaSize::plus).orElse(EmbyMediaSize.UNKNOWN);
    }

    private void visitSizedVideos(Map<String, String> scope, Consumer<JsonNode> visit) {
        Map<String, String> params = new HashMap<>(scope);
        params.put("Recursive", "true");
        params.put("GroupItemsIntoCollections", "false");
        params.put("Fields", "Size");
        params.put("SortBy", "Id");
        params.put("Limit", "1000");
        int offset = 0;
        while (true) {
            params.put("StartIndex", String.valueOf(offset));
            JsonNode response = get("/Items", params);
            JsonNode items = response.path("Items");
            JsonNode total = response.path("TotalRecordCount");
            if (!items.isArray() || !total.canConvertToInt()
                    || (items.isEmpty() && offset < total.intValue())) {
                throw new EmbyClientException("Emby 媒体容量分页结果不完整");
            }
            items.forEach(visit);
            offset += items.size();
            if (offset >= total.intValue()) return;
        }
    }

    private Long mediaBytes(JsonNode item) {
        JsonNode bytes = item.path("Size");
        return bytes.isIntegralNumber() && bytes.canConvertToLong() && bytes.longValue() > 0
                ? bytes.longValue() : null;
    }

    public EmbyMediaLibraryItem getTopLevelMediaItem(
            String libraryId,
            String itemType,
            String itemId
    ) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("ParentId", libraryId);
        params.put("Recursive", "true");
        params.put("IncludeItemTypes", itemType);
        params.put("Ids", itemId);
        params.put("Fields", "Path,DateCreated,ProductionYear,ImageTags");
        params.put("GroupItemsIntoCollections", "false");
        params.put("Limit", "1");
        EmbyMediaLibraryPage page = mediaLibraryPage(params);
        return page.items().stream()
                .filter(item -> itemId.equals(item.id()) && itemType.equals(item.type()))
                .findFirst()
                .orElse(null);
    }

    public List<EmbyRemoteSearchCandidate> searchRemoteMetadata(
            String itemId,
            String itemType,
            String title,
            Integer year
    ) {
        Map<String, Object> searchInfo = new LinkedHashMap<>();
        searchInfo.put("Name", title);
        searchInfo.put("MetadataLanguage", "zh-CN");
        searchInfo.put("ProviderIds", Map.of());
        searchInfo.put("IsAutomated", false);
        if (year != null) {
            searchInfo.put("Year", year);
        }
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("SearchInfo", searchInfo);
        request.put("ItemId", numericItemId(itemId));
        request.put("IncludeDisabledProviders", false);
        JsonNode root = postJson(
                "/Items/RemoteSearch/" + ("Movie".equals(itemType) ? "Movie" : "Series"),
                Map.of(),
                writeJson(request)
        );
        return remoteMetadataCandidates(root);
    }

    /** 官方 Movie 远程搜索只接受唯一的准确 provider 身份，不以标题相似度替代。 */
    public EmbyRemoteSearchCandidate findOrganizationMovieCandidate(
            String itemId, int expectedTmdbId, String title, Integer year
    ) {
        return organizationCandidate("Movie", itemId, expectedTmdbId, title, year);
    }

    public EmbyRemoteSearchCandidate findOrganizationSeriesCandidate(String itemId, int tmdbId, String title) {
        return organizationCandidate("Series", itemId, tmdbId, title, null);
    }

    private EmbyRemoteSearchCandidate organizationCandidate(String type, String itemId, int expectedTmdbId,
                                                            String title, Integer year) {
        if (!StringUtils.hasText(itemId) || itemId.contains(",") || expectedTmdbId <= 0 || !StringUtils.hasText(title)) {
            throw new EmbyClientException("Emby 候选查询身份无效");
        }
        Map<String, Object> searchInfo = new LinkedHashMap<>();
        searchInfo.put("Name", title);
        searchInfo.put("MetadataLanguage", "zh-CN");
        searchInfo.put("ProviderIds", Map.of("Tmdb", Integer.toString(expectedTmdbId)));
        searchInfo.put("IsAutomated", false);
        if (year != null) searchInfo.put("Year", year);
        JsonNode root = postJson("/Items/RemoteSearch/" + type, Map.of(), writeJson(Map.of(
                "SearchInfo", searchInfo, "ItemId", numericItemId(itemId), "IncludeDisabledProviders", false)));
        if (!root.isArray()) throw new EmbyClientException("EMBY_REPAIR_CANDIDATE_INVALID_RESPONSE");
        JsonNode exact = null;
        for (JsonNode candidate : root) {
            JsonNode providerIds = candidate.path("ProviderIds");
            if (!organizationProviderIdsConsistent(providerIds)) {
                throw new EmbyClientException("EMBY_REPAIR_CANDIDATE_PROVIDER_CONFLICT");
            }
            if (!Integer.toString(expectedTmdbId).equals(organizationTmdbId(providerIds))) continue;
            JsonNode productionYear = candidate.path("ProductionYear");
            if (year != null && (!productionYear.isIntegralNumber() || !productionYear.canConvertToInt()
                    || year != productionYear.intValue())) {
                throw new EmbyClientException("EMBY_REPAIR_CANDIDATE_YEAR_CONFLICT");
            }
            if (exact != null) throw new EmbyClientException("EMBY_REPAIR_CANDIDATE_AMBIGUOUS");
            if (!candidate.path("Name").isTextual() || candidate.path("Name").asText().isBlank()) {
                throw new EmbyClientException("EMBY_REPAIR_CANDIDATE_INVALID_RESPONSE");
            }
            exact = candidate;
        }
        if (exact == null) throw new EmbyClientException("EMBY_REPAIR_CANDIDATE_NOT_FOUND");
        return remoteMetadataCandidates(objectMapper.createArrayNode().add(exact)).get(0);
    }

    private List<EmbyRemoteSearchCandidate> remoteMetadataCandidates(JsonNode root) {
        if (!root.isArray()) {
            throw new EmbyClientException("Emby remote metadata search response is incomplete");
        }
        List<EmbyRemoteSearchCandidate> candidates = new ArrayList<>();
        for (JsonNode item : root) {
            Map<String, String> providerIds = stringMap(item.path("ProviderIds"));
            String provider = text(item, "SearchProviderName");
            String name = text(item, "Name");
            if (!StringUtils.hasText(name)) {
                continue;
            }
            candidates.add(new EmbyRemoteSearchCandidate(
                    candidateId(provider, new java.util.TreeMap<>(providerIds).toString(),
                            name, String.valueOf(integerOrNull(item, "ProductionYear"))),
                    name,
                    text(item, "OriginalTitle"),
                    integerOrNull(item, "ProductionYear"),
                    providerIds,
                    provider,
                    text(item, "Overview"),
                    text(item, "ImageUrl"),
                    item.deepCopy()
            ));
        }
        return candidates;
    }

    public void applyRemoteMetadata(
            String itemId,
            EmbyRemoteSearchCandidate candidate,
            boolean replaceAllImages
    ) {
        postJson(
                "/Items/RemoteSearch/Apply/" + encodePath(itemId),
                Map.of("ReplaceAllImages", String.valueOf(replaceAllImages)),
                candidate.raw().toString()
        );
    }

    public List<EmbyRemoteImageCandidate> listRemotePrimaryImages(String itemId) {
        JsonNode root = get("/Items/" + encodePath(itemId) + "/RemoteImages", Map.of(
                "Type", "Primary",
                "StartIndex", "0",
                "Limit", "40",
                "IncludeAllLanguages", "true"
        ));
        JsonNode images = root.path("Images");
        if (!images.isArray()) {
            throw new EmbyClientException("Emby remote image response is incomplete");
        }
        List<EmbyRemoteImageCandidate> candidates = new ArrayList<>();
        for (JsonNode image : images) {
            String provider = text(image, "ProviderName");
            String url = text(image, "Url");
            if (!StringUtils.hasText(provider) || !StringUtils.hasText(url)) {
                continue;
            }
            candidates.add(new EmbyRemoteImageCandidate(
                    candidateId(provider, url),
                    provider,
                    url,
                    text(image, "ThumbnailUrl"),
                    integerOrNull(image, "Width"),
                    integerOrNull(image, "Height"),
                    text(image, "Language")
            ));
        }
        return candidates;
    }

    public EmbyPrimaryImage getRemoteImage(String providerName, String imageUrl) {
        return sendPrimaryImage(HttpRequest.newBuilder(uri("/Items/RemoteSearch/Image", Map.of(
                                "ProviderName", providerName,
                                "ImageUrl", imageUrl
                        )))
                .timeout(Duration.ofSeconds(60))
                .header("X-Emby-Token", cleanConfigValue(properties.getApiKey()))
                .GET()
                .build());
    }

    public void downloadRemotePrimaryImage(String itemId, EmbyRemoteImageCandidate candidate) {
        postJson(
                "/Items/" + encodePath(itemId) + "/RemoteImages/Download",
                Map.of(
                        "Type", "Primary",
                        "ProviderName", candidate.providerName(),
                        "ImageUrl", candidate.url()
                ),
                "{}"
        );
    }

    public List<EmbyCollection> listCollections(String parentId) {
        return items(Map.of(
                "IncludeItemTypes", "BoxSet",
                "Recursive", "true",
                "Fields", "Path,ParentId",
                "ParentId", parentId,
                "Limit", "10000"
        )).stream()
                .map(item -> new EmbyCollection(item.id(), item.name()))
                .toList();
    }

    public List<EmbyItem> listCollectionVideoItems(String collectionId) {
        return items(Map.of(
                "ParentId", collectionId,
                "Recursive", "true",
                "IncludeItemTypes", "Movie,Video,Episode",
                "Limit", "10000"
        ));
    }

    public Set<String> listCollectionMemberIds(Collection<String> collectionIds) {
        if (collectionIds.isEmpty()) {
            return Set.of();
        }
        return items(Map.of(
                "CollectionIds", String.join(",", collectionIds),
                "IncludeItemTypes", "Movie,Video",
                "Recursive", "true",
                "Limit", "10000"
        )).stream().map(EmbyItem::id).collect(Collectors.toSet());
    }

    public List<EmbyItemState> listItemStates(Collection<String> itemIds) {
        List<String> distinctItemIds = itemIds.stream()
                .filter(StringUtils::hasText)
                .distinct()
                .toList();
        if (distinctItemIds.isEmpty()) {
            return List.of();
        }

        JsonNode root = get("/Items", Map.of(
                "Ids", String.join(",", distinctItemIds),
                "Fields", "Path,ImageTags,MediaSources,MediaStreams"
        ));
        JsonNode items = root.path("Items");
        if (!items.isArray()) {
            return List.of();
        }

        List<EmbyItemState> states = new ArrayList<>();
        for (JsonNode item : items) {
            JsonNode mediaStreams = item.path("MediaStreams");
            states.add(new EmbyItemState(
                    text(item, "Id", "id"),
                    text(item, "Name", "name"),
                    text(item, "Type", "type"),
                    text(item, "Path", "path"),
                    StringUtils.hasText(item.path("ImageTags").path("Primary").asText(null)),
                    mediaStreams.isArray() ? mediaStreams.size() : 0
            ));
        }
        return states;
    }

    public boolean hasPrimaryImage(String itemId) {
        return listItemStates(List.of(itemId)).stream()
                .anyMatch(EmbyItemState::hasPrimaryImage);
    }

    public void refreshItemImages(String itemId) {
        postJson("/Items/" + encodePath(itemId) + "/Refresh", Map.of(
                "Recursive", "false",
                "ImageRefreshMode", "FullRefresh",
                "MetadataRefreshMode", "FullRefresh",
                "ReplaceAllImages", "true",
                "ReplaceAllMetadata", "false"
        ), "{\"ReplaceThumbnailImages\":true}");
    }

    public void refreshCollectionImages(String collectionId) {
        post("/Items/" + encodePath(collectionId) + "/Refresh", Map.of(
                "Recursive", "false",
                "MetadataRefreshMode", "Default",
                "ImageRefreshMode", "FullRefresh",
                "ReplaceAllImages", "false",
                "ReplaceAllMetadata", "false"
        ));
    }

    /** Resolve the physical root inside one library; aggregate CollectionFolder refreshes do not discover new series. */
    public String requirePhysicalFolderId(String libraryId, String rootPath) {
        if (!StringUtils.hasText(libraryId) || libraryId.contains(",") || !StringUtils.hasText(rootPath)
                || !rootPath.startsWith("/") || !java.nio.file.Path.of(rootPath).normalize().toString().equals(rootPath))
            throw new EmbyClientException("Emby physical folder binding is invalid");
        Map<String, String> params = new LinkedHashMap<>(Map.of("ParentId", libraryId, "Recursive", "true",
                "IncludeItemTypes", "Folder", "Fields", "Path", "SortBy", "Id", "SortOrder", "Ascending", "Limit", "100"));
        Set<String> seenIds = new HashSet<>();
        String selected = null;
        Integer expectedTotal = null;
        int offset = 0;
        for (int page = 0; page < 20; page++) {
            params.put("StartIndex", Integer.toString(offset));
            JsonNode response = get("/Items", params);
            JsonNode total = response.path("TotalRecordCount");
            List<EmbyItem> folders = items(response);
            if (!total.isIntegralNumber() || !total.canConvertToInt() || total.intValue() < 0 || total.intValue() > 2000
                    || expectedTotal != null && expectedTotal != total.intValue() || folders.size() > 100
                    || (long) offset + folders.size() > total.intValue() || folders.isEmpty() && offset < total.intValue())
                throw new EmbyClientException("Emby physical folder pagination is incomplete or changed");
            expectedTotal = total.intValue();
            for (EmbyItem folder : folders) {
                if (!seenIds.add(folder.id()) || folder.id().contains(",") || folder.id().equals(libraryId)
                        || !"Folder".equals(folder.type()) || !StringUtils.hasText(folder.path()))
                    throw new EmbyClientException("Emby physical folder identity or path is invalid");
                if (rootPath.equals(folder.path())) {
                    if (selected != null) throw new EmbyClientException("Emby physical folder path is ambiguous");
                    selected = folder.id();
                }
            }
            offset += folders.size();
            if (offset == expectedTotal) {
                if (selected == null) throw new EmbyClientException("Emby exact physical folder is absent");
                return selected;
            }
        }
        throw new EmbyClientException("Emby physical folder pagination exceeds bounded capacity");
    }

    public void refreshLibrary(String libraryId) {
        postJson("/Items/" + encodePath(libraryId) + "/Refresh", Map.of(
                "Recursive", "true",
                "MetadataRefreshMode", "Default",
                "ImageRefreshMode", "Default",
                "ReplaceAllMetadata", "false",
                "ReplaceAllImages", "false"
        ), "{\"ReplaceThumbnailImages\":false}");
    }

    public void materializePrimaryImage(String itemId) {
        sendDiscarding("GET", "/Items/" + encodePath(itemId) + "/Images/Primary", Map.of());
    }

    public byte[] getPrimaryImage(String itemId) {
        return getPrimaryImageWithContentType(itemId).bytes();
    }

    public EmbyPrimaryImage getPrimaryImageWithContentType(String itemId) {
        return sendPrimaryImage(
                HttpRequest.newBuilder(uri(
                                "/Items/" + encodePath(itemId) + "/Images/Primary",
                                Map.of()
                        ))
                        .timeout(timeout())
                        .header("Accept", "image/*")
                        .header("X-Emby-Token", cleanConfigValue(properties.getApiKey()))
                        .GET()
                        .build()
        );
    }

    public void uploadPrimaryImage(String itemId, byte[] imageBytes) {
        if (imageBytes == null || imageBytes.length == 0) {
            throw new EmbyClientException("Emby Primary image is empty");
        }
        byte[] encodedImage = Base64.getEncoder().encode(imageBytes);
        sendBytes(
                HttpRequest.newBuilder(uri(
                                "/Items/" + encodePath(itemId) + "/Images/Primary",
                                Map.of()
                        ))
                        .timeout(timeout())
                        .header("Accept", "application/json")
                        .header("Content-Type", "image/jpeg")
                        .header("X-Emby-Token", cleanConfigValue(properties.getApiKey()))
                        .POST(HttpRequest.BodyPublishers.ofByteArray(encodedImage))
                        .build()
        );
    }

    public String createCollection(String name, List<String> itemIds, String parentId) {
        JsonNode root = post("/Collections", Map.of(
                "Name", name,
                "Ids", String.join(",", itemIds),
                "ParentId", parentId
        ));
        String id = text(root, "Id", "id");
        if (StringUtils.hasText(id)) {
            return id;
        }
        return listCollections(parentId).stream()
                .filter(collection -> name.equals(collection.name()))
                .map(EmbyCollection::id)
                .findFirst()
                .orElseThrow(() -> new EmbyClientException("Emby collection id missing after create"));
    }

    public void addItemsToCollection(String collectionId, List<String> itemIds) {
        if (itemIds.isEmpty()) {
            return;
        }
        post("/Collections/" + encodePath(collectionId) + "/Items", Map.of(
                "Ids", String.join(",", itemIds)
        ));
    }

    public void deleteCollection(String collectionId) {
        delete("/Items", Map.of("Ids", collectionId));
    }

    private List<EmbyItem> items(Map<String, String> params) {
        return items("/Items", params);
    }

    private List<EmbyItem> items(String path, Map<String, String> params) {
        return items(get(path, params));
    }

    private List<EmbyItem> items(JsonNode root) {
        JsonNode items = root.path("Items");
        if (!items.isArray()) {
            throw new EmbyClientException("Emby items response is incomplete");
        }

        List<EmbyItem> result = new ArrayList<>();
        Set<String> seenIds = new HashSet<>();
        for (JsonNode item : items) {
            String id = text(item, "Id", "id");
            if (!StringUtils.hasText(id) || !seenIds.add(id)) {
                throw new EmbyClientException("Emby items response contains an invalid item id");
            }
            result.add(new EmbyItem(
                    id,
                    text(item, "Name", "name"),
                    text(item, "Type", "type"),
                    text(item, "Path", "path"),
                    text(item, "DateCreated", "dateCreated"),
                    doubleOrNull(item, "CommunityRating", "communityRating"),
                    text(item, "SeriesId", "seriesId"),
                    text(item, "SeriesName", "seriesName"),
                    integerOrNull(item, "ParentIndexNumber", "parentIndexNumber")
            ));
        }
        return result;
    }

    private List<EmbyCatalogItem> catalogItems(Map<String, String> params) {
        JsonNode root = get("/Items", params);
        JsonNode items = root.path("Items");
        if (!items.isArray()) {
            return List.of();
        }

        List<EmbyCatalogItem> result = new ArrayList<>();
        for (JsonNode item : items) {
            result.add(new EmbyCatalogItem(
                    text(item, "Id", "id"),
                    text(item, "Name", "name"),
                    text(item, "Type", "type"),
                    text(item, "Path", "path"),
                    integerOrNull(item, "IndexNumber", "indexNumber")
            ));
        }
        return result;
    }

    private EmbyMediaLibraryPage mediaLibraryPage(Map<String, String> params) {
        JsonNode root = get("/Items", params);
        JsonNode items = root.path("Items");
        JsonNode totalRecordCount = root.path("TotalRecordCount");
        if (!items.isArray() || !totalRecordCount.canConvertToInt()) {
            throw new EmbyClientException("Emby media library response is incomplete");
        }

        List<EmbyMediaLibraryItem> result = new ArrayList<>();
        for (JsonNode item : items) {
            result.add(new EmbyMediaLibraryItem(
                    text(item, "Id", "id"),
                    text(item, "Name", "name"),
                    fileName(item),
                    text(item, "Type", "type"),
                    integerOrNull(item, "ProductionYear", "productionYear"),
                    text(item, "DateCreated", "dateCreated"),
                    item.path("ImageTags").path("Primary").asText(null),
                    mediaBytes(item)
            ));
        }
        return new EmbyMediaLibraryPage(result, totalRecordCount.asInt());
    }

    private String fileName(JsonNode item) {
        String path = text(item, "Path", "path");
        if (!StringUtils.hasText(path)) {
            return null;
        }
        int separator = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        return separator < 0 ? path : path.substring(separator + 1);
    }

    private List<EmbyDeletionItem> deletionItems(Map<String, String> params) {
        JsonNode root = get("/Items", params);
        JsonNode itemNodes = root.path("Items");
        if (!itemNodes.isArray()) {
            throw new EmbyClientException("Emby deletion item response is incomplete");
        }
        List<EmbyDeletionItem> result = new ArrayList<>();
        for (JsonNode item : itemNodes) {
            List<String> sourcePaths = new ArrayList<>();
            JsonNode mediaSources = item.path("MediaSources");
            if (mediaSources.isArray()) {
                for (JsonNode mediaSource : mediaSources) {
                    String sourcePath = text(mediaSource, "Path", "path");
                    if (StringUtils.hasText(sourcePath)) {
                        sourcePaths.add(sourcePath);
                    }
                }
            }
            result.add(new EmbyDeletionItem(
                    text(item, "Id", "id"),
                    text(item, "Name", "name"),
                    text(item, "Type", "type"),
                    text(item, "Path", "path"),
                    integerOrNull(item, "IndexNumber", "indexNumber"),
                    text(item, "DateCreated", "dateCreated"),
                    sourcePaths.stream().distinct().toList()
            ));
        }
        return result;
    }

    private JsonNode get(String path, Map<String, String> params) {
        return send("GET", path, params);
    }

    private JsonNode post(String path, Map<String, String> params) {
        return send("POST", path, params);
    }

    private JsonNode postJson(String path, Map<String, String> params, String body) {
        return send("POST_JSON", path, params, body);
    }

    private JsonNode delete(String path, Map<String, String> params) {
        return send("DELETE", path, params);
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            throw new EmbyClientException("Emby request body could not be serialized", exception);
        }
    }

    private JsonNode send(String method, String path, Map<String, String> params) {
        return send(method, path, params, null);
    }

    private JsonNode send(String method, String path, Map<String, String> params, String body) {
        validateConfiguration();
        URI uri = uri(path, params);
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(path.contains("/RemoteSearch/") || path.contains("/RemoteImages")
                        ? Duration.ofSeconds(60) : timeout())
                .header("Accept", "application/json")
                .header("X-Emby-Token", cleanConfigValue(properties.getApiKey()));
        HttpRequest request = switch (method) {
            case "POST_JSON" -> builder
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body == null ? "{}" : body))
                    .build();
            case "POST" -> builder.POST(HttpRequest.BodyPublishers.noBody()).build();
            case "DELETE" -> builder.DELETE().build();
            default -> builder.GET().build();
        };

        try {
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new EmbyClientException("Emby returned non-success status " + response.statusCode());
            }
            String responseBody = response.body();
            if (!StringUtils.hasText(responseBody)) {
                return objectMapper.createObjectNode();
            }
            return objectMapper.readTree(responseBody);
        } catch (JsonProcessingException exception) {
            throw new EmbyClientException("Emby response is not valid JSON", exception);
        } catch (HttpTimeoutException exception) {
            throw new EmbyClientException("Emby request timed out after " + timeoutHint(), exception);
        } catch (IOException exception) {
            throw new EmbyClientException("Emby request failed", exception);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new EmbyClientException("Emby request interrupted", exception);
        }
    }

    private void sendDiscarding(String method, String path, Map<String, String> params) {
        validateConfiguration();
        URI uri = uri(path, params);
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(timeout())
                .header("X-Emby-Token", cleanConfigValue(properties.getApiKey()));
        HttpRequest request = "GET".equals(method)
                ? builder.GET().build()
                : builder.method(method, HttpRequest.BodyPublishers.noBody()).build();
        try {
            HttpResponse<Void> response = httpClient.send(request, HttpResponse.BodyHandlers.discarding());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new EmbyClientException("Emby returned non-success status " + response.statusCode());
            }
        } catch (HttpTimeoutException exception) {
            throw new EmbyClientException("Emby request timed out after " + timeoutHint(), exception);
        } catch (IOException exception) {
            throw new EmbyClientException("Emby request failed", exception);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new EmbyClientException("Emby request interrupted", exception);
        }
    }

    private byte[] sendBytes(HttpRequest request) {
        validateConfiguration();
        try {
            HttpResponse<byte[]> response = httpClient.send(
                    request,
                    HttpResponse.BodyHandlers.ofByteArray()
            );
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new EmbyClientException("Emby returned non-success status " + response.statusCode());
            }
            return response.body();
        } catch (HttpTimeoutException exception) {
            throw new EmbyClientException("Emby request timed out after " + timeoutHint(), exception);
        } catch (IOException exception) {
            throw new EmbyClientException("Emby request failed", exception);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new EmbyClientException("Emby request interrupted", exception);
        }
    }

    private EmbyPrimaryImage sendPrimaryImage(HttpRequest request) {
        validateConfiguration();
        try {
            HttpResponse<byte[]> response = httpClient.send(
                    request,
                    HttpResponse.BodyHandlers.ofByteArray()
            );
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new EmbyClientException("Emby returned non-success status " + response.statusCode());
            }
            String contentType = response.headers()
                    .firstValue("Content-Type")
                    .orElse("application/octet-stream");
            return new EmbyPrimaryImage(response.body(), contentType);
        } catch (HttpTimeoutException exception) {
            throw new EmbyClientException("Emby request timed out after " + timeoutHint(), exception);
        } catch (IOException exception) {
            throw new EmbyClientException("Emby request failed", exception);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new EmbyClientException("Emby request interrupted", exception);
        }
    }

    private URI uri(String path, Map<String, String> params) {
        Map<String, String> queryParams = new LinkedHashMap<>(params);
        String query = queryParams.entrySet().stream()
                .map(entry -> encode(entry.getKey()) + "=" + encode(entry.getValue()))
                .reduce((left, right) -> left + "&" + right)
                .orElse("");
        String baseUrl = cleanConfigValue(properties.getBaseUrl()).replaceAll("/+$", "");
        return URI.create(baseUrl + path + (query.isEmpty() ? "" : "?" + query));
    }

    private void validateConfiguration() {
        if (!StringUtils.hasText(cleanConfigValue(properties.getBaseUrl()))
                || !StringUtils.hasText(cleanConfigValue(properties.getApiKey()))) {
            throw new EmbyClientException("Emby configuration is incomplete");
        }
    }

    private Duration timeout() {
        return properties.getTimeout() == null ? Duration.ofSeconds(10) : properties.getTimeout();
    }

    private String timeoutHint() {
        Duration duration = timeout();
        long millis = duration.toMillis();
        return millis % 1000 == 0 ? duration.toSeconds() + "s" : millis + "ms";
    }

    private String text(JsonNode node, String... fields) {
        for (String field : fields) {
            JsonNode value = node.path(field);
            if (!value.isMissingNode() && !value.isNull()) {
                return value.asText();
            }
        }
        return null;
    }

    private Integer integerOrNull(JsonNode node, String... fields) {
        for (String field : fields) {
            JsonNode value = node.path(field);
            if (!value.isMissingNode() && !value.isNull() && value.canConvertToInt()) {
                return value.asInt();
            }
        }
        return null;
    }

    private Double doubleOrNull(JsonNode node, String... fields) {
        for (String field : fields) {
            JsonNode value = node.path(field);
            if (!value.isMissingNode() && !value.isNull() && value.isNumber()) {
                return value.asDouble();
            }
        }
        return null;
    }

    private Map<String, String> stringMap(JsonNode node) {
        Map<String, String> values = new LinkedHashMap<>();
        if (node.isObject()) {
            node.fields().forEachRemaining(entry -> {
                if (!entry.getValue().isNull()) {
                    values.put(entry.getKey(), entry.getValue().asText());
                }
            });
        }
        return values;
    }

    private String candidateId(String... values) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String value : values) {
                digest.update((value == null ? "" : value).getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    private Object numericItemId(String itemId) {
        try {
            return Long.parseLong(itemId);
        } catch (NumberFormatException exception) {
            return itemId;
        }
    }

    private String encode(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
    }

    private String encodePath(String value) {
        return encode(value).replace("+", "%20");
    }

    private String cleanConfigValue(String value) {
        if (value == null) {
            return "";
        }
        String cleaned = value.trim();
        if (cleaned.length() >= 2
                && ((cleaned.startsWith("'") && cleaned.endsWith("'"))
                || (cleaned.startsWith("\"") && cleaned.endsWith("\"")))) {
            cleaned = cleaned.substring(1, cleaned.length() - 1).trim();
        }
        return cleaned;
    }
}
