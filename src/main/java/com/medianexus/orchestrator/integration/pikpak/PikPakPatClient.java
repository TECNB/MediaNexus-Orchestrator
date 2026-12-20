package com.medianexus.orchestrator.integration.pikpak;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.config.OpenListProperties;
import com.medianexus.orchestrator.config.PikPakPatProperties;
import com.medianexus.orchestrator.integration.openlist.OfflineSubmissionRate;
import com.medianexus.orchestrator.integration.openlist.OpenListClientException;
import com.medianexus.orchestrator.integration.openlist.OpenListOfflineTaskInfo;
import com.medianexus.orchestrator.integration.openlist.OpenListStorageStatus;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/** PikPak 云盘离线下载。只在路径命中已配置令牌时使用。 */
@Component
public class PikPakPatClient {

    private static final String API_ROOT = "https://api-drive.mypikpak.com";
    private static final String COMPLETE_FILTER =
            "{\"trashed\":{\"eq\":false}}";
    private static final String OPEN_FILTER =
            "{\"phase\":{\"in\":\"PHASE_TYPE_RUNNING,PHASE_TYPE_PENDING\"}}";

    private final PikPakPatProperties properties;
    private final ObjectMapper objectMapper;
    private final PikPakLocalUpload localUpload;
    private final Duration timeout;
    private final HttpClient httpClient;
    private final Set<String> folderCreateSent = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, String> folderIds = new ConcurrentHashMap<>();
    private final ThreadLocal<Map<String, List<FileEntry>>> readRound = new ThreadLocal<>();
    private record AccountProof(String configuration, String accountId) {}
    private final Map<String, AccountProof> accountProofs = new java.util.HashMap<>();

    public ReadRound readRound() { return new ReadRound(); }
    public final class ReadRound implements AutoCloseable {
        private final Map<String, List<FileEntry>> previous = readRound.get();
        private ReadRound() { readRound.set(new java.util.HashMap<>()); }
        @Override public void close() { if (previous == null) readRound.remove(); else readRound.set(previous); }
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.medianexus.orchestrator.service.IngestTaskEvents events;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.medianexus.orchestrator.mapper.SystemSettingMapper settings;

