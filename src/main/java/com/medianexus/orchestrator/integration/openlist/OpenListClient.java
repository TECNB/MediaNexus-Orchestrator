package com.medianexus.orchestrator.integration.openlist;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.config.OpenListProperties;
import com.medianexus.orchestrator.integration.pikpak.PikPakPatClient;
import com.medianexus.orchestrator.integration.openlist.OpenListDirectoryPrepareException.Reason;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.util.StringUtils;

/**
 * OpenList API 客户端。
 *
 * 本客户端暴露 magnet 导入所需的完整 OpenList 操作：离线下载任务、文件枚举、
 * 批量重命名、移动、删除和目录创建。所有路径在请求前都会规范化为 OpenList
 * 使用的绝对路径格式。
 */
@Component
public class OpenListClient {

    private static final Logger log = LoggerFactory.getLogger(OpenListClient.class);
    private static final int MAX_LOG_BODY_LENGTH = 500;
    private static final int MAX_UPLOAD_DNS_ATTEMPTS = 3;
    private static final int DIRECTORY_CREATE_PARALLELISM = 4;
    private static final List<String> NOT_FOUND_KEYWORDS = List.of(
            "not found",
            "does not exist",
            "object not found",
            "file not found",
            "目录不存在",
            "路径不存在"
    );

    private final OpenListProperties properties;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final PikPakPatClient pikpakPat;
    @Autowired private com.medianexus.orchestrator.integration.clouddrive.MediaInventory inventory;

    public boolean usesAdultPat(String path) {
        return usesPat(path) && pikpakPat.usesAdultAccount(path);
    }

    private boolean media(String path) { return usesPat(path) && !pikpakPat.usesAdultAccount(path); }

    public OpenListClient(OpenListProperties properties, ObjectMapper objectMapper) {
        this(properties, objectMapper, null);
    }

