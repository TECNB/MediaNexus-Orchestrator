package com.medianexus.orchestrator.integration.emby;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.medianexus.orchestrator.config.EmbyProperties;
import com.medianexus.orchestrator.config.JavMetadataProperties;
import com.medianexus.orchestrator.integration.javdb.JavdbMetadataSnapshot;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.MemoryCacheImageInputStream;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/** Writes only an already-ingested, exactly matched item; never asks a metadata provider to identify it. */
@Component
public class EmbyJavMetadataWriter {
    private static final int MAX_BYTES = 24 * 1024 * 1024;
    private final EmbyProperties emby;
    private final String imageBaseUrl;
    private final Duration timeout;
    private final ObjectMapper mapper;
    private final HttpClient client;

    @Autowired
    public EmbyJavMetadataWriter(EmbyProperties emby, JavMetadataProperties properties, ObjectMapper mapper) {
        this(emby, properties.getImageBaseUrl(), properties.getRequestTimeout(), mapper, properties.getBadgeBaseUrl());
    }

    EmbyJavMetadataWriter(EmbyProperties emby, String imageBaseUrl, Duration timeout, ObjectMapper mapper) {
        this(emby, imageBaseUrl, timeout, mapper, null);
    }

    EmbyJavMetadataWriter(EmbyProperties emby, String imageBaseUrl, Duration timeout, ObjectMapper mapper,
                          String badgeBaseUrl) {
        this.emby = emby;
        this.imageBaseUrl = imageBaseUrl.replaceAll("/+$", "");
        this.timeout = timeout;
        this.mapper = mapper;
        this.client = HttpClient.newBuilder().connectTimeout(timeout).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    public record Artwork(byte[] primary, byte[] thumb, byte[] backdrop) { }

    public Artwork prepareImages(JavdbMetadataSnapshot source, boolean chineseSubtitles) {
        return new Artwork(prepareImage("Primary", source, badge(chineseSubtitles, false)),
                prepareImage("Thumb", source, null), prepareImage("Backdrop", source, null));
    }

    public byte[] preparePrimary(JavdbMetadataSnapshot source, boolean chineseSubtitles, boolean cracked) {
        return prepareImage("Primary", source, badge(chineseSubtitles, cracked));
    }
    public byte[] prepareThumb(JavdbMetadataSnapshot source) { return prepareImage("Thumb", source, null); }
    public byte[] prepareBackdrop(JavdbMetadataSnapshot source) { return prepareImage("Backdrop", source, null); }

    static String badge(boolean subtitles, boolean cracked) {
        if (subtitles && cracked) return "uc.png";
        if (cracked) return "u.png";
        if (subtitles) return "zimu.png";
        return null;
    }


    private static final java.util.regex.Pattern CJK_CHAR = java.util.regex.Pattern.compile("[\\u3040-\\u30ff\\u3400-\\u4dbf\\u4e00-\\u9fff]");
    private static final java.util.regex.Pattern DATE_FOLDER_TITLE = java.util.regex.Pattern.compile("^\\d{1,2}\\.\\d{1,2}$");
    private static final java.util.regex.Pattern CODE_ONLY_TITLE = java.util.regex.Pattern.compile(
            "(?i)^(?:[a-z0-9.-]+\\.(?:com|net|org|tv|me|cc|xyz)@)?(?:fc2[-_ ]?ppv[-_ ]?\\d{5,8}|[a-z]{2,6}[-_ ]?\\d{2,5})(?:[-_ .]+(?:ltx|uc|u|c|ch|hd|fhd|4k|8k|restored|wm|gg5|uncensored|leaked|sub|vr))*$");

    public static boolean isPlaceholderTitle(String name, String strmPath, String code) {
        if (name == null || name.isBlank()) return true;
        String trimmed = name.trim();
        if (trimmed.contains("· 第")) return false;
        if (DATE_FOLDER_TITLE.matcher(trimmed).matches()) return true;
        if (trimmed.toLowerCase(java.util.Locale.ROOT).startsWith("adult-task-")) return true;
        if (strmPath != null && !strmPath.isBlank()) {
            try {
                java.nio.file.Path p = java.nio.file.Path.of(strmPath);
                java.nio.file.Path fn = p.getFileName();
                if (fn != null) {
                    String fileName = fn.toString();
                    String stem = fileName.endsWith(".strm") ? fileName.substring(0, fileName.length() - 5) : fileName;
                    if (trimmed.equalsIgnoreCase(stem) || trimmed.equalsIgnoreCase(fileName)) return true;
                }
                java.nio.file.Path parent = p.getParent();
                if (parent != null && parent.getFileName() != null
                        && trimmed.equalsIgnoreCase(parent.getFileName().toString())) return true;
            } catch (RuntimeException ignored) {
                // ignore malformed path
            }
        }
        if (!CJK_CHAR.matcher(trimmed).find()) {
            if (CODE_ONLY_TITLE.matcher(trimmed).matches()) return true;
            if (code != null && !code.isBlank() && trimmed.equalsIgnoreCase(code.trim())) return true;
        }
        return false;
    }

    private static String cleanTitle(JavdbMetadataSnapshot source) {
        String title = source.title() == null ? "" : source.title().trim();
        String code = source.code() == null ? "" : source.code().trim();
        if (!code.isEmpty() && !title.isEmpty()) {
            title = title.replaceFirst("(?i)^" + java.util.regex.Pattern.quote(code) + "[\\s\\-_:：]+", "").trim();
        }
        return title;
    }

    private static String canonicalName(JavdbMetadataSnapshot source) {
        String title = cleanTitle(source);
        return title.isEmpty() ? source.code() : source.code() + " " + title;
    }

    /** The automatic path fills gaps only. Never replace a poster or remove existing backdrops. */
    public synchronized boolean fillMissing(String id, String path, JavdbMetadataSnapshot source,
                                             boolean subtitles, boolean cracked, Artwork artwork) {
        ObjectNode item = checkedItem(id, path);
        String provider = item.path("ProviderIds").path("JavDB").asText("");
        if (!provider.isBlank() && !provider.equals(source.sourceId())) throw failure("JAVDB identity conflict");
        if (provider.isBlank() && item.path("LockData").asBoolean()) throw failure("Locked item");
        ObjectNode patch = item.deepCopy();
        boolean placeholderName = isPlaceholderTitle(item.path("Name").asText(""), path, source.code());
        String currentSort = item.path("SortName").asText("");
        boolean placeholderSort = !source.code().equalsIgnoreCase(currentSort)
                && isPlaceholderTitle(currentSort, path, source.code());
        if (provider.isBlank()) {
            if (!patch.path("ProviderIds").isObject()) patch.putObject("ProviderIds");
            ((ObjectNode) patch.path("ProviderIds")).put("JavDB", source.sourceId());
            ObjectNode defaults = metadata(item.deepCopy(), source, subtitles, cracked);
            if (placeholderName) {
                patch.set("Name", defaults.get("Name"));
                patch.set("SortName", defaults.get("SortName"));
                patch.set("ForcedSortName", defaults.get("ForcedSortName"));
            } else if (placeholderSort) {
                patch.set("SortName", defaults.get("SortName"));
                patch.set("ForcedSortName", defaults.get("ForcedSortName"));
            }
            for (String key : List.of("OriginalTitle", "People", "Genres", "GenreItems", "Studios",
                    "PremiereDate", "ProductionYear", "Tags", "TagItems")) {
                JsonNode original = item.path(key);
                if (original.isMissingNode() || original.isNull() || original.isEmpty() && original.isArray()
                        || original.isTextual() && original.asText().isBlank()) patch.set(key, defaults.get(key));
            }
            patch.put("LockData", true);
        } else if (placeholderName || placeholderSort) {
            ObjectNode defaults = metadata(item.deepCopy(), source, subtitles, cracked);
            if (placeholderName) {
                patch.set("Name", defaults.get("Name"));
                JsonNode originalTitle = item.path("OriginalTitle");
                if (originalTitle.isMissingNode() || originalTitle.isNull()
                        || originalTitle.isTextual() && originalTitle.asText().isBlank()) {
                    patch.set("OriginalTitle", defaults.get("OriginalTitle"));
                }
            }
            patch.set("SortName", defaults.get("SortName"));
            patch.set("ForcedSortName", defaults.get("ForcedSortName"));
            patch.put("LockData", true);
        }
        if (!item.hasNonNull("CommunityRating") && source.communityRating() != null)
            patch.put("CommunityRating", source.communityRating());
        boolean changed = !patch.equals(item);
        if (changed) {
            patch.remove(List.of("UserData", "TrailerUrl", "TrailerUrls"));
            embyRequest("POST", "/Items/" + encode(id), json(patch), "application/json");
            ObjectNode actual = checkedItem(id, path);
            if (!source.sourceId().equals(actual.path("ProviderIds").path("JavDB").asText())
                    || !patch.path("Name").asText("").equals(actual.path("Name").asText(""))
                    || (patch.hasNonNull("CommunityRating") && (!actual.hasNonNull("CommunityRating")
                    || Math.abs(actual.path("CommunityRating").asDouble() - patch.path("CommunityRating").asDouble()) > 0.001)))
                throw failure("Metadata readback mismatch");
        }
        if (artwork == null) return changed;
        JsonNode images = readJson(embyRequest("GET", "/Items/" + encode(id) + "/Images", null, null));
        if (!images.isArray()) throw failure("Invalid Emby image inventory");
        java.util.Set<String> present = new java.util.HashSet<>();
        images.forEach(image -> present.add(image.path("ImageType").asText()));
        for (String role : List.of("Primary", "Thumb", "Backdrop")) {
            if (present.contains(role)) continue;
            byte[] bytes = switch (role) {
                case "Primary" -> artwork.primary();
                case "Thumb" -> artwork.thumb();
                default -> artwork.backdrop();
            };
            validateImage(bytes);
            writeImage(id, path, role, bytes);
            verifyImage(id, role.equals("Backdrop") ? "Backdrop/0" : role, bytes);
            changed = true;
        }
        return changed;
    }

    public void writeMetadataAndVerify(String itemId, String expectedStrmPath, JavdbMetadataSnapshot source,
                                       boolean chineseSubtitles, boolean cracked) {
        ObjectNode expected = metadata(checkedItem(itemId, expectedStrmPath), source, chineseSubtitles, cracked);
        embyRequest("POST", "/Items/" + encode(itemId), json(expected), "application/json");
        verifyMetadata(expected, checkedItem(itemId, expectedStrmPath));
    }

    private byte[] prepareImage(String role, JavdbMetadataSnapshot source, String badge) {
        String url = imageBaseUrl + "/v1/images/" + role.toLowerCase(java.util.Locale.ROOT) + "/JavBus/" + encode(source.sourceId())
                + "?url=" + encode(source.coverUrl()) + "&pos=1"
                + (role.equals("Primary") ? "&ratio=" + (2.0 / 3.0) : "")
                + (role.equals("Primary") && "zimu.png".equals(badge) ? "&badge=" + encode(badge) : "");
        HttpResponse<byte[]> response = exchange(HttpRequest.newBuilder(uri(url)).GET().build());
        if (!response.headers().firstValue("Content-Type").orElse("").toLowerCase(java.util.Locale.ROOT)
                .startsWith("image/")) throw failure("Image content type rejected");
        return jpeg(response.body(), "u.png".equals(badge) || "uc.png".equals(badge) ? badge : null);
    }

    public void writeAndVerify(String itemId, String expectedStrmPath, JavdbMetadataSnapshot source,
                               boolean chineseSubtitles, boolean cracked, Artwork artwork) {
        // Validate all caller-supplied artwork before the first remote mutation.
        validateImage(artwork.primary());
        validateImage(artwork.thumb());
        validateImage(artwork.backdrop());
        ObjectNode expected = metadata(checkedItem(itemId, expectedStrmPath), source, chineseSubtitles, cracked);
        embyRequest("POST", "/Items/" + encode(itemId), json(expected), "application/json");
        writeImage(itemId, expectedStrmPath, "Primary", artwork.primary());
        writeImage(itemId, expectedStrmPath, "Thumb", artwork.thumb());
        JsonNode images = readJson(embyRequest("GET", "/Items/" + encode(itemId) + "/Images", null, null));
        if (!images.isArray()) throw failure("Invalid Emby image inventory");
        java.util.List<Integer> indices = new java.util.ArrayList<>();
        for (JsonNode image : images) {
            if ("Backdrop".equals(image.path("ImageType").asText())) {
                if (!image.path("ImageIndex").canConvertToInt() || image.path("ImageIndex").asInt() < 0)
                    throw failure("Invalid Emby backdrop index");
                indices.add(image.path("ImageIndex").asInt());
            }
        }
        indices.stream().distinct().sorted(java.util.Comparator.reverseOrder()).forEach(index -> {
            checkedItem(itemId, expectedStrmPath);
            embyRequest("DELETE", "/Items/" + encode(itemId) + "/Images/Backdrop/" + index, null, null);
        });
        writeImage(itemId, expectedStrmPath, "Backdrop", artwork.backdrop());
        verifyImage(itemId, "Primary", artwork.primary());
        verifyImage(itemId, "Thumb", artwork.thumb());
        verifyImage(itemId, "Backdrop/0", artwork.backdrop());
        JsonNode finalImages = readJson(embyRequest("GET", "/Items/" + encode(itemId) + "/Images", null, null));
        int backdrops = 0;
        if (!finalImages.isArray()) throw failure("Invalid Emby image inventory");
        for (JsonNode image : finalImages) {
            if ("Backdrop".equals(image.path("ImageType").asText())) backdrops++;
        }
        if (backdrops != 1) throw failure("Emby backdrop verification failed");
        verifyMetadata(expected, checkedItem(itemId, expectedStrmPath));
    }

    /** Recheck persisted claims without triggering providers or overwriting later user edits. */
    public void verify(String itemId, String expectedStrmPath, JavdbMetadataSnapshot source,
                       boolean chineseSubtitles, boolean cracked, Artwork artwork) {
        ObjectNode actual = checkedItem(itemId, expectedStrmPath);
        ObjectNode expected = metadata(actual.deepCopy(), source, chineseSubtitles, cracked);
        verifyMetadata(expected, actual);
        verifyImage(itemId, "Primary", artwork.primary());
        verifyImage(itemId, "Thumb", artwork.thumb());
        verifyImage(itemId, "Backdrop/0", artwork.backdrop());
    }

    private ObjectNode metadata(ObjectNode item, JavdbMetadataSnapshot source, boolean subtitles, boolean cracked) {
        item.remove(List.of("UserData", "TrailerUrl", "TrailerUrls"));
        String clean = cleanTitle(source);
        String name = canonicalName(source);
        item.put("Name", name).put("OriginalTitle", clean).put("SortName", source.code()).put("ForcedSortName", source.code());
        item.put("Overview", "").put("OfficialRating", "").putNull("CriticRating");
        item.set("ProviderIds", mapper.createObjectNode().put("JavDB", source.sourceId()));
        ArrayNode people = item.putArray("People");
        source.actors().forEach(actor -> people.addObject().put("Name", actor).put("Type", "Actor"));
        source.directors().forEach(director -> people.addObject().put("Name", director).put("Type", "Director"));
        item.set("Genres", mapper.valueToTree(source.genres()));
        ArrayNode genreItems = item.putArray("GenreItems");
        source.genres().forEach(genre -> genreItems.addObject().put("Name", genre));
        ArrayNode studios = item.putArray("Studios");
        source.studios().forEach(studio -> studios.addObject().put("Name", studio));
        ArrayNode tags = mapper.createArrayNode();
        JsonNode originalTags = item.has("TagItems") ? item.path("TagItems") : item.path("Tags");
        originalTags.forEach(tag -> {
            String tagName = tag.isObject() ? tag.path("Name").asText() : tag.asText();
            if (!List.of("中文字幕", "破解").contains(tagName)) tags.add(tagName);
        });
        if (subtitles) tags.add("中文字幕");
        if (cracked) tags.add("破解");
        item.set("Tags", tags);
        ArrayNode tagItems = item.putArray("TagItems");
        tags.forEach(tag -> tagItems.addObject().put("Name", tag.asText()));
        item.putArray("RemoteTrailers");
        item.putArray("Taglines");
        item.putArray("ProductionLocations");
        item.put("LocalTrailerCount", 0);
        item.putNull("PremiereDate").putNull("ProductionYear").putNull("CommunityRating");
        if (source.releaseDate() != null && !source.releaseDate().isBlank()) {
            java.time.LocalDate date = java.time.LocalDate.parse(source.releaseDate());
            item.put("PremiereDate", date + "T00:00:00.000Z").put("ProductionYear", date.getYear());
        }
        if (source.communityRating() != null) item.put("CommunityRating", source.communityRating());
        item.put("LockData", true);
        return item;
    }

    private void verifyMetadata(ObjectNode expected, ObjectNode actual) {
        for (String field : List.of("Name", "OriginalTitle", "ProviderIds", "Genres", "Overview", "LockData",
                "ProductionYear", "CommunityRating", "RemoteTrailers", "Taglines",
                "PremiereDate", "SortName", "ForcedSortName", "OfficialRating", "CriticRating", "ProductionLocations")) {
            JsonNode wanted = expected.path(field), received = actual.path(field);
            if (wanted.isNull() || wanted.isMissingNode() || (wanted.isTextual() && wanted.asText().isEmpty())
                    || (wanted.isArray() && wanted.isEmpty())) {
                if (received.isNull() || received.isMissingNode() || (received.isTextual() && received.asText().isEmpty())
                        || (received.isArray() && received.isEmpty())) continue;
            }
            if (wanted.isNumber() && received.isNumber() && Math.abs(wanted.asDouble() - received.asDouble()) < 0.001) continue;
            if (field.equals("PremiereDate") && received.isTextual() && wanted.isTextual()
                    && java.time.Instant.parse(wanted.asText()).equals(java.time.Instant.parse(received.asText()))) continue;
            if (!wanted.equals(received)) throw failure("Emby metadata verification failed: " + field);
        }
        for (String field : List.of("People", "Studios", "GenreItems", "TagItems")) {
            ArrayNode projected = mapper.createArrayNode();
            actual.path(field).forEach(entry -> {
                ObjectNode person = projected.addObject().put("Name", entry.path("Name").asText());
                if (field.equals("People")) person.put("Type", entry.path("Type").asText());
            });
            if (!expected.path(field).equals(projected)) throw failure("Emby metadata verification failed: " + field);
        }
        if (actual.hasNonNull("TrailerUrl") && !actual.path("TrailerUrl").asText().isEmpty())
            throw failure("Emby trailer identity verification failed");
    }

    private ObjectNode checkedItem(String id, String path) {
        JsonNode users = readJson(embyRequest("GET", "/Users/Query", null, null)).path("Items");
        String userId = null;
        for (JsonNode user : users) if (user.path("Policy").path("IsAdministrator").asBoolean()) {
            userId = user.path("Id").asText(); break;
        }
        if (userId == null) throw failure("Emby administrator unavailable");
        JsonNode loaded = readJson(embyRequest("GET", "/Users/" + encode(userId) + "/Items/" + encode(id), null, null));
        if (!(loaded instanceof ObjectNode item)
                || !id.equals(item.path("Id").asText()) || !path.equals(item.path("Path").asText()))
            throw failure("Emby exact item path verification failed");
        return item;
    }

    private void writeImage(String id, String path, String role, byte[] bytes) {
        checkedItem(id, path);
        embyRequest("POST", "/Items/" + encode(id) + "/Images/" + role,
                Base64.getEncoder().encode(bytes), "image/jpeg");
    }

    private void verifyImage(String id, String role, byte[] expected) {
        byte[] actual = embyRequest("GET", "/Items/" + encode(id) + "/Images/" + role, null, null);
        validateImage(actual);
        if (!MessageDigest.isEqual(sha256(expected), sha256(actual))) throw failure("Emby image verification failed");
    }

    private byte[] embyRequest(String method, String path, byte[] body, String contentType) {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri(emby.getBaseUrl().replaceAll("/+$", "") + path))
                .header("X-Emby-Token", emby.getApiKey());
        if (contentType != null) request.header("Content-Type", contentType);
        return exchange(request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofByteArray(body)).build()).body();
    }

    private HttpResponse<byte[]> exchange(HttpRequest request) {
        CompletableFuture<HttpResponse<byte[]>> response = client.sendAsync(request,
                ignored -> new BoundedBody());
        try {
            HttpResponse<byte[]> result = response.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (result.statusCode() < 200 || result.statusCode() >= 300)
                throw failure("Remote request rejected, status " + result.statusCode());
            return result;
        } catch (InterruptedException exception) {
            response.cancel(true);
            Thread.currentThread().interrupt();
            throw failure("Remote request interrupted");
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException exception) {
            response.cancel(true);
            // Transport exceptions may include signed image URLs or credentials; do not retain their causes.
            throw failure("Remote request failed or timed out");
        }
    }

    private JsonNode readJson(byte[] bytes) {
        try { return mapper.readTree(bytes); }
        catch (IOException exception) { throw failure("Invalid Emby JSON response"); }
    }

    private byte[] json(ObjectNode item) {
        try { return mapper.writeValueAsBytes(item); }
        catch (IOException exception) { throw failure("Metadata serialization failed"); }
    }

    private static URI uri(String url) {
        try { return URI.create(url); }
        catch (IllegalArgumentException exception) { throw failure("Invalid remote endpoint"); }
    }

    private static String encode(String text) { return URLEncoder.encode(text, StandardCharsets.UTF_8); }
    private static IllegalStateException failure(String message) { return new IllegalStateException(message); }

    private static byte[] sha256(byte[] bytes) {
        try { return MessageDigest.getInstance("SHA-256").digest(bytes); }
        catch (NoSuchAlgorithmException exception) { throw failure("SHA-256 unavailable"); }
    }

    private static void validateImage(byte[] bytes) { decode(bytes); }

    private static byte[] jpeg(byte[] bytes, String localBadge) {
        BufferedImage decoded = decode(bytes);
        BufferedImage rgb = new BufferedImage(decoded.getWidth(), decoded.getHeight(), BufferedImage.TYPE_INT_RGB);
        var graphics = rgb.createGraphics();
        try { graphics.setColor(Color.WHITE); graphics.fillRect(0, 0, rgb.getWidth(), rgb.getHeight());
            graphics.drawImage(decoded, 0, 0, null);
            if (localBadge != null) {
                BufferedImage badge = loadBadge(localBadge);
                int height = Math.max(1, rgb.getHeight() / 5);
                int width = Math.max(1, (int) Math.round((double) badge.getWidth() * height / badge.getHeight()));
                graphics.drawImage(badge, 0, 0, width, height, null);
            }
        }
        finally { graphics.dispose(); }
        try (ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            if (!ImageIO.write(rgb, "jpeg", output)) throw failure("JPEG encoder unavailable");
            byte[] jpeg = output.toByteArray();
            if (jpeg.length > MAX_BYTES) throw failure("Image byte limit exceeded");
            return jpeg;
        } catch (IOException exception) { throw failure("Image encoding failed"); }
    }

    private static BufferedImage loadBadge(String name) {
        try (var input = EmbyJavMetadataWriter.class.getResourceAsStream("/jav-badges/" + name)) {
            if (input == null) throw failure("Bundled JAV badge missing");
            return decode(input.readNBytes(MAX_BYTES + 1));
        } catch (IOException exception) { throw failure("Bundled JAV badge unreadable"); }
    }

    private static BufferedImage decode(byte[] bytes) {
        if (bytes == null || bytes.length == 0 || bytes.length > MAX_BYTES) throw failure("Invalid image byte size");
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) throw failure("Invalid image content");
            ImageReader reader = readers.next();
            try {
                reader.setInput(input, true, true);
                int width = reader.getWidth(0), height = reader.getHeight(0);
                if (width < 1 || height < 1 || width > 8192 || height > 8192 || (long) width * height > 24_000_000)
                    throw failure("Image dimension limit exceeded");
                BufferedImage decoded = reader.read(0);
                if (decoded == null) throw failure("Invalid image content");
                return decoded;
            } finally { reader.dispose(); }
        } catch (IOException exception) { throw failure("Image decoding failed"); }
    }

    private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> body = new CompletableFuture<>();
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private Flow.Subscription subscription;
        public java.util.concurrent.CompletionStage<byte[]> getBody() { return body; }
        public void onSubscribe(Flow.Subscription subscription) { this.subscription = subscription; subscription.request(1); }
        public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                if (buffer.remaining() > MAX_BYTES - bytes.size()) {
                    subscription.cancel(); body.completeExceptionally(failure("Response byte limit exceeded")); return;
                }
                byte[] chunk = new byte[buffer.remaining()];
                buffer.get(chunk); bytes.writeBytes(chunk);
            }
            subscription.request(1);
        }
        public void onError(Throwable error) { body.completeExceptionally(failure("Response read failed")); }
        public void onComplete() { body.complete(bytes.toByteArray()); }
    }
}