    public PikPakPatClient(
            PikPakPatProperties properties, OpenListProperties openListProperties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.localUpload = new PikPakLocalUpload(properties, objectMapper);
        Duration configured = openListProperties.getTimeout();
        this.timeout = configured == null || configured.isZero() || configured.isNegative()
                ? Duration.ofSeconds(120) : configured;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(this.timeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    /** 未命中已配置前缀时返回 null，由 OpenList 继续处理。 */
    public String submit(String path, String url) {
        return submit(path, url, ignored -> {});
    }

    public String submit(String path, String url, java.util.function.Consumer<String> saveParent) {
        Account account = match(normalize(path));
        if (account == null) {
            return null;
        }
        if (url == null || url.isBlank()) {
            throw new OpenListClientException("离线链接为空");
        }
        String parent = resolveParent(account, path);
        saveParent.accept(parent);
        String body = write(Map.of(
                "kind", "drive#file",
                "upload_type", "UPLOAD_TYPE_URL",
                "url", Map.of("url", url),
                "parent_id", parent));
        OfflineSubmissionRate.awaitTurn();
        HttpResult result = send("POST", "/drive/v1/files", account.token, body);
        if (result.status < 200 || result.status >= 300 || result.body == null) {
            throw new OpenListClientException("PikPak PAT 提交离线任务失败: " + errorText(result));
        }
        String taskId = createdTaskId(result.body);
        if (taskId.isEmpty()) {
            throw new OpenListClientException("PikPak PAT 任务 id 缺失");
        }
        return "pat:" + account.key + ":" + taskId;
    }

    private JsonNode archiveRequest(String path, String route, Object form) {
        if (!usesAdultAccount(path)) throw new IllegalArgumentException();
        HttpResult response = send(form == null ? "GET" : "POST", "/decompress/v1/" + route,
                requiredAccount(path).token, form == null ? null : write(form));
        requireSuccess(response);
        return response.body;
    }

    public List<JsonNode> archiveFiles(String path, FileEntry zip) {
        List<JsonNode> entries = new ArrayList<>();
        var pending = new java.util.ArrayDeque<String>();
        Set<String> seen = new HashSet<>();
        pending.add("");
        while (!pending.isEmpty()) {
            String directory = pending.remove();
            if (!seen.add(directory) || seen.size() > 128) throw new IllegalStateException();
            var response = archiveRequest(path, "list", Map.of("file_id",zip.id(),"gcid",zip.gcid(),
                    "password","","path",directory));
            if (!"OK".equals(response.path("status").asText()) || !response.path("files").isArray())
                throw new IllegalStateException();
            for (var file : response.path("files")) {
                String name = file.path("path").asText();
                if (name.startsWith("/") || name.contains("\\") || name.isBlank()
                        || List.of(name.split("/")).contains("..")) throw new IllegalStateException();
                if (file.path("kind").asText().matches("(?i).*(folder|dir).*")) pending.add(name);
                else {
                    validateName(file.path("filename").asText());
                    entries.add(file);
                }
            }
        }
        return entries;
    }

    public String extractVideos(String path, FileEntry zip, List<JsonNode> videos) {
        if (videos.isEmpty()) throw new IllegalArgumentException();
        String id = archiveRequest(path,"decompress",Map.of("file_id",zip.id(),"gcid",zip.gcid(),
                "password","","files",videos,"default_parent",true)).path("task_id").asText();
        validateId(id);
        return id;
    }

    public String extractionPhase(String path, String id) {
        validateId(id);
        return archiveRequest(path,"progress?task_id="+id,null).path("phase").asText();
    }

    public boolean matches(String path) {
        return match(normalize(path)) != null;
    }

    public boolean usesAdultAccount(String path) {
        Account selected = match(normalize(path));
        return selected != null && "adult".equals(selected.key);
    }

    /** 影视盘使用配置绑定的调度范围，实际文件操作另核对 CD2 实时映射。 */
    public com.medianexus.orchestrator.integration.openlist.OpenListClient.OfflineDirectory offlineDirectory(String path) {
        Account account = requiredAccount(path);
        String accountId = "adult".equals(account.key) ? verifiedAccount(account) : "media:" + configuration(account);
        String relative = normalize(path).substring(account.prefix.length());
        return new com.medianexus.orchestrator.integration.openlist.OpenListClient.OfflineDirectory(
                accountId, "/", relative.isEmpty() ? "/" : relative);
    }

    // 下载后的调度认领使用本地配置指纹。轮换后不接管旧配置的写入。
    private String configuration(Account account) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest((apiBase() + "\n" + account.prefix + "\n" + account.token).getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private synchronized String verifiedAccount(Account account) {
        String configuration = configuration(account);
        AccountProof known = accountProofs.get(account.key);
        if (known != null && known.configuration().equals(configuration)) return known.accountId();
        accountProofs.remove(account.key);
        HttpResult response = send("GET", "/v1/user/me", account.token, null);
        requireSuccess(response);
        String email = response.body.path("email").asText("").trim().toLowerCase(java.util.Locale.ROOT);
        if (email.isBlank() || response.body.path("sub").asText(response.body.path("id").asText("")).isBlank())
            throw new OpenListClientException("PAT 真实账号身份不可确认");
        // Root access is part of the verified configuration, never a persisted token or file-location cache.
        try (var round = readRound()) { children(account, ""); }
        String accountId = java.util.UUID.nameUUIDFromBytes(email.getBytes(StandardCharsets.UTF_8)).toString();
        accountProofs.put(account.key, new AccountProof(configuration, accountId));
        return accountId;
    }

    public record FileEntry(String id, String name, String parentId, long bytes, boolean directory, String gcid, boolean completed,
                            Long duration, Integer width, Integer height) {
        public FileEntry(String id, String name, String parentId, long bytes, boolean directory, String gcid, boolean completed) {
            this(id, name, parentId, bytes, directory, gcid, completed, null, null, null);
        }
        public FileEntry(String id, String name, String parentId, long bytes, boolean directory, String gcid) {
            this(id, name, parentId, bytes, directory, gcid, true);
        }
    }

    public List<FileEntry> children(String path) {
        Account account = requiredAccount(path);
        String parent = directoryId(path);
        if (parent == null) throw new OpenListClientException("PAT 目录不存在");
        return children(account, parent);
    }

    private List<FileEntry> children(Account account, String parent) {
        String cacheKey = account.key + ":" + parent;
        Map<String, List<FileEntry>> cache = readRound.get();
        if (cache != null && cache.containsKey(cacheKey)) return cache.get(cacheKey);
        List<FileEntry> files = new ArrayList<>();
        Set<String> pages = new HashSet<>();
        String page = "";
        do {
            if (!pages.add(page) || pages.size() > 1000) throw new OpenListClientException("PAT 分页未推进");
            HttpResult response = send("GET", filesQuery(parent, page), account.token, null);
            requireSuccess(response);
            if (!response.body.path("files").isArray()) throw new OpenListClientException("PAT 目录响应无效");
            for (JsonNode node : response.body.path("files")) {
                if (node.path("trashed").asBoolean(false)) continue;
                files.add(fileEntry(node, parent));
            }
            page = response.body.path("next_page_token").asText("");
        } while (!page.isEmpty());
        if (cache != null) cache.put(cacheKey, List.copyOf(files));
        return files;
    }

    /** Fresh read-only resolution; never consults the directory-creation cache. */
    public String directoryId(String path) {
        Account account = requiredAccount(path);
        String normalized = normalize(path);
        String parent = "";
        if (normalized.equals(account.prefix)) return parent;
        for (String segment : normalized.substring(account.prefix.length() + 1).split("/")) {
            validateName(segment);
            List<FileEntry> hits = children(account, parent).stream().filter(f -> f.name.equals(segment)).toList();
            if (hits.isEmpty()) return null;
            if (hits.size() != 1 || !hits.get(0).directory || !hits.get(0).completed) throw new OpenListClientException("PAT 目录身份冲突");
            parent = hits.get(0).id;
        }
        return parent;
    }

    public FileEntry fileAtPath(String path) {
        String normalized = normalize(path);
        int slash = normalized.lastIndexOf('/');
        String parent = normalized.substring(0, slash);
        String name = normalized.substring(slash + 1);
        String id = directoryId(parent);
        if (id == null) return null;
        List<FileEntry> hits = children(requiredAccount(path), id).stream().filter(f -> f.name.equals(name)).toList();
        if (hits.size() > 1) throw new OpenListClientException("PAT 文件名重复");
        return hits.isEmpty() ? null : hits.get(0);
    }

    public FileEntry fileById(String path, String id) {
        validateId(id);
        HttpResult response = send("GET", "/drive/v1/files/" + enc(id), requiredAccount(path).token, null);
        if (response.status == 404) return null;
        requireSuccess(response);
        JsonNode node = fileBody(response.body);
        if (node.path("trashed").asBoolean(false)) return null;
        FileEntry file = fileEntry(node, null);
        if (!file.completed()) return null;
        if (!file.id.equals(id)) throw new OpenListClientException("PAT 文件 ID 不匹配");
        return file;
    }

    record UploadReceipt(String path, String fileId, String uploadedName, java.nio.file.Path attempt) { }
    private final ThreadLocal<Map<String, UploadReceipt>> uploadedFiles = ThreadLocal.withInitial(java.util.HashMap::new);

    public synchronized void readSubtitle(String remotePath, String expectedId, java.nio.file.Path destination) {
        FileEntry previous = expectedSubtitle(remotePath, expectedId);
        localUpload.download(previous.id(), destination, requiredAccount(remotePath).token);
        try {
            if (java.nio.file.Files.size(destination) != previous.bytes() || !previous.equals(fileAtPath(remotePath)))
                throw new OpenListClientException("PAT 原字幕内容或身份已变化，请重新预览");
        } catch (IOException failure) { throw new OpenListClientException("PAT 原字幕不可读，未替换"); }
    }

    private FileEntry expectedSubtitle(String path, String expectedId) {
        validateId(expectedId);
        FileEntry previous = fileAtPath(path);
        if (previous == null || !expectedId.equals(previous.id()) || previous.directory() || !previous.completed()
                || previous.bytes() <= 0 || previous.bytes() > 64L * 1024 * 1024)
            throw new OpenListClientException("PAT 原字幕身份已变化或不可核验，请重新预览");
        return previous;
    }

    public synchronized void replaceFile(java.nio.file.Path local, String remotePath, String expectedId) {
        FileEntry previous = expectedSubtitle(remotePath, expectedId);
        uploadVerified(local, remotePath, previous);
    }

    public synchronized void replaceSubtitle(java.nio.file.Path local, String newPath, String oldPath, String expectedId) {
        String target = normalize(newPath), prior = normalize(oldPath);
        String parent = target.substring(0, target.lastIndexOf('/'));
        if (!parent.equals(prior.substring(0, prior.lastIndexOf('/'))) || target.equals(prior))
            throw new OpenListClientException("PAT 跨格式字幕必须位于同一目录");
        FileEntry previous = expectedSubtitle(prior, expectedId);
        if (fileAtPath(target) != null) throw new OpenListClientException("PAT 新字幕目标已存在，未替换");
        uploadVerified(local, target, previous);
    }

    public synchronized void uploadFile(java.nio.file.Path local, String remotePath, boolean overwrite) {
        FileEntry previous = fileAtPath(remotePath);
        if (previous != null && (!overwrite || previous.directory() || !previous.completed()))
            throw new OpenListClientException("PAT 字幕已存在或目标不允许覆盖");
        uploadVerified(local, remotePath, previous);
    }

    private void uploadVerified(java.nio.file.Path local, String remotePath, FileEntry previous) {
        String path = normalize(remotePath);
        Account account = requiredAccount(path);
        int slash = path.lastIndexOf('/');
        String parentPath = path.substring(0, slash), name = path.substring(slash + 1);
        String previousPath = previous == null ? path : parentPath + "/" + previous.name();
        validateName(name);
        String parent = directoryId(parentPath);
        if (parent == null) throw new OpenListClientException("PAT 字幕目标目录不存在");
        String accountId = verifiedAccount(account);
        var uploaded = localUpload.upload(local, parent, name, accountId, account.token);
        String id = uploaded.id();
        FileEntry created = fileById(path, id);
        long bytes;
        try { bytes = java.nio.file.Files.size(local); }
        catch (IOException unreadable) { throw new OpenListClientException("PAT 本地字幕不可读，上传结果已保留"); }
        if (created == null || created.directory() || !parent.equals(created.parentId()) || created.bytes() != bytes
                || previous != null && previous.id().equals(id))
            throw new OpenListClientException("PAT 上传文件身份不匹配，结果保留待核对");
        FileEntry current = fileAtPath(path);
        if (previous == null) {
            if (!name.equals(created.name()) || current == null || !id.equals(current.id()))
                throw new OpenListClientException("PAT 上传期间出现同名冲突，文件保留待核对");
        } else {
            if (!previous.equals(fileAtPath(previousPath)) || (previousPath.equals(path)
                    ? !previous.equals(current) || name.equals(created.name())
                    : !name.equals(created.name()) || current == null || !id.equals(current.id())))
                throw new OpenListClientException("PAT 原字幕或新目标已变化，禁止覆盖");
            localUpload.backupPrevious(uploaded, previous.id(), previous.bytes(), account.token);
            if (!previous.equals(fileAtPath(previousPath)) || !java.util.Objects.equals(current, fileAtPath(path)))
                throw new OpenListClientException("PAT 原字幕或新目标已变化，禁止覆盖");
            localUpload.checkpoint(uploaded, Map.of("account", accountId, "parent", parent, "name", name,
                    "oldId", previous.id(), "oldName", previous.name(), "oldGcid", previous.gcid(),
                    "oldBytes", previous.bytes(), "newId", id, "phase", "TRASH_SENT"));
            trashUploadObject(account, previous.id());
            if (!uploadObjectRemoved(previousPath, previous.id()) || fileAtPath(previousPath) != null)
                throw new OpenListClientException("PAT 原字幕回收结果未确认，未重试");
            localUpload.checkpoint(uploaded, Map.of("account", accountId, "parent", parent, "name", name,
                    "oldId", previous.id(), "newId", id, "phase", "RENAME_SENT"));
            try { if (!name.equals(created.name())) rename(path, id, name); }
            catch (OpenListClientException outcomeUnknown) {
                created = fileById(path, id);
                FileEntry observed = fileAtPath(path);
                if (created == null || !name.equals(created.name()) || observed == null || !id.equals(observed.id()))
                    throw outcomeUnknown;
            }
            created = fileById(path, id);
            FileEntry finalEntry = fileAtPath(path);
            if (created == null || !name.equals(created.name()) || !parent.equals(created.parentId())
                    || created.bytes() != bytes || finalEntry == null || !id.equals(finalEntry.id()))
                throw new OpenListClientException("PAT 覆盖后字幕身份未确认，未重试");
        }
        localUpload.checkpoint(uploaded, Map.of("account", accountId, "parent", parent, "name", name,
                "uploadedName", created.name(), "oldId", previous == null ? "" : previous.id(),
                "newId", id, "phase", "VERIFIED"));
        if (previous == null) uploadedFiles.get().put(path, new UploadReceipt(path, id, created.name(), uploaded.attempt()));
        localUpload.complete(uploaded);
    }

    public boolean cleanupUploadedFile(String remotePath) {
        String path = normalize(remotePath);
        UploadReceipt receipt = uploadedFiles.get().get(path);
        if (receipt == null) throw new OpenListClientException("PAT 缺少本批次上传身份，未删除字幕");
        FileEntry current = fileById(path, receipt.fileId());
        if (current == null) { finishCleanup(path, receipt); return true; }
        String actualPath = normalize(path.substring(0, path.lastIndexOf('/') + 1) + receipt.uploadedName());
        FileEntry occupant = fileAtPath(actualPath);
        if (occupant == null || !receipt.fileId().equals(occupant.id()))
            throw new OpenListClientException("PAT 字幕身份已变化，未删除");
        trashUploadObject(requiredAccount(path), receipt.fileId());
        if (!uploadObjectRemoved(path, receipt.fileId())) throw new OpenListClientException("PAT 字幕回收结果未确认");
        finishCleanup(path, receipt);
        return true;
    }

    private void finishCleanup(String path, UploadReceipt receipt) {
        try { localUpload.cleanupComplete(new PikPakLocalUpload.UploadReference(receipt.fileId(), receipt.attempt())); }
        catch (IOException failure) { throw new OpenListClientException("PAT 字幕已回收但清理记录未确认"); }
        uploadedFiles.get().remove(path, receipt);
    }

    public void releaseUploadReceipts() { uploadedFiles.remove(); }

    public void trashMediaFiles(String path, List<String> ids) {
        Account account = requiredAccount(path);
        if (!"media-b".equals(account.key) || ids.isEmpty()) throw new OpenListClientException("媒体盘回收目标不正确");
        ids.forEach(this::validateId);
        if (readRound.get() != null) readRound.get().clear();
        requireSuccess(send("POST", "/drive/v1/files:batchTrash", account.token, write(Map.of("ids", ids))));
    }

    public void trashById(String path, String id) {
        validateId(id);
        trashUploadObject(requiredAccount(path), id);
    }

    public boolean confirmTrashed(String path, String id) {
        validateId(id);
        return uploadObjectRemoved(path, id);
    }

    private void trashUploadObject(Account account, String id) {
        if (readRound.get() != null) readRound.get().clear();
        requireSuccess(send("POST", "/drive/v1/files:batchTrash", account.token, write(Map.of("ids", List.of(id)))));
    }

    /** 仅在已经发送回收后使用；接受确切 ID 的明确回收状态，其他 400 仍须回收站证据。 */
    private boolean uploadObjectRemoved(String path, String id) {
        Account account = requiredAccount(path);
        HttpResult observed = send("GET", "/drive/v1/files/" + enc(id), account.token, null);
        if (observed.status == 404) return true;
        if (observed.status >= 200 && observed.status < 300)
            return fileBody(observed.body).path("trashed").asBoolean(false);
        if (observed.status != 400) { requireSuccess(observed); return false; }
        if (observed.body != null && "file_in_recycle_bin".equals(observed.body.path("error").asText())
                && observed.body.path("error_code").asInt(-1) == 9) return true;
        String page = "";
        Set<String> pages = new HashSet<>();
        do {
            if (!pages.add(page) || pages.size() > 100) return false;
            HttpResult trash = send("GET", "/drive/v1/files?limit=100&filters="
                    + enc("{\"trashed\":{\"eq\":true}}") + "&page_token=" + enc(page), account.token, null);
            requireSuccess(trash);
            JsonNode files = trash.body.path("files");
            if (!files.isArray()) return false;
            for (JsonNode file : files)
                if (id.equals(file.path("id").asText()) && file.path("trashed").asBoolean(false)) return true;
            page = trash.body.path("next_page_token").asText("");
        } while (!page.isBlank());
        return false;
    }

    public void rename(String path, String id, String name) {
        if (readRound.get() != null) readRound.get().clear();
        validateId(id); validateName(name);
        requireSuccess(send("PATCH", "/drive/v1/files/" + enc(id), requiredAccount(path).token, write(Map.of("name", name))));
    }

    public void move(String path, String id, String parentId) {
        if (readRound.get() != null) readRound.get().clear();
        validateId(id);
        if (!parentId.isEmpty()) validateId(parentId);
        var body = new java.util.LinkedHashMap<String, Object>();
        body.put("ids", List.of(id)); body.put("to", Map.of("parent_id", parentId));
        requireSuccess(send("POST", "/drive/v1/files:batchMove", requiredAccount(path).token, write(body)));
    }

    public void ensureDirectoryReady(String path, String root) {
        Account account = requiredAccount(path);
        String normalized = normalize(path), base = normalize(root);
        if (!normalized.equals(base) && !normalized.startsWith(base + "/")) throw new OpenListClientException("PAT 路径越界");
        if (!requiredAccount(root).equals(account) || directoryId(root) == null) throw new OpenListClientException("PAT 基础目录不存在");
        resolveParent(account, normalized);
    }

    /** Read-only account-local duplicate check. A refusal here precedes the submission call. */
    public void requireResourceAvailable(String path, String hash) {
        if (hash == null || hash.isBlank()) throw new OpenListClientException("PAT 资源 hash 缺失");
        Account account = requiredAccount(path);
        String page = "";
        Set<String> seen = new HashSet<>();
        do {
            if (!seen.add(page) || seen.size() > 100) throw new OpenListClientException("PAT 任务分页未推进");
            HttpResult result = send("GET", tasksQuery(page), account.token, null);
            requireSuccess(result);
            if (!result.body.path("tasks").isArray()) throw new OpenListClientException("PAT 活动任务响应无效");
            for (JsonNode task : result.body.path("tasks")) {
                if (!Set.of("PHASE_TYPE_RUNNING", "PHASE_TYPE_PENDING").contains(task.path("phase").asText(""))) continue;
                String url = task.path("params").path("url").asText("");
                if (canonicalBtih(hash).equalsIgnoreCase(downloadKey(url)))
                    throw new OpenListClientException("PAT 当前账号已有相同资源活动任务，禁止重复提交");
            }
            page = result.body.path("next_page_token").asText("");
        } while (!page.isEmpty());
    }

    private String downloadKey(String url) {
        var ed2k = com.medianexus.orchestrator.integration.openlist.Ed2kFileLink.parse(url);
        if (ed2k.isPresent()) return ed2k.get().downloadKey();
        if (!url.regionMatches(true, 0, "magnet:?", 0, 8)) return "";
        for (String parameter : url.substring(8).split("&")) {
            int equals = parameter.indexOf('=');
            if (equals < 0) continue;
            try {
                String key = java.net.URLDecoder.decode(parameter.substring(0, equals), StandardCharsets.UTF_8);
                String value = java.net.URLDecoder.decode(parameter.substring(equals + 1), StandardCharsets.UTF_8);
                if (key.equalsIgnoreCase("xt") && value.regionMatches(true, 0, "urn:btih:", 0, 9))
                    return canonicalBtih(value.substring(9));
            } catch (IllegalArgumentException malformed) {
                throw new OpenListClientException("PAT 活动资源链接编码无效");
            }
        }
        return "";
    }

    public static String canonicalBtih(String hash) {
        if (!hash.matches("(?i)[a-z2-7]{32}")) return hash.toLowerCase(java.util.Locale.ROOT);
        byte[] bytes = new byte[20];
        int buffer = 0, bits = 0, index = 0;
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
        for (char character : hash.toUpperCase(java.util.Locale.ROOT).toCharArray()) {
            buffer = (buffer << 5) | alphabet.indexOf(character);
            bits += 5;
            if (bits >= 8) {
                bits -= 8;
                bytes[index++] = (byte) (buffer >> bits);
            }
        }
        return java.util.HexFormat.of().formatHex(bytes);
    }

    /** Only completed entries in the directory we will mutate authorize organization.
     * Account-wide task counts carry no destination identity and are not a write lock. */
    public void requireWritersQuiet(String path) {
        Account account = requiredAccount(path);
        try (var round = readRound()) {
            String root = directoryId(path);
            if (root == null) throw new OpenListClientException("PAT 整理目录不存在");
            var pending = new java.util.ArrayDeque<String>();
            Set<String> visited = new HashSet<>();
            pending.add(root);
            while (!pending.isEmpty()) {
                String parent = pending.removeFirst();
                if (!visited.add(parent) || visited.size() > 10000)
                    throw new OpenListClientException("PAT 整理目录身份重复或范围过大");
                for (FileEntry file : children(account, parent)) {
                    if (!file.completed()) throw new OpenListClientException("PAT 整理目录存在未完成文件");
                    if (file.directory()) pending.addLast(file.id());
                }
            }
        }
    }

    private Account requiredAccount(String path) {
        Account account = match(normalize(path));
        if (account == null) throw new OpenListClientException("PAT 路径未配置");
        return account;
    }

    private FileEntry fileEntry(JsonNode node, String parent) {
        String id = node.path("id").asText("");
        String name = node.path("name").asText("");
        validateId(id); validateName(name);
        String kind = node.path("kind").asText("");
        if (!Set.of("drive#folder", "drive#file").contains(kind)) throw new OpenListClientException("PAT 文件类型缺失");
        String actualParent = node.path("parent_id").asText(parent);
        if (actualParent == null || parent != null && !parent.equals(actualParent)) throw new OpenListClientException("PAT 父目录不匹配");
        long bytes = "drive#folder".equals(kind) ? 0 : requiredLong(node.get("size"));
        if (bytes < 0) throw new OpenListClientException("PAT 文件大小无效");
        boolean completed = "PHASE_TYPE_COMPLETE".equals(node.path("phase").asText(""))
                || "drive#folder".equals(kind) && !node.hasNonNull("phase");
        var params = node.path("params");
        Integer seconds = positive(params, "duration");
        return new FileEntry(id, name, actualParent, bytes, "drive#folder".equals(kind),
                node.path("hash").asText(node.path("gcid").asText("")), completed,
                seconds == null ? null : seconds.longValue(), positive(params, "width"), positive(params, "height"));
    }

    private static Integer positive(JsonNode params, String field) {
        try {
            int value = Integer.parseInt(params.path(field).asText());
            return value > 0 ? value : null;
        } catch (NumberFormatException ignored) { return null; }
    }

    private JsonNode fileBody(JsonNode node) { return node.path("file").isObject() ? node.path("file") : node; }
    private void requireSuccess(HttpResult result) {
        if (result.status < 200 || result.status >= 300 || result.body == null) throw new OpenListClientException("PAT 请求失败: HTTP " + result.status);
    }
    private void validateId(String id) {
        if (id == null || !id.matches("[A-Za-z0-9_-]{1,256}")) throw new OpenListClientException("PAT 文件 ID 无效");
    }
    private void validateName(String name) {
        if (name == null || name.isBlank() || name.contains("/") || name.contains("\\") || name.equals(".") || name.equals(".."))
            throw new OpenListClientException("PAT 文件名无效");
    }

    public OpenListStorageStatus storageStatus(String path) {
        Account account = match(normalize(path));
        if (account == null) {
            throw new OpenListClientException("PikPak PAT 路径未配置");
        }
        HttpResult result = send("GET", "/drive/v1/about", account.token, null);
        if (result.status != 200 || result.body == null) {
            throw new OpenListClientException("PikPak PAT 容量查询失败: " + errorText(result));
        }
        JsonNode quota = result.body.path("quota");
        long limit = requiredLong(quota.get("limit"));
        long usage = requiredLong(quota.get("usage"));
        return new OpenListStorageStatus("PikPak", true, usage, limit, Math.max(0L, limit - usage));
    }

    /** 只计 RUNNING 与 PENDING。接口失败必须抛出，不能当成 0。 */
    public int unfinishedCount() {
        int count = 0;
        for (Account account : accounts()) {
            count += countOpen(account);
        }
        return count;
    }

    public OpenListOfflineTaskInfo task(String taskId) {
        Parsed parsed = parse(taskId);
        HttpResult result = send("GET", "/drive/v1/tasks/" + enc(parsed.rawId), parsed.account.token, null);
        if (result.status == 404) {
            return new OpenListOfflineTaskInfo(taskId, 4, "missing", 0, null, "");
        }
        if (result.status != 200 || result.body == null) {
            throw new OpenListClientException("PikPak PAT 查询任务失败: " + errorText(result));
        }
        return mapTask(taskId, taskBody(result.body));
    }

    /** 单次只读观测，404 仅在原账号活动队列确实为空且原暂存目录可读、为空时才提供复核依据。 */
    public String missingEpisodeDirectory(String taskId, String path) {
        Parsed parsed = parse(taskId);
        if (!parsed.account.equals(requiredAccount(path)) || usesAdultAccount(path)) return null;
        if (!"missing".equals(task(taskId).status())) return null;
        var active = send("GET", tasksQuery(""), parsed.account.token, null);
        if (active.status != 200 || active.body == null || !active.body.path("tasks").isArray()
                || !active.body.path("tasks").isEmpty()
                || active.body.hasNonNull("next_page_token") && !"".equals(active.body.path("next_page_token").asText())) return null;
        try (var round = readRound()) {
            String directory = directoryId(path);
            if (directory == null || directory.isBlank() || !children(parsed.account, directory).isEmpty()) return null;
            return directory;
        }
    }

    public void cancelActiveDownload(String taskId) {
        Parsed parsed = parse(taskId);
        HttpResult current = send("GET", "/drive/v1/tasks/" + enc(parsed.rawId), parsed.account.token, null);
        if (current.status != 200 || current.body == null) throw new OpenListClientException("无法核实上游任务");
        JsonNode task = taskBody(current.body);
        if (!parsed.rawId.equals(task.path("id").asText(""))
                || !Set.of("PHASE_TYPE_PENDING", "PHASE_TYPE_RUNNING").contains(task.path("phase").asText(""))) {
            throw new IllegalStateException("上游任务已结束或状态不可取消，请刷新");
        }
        HttpResult result = deleteTaskOnly(parsed);
        if (result.status != 200 && result.status != 204 || result.body != null && result.body.hasNonNull("error"))
            throw new OpenListClientException("上游未确认取消");
    }

    private HttpResult deleteTaskOnly(Parsed parsed) {
        return send(
                "DELETE",
                "/drive/v1/tasks?task_ids=" + enc(parsed.rawId) + "&delete_files=false",
                parsed.account.token,
                null);
    }

    public void deleteTask(String taskId) {
        HttpResult result = deleteTaskOnly(parse(taskId));
        if (result.status == 404 || (result.status >= 200 && result.status < 300)) {
            return;
        }
        throw new OpenListClientException("PikPak PAT 删除任务失败: " + errorText(result));
    }

    public void retry(String taskId) {
        parse(taskId);
        throw new OpenListClientException("PikPak PAT 没有已核实的任务重试接口，拒绝静默重发");
    }

    private int countOpen(Account account) {
        int count = 0;
        String page = "";
        Set<String> seen = new HashSet<>();
        while (true) {
            if (!seen.add(page) || seen.size() > 100) {
                throw new OpenListClientException("PikPak PAT 任务分页未推进，暂停新提交");
            }
            HttpResult result = send("GET", tasksQuery(page), account.token, null);
            if (result.status != 200 || result.body == null || !result.body.path("tasks").isArray()) {
                throw new OpenListClientException("PikPak PAT 无法核实遗留任务，暂停新提交");
            }
            for (JsonNode task : result.body.path("tasks")) {
                String phase = task.path("phase").asText("");
                if ("PHASE_TYPE_RUNNING".equals(phase) || "PHASE_TYPE_PENDING".equals(phase)) {
                    count++;
                }
            }
            String next = result.body.path("next_page_token").asText("");
            if (next.isEmpty()) {
                return count;
            }
            page = next;
        }
    }

    private String resolveParent(Account account, String path) {
        String normalized = normalize(path);
        String relative = normalized.equals(account.prefix) ? "" : normalized.substring(account.prefix.length() + 1);
        String parent = "";
        String walked = account.prefix;
        if (relative.isEmpty()) {
            return "";
        }
        for (String segment : relative.split("/", -1)) {
            if (segment.isEmpty()) {
                continue;
            }
            if (".".equals(segment) || "..".equals(segment)) {
                throw new OpenListClientException("入库路径无效");
            }
            walked = walked + "/" + segment;
            parent = folder(account, parent, segment, walked);
        }
        return parent;
    }

    public boolean sameAccount(String first, String second) { return requiredAccount(first).equals(requiredAccount(second)); }

    private String folderIntent(Account account, String parentId, String name) {
        return "pat_folder_" + java.util.UUID.nameUUIDFromBytes((account.prefix + "\n" + parentId + "\n" + name).getBytes(StandardCharsets.UTF_8));
    }

    private synchronized String folder(Account account, String parentId, String name, String walked) {
        String cacheKey = account.key + "\n" + walked;
        String intent = folderIntent(account, parentId, name);
        String known = settings == null ? null : settings.selectSettingValue(intent);
        if ("SENT".equals(known) || folderCreateSent.contains(intent))
            throw new OpenListClientException("PAT 建目录结果未知，仅允许按已知 ID 核对");
        if (known != null) {
            FileEntry existing = fileById(walked, known);
            if (existing == null || !existing.directory() || !existing.name().equals(name) || !existing.parentId().equals(parentId))
                throw new OpenListClientException("PAT 已建目录身份发生变化");
            return known;
        }
        String cached = folderIds.get(cacheKey);
        if (cached != null) {
            return cached;
        }
        String id = findFolder(account, parentId, name);
        if (id == null) {
            id = createFolder(account, parentId, name);
        }
        folderIds.put(cacheKey, id);
        return id;
    }

    private String findFolder(Account account, String parentId, String name) {
        String page = "";
        Set<String> seen = new HashSet<>();
        List<String> hits = new ArrayList<>();
        while (true) {
            if (!seen.add(page) || seen.size() > 100) {
                throw new OpenListClientException("PikPak PAT 列目录分页未推进");
            }
            HttpResult result = send("GET", filesQuery(parentId, page), account.token, null);
            if (result.status != 200 || result.body == null) {
                throw new OpenListClientException("PikPak PAT 列目录失败: " + errorText(result));
            }
            if (!result.body.path("files").isArray()) throw new OpenListClientException("PAT 目录响应无效");
            for (JsonNode file : result.body.path("files")) {
                if (name.equals(file.path("name").asText()) && "drive#folder".equals(file.path("kind").asText())) {
                    String id = file.path("id").asText("");
                    if (!id.isEmpty()) {
                        hits.add(id);
                    }
                }
            }
            String next = result.body.path("next_page_token").asText("");
            if (next.isEmpty()) {
                break;
            }
            page = next;
        }
        if (hits.size() > 1) {
            throw new OpenListClientException("PikPak PAT 目录名重复: " + name);
        }
        return hits.isEmpty() ? null : hits.get(0);
    }

    private String createFolder(Account account, String parentId, String name) {
        String intentKey = folderIntent(account, parentId, name);
        boolean claimed = settings == null ? folderCreateSent.add(intentKey) : settings.claimPatFolderCreate(intentKey) == 1;
        if (!claimed) throw new OpenListClientException("PAT 建目录已有 SENT，仅允许只读核对");
        if (readRound.get() != null) readRound.get().clear();
        HttpResult result = send("POST", "/drive/v1/files", account.token, write(Map.of(
                "kind", "drive#folder",
                "parent_id", parentId,
                "name", name)));
        if (result.status >= 200 && result.status < 300) {
            String id = createdFolderId(result.body);
            if (id != null) {
                folderCreateSent.remove(intentKey);
                if (settings != null) settings.upsertSetting(intentKey, id);
                return id;
            }
        }
        throw new OpenListClientException("PikPak PAT 建目录结果未知，禁止按同名副本推断");
    }

    private OpenListOfflineTaskInfo mapTask(String taskId, JsonNode task) {
        String phase = task.path("phase").asText("");
        Integer progress = progress(task.path("progress"));
        String error = "";
        int state = switch (phase) {
            case "PHASE_TYPE_COMPLETE" -> { progress = 100; yield 2; }
            case "PHASE_TYPE_RUNNING" -> 1;
            case "PHASE_TYPE_PENDING" -> 0;
            case "PHASE_TYPE_ERROR" -> { error = "PHASE_TYPE_ERROR"; yield 7; }
            default -> 1;
        };
        return new OpenListOfflineTaskInfo(
                taskId, state, phase.isEmpty() ? "unknown" : phase, progress, fileSize(task), error);
    }

    private Account match(String path) {
        List<Account> matched = accounts().stream()
                .filter(account -> path.equals(account.prefix) || path.startsWith(account.prefix + "/"))
                .toList();
        if (matched.isEmpty()) {
            return null;
        }
        int longest = matched.stream().mapToInt(account -> account.prefix.length()).max().orElse(0);
        List<Account> winners = matched.stream().filter(account -> account.prefix.length() == longest).toList();
        if (winners.size() != 1) {
            throw new OpenListClientException("PikPak PAT 路径前缀冲突");
        }
        return winners.get(0);
    }

    private List<Account> accounts() {
        List<Account> accounts = new ArrayList<>();
        add(accounts, "media-b", properties.getMediaBPrefix(), properties.getMediaBToken());
        add(accounts, "adult", properties.getAdultPrefix(), properties.getAdultToken());
        return accounts;
    }

    private void add(List<Account> accounts, String key, String prefix, String token) {
        String cleanedToken = token(token);
        String rawPrefix = clean(prefix);
        if (cleanedToken.isEmpty() || rawPrefix.isEmpty()) {
            return;
        }
        String cleanedPrefix = normalize(rawPrefix);
        if ("/".equals(cleanedPrefix)) {
            throw new OpenListClientException("PikPak PAT 前缀不能是根路径");
        }
        accounts.add(new Account(key, cleanedPrefix, cleanedToken));
    }

    private Parsed parse(String taskId) {
        String[] parts = taskId == null ? new String[0] : taskId.split(":", 3);
        if (parts.length < 3 || !"pat".equals(parts[0]) || parts[1].isBlank() || parts[2].isBlank()) {
            throw new OpenListClientException("PikPak PAT 任务 id 无效");
        }
        Account account = accounts().stream()
                .filter(item -> item.key.equals(parts[1]))
                .findFirst()
                .orElseThrow(() -> new OpenListClientException("PikPak PAT 账号未配置: " + parts[1]));
        return new Parsed(account, parts[2]);
    }

    private Duration requestTimeout() {
        var deadline = io.grpc.Context.current().getDeadline();
        if (deadline == null) return timeout;
        long remaining = deadline.timeRemaining(java.util.concurrent.TimeUnit.MILLISECONDS);
        if (remaining <= 0) throw new OpenListClientException("PAT 只读核对时间已用尽");
        return Duration.ofMillis(Math.min(timeout.toMillis(), remaining));
    }

    private HttpResult send(String method, String path, String token, String json) {
        long started = System.nanoTime();
        int status = 0;
        String requestId = java.util.UUID.randomUUID().toString();
        try {
            String base = path.equals("/v1/user/me") && apiBase().equals(API_ROOT) ? "https://user.mypikpak.com" : apiBase();
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base + path))
                    .timeout(requestTimeout())
                    .header("Authorization", "Bearer " + token);
            switch (method) {
                case "GET" -> builder.GET();
                case "DELETE" -> builder.DELETE();
                case "POST" -> builder.header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8));
                case "PATCH" -> builder.header("Content-Type", "application/json")
                        .method("PATCH", HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8));
                default -> throw new IllegalArgumentException(method);
            }
            HttpResponse<String> response = httpClient.send(
                    builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            status = response.statusCode();
            return new HttpResult(response.statusCode(), readJson(response.body()));
        } catch (HttpTimeoutException exception) {
            throw new OpenListClientException("PikPak PAT 请求超时", exception);
        } catch (IOException exception) {
            throw new OpenListClientException("PikPak PAT 请求失败", exception);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new OpenListClientException("PikPak PAT 请求被中断", exception);
        } catch (IllegalArgumentException exception) {
            throw new OpenListClientException("PikPak PAT 地址无效", exception);
        } finally {
            if (events != null) events.debugCurrent("pat.http", Map.of("provider", "PIKPAK_PAT", "method", method,
                    "endpoint", path.split("\\?", 2)[0], "duration_ms", (System.nanoTime() - started) / 1000000,
                    "http_status", status, "request_id", requestId, "result", status >= 200 && status < 300 ? "OK" : "UNKNOWN"));
        }
    }