    @Autowired
    public OpenListClient(OpenListProperties properties, ObjectMapper objectMapper, PikPakPatClient pikpakPat) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.pikpakPat = pikpakPat;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(timeout())
                .build();
    }

    /**
     * 创建 OpenList 离线下载任务并返回上游任务 id。
     */
    public String submitAdultDownload(String path, String link, java.util.function.Consumer<String> saveParent) {
        if (!usesAdultPat(path)) throw new OpenListClientException("Adult 暂存账号已改变");
        return pikpakPat.submit(path, link, saveParent);
    }

    public String addOfflineDownload(String path, String magnet) {
        return addOfflineDownload(path, magnet, offlineTool());
    }

    public String addOfflineDownload(String path, String magnet, String tool) {
        if (pikpakPat != null) {
            String submitted = pikpakPat.submit(path, magnet);
            if (submitted != null) {
                return submitted;
            }
        }
        OfflineSubmissionRate.awaitTurn();
        JsonNode data = post("fs/add_offline_download", Map.of(
                "path", normalizePath(path),
                "urls", List.of(magnet),
                "tool", cleanConfigValue(tool),
                "delete_policy", deletePolicy()
        ));

        JsonNode tasks = data.path("tasks");
        if (tasks.isArray() && tasks.size() > 0) {
            String id = tasks.get(0).path("id").asText("");
            if (StringUtils.hasText(id)) {
                return id;
            }
        }
        throw new OpenListClientException("OpenList offline task id missing");
    }

    public OpenListStorageStatus storageStatus() {
        OpenListStorageStatus status = readStorageStatus();
        if (status.totalBytes() == null) {
            status = readStorageStatus();
        }
        return status;
    }

    /** 容量按实际目标路径选择存储；禁用、未知或更具体的其它驱动不会回退另一账号。 */
    public OpenListStorageStatus storageStatusForPath(String path) {
        if (pikpakPat != null && pikpakPat.matches(path)) {
            return pikpakPat.storageStatus(path);
        }
        JsonNode selected = storageForPath(path);
        if (selected == null || !"PikPak".equalsIgnoreCase(selected.path("driver").asText())) {
            throw new OpenListClientException("指定入库目标没有可确认的 PikPak 存储");
        }
        JsonNode details = selected.path("mount_details");
        return new OpenListStorageStatus("PikPak", !selected.path("disabled").asBoolean(false)
                && "work".equalsIgnoreCase(selected.path("status").asText()),
                longValue(details, "used_space"), longValue(details, "total_space"), longValue(details, "free_space"));
    }

    private JsonNode storageForPath(String path) {
        if (!StringUtils.hasText(path) || !path.startsWith("/")) {
            throw new OpenListClientException("入库目标路径无效");
        }
        String target = normalizePath(path);
        JsonNode selected = null;
        int longestPrefix = -1;
        int visited = 0;
        Set<String> seenPages = new java.util.HashSet<>();
        for (int page = 1; ; page++) {
            JsonNode root = getRoot("admin/storage/list?page=" + page + "&per_page=100");
            if (!isSuccess(root) || !root.path("data").path("content").isArray()) {
                throw new OpenListClientException("OpenList 存储列表不可读取");
            }
            JsonNode content = root.path("data").path("content");
            if (content.size() == 100 && !seenPages.add(content.toString())) {
                throw new OpenListClientException("OpenList 存储分页未推进，无法确认目标");
            }
            for (JsonNode storage : content) {
                String rawMount = storage.path("mount_path").asText();
                if (!StringUtils.hasText(rawMount) || !rawMount.startsWith("/")) continue;
                String mount = normalizePath(rawMount);
                if ((target.equals(mount) || target.startsWith(mount.equals("/") ? "/" : mount + "/"))
                        && mount.length() > longestPrefix) {
                    selected = storage;
                    longestPrefix = mount.length();
                }
            }
            visited += content.size();
            long total = root.path("data").path("total").asLong(-1);
            if (content.size() < 100 || (total >= 0 && visited >= total)) break;
        }
        return selected;
    }

    public boolean usesPat(String path) { return pikpakPat != null && pikpakPat.matches(path); }

    public void requireOfflineResourceAvailable(String path, String hash) {
        if (usesPat(path)) pikpakPat.requireResourceAvailable(path, hash);
    }

    public void requireOrganizationQueuesQuiet(String path) {
        if (media(path)) return; // 整理沿用调度器的目录认领和下载完成记录。
        if (usesPat(path)) {
            pikpakPat.requireWritersQuiet(path);
        } else {
            requireOrganizationQueuesQuiet();
        }
    }

    /** No credential material leaves this adapter; different cloud roots cannot be assumed disjoint. */
    public record OfflineDirectory(String account, String rootId, String relativePath, String ingestPath) {
        public OfflineDirectory(String account, String rootId, String relativePath) {
            this(account, rootId, relativePath, null);
        }

        public OfflineDirectory withIngestPath(String path) {
            return new OfflineDirectory(account, rootId, relativePath, path);
        }
    }

    public OfflineDirectory offlineDirectoryForPath(String path) {
        if (usesPat(path)) return pikpakPat.offlineDirectory(path);
        JsonNode storage = storageForPath(path);
        if (storage == null || !"PikPak".equalsIgnoreCase(storage.path("driver").asText())
                || storage.path("disabled").asBoolean(false)) {
            return new OfflineDirectory("unknown", "", "/");
        }
        try {
            JsonNode addition = objectMapper.readTree(storage.path("addition").asText("{}"));
            if (addition == null || !addition.isObject()) return new OfflineDirectory("unknown", "", "/");
            String username = addition.path("username").asText("").trim().toLowerCase(java.util.Locale.ROOT);
            JsonNode configuredRoot = addition.path("root_folder_id");
            String rootId = configuredRoot.isTextual() ? configuredRoot.textValue() : "";
            // PikPak 的显式空 root 是账号根；缺失/错误类型/非健康存储仍不证明目录可分离。
            if (configuredRoot.isTextual() && rootId.isEmpty() && "work".equalsIgnoreCase(storage.path("status").asText())) {
                JsonNode rootListing = post("fs/list", Map.of("path", normalizePath(storage.path("mount_path").asText()),
                        "page", 1, "per_page", 1, "refresh", true));
                if (!rootListing.isObject() || !rootListing.path("content").isArray())
                    throw new OpenListClientException("PikPak 账号根目录响应不可确认，保留目录互斥");
                rootId = "/";
            }
            if (username.isBlank()) return new OfflineDirectory("unknown", "", "/");
            String account = java.util.UUID.nameUUIDFromBytes(username.getBytes(StandardCharsets.UTF_8)).toString();
            String mount = normalizePath(storage.path("mount_path").asText());
            String relative = normalizePath(path).substring(mount.equals("/") ? 0 : mount.length());
            return new OfflineDirectory(account, rootId, relative.isEmpty() ? "/" : relative);
        } catch (JsonProcessingException exception) {
            return new OfflineDirectory("unknown", "", "/");
        }
    }


    private OpenListStorageStatus readStorageStatus() {
        JsonNode root = getRoot("admin/storage/list?page=1&per_page=100");
        if (!isSuccess(root)) {
            throw new OpenListClientException("OpenList returned non-success payload: " + message(root));
        }
        JsonNode content = root.path("data").path("content");
        if (!content.isArray()) {
            throw new OpenListClientException("OpenList storage list missing");
        }

        for (JsonNode storage : content) {
            if (!"PikPak".equalsIgnoreCase(storage.path("driver").asText())
                    || storage.path("disabled").asBoolean(false)) {
                continue;
            }
            JsonNode details = storage.path("mount_details");
            return new OpenListStorageStatus(
                    "PikPak",
                    "work".equalsIgnoreCase(storage.path("status").asText()),
                    longValue(details, "used_space"),
                    longValue(details, "total_space"),
                    longValue(details, "free_space")
            );
        }
        throw new OpenListClientException("OpenList PikPak storage missing");
    }

    /** Includes transfer work: a restart must not silently reset upstream capacity to zero. */
    public int unfinishedOfflineTaskCount() {
        int count = 0;
        for (String manager : List.of("offline_download", "offline_download_transfer")) {
            JsonNode root = getRoot("task/" + manager + "/undone");
            if (!isSuccess(root) || !root.path("data").isArray()) {
                throw new OpenListClientException("无法核实 OpenList 遗留离线任务，暂停新提交");
            }
            count += root.path("data").size();
        }
        return pikpakPat == null ? count : count + pikpakPat.unfinishedCount();
    }

    /** Includes every OpenList writer queue, not only download capacity. */
    public void requireOrganizationQueuesQuiet() {
        for (String manager : List.of("offline_download", "offline_download_transfer", "move", "copy", "upload")) {
            JsonNode root = getRoot("task/" + manager + "/undone");
            if (!isSuccess(root) || !root.path("data").isArray() || !root.path("data").isEmpty())
                throw new OpenListClientException("上游写入队列未结清，禁止整理恢复写入");
        }
    }

    /**
     * 查询 OpenList 离线下载任务状态。
     *
     * state 的业务解释和进度打印留给任务编排层处理，本方法只保留上游原始任务快照。
     */
    public OpenListOfflineTaskInfo offlineTaskInfo(String taskId) {
        if (patTask(taskId)) {
            return pikpakPat.task(taskId);
        }
        JsonNode data = post("task/offline_download/info?tid=" + encode(taskId), Map.of());
        return objectMapper.convertValue(data, OpenListOfflineTaskInfo.class);
    }

    public OpenListOfflineTaskInfo offlineTaskInfo(String taskId, Duration requestTimeout) {
        if (patTask(taskId)) {
            return pikpakPat.task(taskId);
        }
        JsonNode data = post("task/offline_download/info?tid=" + encode(taskId), Map.of(), requestTimeout);
        return objectMapper.convertValue(data, OpenListOfflineTaskInfo.class);
    }

    /** One cancel and one staging-directory removal; no retry or remote-stop inference. */
    public String discardTimedOutDownload(String taskId, String targetPath, String tempPath) {
        String parent = normalizePath(targetPath);
        String staging = normalizePath(tempPath);
        String name = staging.substring(staging.lastIndexOf('/') + 1);
        if (!staging.equals(joinPath(parent, name))
                || !name.matches("adult-task-[0-9a-f]{8}-[0-9]{2,}-[a-zA-Z0-9]{1,8}"))
            throw new OpenListClientException("拒绝清理非下载项专属临时目录");
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        String cancel;
        try {
            if (patTask(taskId)) {
                pikpakPat.deleteTask(taskId);
            } else {
                post("task/offline_download/cancel?tid=" + encode(taskId), Map.of(), Duration.ofSeconds(2));
            }
            cancel = "cancel=ACKNOWLEDGED";
        } catch (RuntimeException failure) {
            cancel = "cancel=FAILED(" + discardFailure(failure) + ")";
        }
        try {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) return cancel + "; cleanup=FAILED(budget exhausted); path=" + staging;
            post("fs/remove", Map.of("dir", parent, "names", List.of(name)), Duration.ofNanos(remaining));
            return cancel + "; cleanup=ACKNOWLEDGED; path=" + staging;
        } catch (RuntimeException failure) {
            return cancel + "; cleanup=FAILED(" + discardFailure(failure) + "); path=" + staging;
        }
    }

    private String discardFailure(RuntimeException failure) {
        String message = failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();
        return message.replaceAll("[\\r\\n\\t]", " ").substring(0, Math.min(message.length(), 240));
    }

    /**
     * 触发 OpenList 对离线下载任务执行重试。
     */
    public void retryOfflineTask(String taskId) {
        if (patTask(taskId)) {
            pikpakPat.retry(taskId);
            return;
        }
        postForm("task/offline_download/retry", "tid=" + encode(taskId));
    }

    public void cancelActiveDownload(String taskId) {
        if (pikpakPat == null) throw new OpenListClientException("当前下载服务不可用");
        pikpakPat.cancelActiveDownload(taskId);
    }

    /**
     * Cancel the OpenList task and let the offline tool stop the upstream download.
     */
    public void cancelOfflineTask(String taskId) {
        if (patTask(taskId)) {
            pikpakPat.deleteTask(taskId);
            return;
        }
        post("task/offline_download/cancel?tid=" + encode(taskId), Map.of());
    }

    /**
     * 删除 OpenList 离线下载任务记录；不删除已经保存到文件系统的内容。
     */
    public void deleteOfflineTask(String taskId) {
        if (patTask(taskId)) {
            pikpakPat.deleteTask(taskId);
            return;
        }
        post("task/offline_download/delete_some", List.of(taskId));
    }

    public boolean supportsOfflineTask(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return false;
        }
        if (taskId.startsWith("pat:")) {
            return pikpakPat != null;
        }
        return StringUtils.hasText(cleanConfigValue(properties.getBaseUrl()))
                && StringUtils.hasText(cleanConfigValue(properties.getAuthorization()));
    }

    private boolean patTask(String taskId) {
        if (taskId == null || !taskId.startsWith("pat:")) {
            return false;
        }
        if (pikpakPat == null) {
            throw new OpenListClientException("PikPak PAT 未启用，无法处理任务");
        }
        return true;
    }

    /**
     * 列出单层目录内容，返回结果按文件大小倒序排序，便于优先处理主体视频文件。
     */
    public List<OpenListFileInfo> listFiles(String path) {
        return listFiles(path, false);
    }

    public List<OpenListFileInfo> listFiles(String path, boolean refresh) {
        if (media(path)) return inventory.list(normalizePath(path), refresh);
        return providerFiles(path, refresh);
    }

    // 独立的字幕上传流程使用原提供方 ID，不能把 CD2 路径身份用于覆盖上传。
    public List<OpenListFileInfo> providerFiles(String path, boolean refresh) {
        if (usesPat(path)) return pikpakPat.children(path).stream()
                .map(f -> new OpenListFileInfo(f.name(), f.bytes(), f.directory(), normalizePath(path), f.id(), f.duration(), f.width(), f.height(), f.gcid()))
                .sorted(Comparator.comparing(f -> -(f.size() == null ? 0L : f.size()))).toList();
        JsonNode data = post("fs/list", Map.of(
                "path", normalizePath(path),
                "page", 1,
                "per_page", 0,
                "refresh", refresh
        ));
        JsonNode content = data.path("content");
        if (!content.isArray()) {
            return List.of();
        }

        List<OpenListFileInfo> files = new ArrayList<>();
        for (JsonNode item : content) {
            files.add(new OpenListFileInfo(
                    item.path("name").asText(""),
                    item.path("size").isNumber() ? item.path("size").asLong() : null,
                    item.path("is_dir").asBoolean(item.path("isDir").asBoolean(false)),
                    normalizePath(path)
            ));
        }
        files.sort(Comparator.comparing(file -> Long.MAX_VALUE - (file.size() == null ? 0L : file.size())));
        return files;
    }

    /**
     * 递归查找目录下所有文件，不返回目录自身。
     */
    public List<OpenListFileInfo> findFiles(String path) {
        return findFiles(path, false);
    }

    public List<OpenListFileInfo> findFiles(String path, boolean refresh) {
        if (usesPat(path) && !media(path)) {
            try (var round = pikpakPat.readRound()) { return collectFiles(path, refresh); }
        }
        return collectFiles(path, refresh);
    }

    private List<OpenListFileInfo> collectFiles(String path, boolean refresh) {
        List<OpenListFileInfo> children = listFiles(path, refresh);
        List<OpenListFileInfo> files = new ArrayList<>();
        for (OpenListFileInfo child : children) {
            if (Boolean.TRUE.equals(child.isDir())) {
                files.addAll(collectFiles(joinPath(path, child.name()), refresh));
            } else {
                files.add(child);
            }
        }
        files.sort(Comparator.comparing(file -> Long.MAX_VALUE - (file.size() == null ? 0L : file.size())));
        return files;
    }

    /**
     * 确认 OpenList 目录可用：根路径必须已经存在，根以下层级按需创建。
     */
    public void ensureDirectoryReady(String fullPath, String rootPath) {
        if (usesPat(fullPath)) { pikpakPat.ensureDirectoryReady(fullPath, rootPath); return; }
        String normalizedFullPath = normalizePath(fullPath);
        String normalizedRootPath = normalizePath(rootPath);

        if (!pathExists(normalizedRootPath)) {
            throw new OpenListDirectoryPrepareException(
                    Reason.ROOT_NOT_FOUND,
                    "OpenList root path does not exist: " + normalizedRootPath
            );
        }
        if (normalizedFullPath.equals(normalizedRootPath)) {
            return;
        }

        String rootPrefix = normalizedRootPath.endsWith("/")
                ? normalizedRootPath
                : normalizedRootPath + "/";
        if (!normalizedFullPath.startsWith(rootPrefix)) {
            throw new OpenListDirectoryPrepareException(
                    Reason.PATH_OUTSIDE_ROOT,
                    "OpenList target path is outside root path"
            );
        }
        if (pathExists(normalizedFullPath)) {
            return;
        }

        String currentPath = normalizedRootPath;
        String relativePath = normalizedFullPath.substring(rootPrefix.length());
        for (String segment : relativePath.split("/")) {
            if (!StringUtils.hasText(segment)) {
                continue;
            }
            currentPath = joinPath(currentPath, segment);
            if (pathExists(currentPath)) {
                continue;
            }
            try {
                mkdir(currentPath);
                refreshPath(parentPath(currentPath));
                if (waitUntilPathExists(currentPath)) {
                    continue;
                }
                throw new OpenListDirectoryPrepareException(
                        Reason.TARGET_CREATE_FAILED,
                        "OpenList target directory did not become visible: " + currentPath
                );
            } catch (OpenListDirectoryPrepareException exception) {
                throw exception;
            } catch (OpenListClientException exception) {
                throw new OpenListDirectoryPrepareException(
                        Reason.TARGET_CREATE_FAILED,
                        "OpenList target directory create failed: " + currentPath,
                        exception
                );
            }
        }
    }

    /**
     * 在已知父目录下准备一批直接子目录，并通过父目录清单统一确认全部可见。
     */
    public void ensureChildDirectoriesReady(String parentPath, List<String> childNames) {
        String normalizedParentPath = normalizePath(parentPath);
        Set<String> requiredNames = normalizeChildDirectoryNames(childNames);
        if (requiredNames.isEmpty()) {
            return;
        }

        try {
            createChildDirectories(normalizedParentPath, List.copyOf(requiredNames));
            if (waitUntilChildDirectoriesVisible(normalizedParentPath, requiredNames)) {
                return;
            }
            throw new OpenListDirectoryPrepareException(
                    Reason.TARGET_CREATE_FAILED,
                    "OpenList child directories did not become visible under: " + normalizedParentPath
            );
        } catch (OpenListDirectoryPrepareException exception) {
            throw exception;
        } catch (OpenListClientException exception) {
            throw new OpenListDirectoryPrepareException(
                    Reason.TARGET_CREATE_FAILED,
                    "OpenList child directory prepare failed under: " + normalizedParentPath,
                    exception
            );
        }
    }

    private Set<String> normalizeChildDirectoryNames(List<String> childNames) {
        Set<String> normalizedNames = new LinkedHashSet<>();
        for (String childName : childNames) {
            String normalizedName = childName == null ? "" : childName.trim();
            if (!StringUtils.hasText(normalizedName)
                    || normalizedName.contains("/")
                    || normalizedName.contains("\\")
                    || normalizedName.equals(".")
                    || normalizedName.equals("..")) {
                throw new OpenListDirectoryPrepareException(
                        Reason.PATH_OUTSIDE_ROOT,
                        "OpenList child directory name is invalid: " + childName
                );
            }
            normalizedNames.add(normalizedName);
        }
        return normalizedNames;
    }

    private void createChildDirectories(String parentPath, List<String> childNames) {
        ExecutorService executor = Executors.newFixedThreadPool(
                Math.min(DIRECTORY_CREATE_PARALLELISM, childNames.size())
        );
        try {
            List<Future<Void>> futures = executor.invokeAll(childNames.stream()
                    .<Callable<Void>>map(name -> () -> {
                        mkdir(joinPath(parentPath, name));
                        return null;
                    })
                    .toList());
            for (Future<Void> future : futures) {
                try {
                    future.get();
                } catch (ExecutionException exception) {
                    Throwable cause = exception.getCause();
                    if (cause instanceof OpenListClientException clientException) {
                        throw clientException;
                    }
                    throw new OpenListClientException("OpenList child directory create failed", cause);
                }
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new OpenListDirectoryPrepareException(
                    Reason.TARGET_CREATE_FAILED,
                    "OpenList child directory prepare interrupted",
                    exception
            );
        } finally {
            executor.shutdownNow();
        }
    }

    private boolean waitUntilChildDirectoriesVisible(String parentPath, Set<String> requiredNames) {
        int attempts = 3;
        for (int index = 0; index < attempts; index++) {
            if (visibleDirectoryNames(parentPath).containsAll(requiredNames)) {
                return true;
            }
            if (index < attempts - 1) {
                sleep(Duration.ofMillis(300));
            }
        }
        return false;
    }

    private Set<String> visibleDirectoryNames(String parentPath) {
        return listFiles(parentPath, true).stream()
                .filter(file -> Boolean.TRUE.equals(file.isDir()))
                .map(OpenListFileInfo::name)
                .collect(LinkedHashSet::new, Set::add, Set::addAll);
    }

    /**
     * 确认绝对路径的完整目录层级可用；首级目录视为 OpenList 存储根，根以下层级按需创建。
     */
    public void ensureDirectoryHierarchy(String fullPath) {
        String normalizedFullPath = normalizePath(fullPath);
        String storageRoot = Arrays.stream(normalizedFullPath.split("/"))
                .filter(StringUtils::hasText)
                .findFirst()
                .map(segment -> "/" + segment)
                .orElse("/");
        ensureDirectoryReady(normalizedFullPath, storageRoot);
    }
    /** A read round must end before any CD2 mutation or visibility retry. */
    public PikPakPatClient.ReadRound identityRound() {
        return pikpakPat == null ? null : pikpakPat.readRound();
    }

    public String organizationDirectoryId(String path) {
        return pikpakPat.directoryId(path);
    }

    /** Only official PikPak identity leaves this boundary; signed download URLs never do. */
    public record FileIdentity(String providerFileId, String gcid, long bytes, String path) { }

    /** 只供 Adult 移动冲突仲裁。列表项的 ID 必须能独立回查到同一父目录与文件。 */
    public FileIdentity readAdultChild(String path) {
        if (!usesAdultPat(path)) throw new OpenListClientException("Adult 文件不属于原账号");
        int slash = path.lastIndexOf('/');
        String parent = pikpakPat.directoryId(path.substring(0, slash));
        if (parent == null || parent.isBlank()) throw new OpenListClientException("PAT 父目录身份不明");
        var listed = pikpakPat.fileAtPath(path);
        if (listed == null) return null;
        var child = pikpakPat.fileById(path, listed.id());
        if (child == null || child.directory() || !listed.completed() || !child.completed()
                || !parent.equals(child.parentId()) || !parent.equals(listed.parentId())
                || !path.substring(slash + 1).equals(child.name()) || child.bytes() != listed.bytes()
                || !java.util.Objects.equals(child.gcid(), listed.gcid()))
            throw new OpenListClientException("PAT 父子身份不符");
        return new FileIdentity(child.id(), child.gcid(), child.bytes(), path);
    }

    /** Null means positively absent, never malformed identity or failed observation. */
    public FileIdentity readIdentity(String path) {
        if (usesPat(path)) {
            var file = pikpakPat.fileAtPath(path);
            if (file == null) return null;
            if (file.directory() || !file.completed()) throw new OpenListClientException("PAT 文件身份为目录或文件尚未完成");
            return new FileIdentity(file.id(), file.gcid(), file.bytes(), path);
        }
        if (path == null || !path.equals(normalizePath(path)) || path.contains("\\")
                || Arrays.stream(path.split("/", -1)).anyMatch(part -> part.equals(".") || part.equals("..")))
            throw new OpenListClientException("文件身份路径无效");
        // Do not use post(), whose generic upstream error can include signed URLs.
        JsonNode root;
        try {
            validateConfiguration();
            HttpRequest request = requestBuilder("fs/get").header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(writeJson(Map.of("path", path, "refresh", true)))).build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) throw new OpenListClientException("文件身份读取失败");
            root = objectMapper.readTree(response.body());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new OpenListClientException("文件身份读取中断");
        } catch (IOException | RuntimeException unavailable) {
            throw new OpenListClientException("文件身份读取失败");
        }
        if (!isSuccess(root)) {
            String error = message(root).toLowerCase(java.util.Locale.ROOT);
            if (root != null && (root.path("code").asInt() == 404
                    || root.path("code").asInt() == 500 && (error.equals("object not found")
                    || error.equals("file not found") || error.contains("failed get")
                    && (error.contains("object not found") || error.contains("file not found"))))) return null;
            throw new OpenListClientException("文件身份读取失败");
        }
        return parseIdentity(path, root.path("data"));
    }

    static FileIdentity parseIdentity(String path, JsonNode data) {
        try {
            String name = path.substring(path.lastIndexOf('/') + 1);
            if (name.isEmpty() || !name.equals(data.path("name").asText())
                    || (data.has("path") && !path.equals(data.path("path").asText()))
                    || !data.path("is_dir").isBoolean() || data.path("is_dir").booleanValue()
                    || !data.path("size").isIntegralNumber() || !data.path("size").canConvertToLong()
                    || data.path("size").longValue() <= 0) throw new IllegalArgumentException();
            String gcid = data.path("hash_info").path("gcid").asText("");
            if (!gcid.matches("[a-fA-F0-9]{40}")) throw new IllegalArgumentException();
            URI url = URI.create(data.path("raw_url").asText(""));
            String host = url.getHost() == null ? "" : url.getHost().toLowerCase(java.util.Locale.ROOT);
            if (!"https".equalsIgnoreCase(url.getScheme()) || url.getRawUserInfo() != null
                    || (url.getPort() != -1 && url.getPort() != 443) || url.getRawFragment() != null
                    || !(host.endsWith(".mypikpak.net") || host.endsWith(".mypikpak.com")))
                throw new IllegalArgumentException();
            String id = null;
            for (String parameter : (url.getRawQuery() == null ? "" : url.getRawQuery()).split("&", -1)) {
                String[] pair = parameter.split("=", 2);
                String key = java.net.URLDecoder.decode(pair[0], StandardCharsets.UTF_8);
                if (!key.equals("fileid")) continue;
                if (id != null || pair.length != 2) throw new IllegalArgumentException();
                id = java.net.URLDecoder.decode(pair[1], StandardCharsets.UTF_8);
                if (!id.matches("[A-Za-z0-9_-]{1,256}")) throw new IllegalArgumentException();
            }
            if (id == null) throw new IllegalArgumentException();
            return new FileIdentity(id, gcid.toLowerCase(java.util.Locale.ROOT), data.path("size").longValue(), path);
        } catch (RuntimeException invalid) {
            // Neither the raw URL, parser exception nor response body may enter logs or the journal.
            throw new OpenListClientException("缺少可信 PikPak 文件身份");
        }
    }

    /** Alternative releases require a fresh, complete empty target; malformed listings are unknown. */
    public void requireEmptyAlternativeTarget(String path) {
        if (media(path)) {
            if (inventory.directoryId(path) == null || inventory.list(path, true).isEmpty()) return;
            throw new OpenListClientException("CD2 替代发布目录非空");
        }
        if (usesPat(path)) {
            if (pikpakPat.directoryId(path) == null || pikpakPat.children(path).isEmpty()) return;
            throw new OpenListClientException("PAT 替代发布目录非空");
        }
        if (!pathExists(path)) return;
        JsonNode data = post("fs/list", Map.of("path", normalizePath(path), "page", 1, "per_page", 0, "refresh", true));
        JsonNode total = data.path("total");
        JsonNode content = data.path("content");
        if (total.isIntegralNumber() && total.canConvertToLong() && total.longValue() == 0
                && data.has("content") && (content.isNull() || content.isArray() && content.isEmpty())) return;
        throw new OpenListClientException("替代发布目录非空或响应不可确认，禁止覆盖或重放");
    }

    /**
     * 判断路径是否存在。OpenList 以非 200 业务码表示不存在时返回 false。
     */
    public boolean pathExists(String path) {
        if (usesPat(path)) {
            return pikpakPat.directoryId(path) != null;
        }
        JsonNode root = postRoot("fs/get", Map.of("path", normalizePath(path)));
        if (isSuccess(root)) {
            return true;
        }
        if (isNotFound(root)) {
            return false;
        }
        log.warn(
                "OpenList path check returned non-success code={} message={}",
                root == null ? null : root.path("code").asInt(-1),
                message(root)
        );
        throw new OpenListClientException("OpenList path check failed: " + message(root));
    }

    /**
     * 创建目录；OpenList 返回“已存在”时视为成功，保证路径准备操作幂等。
     */
    public void mkdir(String path) {
        if (usesPat(path)) {
            String normalized = normalizePath(path);
            int separator = normalized.lastIndexOf('/');
            pikpakPat.ensureDirectoryReady(normalized, normalized.substring(0, separator));
            return;
        }
        JsonNode root = postRoot("fs/mkdir", Map.of("path", normalizePath(path)));
        if (!isSuccess(root) && !message(root).contains("exist") && !message(root).contains("已存在")) {
            throw new OpenListClientException("OpenList mkdir failed: " + message(root));
        }
    }

    /**
     * 将同一来源目录下的一组文件移动到目标目录。
     */
    public void move(String srcDir, String dstDir, List<String> names) {
        if (names.isEmpty()) {
            return;
        }
        post("fs/move", Map.of(
                "src_dir", normalizePath(srcDir),
                "dst_dir", normalizePath(dstDir),
                "names", names
        ));
    }

    /**
     * 在同一目录内批量重命名文件。
     */
    public void batchRename(String srcDir, Map<String, String> renameMap) {
        if (renameMap.isEmpty()) {
            return;
        }
        List<Map<String, String>> renameObjects = renameMap.entrySet().stream()
                .map(entry -> Map.of("src_name", entry.getKey(), "new_name", entry.getValue()))
                .toList();
        post("fs/batch_rename", Map.of(
                "src_dir", normalizePath(srcDir),
                "rename_objects", renameObjects
        ));
    }

    /**
     * 删除同一目录下的一组文件或空目录。
     */
    public void remove(String dir, List<String> names) {
        if (names.isEmpty()) {
            return;
        }
        post("fs/remove", Map.of(
                "dir", normalizePath(dir),
                "names", names
        ));
    }

    /**
     * 通过 OpenList 文件上传 API 将本地文件写入指定远端路径。
     */
    public void uploadFile(Path localFile, String remotePath, boolean overwrite) {
        if (usesPat(remotePath)) { pikpakPat.uploadFile(localFile, remotePath, overwrite); return; }
        validateConfiguration();
        String normalizedRemotePath = normalizePath(remotePath);
        for (int attempt = 1; attempt <= MAX_UPLOAD_DNS_ATTEMPTS; attempt++) {
            try {
                HttpRequest request = requestBuilder("fs/put")
                        .header("Content-Type", "application/octet-stream")
                        .header("File-Path", encodeHeaderValue(normalizedRemotePath))
                        .header("Overwrite", Boolean.toString(overwrite))
                        .PUT(HttpRequest.BodyPublishers.ofFile(localFile))
                        .build();
                JsonNode root = send(request, "fs/put");
                if (isSuccess(root)) {
                    return;
                }
                String upstreamMessage = message(root);
                if (isRetryableUploadDnsFailure(upstreamMessage) && attempt < MAX_UPLOAD_DNS_ATTEMPTS) {
                    log.warn(
                            "OpenList upload DNS failure; retrying path={} attempt={}/{} message={}",
                            normalizedRemotePath,
                            attempt,
                            MAX_UPLOAD_DNS_ATTEMPTS,
                            upstreamMessage
                    );
                    sleepUploadRetry(Duration.ofSeconds(attempt));
                    continue;
                }
                log.warn(
                        "OpenList returned non-success payload action=fs/put path={} code={} message={}",
                        normalizedRemotePath,
                        root == null ? null : root.path("code").asInt(-1),
                        upstreamMessage
                );
                throw new OpenListClientException("OpenList upload failed: " + upstreamMessage);
            } catch (IOException exception) {
                throw new OpenListClientException("OpenList upload body prepare failed: " + localFile, exception);
            }
        }
        throw new OpenListClientException("OpenList upload failed after DNS retries");
    }

    /** 只替换预览已授权的 PAT 对象，不回退到按名称覆盖。 */
    public void replaceFile(Path localFile, String remotePath, String expectedId) {
        if (!usesPat(remotePath)) throw new OpenListClientException("目标不支持 PAT 身份核验，未替换字幕");
        pikpakPat.replaceFile(localFile, remotePath, expectedId);
    }

    /** 跨格式替换：新旧文件须在同一 PAT 媒体目录，旧对象按预览身份回收。 */
    public void replaceSubtitle(Path localFile, String newPath, String oldPath, String expectedId) {
        if (!usesPat(newPath) || !usesPat(oldPath)) throw new OpenListClientException("目标不支持 PAT 身份核验，未替换字幕");
        pikpakPat.replaceSubtitle(localFile, newPath, oldPath, expectedId);
    }

    public void readSubtitle(String remotePath, String expectedId, Path destination) {
        if (!usesPat(remotePath)) throw new OpenListClientException("目标不支持 PAT 内容核验，未替换字幕");
        pikpakPat.readSubtitle(remotePath, expectedId, destination);
    }

    public void releaseUploadReceipts() {
        if (pikpakPat != null) pikpakPat.releaseUploadReceipts();
    }

    /** PAT cleanup is confirmed per receipt; OpenList retains its legacy batch-delete behavior. */
    public boolean cleanupUploadedFile(String remotePath) {
        if (usesPat(remotePath)) return pikpakPat.cleanupUploadedFile(remotePath);
        String path = normalizePath(remotePath);
        int slash = path.lastIndexOf('/');
        remove(path.substring(0, slash), List.of(path.substring(slash + 1)));
        return true;
    }

    /**
     * 拼接 OpenList 路径片段，并保持结果为规范化绝对路径。
     */
    public String joinPath(String base, String segment) {
        String normalizedBase = normalizePath(base);
        String cleanSegment = segment == null ? "" : segment.replace("\\", "/");
        while (cleanSegment.startsWith("/")) {
            cleanSegment = cleanSegment.substring(1);
        }
        return normalizedBase.endsWith("/") ? normalizedBase + cleanSegment : normalizedBase + "/" + cleanSegment;
    }

    /**
     * 规范化 OpenList 路径：去除多余斜杠、补齐开头斜杠，并移除非根路径末尾斜杠。
     */
    public String normalizePath(String path) {
        String normalized = StringUtils.hasText(path) ? path.trim().replace("\\", "/") : "/";
        normalized = normalized.replaceAll("/{2,}", "/");
        if (!normalized.startsWith("/")) {
            normalized = "/" + normalized;
        }
        if (normalized.length() > 1 && normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }

    private JsonNode post(String action, Object body) {
        return post(action, body, timeout());
    }

    private JsonNode post(String action, Object body, Duration requestTimeout) {
        JsonNode root = postRoot(action, body, requestTimeout);
        if (!isSuccess(root)) {
            log.warn(
                    "OpenList returned non-success payload action={} code={} message={}",
                    action,
                    root == null ? null : root.path("code").asInt(-1),
                    message(root)
            );
            throw new OpenListClientException("OpenList returned non-success payload: " + message(root));
        }
        JsonNode data = root.get("data");
        return data == null || data.isNull() ? objectMapper.createObjectNode() : data;
    }

    private JsonNode getRoot(String action) {
        validateConfiguration();
        HttpRequest request = requestBuilder(action).GET().build();
        return send(request, action);
    }

    private void refreshPath(String path) {
        try {
            JsonNode root = postRoot("fs/list", Map.of(
                    "path", normalizePath(path),
                    "page", 1,
                    "per_page", 1,
                    "refresh", true
            ));
            if (!isSuccess(root)) {
                log.warn("OpenList refresh path returned non-success path={} message={}", path, message(root));
            }
        } catch (OpenListClientException exception) {
            log.warn("OpenList refresh path failed path={}", path, exception);
        }
    }

    private JsonNode postRoot(String action, Object body) {
        return postRoot(action, body, timeout());
    }

    private JsonNode postRoot(String action, Object body, Duration requestTimeout) {
        validateConfiguration();
        HttpRequest request = requestBuilder(action).timeout(requestTimeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(writeJson(body)))
                .build();
        return send(request, action);
    }

    private JsonNode postForm(String action, String body) {
        validateConfiguration();
        HttpRequest request = requestBuilder(action)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        JsonNode root = send(request, action);
        if (!isSuccess(root)) {
            log.warn(
                    "OpenList returned non-success payload action={} code={} message={}",
                    action,
                    root == null ? null : root.path("code").asInt(-1),
                    message(root)
            );
            throw new OpenListClientException("OpenList returned non-success payload: " + message(root));
        }
        return root.path("data");
    }

    private HttpRequest.Builder requestBuilder(String action) {
        String baseUrl = cleanConfigValue(properties.getBaseUrl()).replaceAll("/+$", "");
        String normalizedAction = action.startsWith("/") ? action.substring(1) : action;
        return HttpRequest.newBuilder(URI.create(baseUrl + "/api/" + normalizedAction))
                .timeout(timeout())
                .header("Authorization", cleanConfigValue(properties.getAuthorization()));
    }

    private JsonNode send(HttpRequest request, String action) {
        try {
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                log.warn(
                        "OpenList request returned non-success status action={} status={} body={}",
                        action,
                        response.statusCode(),
                        truncateForLog(response.body())
                );
                throw new OpenListClientException("OpenList returned non-success status for " + action);
            }
            return objectMapper.readTree(response.body());
        } catch (HttpTimeoutException exception) {
            throw new OpenListClientException(
                    "OpenList 请求超时: " + action + " 超过 " + request.timeout().orElse(timeout())
                            + "；操作结果未确认",
                    exception
            );
        } catch (IOException exception) {
            throw new OpenListClientException(
                    "OpenList request failed for " + action + " ("
                            + exception.getClass().getSimpleName() + ": " + exception.getMessage() + ")",
                    exception
            );
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new OpenListClientException("OpenList request interrupted for " + action, exception);
        }
    }

    private String writeJson(Object body) {
        try {
            return objectMapper.writeValueAsString(body);
        } catch (JsonProcessingException exception) {
            throw new OpenListClientException("OpenList request serialization failed", exception);
        }
    }

    private boolean isSuccess(JsonNode root) {
        return root != null && root.path("code").asInt(-1) == 200;
    }

    private boolean isNotFound(JsonNode root) {
        String normalizedMessage = message(root).toLowerCase();
        return NOT_FOUND_KEYWORDS.stream().anyMatch(normalizedMessage::contains);
    }

    private String message(JsonNode root) {
        return root == null ? "" : root.path("message").asText("");
    }

    private Long longValue(JsonNode parent, String field) {
        JsonNode value = parent.path(field);
        return value.isIntegralNumber() ? value.asLong() : null;
    }

    private boolean waitUntilPathExists(String path) {
        int attempts = 3;
        for (int index = 0; index < attempts; index++) {
            if (pathExists(path)) {
                return true;
            }
            if (index < attempts - 1) {
                sleep(Duration.ofMillis(300));
            }
        }
        return false;
    }

    private String parentPath(String path) {
        String normalized = normalizePath(path);
        int index = normalized.lastIndexOf('/');
        return index <= 0 ? "/" : normalized.substring(0, index);
    }

    private void sleep(Duration duration) {
        try {
            Thread.sleep(duration.toMillis());
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new OpenListDirectoryPrepareException(
                    Reason.TARGET_CREATE_FAILED,
                    "OpenList directory prepare interrupted",
                    exception
            );
        }
    }

    private boolean isRetryableUploadDnsFailure(String upstreamMessage) {
        String normalizedMessage = upstreamMessage == null ? "" : upstreamMessage.toLowerCase();
        return normalizedMessage.contains("no such host")
                || normalizedMessage.contains("temporary failure in name resolution");
    }

    private void sleepUploadRetry(Duration duration) {
        try {
            Thread.sleep(duration.toMillis());
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new OpenListClientException("OpenList upload retry interrupted", exception);
        }
    }

    private String truncateForLog(String value) {
        if (value == null) {
            return value;
        }
        String normalized = value.replaceAll("[\\r\\n\\t]+", " ");
        return normalized.length() <= MAX_LOG_BODY_LENGTH
                ? normalized
                : normalized.substring(0, MAX_LOG_BODY_LENGTH);
    }

    private void validateConfiguration() {
        if (!StringUtils.hasText(cleanConfigValue(properties.getBaseUrl()))
                || !StringUtils.hasText(cleanConfigValue(properties.getAuthorization()))) {
            throw new OpenListClientException("OpenList configuration is incomplete");
        }
    }

    private String offlineTool() {
        return cleanConfigValue(properties.getOfflineTool());
    }

    private String deletePolicy() {
        return cleanConfigValue(properties.getDeletePolicy());
    }

    private Duration timeout() {
        return properties.getTimeout();
    }

    private String timeoutHint() {
        Duration configuredTimeout = timeout();
        long millis = configuredTimeout.toMillis();
        String value = millis % 1000 == 0
                ? configuredTimeout.toSeconds() + "s"
                : millis + "ms";
        return "MEDIANEXUS_OPENLIST_TIMEOUT=" + value;
    }

    private String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private String encodeHeaderValue(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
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
