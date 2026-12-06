package com.medianexus.orchestrator.integration.pikpak;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.config.OpenListProperties;
import com.medianexus.orchestrator.config.PikPakPatProperties;
import com.medianexus.orchestrator.integration.openlist.OpenListClient;
import com.medianexus.orchestrator.integration.openlist.OpenListClientException;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PikPakSubtitleUploadTest {
    @TempDir Path temp;
    private final ObjectMapper json = new ObjectMapper();
    private final Map<String, Map<String, Object>> files = new LinkedHashMap<>();
    private final List<String> trashed = new ArrayList<>();
    private HttpServer server;
    private OpenListClient client;
    private PikPakPatProperties pat;
    private OpenListProperties legacy;
    private Path local;
    private int uploads;
    private boolean unknownResult;
    private boolean wrongParent;
    private boolean renameFails;
    private boolean renameResponseLost;
    private boolean concurrentConflict;
    private boolean trashedGetReturnsBadRequest;
    private boolean omitTrashEvidence;
    private boolean explicitRecycleError;

    @BeforeEach
    void setup() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
        Path executable = temp.resolve("pikpak");
        Files.writeString(executable, "#!/usr/bin/env python3\n" + """
                import sys,os,json,urllib.request,pathlib
                args=sys.argv[1:]
                base='http://127.0.0.1:PORT'
                if args[0]=='upload':
                    req=urllib.request.Request(base+'/fake-upload',data=b'{}',headers={'Authorization':'Bearer '+os.environ['PIKPAK_TOKEN']})
                    response=json.load(urllib.request.urlopen(req))
                    if response.get('unknown'):sys.exit(7)
                    print(json.dumps(response))
                elif args[0]=='download':
                    pathlib.Path(args[args.index('-o')+1]).write_bytes(b'test')
                """.replace("PORT", Integer.toString(server.getAddress().getPort())));
        executable.toFile().setExecutable(true);
        pat = new PikPakPatProperties();
        pat.setApiBase("http://127.0.0.1:" + server.getAddress().getPort());
        pat.setMediaBPrefix("/media-b");
        pat.setMediaBToken("test-token");
        pat.setUploadExecutable(executable.toString());
        pat.setUploadStateDirectory(temp.resolve("state").toString());
        pat.setUploadTimeout(Duration.ofSeconds(5));
        legacy = new OpenListProperties();
        legacy.setTimeout(Duration.ofSeconds(2));
        local = temp.resolve("local.srt");
        Files.writeString(local, "test");
        newClient();
    }

    @AfterEach void stop() { server.stop(0); }

    @Test
    void crossFormatVerifiesNewObjectBeforeRecyclingExactOldAss() throws IOException {
        files.put("old", file("old", "movie.zh.ass", "folder"));
        client.replaceSubtitle(local, "/media-b/Media/movie.zh.srt", "/media-b/Media/movie.zh.ass", "old");
        assertThat(uploads).isEqualTo(1);
        assertThat(trashed).containsExactly("old");
        assertThat(files.get("new").get("name")).isEqualTo("movie.zh.srt");
        assertThatThrownBy(() -> client.cleanupUploadedFile("/media-b/Media/movie.zh.srt")).hasMessageContaining("缺少本批次");
    }

    @Test
    void exactIdRecycleErrorConfirmsTrashEvenWhenListOmitsIt() {
        files.put("old", file("old", "movie.zh.srt", "folder"));
        explicitRecycleError = true;
        omitTrashEvidence = true;
        client.replaceFile(local, "/media-b/Media/movie.zh.srt", "old");
        assertThat(trashed).containsExactly("old");
        assertThat(files.get("new").get("name")).isEqualTo("movie.zh.srt");
    }

    @Test
    void badRequestAfterTrashRequiresExactReadOnlyTrashEvidence() {
        files.put("old", file("old", "movie.zh.srt", "folder"));
        trashedGetReturnsBadRequest = true;
        client.replaceFile(local, "/media-b/Media/movie.zh.srt", "old");
        assertThat(trashed).containsExactly("old");
        assertThat(uploads).isEqualTo(1);
    }

    @Test
    void badRequestWithoutExactTrashEvidenceStopsBeforeRenameAndReplay() {
        files.put("old", file("old", "movie.zh.srt", "folder"));
        trashedGetReturnsBadRequest = true;
        omitTrashEvidence = true;
        assertThatThrownBy(() -> client.replaceFile(local, "/media-b/Media/movie.zh.srt", "old"))
                .hasMessageContaining("回收结果未确认");
        assertThat(files.get("new").get("name")).isEqualTo("movie.zh(1).srt");
        assertThat(trashed).containsExactly("old");
    }

    @Test
    void replacementRequiresExactAuthorizedIdAndPreservesOldContentCheckpoint() throws IOException {
        files.put("old", file("old", "movie.zh.srt", "folder"));
        assertThatThrownBy(() -> client.replaceFile(local, "/media-b/Media/movie.zh.srt", "other"))
                .hasMessageContaining("身份已变化");
        assertThat(uploads).isZero();
        client.replaceFile(local, "/media-b/Media/movie.zh.srt", "old");
        assertThat(trashed).containsExactly("old");
        try (var paths = Files.walk(temp.resolve("state"))) {
            Path backup = paths.filter(p -> p.getFileName().toString().equals("old-subtitle")).findFirst().orElseThrow();
            assertThat(Files.readString(backup)).isEqualTo("test");
            assertThat(json.readTree(Files.readString(backup.resolveSibling("old-content.json"))).path("oldId").asText()).isEqualTo("old");
        }
    }

    @Test
    void refusesExistingSubtitleWithoutExplicitOverwrite() {
        files.put("old", file("old", "movie.zh.srt", "folder"));
        assertThatThrownBy(() -> client.uploadFile(local, "/media-b/Media/movie.zh.srt", false)).hasMessageContaining("已存在");
        assertThat(uploads).isZero();
        assertThat(trashed).isEmpty();
    }

    @Test
    void uploadsToOwnedFolderVerifiesBytesAndCleansOnlyItsOwnId() {
        client.uploadFile(local, "/media-b/Media/movie.zh.srt", false);
        assertThat(client.listFiles("/media-b/Media")).extracting(f -> f.name()).contains("movie.zh.srt");
        client.cleanupUploadedFile("/media-b/Media/movie.zh.srt");
        assertThat(trashed).containsExactly("new");
    }

    @Test
    void concurrentSameNameUploadIsRejectedWithoutDeletingEitherFile() {
        concurrentConflict = true;
        assertThatThrownBy(() -> client.uploadFile(local, "/media-b/Media/movie.zh.srt", false))
                .hasMessageContaining("同名冲突");
        assertThat(files).containsKeys("new", "external");
        assertThat(trashed).isEmpty();
        assertThatThrownBy(() -> client.uploadFile(local, "/media-b/Media/movie.zh.srt", true))
                .hasMessageContaining("已有发送记录");
        assertThat(uploads).isEqualTo(1);
    }

    @Test
    void explicitOverwriteVerifiesNewFileBeforeRetiringOldId() {
        files.put("old", file("old", "movie.zh.srt", "folder"));
        client.uploadFile(local, "/media-b/Media/movie.zh.srt", true);
        assertThat(client.listFiles("/media-b/Media")).extracting(f -> f.name()).contains("movie.zh.srt");
        assertThat(trashed).containsExactly("old");
        assertThatThrownBy(() -> client.cleanupUploadedFile("/media-b/Media/movie.zh.srt")).hasMessageContaining("缺少本批次");
        assertThat(trashed).containsExactly("old");
    }

    @Test
    void unknownUploadResultIsNeverReplayedOrUsedToDeletePriorFile() {
        files.put("old", file("old", "movie.zh.srt", "folder"));
        unknownResult = true;
        assertThatThrownBy(() -> client.uploadFile(local, "/media-b/Media/movie.zh.srt", true)).hasMessageContaining("未自动重试");
        assertThatThrownBy(() -> client.uploadFile(local, "/media-b/Media/movie.zh.srt", true)).hasMessageContaining("已有发送记录");
        assertThat(uploads).isEqualTo(1);
        assertThat(trashed).isEmpty();
    }

    @Test
    void retryWithNewTemporaryPathAndClientCannotBypassPendingIntent() throws IOException {
        files.put("old", file("old", "movie.zh.srt", "folder"));
        unknownResult = true;
        assertThatThrownBy(() -> client.uploadFile(local, "/media-b/Media/movie.zh.srt", true)).hasMessageContaining("未自动重试");
        Path replacement = Files.copy(local, temp.resolve("another-temporary-name.srt"));
        newClient();
        assertThatThrownBy(() -> client.uploadFile(replacement, "/media-b/Media/movie.zh.srt", true)).hasMessageContaining("已有发送记录");
        assertThat(uploads).isEqualTo(1);
        assertThat(trashed).isEmpty();
    }

    @Test
    void renameFailureKeepsOldAndNewIdsInDurableCheckpoint() throws IOException {
        files.put("old", file("old", "movie.zh.srt", "folder"));
        renameFails = true;
        assertThatThrownBy(() -> client.uploadFile(local, "/media-b/Media/movie.zh.srt", true)).isInstanceOf(OpenListClientException.class);
        JsonNode checkpoint = replacementCheckpoint();
        assertThat(checkpoint.path("oldId").asText()).isEqualTo("old");
        assertThat(checkpoint.path("newId").asText()).isEqualTo("new");
        assertThat(checkpoint.path("phase").asText()).isEqualTo("RENAME_SENT");
        assertThatThrownBy(() -> client.uploadFile(local, "/media-b/Media/movie.zh.srt", true)).hasMessageContaining("已有发送记录");
        assertThat(uploads).isEqualTo(1);
    }

    @Test
    void lostRenameResponseDoesNotAuthorizeAnotherUpload() {
        files.put("old", file("old", "movie.zh.srt", "folder"));
        renameResponseLost = true;
        client.uploadFile(local, "/media-b/Media/movie.zh.srt", true);
        assertThat(client.listFiles("/media-b/Media")).extracting(f -> f.name()).contains("movie.zh.srt");
        assertThat(uploads).isEqualTo(1);
        assertThat(trashed).containsExactly("old");
    }

    @Test
    void wrongParentNeverAuthorizesRetiringOldSubtitle() {
        files.put("old", file("old", "movie.zh.srt", "folder"));
        wrongParent = true;
        assertThatThrownBy(() -> client.uploadFile(local, "/media-b/Media/movie.zh.srt", true)).hasMessageContaining("身份不匹配");
        assertThat(trashed).isEmpty();
    }

    private void newClient() { client = new OpenListClient(legacy, json, new PikPakPatClient(pat, legacy, json)); }

    private JsonNode replacementCheckpoint() throws IOException {
        try (var paths = Files.walk(temp.resolve("state"))) {
            Path record = paths.filter(p -> p.getFileName().toString().equals("replacement.json")).findFirst().orElseThrow();
            return json.readTree(Files.readString(record));
        }
    }

    private Map<String, Object> file(String id, String name, String parent) {
        return new LinkedHashMap<>(Map.of("id", id, "name", name, "parent_id", parent,
                "kind", "drive#file", "size", "4", "phase", "PHASE_TYPE_COMPLETE", "hash", "gcid-test"));
    }

    private void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        JsonNode request = json.readTree(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        Object response;
        if (path.equals("/v1/user/me")) response = Map.of("sub", "real-id", "email", "test@example.test");
        else if (path.equals("/fake-upload")) {
            assertThat(exchange.getRequestHeaders().getFirst("Authorization")).isEqualTo("Bearer test-token");
            uploads++;
            if (concurrentConflict) files.put("external", file("external", "movie.zh.srt", "folder"));
            boolean duplicate = files.values().stream().anyMatch(f -> "movie.zh.srt".equals(f.get("name")));
            files.put("new", file("new", duplicate ? "movie.zh(1).srt" : "movie.zh.srt", wrongParent ? "other" : "folder"));
            response = Map.of("file_id", "new", "phase", "PHASE_TYPE_COMPLETE", "unknown", unknownResult);
        } else if (path.equals("/drive/v1/files:batchTrash")) {
            for (JsonNode id : request.path("ids")) { trashed.add(id.asText()); files.remove(id.asText()); }
            response = Map.of();
        } else if (path.startsWith("/drive/v1/files/")) {
            Map<String, Object> remote = files.get(path.substring(path.lastIndexOf('/') + 1));
            if (remote == null && explicitRecycleError && trashed.contains(path.substring(path.lastIndexOf('/') + 1))) {
                byte[] error = json.writeValueAsBytes(Map.of("error", "file_in_recycle_bin", "error_code", 9));
                exchange.sendResponseHeaders(400, error.length);
                try (var out = exchange.getResponseBody()) { out.write(error); }
                return;
            }
            if (remote == null) { exchange.sendResponseHeaders(trashedGetReturnsBadRequest && trashed.contains(path.substring(path.lastIndexOf('/') + 1)) ? 400 : 404, -1); exchange.close(); return; }
            if (method.equals("PATCH")) {
                if (renameFails) { exchange.sendResponseHeaders(503, -1); exchange.close(); return; }
                remote.put("name", request.path("name").asText());
                if (renameResponseLost) { exchange.sendResponseHeaders(200, -1); exchange.close(); return; }
            }
            response = remote;
        } else if (path.equals("/drive/v1/files")) {
            if (exchange.getRequestURI().getRawQuery().contains("true")) {
                response = Map.of("files", omitTrashEvidence ? List.of() : trashed.stream().map(id -> Map.of("id", id, "trashed", true)).toList());
                byte[] body = json.writeValueAsBytes(response);
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
                return;
            }
            boolean parent = exchange.getRequestURI().getRawQuery().contains("parent_id=folder");
            response = Map.of("files", parent ? new ArrayList<>(files.values()).stream()
                    .filter(x -> x.get("parent_id").equals("folder")).toList()
                    : List.of(Map.of("id", "folder", "name", "Media", "kind", "drive#folder")));
        } else { exchange.sendResponseHeaders(404, -1); exchange.close(); return; }
        byte[] body = json.writeValueAsBytes(response);
        exchange.sendResponseHeaders(200, body.length);
        try (var out = exchange.getResponseBody()) { out.write(body); }
    }
}