    private String apiBase() {
        String value = clean(properties.getApiBase());
        if (value.isEmpty()) {
            value = API_ROOT;
        }
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        return value;
    }

    private String filesQuery(String parentId, String page) {
        return "/drive/v1/files?parent_id=" + enc(parentId) + "&limit=100&page_token=" + enc(page)
                + "&filters=" + enc(COMPLETE_FILTER);
    }

    private String tasksQuery(String page) {
        return "/drive/v1/tasks?type=offline&limit=10000&page_token=" + enc(page)
                + "&filters=" + enc(OPEN_FILTER);
    }

    private String write(Object body) {
        try {
            return objectMapper.writeValueAsString(body);
        } catch (JsonProcessingException exception) {
            throw new OpenListClientException("PikPak PAT 请求序列化失败", exception);
        }
    }

    private JsonNode readJson(String raw) {
        if (raw == null || raw.isBlank()) {
            return objectMapper.createObjectNode();
        }
        try {
            return objectMapper.readTree(raw);
        } catch (JsonProcessingException exception) {
            return null;
        }
    }

    private String createdTaskId(JsonNode node) {
        JsonNode nested = node.path("task");
        if (nested.isObject() && !nested.path("id").asText("").isEmpty()) {
            return nested.path("id").asText();
        }
        return node.has("phase") ? node.path("id").asText("") : "";
    }

