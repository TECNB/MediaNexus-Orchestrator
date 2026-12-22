package com.medianexus.orchestrator.integration.smartstrm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.medianexus.orchestrator.config.SmartStrmProperties;
import com.medianexus.orchestrator.integration.autosymlink.AutoSymlinkClientException.NotSubmitted;
import com.medianexus.orchestrator.integration.emby.EmbyClient;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 提交与完成分离：任务结束后核验指定输出子树，通知精确路径；写入与通知均不重放。 */
@Component
public class SmartStrmGeneration {
    private static final Logger log = LoggerFactory.getLogger(SmartStrmGeneration.class);
    private final SmartStrmClient client;
    private final SmartStrmAccountClient accounts;
    private final SmartStrmOutputs outputs;
    private final SmartStrmProperties properties;
    private final EmbyClient emby;
    private final ScheduledExecutorService observer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "smartstrm-completion"); thread.setDaemon(true); return thread;
    });
    private final Map<String, Observation> pending = new ConcurrentHashMap<>();
    private String lastNativeAnimeCompletion;
    private Map<String, String> nativeAnimeStable;

    /** 原生定时及 QAS 更新不会进入 Java 提交入口；仅观察完成结果，不再发起生成。 */
    @Scheduled(fixedDelay = 15000, initialDelay = 15000)
    public void observeNativeAnime() {
        if (!isEnabled()) return;
        synchronized (pending) {
            if (pending.containsKey("Quark-Anime")) return;
            try {
                JsonNode task = client.tasks().path("Quark-Anime");
                if (!task.path("running").isBoolean() || task.path("running").asBoolean()
                        || !task.path("config").path("storage_path").asText().equals("/Anime")) return;
                String completed = lastCompletion(client.taskLog("Quark-Anime"));
                if (completed.isEmpty() || completed.equals(lastNativeAnimeCompletion)) return;
                Path output = Path.of(properties.getOutputAliasRoot()).resolve("Quark-Anime");
                Map<String, String> current = snapshot(output);
                if (!current.equals(nativeAnimeStable)) { nativeAnimeStable = current; return; }
                var expected = reconcile(current.keySet());
                lastNativeAnimeCompletion = completed;
                nativeAnimeStable = null;
                notifyChunks(current.keySet().stream().filter(p -> p.endsWith(".strm")).sorted().toList(), emby::notifyMediaCreated);
                verifySubtitles(expected, System.nanoTime() + properties.getCompletionTimeout().toNanos());
            } catch (RuntimeException unavailable) {
                nativeAnimeStable = null;
                log.warn("SmartStrm native anime completion unavailable; no write replayed");
            }
        }
    }

    public SmartStrmGeneration(SmartStrmClient client, SmartStrmAccountClient accounts, SmartStrmOutputs outputs,
            SmartStrmProperties properties, EmbyClient emby) {
        this.client = client; this.accounts = accounts; this.outputs = outputs; this.properties = properties; this.emby = emby;
    }
    public boolean isEnabled() { return client.isEnabled(); }

    public void submit(String uuid, JsonNode request) {
        ObjectNode form = preflight(() -> accounts.readConfiguration(uuid));
        ObjectNode task = preflight(() -> configuredRun(uuid, request, form));
        start(uuid, form, task);
    }

    /** Published manifests own verification and notification; never notify an unverified directory snapshot. */
    public void submitPublished(String uuid, JsonNode request) {
        ObjectNode task = preflight(() -> {
            ObjectNode form = accounts.readConfiguration(uuid);
            ObjectNode run = configuredRun(uuid, request, form);
            outputs.verify(uuid, form.path("symlink_dir").asText());
            return run;
        });
        client.run(task);
    }

    public void requirePilotBinding(String uuid, String source, String output) {
        ObjectNode form = accounts.readConfiguration(uuid);
        if (!source.equals(form.path("media_dir").asText()) || !output.equals(form.path("symlink_dir").asText())
                || form.path("sync_scheduled").asBoolean())
            throw SmartStrmClient.failure("rclone 试点绑定须使用指定本地源、同一正式输出且不启用常规扫描");
        outputs.verify(uuid, output);
    }

    /** Each invocation includes exactly one published file's parent and basename. */
    public void submitPilotFile(String uuid, String source, String output, Path file) {
        ObjectNode task = preflight(() -> {
            requirePilotBinding(uuid, source, output);
            ObjectNode form = accounts.readConfiguration(uuid);
            if (!file.isAbsolute() || !file.normalize().equals(file) || !file.startsWith(Path.of(source))
                    || file.equals(Path.of(source))) throw SmartStrmClient.failure("rclone 试点文件超出登记源");
            ObjectNode request = form.objectNode().put("media_dir", file.getParent().toString()).put("metadata_copyer", false);
            ObjectNode run = configuredRun(uuid, request, form);
            var plugins = (ObjectNode) run.path("plugins");
            if (plugins.path("skip_keyword").path("enabled").asBoolean())
                throw SmartStrmClient.failure("rclone 试点不能覆盖既有文件过滤规则");
            // SmartSTRM v0.5.1 uses Python regex and splits keywords on commas.
            String name = file.getFileName().toString();
            String regex = "^(?!" + name.replaceAll("([\\\\.\\[\\]{}()*+?^$|])", "\\\\$1")
                    .replace(",", "\\x2c") + "$).+$";
            plugins.putObject("skip_keyword").put("enabled", true).put("regex_mode", true)
                    .put("filter_mode", false).put("only_dir", false).put("keywords", regex);
            return run;
        });
        client.run(task);
    }

    /** Check the generator's own directory view, not only the host FUSE stat cache. */
    public void requirePublishedSources(String uuid, Map<String, Long> mountedFiles) {
        ObjectNode form = accounts.readConfiguration(uuid);
        Path root = Path.of(form.path("media_dir").asText());
        Map<Path, Map<String, Long>> parents = new HashMap<>();
        mountedFiles.forEach((name, bytes) -> {
            Path source = Path.of(name);
            if (!source.isAbsolute() || !source.equals(source.normalize()) || !source.startsWith(root)
                    || source.equals(root) || bytes == null || bytes <= 0)
                throw SmartStrmClient.failure("正式源清单不在任务根内");
            parents.computeIfAbsent(source.getParent(), ignored -> new HashMap<>()).put(source.getFileName().toString(), bytes);
        });
        parents.forEach((parent, expected) -> {
            String relative = "/" + root.relativize(parent).toString();
            JsonNode listed = client.browse(uuid, relative);
            if (!listed.path("success").asBoolean() || !listed.path("files").isArray())
                throw SmartStrmClient.failure("SmartStrm 正式源目录尚不可见");
            Map<String, Long> observed = new HashMap<>();
            for (JsonNode file : listed.path("files")) {
                JsonNode size = file.path("size");
                if (size.isIntegralNumber() && observed.put(file.path("name").asText(), size.asLong()) != null)
                    throw SmartStrmClient.failure("SmartStrm 正式源目录存在重复文件");
            }
            expected.forEach((name, bytes) -> {
                if (!bytes.equals(observed.get(name))) throw SmartStrmClient.failure("SmartStrm 正式源文件尚未完整可见");
            });
        });
    }

    private ObjectNode configuredRun(String uuid, JsonNode request, ObjectNode form) {
        if (request == null || !request.isObject()) throw SmartStrmClient.failure("SmartStrm 运行请求必须是 JSON 对象");
        String root = form.path("media_dir").asText().replaceAll("/+$", "");
        String media = request.path("media_dir").asText();
        if (!media.equals(root) && !media.startsWith(root + "/")) throw SmartStrmClient.failure("SmartStrm 扫描路径超出原任务根");
        String relative = media.substring(root.length());
        if (java.util.Arrays.stream(relative.split("/")).anyMatch(part -> part.equals("..") || part.equals(".")))
            throw SmartStrmClient.failure("SmartStrm 扫描路径不能包含相对跳转");
        if (!Path.of(media).isAbsolute() || !Path.of(media).toString().equals(media))
            throw SmartStrmClient.failure("SmartStrm 扫描路径格式无效");
        ObjectNode runForm = form.deepCopy();
        // 字幕上传可临时启用元数据复制，不修改已核验的任务基础配置。
        for (String field : List.of("symlink_creator", "metadata_copyer")) {
            if (request.has(field)) {
                if (!request.path(field).isBoolean()) throw SmartStrmClient.failure("SmartStrm 运行开关必须为布尔值");
                runForm.set(field, request.get(field));
            }
        }
        for (String field : List.of("symlink_ext", "metadata_ext", "symlink_size")) {
            if (request.has(field)) {
                if (!request.path(field).isTextual()) throw SmartStrmClient.failure("SmartStrm 运行过滤配置必须为字符串");
                runForm.set(field, request.get(field));
            }
        }
        ObjectNode task = runForm.objectNode().put("name", uuid).put("storage_path", relative.isEmpty() ? "/" : relative)
                .put("incremental", true).put("keep_local_asset", true).put("dir_time_check", false);
        task.set("plugins", runtimePlugins(uuid, runForm));
        if (request.has("media_exclude_regex")) {
            String pattern = request.path("media_exclude_regex").asText();
            if (pattern.isBlank() || pattern.length() > 1024) throw SmartStrmClient.failure("媒体排除规则无效");
            java.util.regex.Pattern.compile(pattern);
            var plugins = (ObjectNode) task.path("plugins");
            var existing = plugins.path("skip_keyword");
            if (existing.path("enabled").asBoolean(false))
                throw SmartStrmClient.failure("已有文件名筛选规则，不能覆盖本次媒体排除规则");
            plugins.putObject("skip_keyword").put("enabled", true).put("regex_mode", true)
                    .put("filter_mode", false).put("only_dir", false).put("keywords", pattern);
        }
        return task;
    }

    private ObjectNode runtimePlugins(String uuid, ObjectNode form) {
        ObjectNode plugins = ((ObjectNode) accounts.taskConfiguration(uuid, form).path("plugins")).deepCopy();
        ObjectNode filter = (ObjectNode) plugins.path("scan_filter");
        filter.put("media_ext", com.medianexus.orchestrator.service.VideoFileExtensions
                .includeLtxSuffixes(filter.path("media_ext").asText()));
        return plugins;
    }

    /** 原生夸克动漫仍使用同一存储；仅观察实际扫描的输出子树并通知 Emby。 */
    public void submitQuarkAnime(String savePath) {
        ObjectNode task = preflight(() -> {
            JsonNode entry = client.tasks().path("Quark-Anime");
            JsonNode config = entry.path("config");
            String root = config.path("storage_path").asText();
            if (!entry.path("running").isBoolean() || entry.path("running").asBoolean()
                    || !root.equals("/Anime") || !config.path("storage").asText().equals("QuarkTV")
                    || savePath == null || !(savePath.equals(root) || savePath.startsWith(root + "/"))
                    || !Path.of(savePath).normalize().toString().equals(savePath))
                throw SmartStrmClient.failure("夸克动漫任务或扫描路径无效");
            return ((ObjectNode) config).deepCopy().put("name", "Quark-Anime")
                    .put("storage_path", savePath).put("incremental", true).put("keep_local_asset", true);
        });
        Path output = preflight(() -> Path.of(properties.getOutputAliasRoot()).resolve("Quark-Anime")
                .resolve(savePath.substring("/Anime".length()).replaceFirst("^/", "")));
        startAtOutput("Quark-Anime", output, task);
    }

    /** Java 是迁移任务唯一调度者；不接管无 legacy_form 的 Quark 等既有任务。 */
    @Scheduled(cron = "${medianexus.smartstrm.sync-cron}", zone = "${medianexus.smartstrm.sync-zone}")
    public void synchronizeAll() {
        if (!isEnabled()) return;
        for (String uuid : accounts.migratedTaskIds()) {
            try {
                ObjectNode form = accounts.readConfiguration(uuid);
                if (!form.path("sync_enabled").asBoolean() || !form.path("sync_scheduled").asBoolean()) continue;
                ObjectNode task = form.objectNode().put("name", uuid).put("storage_path", "/")
                        .put("incremental", false).put("keep_local_asset", true).put("dir_time_check", false);
                task.set("plugins", runtimePlugins(uuid, form));
                start(uuid, form, task);
            } catch (RuntimeException unavailable) {
                log.warn("SmartStrm scheduled synchronization unavailable task={} reason={}; no write replayed",
                        uuid, unavailable.getMessage());
            }
        }
    }

    private void start(String uuid, ObjectNode form, ObjectNode task) {
        Path output = preflight(() -> outputs.verify(uuid, form.path("symlink_dir").asText())
                .resolve(task.path("storage_path").asText().replaceFirst("^/", "")));
        startAtOutput(uuid, output, task);
    }

    private void startAtOutput(String uuid, Path output, ObjectNode task) {
        synchronized (pending) {
            Observation observation = preflight(() -> {
                if (properties.getCompletionTimeout() == null || properties.getCompletionTimeout().isNegative() || properties.getCompletionTimeout().isZero()
                        || properties.getPollInterval() == null || properties.getPollInterval().toMillis() < 1)
                    throw SmartStrmClient.failure("SmartStrm 完成观察时间配置无效");
                // 同名任务共享一个观察者；多个路径运行排队时合并核验范围，不丢弃后续字幕／入库请求。
                Map<String, String> before = snapshot(output);
                String baselineLog = client.taskLog(uuid);
                Observation current = pending.get(uuid);
                if (current == null) {
                    if (pending.size() >= 128) throw SmartStrmClient.failure("SmartStrm 完成观察容量已满，未提交");
                    current = new Observation(System.nanoTime() + properties.getCompletionTimeout().toNanos(), baselineLog);
                }
                if (!current.before.containsKey(output) && current.before.size() >= 128)
                    throw SmartStrmClient.failure("SmartStrm 完成观察路径容量已满，未提交");
                current.before.putIfAbsent(output, before);
                current.idlePolls = 0;
                current.lastIdle = null;
                current.submissions++;
                pending.put(uuid, current);
                return current;
            });
            // Never translate failures during run or completion scheduling into an unsent result.
            try {
                client.run(task);
            } finally {
                if (!observation.scheduled) { observation.scheduled = true; schedule(uuid); }
            }
        }
    }

    private static <T> T preflight(Supplier<T> check) {
        try {
            return check.get();
        } catch (RuntimeException failure) {
            throw new NotSubmitted(failure);
        }
    }

    private void schedule(String uuid) {
        observer.schedule(() -> poll(uuid), properties.getPollInterval().toMillis(), TimeUnit.MILLISECONDS);
    }

    private void poll(String uuid) {
        synchronized (pending) { pollTask(uuid); }
    }

    private void pollTask(String uuid) {
        Observation observation = pending.get(uuid);
        if (observation == null) return;
        try {
            JsonNode running = client.tasks().path(uuid).path("running");
            if (!running.isBoolean()) throw SmartStrmClient.failure("SmartStrm 运行状态无法核验");
            if (running.asBoolean()) {
                observation.idlePolls = 0;
                observation.lastIdle = null;
            } else {
                Map<String, String> current = new HashMap<>();
                observation.before.keySet().forEach(output -> current.putAll(snapshot(output)));
                observation.idlePolls = current.equals(observation.lastIdle) ? observation.idlePolls + 1 : 1;
                observation.lastIdle = current;
                String taskLog = client.taskLog(uuid);
                boolean ended = completionCount(taskLog) >= observation.baselineCompletions + observation.submissions;
                // 日志滚动会丢失计数；单次运行可用新的末条结束记录确认生命周期，不能仅凭 idle。
                if (!ended && observation.submissions == 1 && !lastCompletion(taskLog).equals(observation.baselineLastCompletion)
                        && !lastCompletion(taskLog).isEmpty()) ended = true;
                if (ended && observation.idlePolls >= 2) {
                    var scope = new java.util.HashSet<>(current.keySet());
                    observation.before.values().forEach(before -> scope.addAll(before.keySet()));
                    var changed = reconcile(scope);
                    pending.remove(uuid, observation);
                    List<String> created = current.keySet().stream().filter(p -> p.endsWith(".strm")).sorted().toList();
                    List<String> deleted = observation.before.values().stream().flatMap(before -> before.keySet().stream())
                            .distinct().filter(path -> path.endsWith(".strm") && !current.containsKey(path)).sorted().toList();
                    if (uuid.equals("Quark-Anime")) lastNativeAnimeCompletion = lastCompletion(taskLog);
                    notifyChunks(created, emby::notifyMediaCreated);
                    notifyChunks(deleted, emby::notifyMediaDeleted);
                    verifySubtitles(changed, observation.deadline);
                    return;
                }
            }
        } catch (RuntimeException unavailable) {
            observation.idlePolls = 0;
            observation.lastIdle = null;
            log.warn("SmartStrm completion observation unavailable; no generation or notification writes replayed");
        }
        if (System.nanoTime() >= observation.deadline) {
            pending.remove(uuid, observation);
            log.warn("SmartStrm completion observation expired; completion remains unverified");
        } else schedule(uuid);
    }

    private static int completionCount(String log) {
        return (int) java.util.regex.Pattern.compile("任务完成").matcher(log).results().count();
    }

    private static String lastCompletion(String log) {
        return java.util.regex.Pattern.compile("(?:[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2} )?任务完成")
                .matcher(log).results().map(java.util.regex.MatchResult::group).reduce((a, b) -> b).orElse("");
    }

    private void notifyChunks(List<String> paths, Consumer<List<String>> notify) {
        for (int offset = 0; offset < paths.size(); offset += 200) {
            try { notify.accept(paths.subList(offset, Math.min(offset + 200, paths.size()))); }
            catch (RuntimeException unknown) { log.warn("SmartStrm Emby notification outcome unknown; chunk not replayed"); }
        }
    }

    private void verifySubtitles(Map<Path, List<SubtitleLinkService.Expected>> paths, long deadline) {
        if (paths.isEmpty()) return;
        if (System.nanoTime() >= deadline) {
            log.warn("SmartStrm 字幕尚未核验，受影响入口数={}", paths.size());
            return;
        }
        observer.schedule(() -> {
            var remaining = new java.util.LinkedHashMap<>(paths);
            for (Path path : paths.keySet()) {
                try {
                    if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) continue;
                    var matches = emby.findVideoItemsByPath(path.toString());
                    if (matches.isEmpty()) {
                        String name = path.getFileName().toString();
                        String base = name.substring(0, name.lastIndexOf(" - ") + 3);
                        try (var siblings = Files.newDirectoryStream(path.getParent())) {
                            for (var file : siblings) {
                                if (!file.getFileName().toString().startsWith(base) || !file.toString().endsWith(".strm")
                                        || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) continue;
                                matches = emby.findVideoItemsByPath(file.toString());
                                if (!matches.isEmpty()) break;
                            }
                        }
                    }
                    if (matches.size() != 1) continue;
                    String id = matches.get(0).id();
                    var item = emby.subtitleMovie(null, id);
                    var matchesByPath = new java.util.ArrayList<JsonNode>();
                    for (var source : item.path("MediaSources"))
                        if (path.toString().equals(source.path("Path").asText())) matchesByPath.add(source);
                    if (matchesByPath.size() != 1 || matchesByPath.get(0).path("Id").asText("").isBlank()) continue;
                    emby.verifyLinkedSubtitles(id, matchesByPath.get(0), paths.get(path));
                    remaining.remove(path);
                } catch (RuntimeException | IOException pending) { /* only retry this source */ }
            }
            verifySubtitles(remaining, deadline);
        }, properties.getPollInterval().toMillis(), TimeUnit.MILLISECONDS);
    }

    private Map<Path, List<SubtitleLinkService.Expected>> reconcile(java.util.Collection<String> paths) {
        return SubtitleLinkService.reconcileExpected(Path.of(properties.getPermittedOutputRoot()), paths);
    }

    private Map<String, String> snapshot(Path output) {
        Map<String, String> files = new HashMap<>();
        try {
            Path permitted = Path.of(properties.getPermittedOutputRoot()).toRealPath();
            Path existing = output;
            while (!Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) existing = existing.getParent();
            if (!existing.toRealPath().startsWith(permitted))
                throw SmartStrmClient.failure("SmartStrm 完成观察路径越界");
            if (!Files.exists(output, LinkOption.NOFOLLOW_LINKS)) return files;
            try (var walk = Files.walk(output, 32)) {
                var entries = walk.limit(10001).toList();
                if (entries.size() > 10000) throw SmartStrmClient.failure("SmartStrm 输出子树超出有界观察容量");
                for (Path path : entries) {
                    if (java.util.stream.StreamSupport.stream(path.spliterator(), false)
                            .anyMatch(part -> part.toString().startsWith("adult-task-") || part.toString().equals("__ltx_replace__"))) continue;
                    if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) && output.relativize(path).getNameCount() >= 32)
                        throw SmartStrmClient.failure("SmartStrm 输出子树超出有界观察深度");
                    if (!path.toString().endsWith(".strm") && !SubtitleLinkService.subtitle(path.toString()) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) continue;
                    BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    if (attributes.size() > 0) files.put(path.toString(), attributes.lastModifiedTime() + ":" + attributes.size());
                }
            }
            return files;
        } catch (IOException exception) { throw SmartStrmClient.failure("SmartStrm 输出子树暂时无法核验"); }
    }
    @PreDestroy public void close() { observer.shutdownNow(); pending.clear(); }
    private static class Observation {
        final Map<Path, Map<String, String>> before = new HashMap<>();
        final long deadline;
        final int baselineCompletions;
        final String baselineLastCompletion;
        int submissions;
        boolean scheduled;
        Map<String, String> lastIdle;
        int idlePolls;
        Observation(long deadline, String baselineLog) {
            this.deadline = deadline;
            this.baselineCompletions = completionCount(baselineLog);
            this.baselineLastCompletion = lastCompletion(baselineLog);
        }
    }
}
