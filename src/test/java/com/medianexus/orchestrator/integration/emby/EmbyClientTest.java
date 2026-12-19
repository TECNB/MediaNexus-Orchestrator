package com.medianexus.orchestrator.integration.emby;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.config.EmbyProperties;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.nio.charset.StandardCharsets;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class EmbyClientTest {

    private HttpServer server;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test void updatesOnlyUnchangedUnlockedTitle() throws Exception {
        var json = new ObjectMapper();
        var item = json.createObjectNode().put("Id","1").put("Type","Movie").put("Name","11-29")
                .put("Path","/a.strm").put("CommunityRating",9.9).put("LockData",false);
        item.putObject("UserData").put("Played",true);
        item.putArray("LockedFields").add("Name");
        var writes = new java.util.concurrent.CopyOnWriteArrayList<String>();
        server.createContext("/Users/u/Items/1", exchange -> {
            byte[] response = json.writeValueAsBytes(item);
            exchange.sendResponseHeaders(200,response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.createContext("/Items/1", exchange -> {
            writes.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(204,-1);
            exchange.close();
        });
        server.start();
        var props = new EmbyProperties();
        props.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        props.setApiKey("test");
        props.setTimeout(Duration.ofSeconds(2));
        var client = new EmbyClient(props,json);
        String title = "【原帖】完整标题【1V/1.2G】";
        client.fillPostTitle("1","u","/a.strm","11-29",title);
        item.putArray("LockedFields");
        item.put("Name","自选片名");
        client.fillPostTitle("1","u","/a.strm","11-29",title);
        assertThat(writes).isEmpty();
        item.put("Name","11-29");
        client.fillPostTitle("1","u","/a.strm","11-29",title);
        assertThat(writes).hasSize(1);
        var sent = json.readTree(writes.get(0));
        assertThat(sent.path("Name").asText()).isEqualTo(title);
        assertThat(sent.has("UserData")).isFalse();
        assertThat(sent.path("CommunityRating").asDouble()).isEqualTo(9.9);
    }

    @Test void sourceInventoryOnlyRequestsUserMetadata() {
        var paths = new java.util.concurrent.CopyOnWriteArrayList<String>();
        server.createContext("/", exchange -> {
            paths.add(exchange.getRequestURI().getPath());
            var response = "{\"Id\":\"item\",\"MediaSources\":[]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        var props = new EmbyProperties();
        props.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        props.setApiKey("test");
        props.setTimeout(Duration.ofSeconds(2));
        new EmbyClient(props, new ObjectMapper()).playbackSources("u", "item");
        assertThat(paths).containsExactly("/Users/u/Items/item");
    }

    @Test void verifiesActualScoreAfterAcceptedWriteAndPreservesExistingValues() {
        var writes = new java.util.concurrent.atomic.AtomicInteger();
        var item = new ObjectMapper().createObjectNode().put("Id","1").put("Path","/a.strm");
        server.createContext("/Users/u/Items/1", exchange -> {
            byte[] response = item.toString().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200,response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.createContext("/Items/1", exchange -> {
            writes.incrementAndGet();
            exchange.sendResponseHeaders(204,-1);
            exchange.close();
        });
        server.start();
        var properties = new EmbyProperties();
        properties.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        properties.setApiKey("test");
        properties.setTimeout(Duration.ofSeconds(2));
        var client = new EmbyClient(properties, new ObjectMapper());
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> client.fillRating("1","u","/a.strm",8.3))
                .isInstanceOf(EmbyClientException.class);
        assertThat(writes.get()).isEqualTo(2);
        item.put("CommunityRating",9.1);
        assertThat(client.fillRating("1","u","/a.strm",8.3)).isFalse();
        assertThat(writes.get()).isEqualTo(2);
    }

    @Test void subtitleAcceptanceWaitsForExactExternalPathLanguageAndReadableContent() {
        var mode = new AtomicReference<>("missing");
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        var mapper = new ObjectMapper();
        server.createContext("/Items", exchange -> {
            var stream = new java.util.HashMap<String, Object>();
            stream.put("Type", "Subtitle"); stream.put("Index", 3);
            stream.put("IsExternal", !mode.get().equals("internal"));
            stream.put("Language", mode.get().equals("language") ? "eng" : "chi");
            stream.put("Path", mode.get().equals("path") ? "/other/Video.zh-CN.srt" : "/media/Video.zh-CN.srt");
            var source = java.util.Map.of("Id", "source", "MediaStreams",
                    mode.get().equals("missing") ? List.of() : List.of(stream));
            var item = java.util.Map.of("Id", "item", "Path", "/media/Video.strm", "MediaSources", List.of(source));
            byte[] bytes = mapper.writeValueAsBytes(java.util.Map.of("Items", List.of(item)));
            exchange.sendResponseHeaders(200, bytes.length); exchange.getResponseBody().write(bytes); exchange.close();
        });
        server.createContext("/Videos/item/source/Subtitles/3/Stream.srt", exchange -> {
            reads.incrementAndGet();
            assertThat(exchange.getRequestHeaders().getFirst("X-Emby-Token")).isEqualTo("test");
            byte[] bytes = "1\n00:00:01,000 --> 00:00:02,000\nsubtitle\n".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(mode.get().equals("read-failed") ? 503 : 200, bytes.length);
            exchange.getResponseBody().write(bytes); exchange.close();
        });
        server.start();
        var properties = new EmbyProperties(); properties.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        properties.setApiKey("test"); properties.setTimeout(Duration.ofSeconds(2));
        var client = new EmbyClient(properties, mapper);
        for (String value : List.of("missing", "internal", "path", "language")) {
            mode.set(value);
            assertThat(client.externalSubtitleReadable("/media/Video.strm", Set.of("/media/Video.zh-CN.srt"), "zh-CN")).isFalse();
        }
        assertThat(reads.get()).isZero();
        mode.set("read-failed");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> client.externalSubtitleReadable(
                "/media/Video.strm", Set.of("/media/Video.zh-CN.srt"), "zh-CN")).isInstanceOf(EmbyClientException.class);
        mode.set("ready");
        assertThat(client.externalSubtitleReadable("/media/Video.strm", Set.of("/media/Video.zh-CN.srt"), "zh-CN")).isTrue();
        assertThat(client.externalSubtitleReadable("/wrong/Video.strm", Set.of("/media/Video.zh-CN.srt"), "zh-CN")).isFalse();
    }

    @Test void samePathOldContentDoesNotPassNewContentAcceptanceAndIndexedBackupMustMatch(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path temp) throws Exception {
        String fresh = "1\r\n00:00:01,000 --> 00:00:02,000\r\n新字幕\r\n";
        var content = new AtomicReference<>(fresh.replace("新字幕", "旧字幕").getBytes(StandardCharsets.UTF_8));
        var indexed = new AtomicReference<>(true);
        server.createContext("/Items", exchange -> {
            byte[] bytes = (indexed.get() ? """
                {"Items":[{"Id":"item","Path":"/media/Video.strm","MediaSources":[{"Id":"source","MediaStreams":[
                  {"Type":"Subtitle","IsExternal":true,"Index":3,"Language":"chi","Path":"/media/Video.zh-CN.srt"}]}]}]}
                """ : "{\"Items\":[]}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length); exchange.getResponseBody().write(bytes); exchange.close();
        });
        server.createContext("/Videos/item/source/Subtitles/3/Stream.srt", exchange -> {
            byte[] bytes = content.get();
            exchange.sendResponseHeaders(200, bytes.length); exchange.getResponseBody().write(bytes); exchange.close();
        });
        server.start();
        var client = new EmbyClient(properties(), new ObjectMapper());
        var paths = Set.of("/media/Video.zh-CN.srt");
        var expected = SubtitleContent.fromBytes("Video.srt", fresh.getBytes(StandardCharsets.UTF_16));
        assertThat(client.externalSubtitleReadable("/media/Video.strm", paths, "zh-CN")).isTrue();
        assertThat(client.externalSubtitleContentMatches("/media/Video.strm", paths, "zh-CN", expected)).isFalse();
        java.nio.file.Path backup = temp.resolve("Video.srt"); java.nio.file.Files.write(backup, fresh.getBytes(StandardCharsets.UTF_16));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> client.verifyExistingSubtitleContent("/media/Video.strm", paths, "zh-CN", backup))
                .hasMessageContaining("正文或时间轴");
        content.set(fresh.replace("\r\n", "\n").getBytes(StandardCharsets.UTF_8));
        assertThat(client.externalSubtitleContentMatches("/media/Video.strm", paths, "zh-CN", expected)).isTrue();
        client.verifyExistingSubtitleContent("/media/Video.strm", paths, "zh-CN", backup);
        content.set(fresh.replace("00:00:02,000", "00:00:03,000").getBytes(StandardCharsets.UTF_8));
        assertThat(client.externalSubtitleContentMatches("/media/Video.strm", paths, "zh-CN", expected)).isFalse();
        indexed.set(false);
        client.verifyExistingSubtitleContent("/media/Video.strm", paths, "zh-CN", temp.resolve("not-needed.srt"));
    }

    @Test void subtitleReadRejectsOversizedResponseBeforeDownloadingContent() {
        server.createContext("/Items", exchange -> {
            byte[] bytes = """
                {"Items":[{"Id":"item","Path":"/media/Video.strm","MediaSources":[{"Id":"source","MediaStreams":[
                  {"Type":"Subtitle","IsExternal":true,"Index":3,"Language":"chi","Path":"/media/Video.zh-CN.srt"}]}]}]}
                """.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length); exchange.getResponseBody().write(bytes); exchange.close();
        });
        server.createContext("/Videos/item/source/Subtitles/3/Stream.srt", exchange -> {
            exchange.sendResponseHeaders(200, SubtitleContent.MAX_BYTES + 1L); exchange.close();
        });
        server.start();
        var client = new EmbyClient(properties(), new ObjectMapper());
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> client.externalSubtitleReadable("/media/Video.strm",
                Set.of("/media/Video.zh-CN.srt"), "zh-CN")).hasMessageContaining("64 MiB");
    }

    @Test void subtitleBodyStallAfterHeadersExpiresAndReleasesCaller() throws Exception {
        var headersSent = new java.util.concurrent.CountDownLatch(1);
        var releaseBody = new java.util.concurrent.CountDownLatch(1);
        server.createContext("/Items", exchange -> {
            byte[] bytes = """
                {"Items":[{"Id":"item","Path":"/media/Video.strm","MediaSources":[{"Id":"source","MediaStreams":[
                  {"Type":"Subtitle","IsExternal":true,"Index":3,"Language":"chi","Path":"/media/Video.zh-CN.srt"}]}]}]}
                """.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length); exchange.getResponseBody().write(bytes); exchange.close();
        });
        server.createContext("/Videos/item/source/Subtitles/3/Stream.srt", exchange -> {
            exchange.sendResponseHeaders(200, 100);
            exchange.getResponseBody().write('1'); exchange.getResponseBody().flush();
            headersSent.countDown();
            try { releaseBody.await(20, java.util.concurrent.TimeUnit.SECONDS); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            finally { exchange.close(); }
        });
        server.start();
        var client = new EmbyClient(properties(), new ObjectMapper());
        var caller = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var started = System.nanoTime();
            var result = caller.submit(() -> org.assertj.core.api.Assertions.catchThrowable(() ->
                    client.externalSubtitleReadable("/media/Video.strm", Set.of("/media/Video.zh-CN.srt"), "zh-CN")));
            assertThat(headersSent.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            Throwable failure = result.get(12, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(failure).isInstanceOf(EmbyClientException.class).hasMessageContaining("待确认");
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isBetween(Duration.ofSeconds(9), Duration.ofSeconds(12));
        } finally {
            releaseBody.countDown();
            caller.shutdownNow();
            assertThat(caller.awaitTermination(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test void subtitleChunkedBodyCannotExceed64MiBEvenWithoutContentLength() {
        server.createContext("/Items", exchange -> {
            byte[] bytes = """
                {"Items":[{"Id":"item","Path":"/media/Video.strm","MediaSources":[{"Id":"source","MediaStreams":[
                  {"Type":"Subtitle","IsExternal":true,"Index":3,"Language":"chi","Path":"/media/Video.zh-CN.srt"}]}]}]}
                """.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length); exchange.getResponseBody().write(bytes); exchange.close();
        });
        server.createContext("/Videos/item/source/Subtitles/3/Stream.srt", exchange -> {
            exchange.sendResponseHeaders(200, 0);
            try {
                byte[] block = new byte[65536];
                for (int i = 0; i <= SubtitleContent.MAX_BYTES / block.length; i++) exchange.getResponseBody().write(block);
            } catch (IOException cancelled) { /* Client cancels at the size boundary. */ }
            finally { exchange.close(); }
        });
        server.start();
        var client = new EmbyClient(properties(), new ObjectMapper());
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> client.externalSubtitleReadable("/media/Video.strm",
                Set.of("/media/Video.zh-CN.srt"), "zh-CN")).hasMessageContaining("64 MiB");
    }

    @Test void organizationIdentityUsesItemsIdsContractAndRejectsWrongProvider() {
        AtomicReference<String> provider = new AtomicReference<>("1171145");
        server.createContext("/Items", exchange -> {
            if (!exchange.getRequestURI().getPath().equals("/Items")) { exchange.sendResponseHeaders(404, -1); exchange.close(); return; }
            String ids = Arrays.stream(exchange.getRequestURI().getRawQuery().split("&"))
                    .filter(p -> p.startsWith("Ids=")).findFirst().orElse("").substring(4);
            String body = ids.equals("season")
                    ? "{\"Items\":[{\"Id\":\"season\",\"Type\":\"Season\",\"IndexNumber\":1,\"ParentId\":\"series\"}]}"
                    : "{\"Items\":[{\"Id\":\"" + ids + "\",\"Type\":\"" + (ids.equals("series") ? "Series" : "Movie") + "\",\"ProviderIds\":{\"Tmdb\":\"" + provider.get() + "\"}}]}";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8); exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes); exchange.close();
        });
        server.start();
        var properties = new EmbyProperties(); properties.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        properties.setApiKey("test"); properties.setTimeout(Duration.ofSeconds(2));
        var client = new EmbyClient(properties, new ObjectMapper());
        client.requireOrganizationIdentity("movie", 1171145, null);
        client.requireOrganizationIdentity("season", 1171145, 1);
        provider.set("");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> client.requireOrganizationIdentity("season", 1171145, 1))
                .hasMessage("剧集身份尚未写入");
        provider.set("999");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> client.requireOrganizationIdentity("season", 1171145, 1))
                .hasMessageContaining("身份冲突");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> client.requireOrganizationIdentity("season", 1171145, 2))
                .hasMessage("季度身份冲突");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> client.requireOrganizationIdentity("movie", 1171145, null))
                .isInstanceOf(EmbyClientException.class);
    }

    @Test void seriesRepairRejectsExtraSeasonAndLockedOrUnrelatedEpisodes() {
        String series = """
                {"TotalRecordCount":1,"Items":[{"Type":"Series","Id":"7","Path":"/TV/Show","ParentId":"3",
                "ProviderIds":{"Tmdb":"99"},"LockData":false,"LockedFields":[],"Etag":"v1"}]}""";
        String tree = """
                {"TotalRecordCount":2,"Items":[{"Type":"Season","Id":"8","ParentId":"7","IndexNumber":1,
                "Path":"/TV/Show/S1","LockData":false,"LockedFields":[],"Etag":"v2"},
                {"Type":"Episode","Id":"9","ParentId":"8","IndexNumber":1,"ParentIndexNumber":1,
                "Path":"/TV/Show/S1/1.strm","MediaSources":[{"Path":"/media/1.mkv"}],
                "LockData":false,"LockedFields":[],"Etag":"v3"}]}""";
        var children = new AtomicReference<>(tree);
        server.createContext("/Items", exchange -> {
            String query = exchange.getRequestURI().getQuery();
            String response = query.contains("Ids=3")
                    ? "{\"Items\":[{\"Id\":\"3\",\"Type\":\"Folder\",\"Path\":\"/TV\"}]}"
                    : query.contains("ParentId=1") ? series : children.get();
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        var client = new EmbyClient(properties(), new ObjectMapper());
        var paths = java.util.Map.of("/TV/Show/S1/1.strm", 1);
        assertThat(client.organizationSeriesIdentity("1", "/TV/Show/S1", 1, paths).id()).isEqualTo("7");
        for (String invalid : List.of(tree.replace("Count\":2", "Count\":3"), tree.replace("false", "true"),
                tree.replace("1.strm", "2.strm"), tree.replace("Number\":1", "Number\":2"))) {
            children.set(invalid);
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> client.organizationSeriesIdentity("1", "/TV/Show/S1", 1, paths))
                    .isInstanceOf(EmbyClientException.class);
        }
    }

    @Test void physicalFolderResolutionUsesScopedCompletePaginationAndExactPath() {
        var queries = new java.util.ArrayList<Set<String>>();
        var mapper = new ObjectMapper();
        server.createContext("/Items", exchange -> {
            String query = exchange.getRequestURI().getRawQuery();
            queries.add(queryParameters(query));
            boolean first = queryParameters(query).contains("StartIndex=0");
            var items = mapper.createArrayNode();
            items.addObject().put("Id", first ? "old-folder" : "physical-folder").put("Type", "Folder")
                    .put("Path", first ? "/strm/Anime" : "/strm/accounts/B/ANIME");
            byte[] bytes = mapper.writeValueAsBytes(mapper.createObjectNode().put("TotalRecordCount", 2).set("Items", items));
            exchange.sendResponseHeaders(200, bytes.length); exchange.getResponseBody().write(bytes); exchange.close();
        });
        server.start();
        var properties = new EmbyProperties(); properties.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        properties.setApiKey("test"); properties.setTimeout(Duration.ofSeconds(2));
        var client = new EmbyClient(properties, mapper);
        assertThat(client.requirePhysicalFolderId("library", "/strm/accounts/B/ANIME")).isEqualTo("physical-folder");
        assertThat(queries).hasSize(2);
        for (var query : queries) assertThat(query).contains("ParentId=library", "Recursive=true", "IncludeItemTypes=Folder", "Fields=Path", "Limit=100");
        assertThat(queries.get(1)).contains("StartIndex=1");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"wrong-path", "duplicate-path", "wrong-type", "blank-id", "overflow", "incomplete"})
    void physicalFolderResolutionRejectsUnprovenExactRoot(String mode) {
        var mapper = new ObjectMapper();
        server.createContext("/Items", exchange -> {
            var items = mapper.createArrayNode();
            items.addObject().put("Id", mode.equals("blank-id") ? "" : "physical")
                    .put("Type", mode.equals("wrong-type") ? "CollectionFolder" : "Folder")
                    .put("Path", mode.equals("wrong-path") ? "/strm/accounts/B/ANIME-other" : "/strm/accounts/B/ANIME");
            if (mode.equals("duplicate-path")) items.addObject().put("Id", "other").put("Type", "Folder").put("Path", "/strm/accounts/B/ANIME");
            var response = mapper.createObjectNode().put("TotalRecordCount", mode.equals("overflow") ? 2001 : items.size());
            response.set("Items", items);
            if (mode.equals("incomplete")) response.remove("TotalRecordCount");
            byte[] bytes = mapper.writeValueAsBytes(response);
            exchange.sendResponseHeaders(200, bytes.length); exchange.getResponseBody().write(bytes); exchange.close();
        });
        server.start();
        var properties = new EmbyProperties(); properties.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        properties.setApiKey("test"); properties.setTimeout(Duration.ofSeconds(2));
        var client = new EmbyClient(properties, mapper);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> client.requirePhysicalFolderId("library", "/strm/accounts/B/ANIME"))
                .isInstanceOf(EmbyClientException.class);
    }


    @Test
    void refreshesOnlyTheSelectedLibraryRecursively() {
        AtomicReference<String> method = new AtomicReference<>();
        AtomicReference<String> query = new AtomicReference<>();
        AtomicReference<String> token = new AtomicReference<>();
        server.createContext("/Items/library-id/Refresh", exchange -> {
            method.set(exchange.getRequestMethod());
            query.set(exchange.getRequestURI().getRawQuery());
            token.set(exchange.getRequestHeaders().getFirst("X-Emby-Token"));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();

        EmbyProperties properties = new EmbyProperties();
        properties.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        properties.setApiKey("emby-token");
        properties.setTimeout(Duration.ofSeconds(2));
        EmbyClient client = new EmbyClient(properties, new ObjectMapper());

        client.refreshLibrary("library-id");

        assertThat(method.get()).isEqualTo("POST");
        assertThat(token.get()).isEqualTo("emby-token");
        assertThat(queryParameters(query.get())).containsExactlyInAnyOrder(
                "Recursive=true",
                "MetadataRefreshMode=Default",
                "ImageRefreshMode=Default",
                "ReplaceAllMetadata=false",
                "ReplaceAllImages=false"
        );
    }

    @Test
    void notifiesEmbyOfExactDeletedPaths() {
        AtomicReference<String> method = new AtomicReference<>();
        AtomicReference<String> requestBody = new AtomicReference<>();
        server.createContext("/Library/Media/Updated", exchange -> {
            method.set(exchange.getRequestMethod());
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.start();

        EmbyProperties properties = new EmbyProperties();
        properties.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        properties.setApiKey("emby-token");
        properties.setTimeout(Duration.ofSeconds(2));
        EmbyClient client = new EmbyClient(properties, new ObjectMapper());

        client.notifyMediaDeleted(List.of("/srv/media/STRM/TV/Series/Season 1/Episode.strm"));

        assertThat(method.get()).isEqualTo("POST");
        assertThat(requestBody.get()).contains(
                "\"Path\":\"/srv/media/STRM/TV/Series/Season 1/Episode.strm\"",
                "\"UpdateType\":\"Deleted\""
        );
    }

    @Test
    void scopesCollectionCreationToTheSelectedLibrary() {
        AtomicReference<String> method = new AtomicReference<>();
        AtomicReference<String> query = new AtomicReference<>();
        server.createContext("/Collections", exchange -> {
            method.set(exchange.getRequestMethod());
            query.set(exchange.getRequestURI().getRawQuery());
            byte[] body = "{\"Id\":\"collection-id\"}".getBytes();
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();

        EmbyProperties properties = new EmbyProperties();
        properties.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        properties.setApiKey("emby-token");
        properties.setTimeout(Duration.ofSeconds(2));
        EmbyClient client = new EmbyClient(properties, new ObjectMapper());

        String collectionId = client.createCollection(
                "Private",
                List.of("item-a", "item-b"),
                "adult-library"
        );

        assertThat(collectionId).isEqualTo("collection-id");
        assertThat(method.get()).isEqualTo("POST");
        assertThat(queryParameters(query.get())).containsExactlyInAnyOrder(
                "Name=Private",
                "Ids=item-a%2Citem-b",
                "ParentId=adult-library"
        );
    }

    @Test
    void scopesCollectionListingToTheSelectedLibrary() {
        AtomicReference<String> query = new AtomicReference<>();
        server.createContext("/Items", exchange -> {
            query.set(exchange.getRequestURI().getRawQuery());
            byte[] body = """
                    {"Items":[{"Id":"collection-id","Name":"Private","Type":"BoxSet"}]}
                    """.getBytes();
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();

        EmbyProperties properties = new EmbyProperties();
        properties.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        properties.setApiKey("emby-token");
        properties.setTimeout(Duration.ofSeconds(2));
        EmbyClient client = new EmbyClient(properties, new ObjectMapper());

        List<EmbyCollection> collections = client.listCollections("adult-library");

        assertThat(collections).containsExactly(new EmbyCollection("collection-id", "Private"));
        assertThat(queryParameters(query.get())).contains(
                "IncludeItemTypes=BoxSet",
                "ParentId=adult-library"
        );
    }

    @Test
    void downloadsAndUploadsPrimaryImageThroughTheEmbyImageApi() throws IOException {
        byte[] sourceImage = new byte[]{1, 2, 3, 4};
        byte[] uploadedImage = new byte[]{5, 6, 7, 8};
        AtomicReference<String> uploadMethod = new AtomicReference<>();
        AtomicReference<String> uploadContentType = new AtomicReference<>();
        AtomicReference<String> uploadToken = new AtomicReference<>();
        AtomicReference<byte[]> uploadBody = new AtomicReference<>();
        server.createContext("/Items/item-id/Images/Primary", exchange -> {
            if ("GET".equals(exchange.getRequestMethod())) {
                exchange.getResponseHeaders().set("Content-Type", "image/png");
                exchange.sendResponseHeaders(200, sourceImage.length);
                exchange.getResponseBody().write(sourceImage);
            } else {
                uploadMethod.set(exchange.getRequestMethod());
                uploadContentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
                uploadToken.set(exchange.getRequestHeaders().getFirst("X-Emby-Token"));
                uploadBody.set(exchange.getRequestBody().readAllBytes());
                exchange.sendResponseHeaders(204, -1);
            }
            exchange.close();
        });
        server.start();

        EmbyProperties properties = new EmbyProperties();
        properties.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        properties.setApiKey("emby-token");
        properties.setTimeout(Duration.ofSeconds(2));
        EmbyClient client = new EmbyClient(properties, new ObjectMapper());

        EmbyPrimaryImage image = client.getPrimaryImageWithContentType("item-id");
        assertThat(image.bytes()).containsExactly(sourceImage);
        assertThat(image.contentType()).isEqualTo("image/png");
        client.uploadPrimaryImage("item-id", uploadedImage);

        assertThat(uploadMethod.get()).isEqualTo("POST");
        assertThat(uploadContentType.get()).isEqualTo("image/jpeg");
        assertThat(uploadToken.get()).isEqualTo("emby-token");
        assertThat(uploadBody.get()).containsExactly(Base64.getEncoder().encode(uploadedImage));
    }

    @Test
    void listsMediaLibraryItemsWithSearchPagingAndDateCreatedOrder() {
        AtomicReference<String> query = new AtomicReference<>();
        server.createContext("/Items", exchange -> {
            query.set(exchange.getRequestURI().getRawQuery());
            byte[] body = """
                    {
                      "Items": [{
                        "Id": "movie-1",
                        "Name": "Movie title",
                        "Path": "/srv/media/STRM/Movies/original-file-name.strm",
                        "Type": "Movie",
                        "Size": 4123000000,
                        "ProductionYear": 2026,
                        "DateCreated": "2026-07-20T12:34:56.0000000Z",
                        "ImageTags": {"Primary": "tag"}
                      }],
                      "TotalRecordCount": 25
                    }
                    """.getBytes();
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();

        EmbyClient client = new EmbyClient(properties(), new ObjectMapper());

        EmbyMediaLibraryPage page = client.listTopLevelMediaItems(
                "movies-id",
                "Movie",
                24,
                24,
                " Movie title "
        );

        assertThat(page.totalRecordCount()).isEqualTo(25);
        assertThat(page.items()).containsExactly(new EmbyMediaLibraryItem(
                "movie-1",
                "Movie title",
                "original-file-name.strm",
                "Movie",
                2026,
                "2026-07-20T12:34:56.0000000Z",
                "tag",
                4_123_000_000L
        ));
        assertThat(queryParameters(query.get())).contains(
                "ParentId=movies-id",
                "Recursive=true",
                "IncludeItemTypes=Movie",
                "Fields=Path%2CDateCreated%2CProductionYear%2CImageTags%2CSize",
                "GroupItemsIntoCollections=false",
                "SortBy=DateCreated",
                "SortOrder=Descending",
                "StartIndex=24",
                "Limit=24",
                "SearchTerm=Movie+title"
        );
    }

    @Test
    void sumsEpisodeSizesBySeriesAcrossPagesAndMarksMissingSizes() {
        server.createContext("/Items", exchange -> {
            Set<String> query = queryParameters(exchange.getRequestURI().getRawQuery());
            assertThat(query).contains("Fields=Size", "ParentId=tv", "IncludeItemTypes=Episode");
            String items = query.contains("StartIndex=0")
                    ? """
                      [{"SeriesId":"complete","Size":4000000000},
                       {"SeriesId":"partial","Size":2000000000}]
                      """
                    : """
                      [{"SeriesId":"complete","Size":3000000000},
                       {"SeriesId":"partial","Size":0},
                       {"SeriesId":"unknown"}]
                      """;
            byte[] response = ("{\"Items\":" + items + ",\"TotalRecordCount\":5}").getBytes();
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();

        var sizes = new EmbyClient(properties(), new ObjectMapper()).listSeriesStorageSizes("tv");

        assertThat(sizes.get("complete")).isEqualTo(new EmbyMediaSize(7_000_000_000L, false));
        assertThat(sizes.get("partial")).isEqualTo(new EmbyMediaSize(2_000_000_000L, true));
        assertThat(sizes.get("unknown")).isEqualTo(EmbyMediaSize.UNKNOWN);
    }

    @Test
    void rejectsIncompleteMediaLibraryResponseInsteadOfTreatingItAsEmpty() {
        server.createContext("/Items", exchange -> {
            byte[] body = "{}".getBytes();
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();

        EmbyClient client = new EmbyClient(properties(), new ObjectMapper());

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> client.listTopLevelMediaItems(
                        "movies-id",
                        "Movie",
                        0,
                        24,
                        null
                ))
                .isInstanceOf(EmbyClientException.class)
                .hasMessage("Emby media library response is incomplete");
    }

    @Test
    void searchesAndAppliesRemoteMetadataCandidate() throws Exception {
        AtomicReference<String> searchBody = new AtomicReference<>();
        AtomicReference<String> applyBody = new AtomicReference<>();
        AtomicReference<String> applyQuery = new AtomicReference<>();
        server.createContext("/Items/RemoteSearch/Series", exchange -> {
            searchBody.set(new String(exchange.getRequestBody().readAllBytes()));
            byte[] body = """
                    [{"Name":"强风吹拂","ProductionYear":2018,
                      "ProviderIds":{"Tvdb":"352853","Tmdb":"82766"},
                      "SearchProviderName":"TheTVDB","ImageUrl":"https://images/poster.jpg"}]
                    """.getBytes();
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/Items/RemoteSearch/Apply/item-1", exchange -> {
            applyQuery.set(exchange.getRequestURI().getRawQuery());
            applyBody.set(new String(exchange.getRequestBody().readAllBytes()));
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.start();
        EmbyClient client = new EmbyClient(properties(), new ObjectMapper());

        List<EmbyRemoteSearchCandidate> candidates = client.searchRemoteMetadata(
                "item-1", "Series", "强风吹拂", 2018
        );
        client.applyRemoteMetadata("item-1", candidates.get(0), true);

        ObjectMapper mapper = new ObjectMapper();
        assertThat(mapper.readTree(searchBody.get()).path("SearchInfo").path("Year").asInt())
                .isEqualTo(2018);
        assertThat(candidates).singleElement().satisfies(candidate -> {
            assertThat(candidate.providerIds()).containsEntry("Tvdb", "352853");
            assertThat(candidate.candidateId()).hasSize(64);
        });
        assertThat(applyQuery.get()).isEqualTo("ReplaceAllImages=true");
        assertThat(mapper.readTree(applyBody.get()).path("ProviderIds").path("Tmdb").asText())
                .isEqualTo("82766");
    }

    @Test
    void listsAndDownloadsOnlySelectedRemotePrimaryImage() throws Exception {
        AtomicReference<String> downloadQuery = new AtomicReference<>();
        AtomicReference<String> previewToken = new AtomicReference<>();
        server.createContext("/Items/item-1/RemoteImages", exchange -> {
            if ("GET".equals(exchange.getRequestMethod())) {
                byte[] body = """
                        {"Images":[{"ProviderName":"TheTVDB","Url":"https://images/poster.jpg",
                          "ThumbnailUrl":"https://images/thumb.jpg","Width":680,"Height":1000,
                          "Language":"zh","Type":"Primary"}],"TotalRecordCount":1}
                        """.getBytes();
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } else {
                downloadQuery.set(exchange.getRequestURI().getRawQuery());
                exchange.sendResponseHeaders(204, -1);
            }
            exchange.close();
        });
        server.createContext("/Items/item-1/RemoteImages/Download", exchange -> {
            downloadQuery.set(exchange.getRequestURI().getRawQuery());
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.createContext("/Items/RemoteSearch/Image", exchange -> {
            previewToken.set(exchange.getRequestHeaders().getFirst("X-Emby-Token"));
            exchange.getResponseHeaders().set("Content-Type", "image/jpeg");
            byte[] body = new byte[]{1, 2, 3};
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        EmbyClient client = new EmbyClient(properties(), new ObjectMapper());

        List<EmbyRemoteImageCandidate> candidates = client.listRemotePrimaryImages("item-1");
        EmbyPrimaryImage preview = client.getRemoteImage("TheTVDB", "https://images/poster.jpg");
        client.downloadRemotePrimaryImage("item-1", candidates.get(0));

        assertThat(candidates).singleElement().satisfies(candidate -> {
            assertThat(candidate.providerName()).isEqualTo("TheTVDB");
            assertThat(candidate.candidateId()).hasSize(64);
        });
        assertThat(queryParameters(downloadQuery.get())).containsExactlyInAnyOrder(
                "Type=Primary",
                "ProviderName=TheTVDB",
                "ImageUrl=https%3A%2F%2Fimages%2Fposter.jpg"
        );
        assertThat(preview.bytes()).containsExactly(1, 2, 3);
        assertThat(preview.contentType()).isEqualTo("image/jpeg");
        assertThat(previewToken.get()).isEqualTo("emby-token");
    }

    @Test
    void createsAUserByCopyingOnlyTheTemplatePolicyAndSetsItsPassword() throws Exception {
        AtomicReference<String> createBody = new AtomicReference<>();
        AtomicReference<String> passwordBody = new AtomicReference<>();
        AtomicReference<String> deleteMethod = new AtomicReference<>();
        server.createContext("/Users/New", exchange -> {
            createBody.set(new String(exchange.getRequestBody().readAllBytes()));
            byte[] body = "{\"Id\":\"new-user-id\",\"Name\":\"alice\"}".getBytes();
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/Users/new-user-id/Password", exchange -> {
            passwordBody.set(new String(exchange.getRequestBody().readAllBytes()));
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.createContext("/Users/new-user-id", exchange -> {
            deleteMethod.set(exchange.getRequestMethod());
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.start();
        EmbyClient client = new EmbyClient(properties(), new ObjectMapper());

        EmbyUserAccount created = client.createUserFromTemplate("alice", "template-id");
        client.updateUserPassword(created.id(), "ABCDEFGH");
        client.deleteUser(created.id());

        ObjectMapper mapper = new ObjectMapper();
        assertThat(mapper.readTree(createBody.get()).path("Name").asText()).isEqualTo("alice");
        assertThat(mapper.readTree(createBody.get()).path("CopyFromUserId").asText()).isEqualTo("template-id");
        assertThat(mapper.readTree(createBody.get()).path("UserCopyOptions").get(0).asText())
                .isEqualTo("UserPolicy");
        assertThat(mapper.readTree(passwordBody.get()).path("NewPw").asText()).isEqualTo("ABCDEFGH");
        assertThat(mapper.readTree(passwordBody.get()).path("ResetPassword").asBoolean()).isFalse();
        assertThat(deleteMethod.get()).isEqualTo("DELETE");
    }

    @Test
    void managesPlaylistMembershipForTheSelectedUser() {
        AtomicReference<String> listQuery = new AtomicReference<>();
        AtomicReference<String> createQuery = new AtomicReference<>();
        AtomicReference<String> addQuery = new AtomicReference<>();
        server.createContext("/Users/user-id/Items", exchange -> {
            listQuery.set(exchange.getRequestURI().getRawQuery());
            byte[] body = "{\"Items\":[{\"Id\":\"playlist-id\",\"Name\":\"Top 250(2026)\"}]}".getBytes();
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/Playlists/playlist-id/Items", exchange -> {
            addQuery.set(exchange.getRequestURI().getRawQuery());
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.createContext("/Playlists", exchange -> {
            createQuery.set(exchange.getRequestURI().getRawQuery());
            byte[] body = "{\"Id\":\"created-playlist-id\"}".getBytes();
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        EmbyClient client = new EmbyClient(properties(), new ObjectMapper());

        assertThat(client.listPlaylists("user-id"))
                .containsExactly(new EmbyPlaylist("playlist-id", "Top 250(2026)"));
        assertThat(client.createPlaylist("Top 250(2025)", "user-id")).isEqualTo("created-playlist-id");
        client.addItemsToPlaylist("playlist-id", "user-id", List.of("movie-1", "movie-2"));

        assertThat(queryParameters(listQuery.get())).containsExactlyInAnyOrder(
                "IncludeItemTypes=Playlist", "Recursive=true", "Limit=10000");
        assertThat(queryParameters(createQuery.get())).containsExactlyInAnyOrder(
                "Name=Top+250%282025%29", "UserId=user-id", "MediaType=Video");
        assertThat(queryParameters(addQuery.get())).containsExactlyInAnyOrder(
                "UserId=user-id", "Ids=movie-1%2Cmovie-2");
    }

    @Test
    void renamesPlaylistUsingTheCompleteEmbyItem() throws Exception {
        AtomicReference<String> updateBody = new AtomicReference<>();
        server.createContext("/Users/user-id/Items/playlist-id", exchange -> {
            byte[] body = "{\"Id\":\"playlist-id\",\"Name\":\"Top 250\",\"Type\":\"Playlist\"}".getBytes();
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/Items/playlist-id", exchange -> {
            updateBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.start();
        EmbyClient client = new EmbyClient(properties(), new ObjectMapper());

        client.renamePlaylist("playlist-id", "user-id", "Top 250(2026)");

        ObjectMapper mapper = new ObjectMapper();
        assertThat(mapper.readTree(updateBody.get()).path("Name").asText()).isEqualTo("Top 250(2026)");
        assertThat(mapper.readTree(updateBody.get()).path("Type").asText()).isEqualTo("Playlist");
    }

    private EmbyProperties properties() {
        EmbyProperties properties = new EmbyProperties();
        properties.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        properties.setApiKey("emby-token");
        properties.setTimeout(Duration.ofSeconds(2));
        return properties;
    }

    private Set<String> queryParameters(String query) {
        return Arrays.stream(query.split("&")).collect(Collectors.toSet());
    }

    @Test void missingPosterRefreshPreservesImagesAndUsesSupportedMode() {
        var query = new AtomicReference<String>();
        server.createContext("/Items/1/Refresh", exchange -> {
            query.set(exchange.getRequestURI().getQuery());
            exchange.sendResponseHeaders(204,-1);
            exchange.close();
        });
        server.createContext("/Items", exchange -> {
            byte[] response = "{\"Items\":[{\"Id\":\"1\"}]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200,response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        var properties = new EmbyProperties();
        properties.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        properties.setApiKey("test");
        properties.setTimeout(Duration.ofSeconds(2));
        new EmbyClient(properties, new ObjectMapper()).refreshMissingImage("1");
        assertThat(query.get()).contains("MetadataRefreshMode=Default", "ReplaceAllImages=false", "ReplaceAllMetadata=false");
    }

    @Test void exactPathIncludesSeriesIdentity() {
        server.createContext("/Items", exchange -> {
            byte[] bytes = """
                    {"Items":[{"Id":"episode","Type":"Episode","Path":"/1.strm","ParentId":"season",
                    "SeriesId":"show","SeriesName":"库名","ParentIndexNumber":1}]}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        var props = new EmbyProperties();
        props.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        props.setApiKey("test");
        props.setTimeout(Duration.ofSeconds(2));
        var item = new EmbyClient(props, new ObjectMapper()).findVideoItemsByPath("/1.strm").get(0);
        assertThat(item.seriesId()).isEqualTo("show");
        assertThat(item.seriesName()).isEqualTo("库名");
        assertThat(item.season()).isEqualTo(1);
    }
}