    private JsonNode taskBody(JsonNode node) {
        JsonNode nested = node.path("task");
        if (nested.isObject() && (nested.hasNonNull("id") || nested.has("phase"))) {
            return nested;
        }
        return node;
    }

    private String createdFolderId(JsonNode node) {
        if (node != null) node = fileBody(node);
        if (node == null || (node.has("kind") && !"drive#folder".equals(node.path("kind").asText()))) {
            return null;
        }
        String id = node.path("id").asText("");
        return id.isEmpty() ? null : id;
    }

    private Integer progress(JsonNode node) {
        if (!node.isNumber()) {
            return null;
        }
        return Math.min(100, Math.max(0, node.asInt()));
    }

    private Long fileSize(JsonNode task) {
        JsonNode node = task.get("file_size");
        if (node == null || node.isNull()) {
            return null;
        }
        try {
            long value = node.isNumber() ? node.longValue() : Long.parseLong(node.asText("").trim());
            return value < 0 ? null : value;
        } catch (NumberFormatException exception) {
            return null;
        }
    }

    private long requiredLong(JsonNode node) {
        if (node == null || node.isNull()) {
            throw new OpenListClientException("PikPak PAT 容量字段缺失");
        }
        try {
            return node.isNumber() ? node.longValue() : Long.parseLong(node.asText("").trim());
        } catch (NumberFormatException exception) {
            throw new OpenListClientException("PikPak PAT 容量字段无效");
        }
    }

    private String errorText(HttpResult result) {
        return "HTTP " + result.status;
    }

    private static String normalize(String path) {
        String normalized = path == null || path.isBlank() ? "/" : path.trim().replace('\\', '/');
        normalized = normalized.replaceAll("/{2,}", "/");
        if (!normalized.startsWith("/")) {
            normalized = "/" + normalized;
        }
        if (normalized.length() > 1 && normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }

    private static String clean(String value) {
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

    private static String token(String value) {
        String cleaned = clean(value);
        return cleaned.regionMatches(true, 0, "Bearer ", 0, 7) ? cleaned.substring(7).trim() : cleaned;
    }

    private static String enc(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
    }

    private record Account(String key, String prefix, String token) {
    }

    private record Parsed(Account account, String rawId) {
    }

    private record HttpResult(int status, JsonNode body) {
    }
}
