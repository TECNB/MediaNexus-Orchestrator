package com.medianexus.orchestrator.service.ltx;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import com.medianexus.orchestrator.config.CloudDrive2Properties;
import com.medianexus.orchestrator.config.PikPakPatProperties;
import com.medianexus.orchestrator.integration.clouddrive.CloudDrive2Files;
import com.medianexus.orchestrator.integration.javdb.JavdbClient;
import com.medianexus.orchestrator.integration.javdb.JavdbClientException;
import com.medianexus.orchestrator.integration.javdb.JavdbEdition;
import com.medianexus.orchestrator.integration.javdb.JavdbMetadataSource;
import com.medianexus.orchestrator.integration.onboarding.CloudDriveAccountClient;
import com.medianexus.orchestrator.integration.openlist.OpenListOfflineTaskInfo;
import com.medianexus.orchestrator.integration.pikpak.PikPakPatClient;
import com.medianexus.orchestrator.mapper.SystemSettingMapper;
import com.medianexus.orchestrator.service.AutoSymlinkRefreshService;
import com.medianexus.orchestrator.service.settings.targets.IngestTargetRegistry;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Replaces a recent Adult JAV file with one LTX ED2K without changing the strm path.
 * The schedule stays off until an admin enables it. A manual run does not require that switch.
 */
@Service
public class LtxReplacementService {

    private static final Logger log = LoggerFactory.getLogger(LtxReplacementService.class);
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final String CONFIG_KEY = "ltx_replacement_v1";
    private static final String RUN_KEY = "ltx_replacement_last_run";
    private static final String COOKIE_KEY = "javdb_automation_cookie";
    private static final Pattern DATE_DIR = Pattern.compile("^(\\d{1,2})\\.(\\d{1,2})$");
    private static final long POLL_MS = 5_000L;
    // ponytail: one 15-minute wait per title. A cold download that needs longer is skipped, not swapped.
    private static final long WAIT_MS = 15 * 60_000L;
    private static final long JAVDB_GAP_MS = 3_000L;
    private static final int READ_TRIES = 8;

    private final SystemSettingMapper settings;
    private final ObjectMapper json;
    private final CloudDrive2Properties cloudDrive;
    private final PikPakPatProperties patProperties;
    private final PikPakPatClient pat;
    private final CloudDrive2Files files;
    private final CloudDriveAccountClient mounts;
    private final IngestTargetRegistry registry;
    private final JavdbMetadataSource metadata;
    private final JavdbClient javdb;
    private final AutoSymlinkRefreshService refreshService;
    @org.springframework.beans.factory.annotation.Autowired
    private com.medianexus.orchestrator.service.StrmDeliveryService delivery;
    private final AtomicBoolean running = new AtomicBoolean();
    private final ExecutorService runner = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "ltx-replacement");
        thread.setDaemon(true);
        return thread;
    });

    public LtxReplacementService(
            SystemSettingMapper settings, ObjectMapper json, CloudDrive2Properties cloudDrive,
            PikPakPatProperties patProperties, PikPakPatClient pat, CloudDrive2Files files,
            CloudDriveAccountClient mounts, IngestTargetRegistry registry, JavdbMetadataSource metadata,
            JavdbClient javdb, AutoSymlinkRefreshService refreshService) {
        this.settings = settings;
        this.json = json;
        this.cloudDrive = cloudDrive;
        this.patProperties = patProperties;
        this.pat = pat;
        this.files = files;
        this.mounts = mounts;
        this.registry = registry;
        this.metadata = metadata;
        this.javdb = javdb;
        this.refreshService = refreshService;
    }

    public View view() {
        LtxReplacement.Settings config = readSettings();
        return new View(config.enabled(), config.dailyDays(), config.weeklyDays(), running.get(), readRun());
    }

    public View save(boolean enabled, int dailyDays, int weeklyDays) {
        LtxReplacement.Settings config;
        try {
            config = LtxReplacement.settings(enabled, dailyDays, weeklyDays);
        } catch (IllegalArgumentException invalid) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, invalid.getMessage(), HttpStatus.BAD_REQUEST);
        }
        settings.upsertSetting(CONFIG_KEY, write(config));
        return view();
    }

    public View start(String scope) {
        String normalized = normalizeScope(scope);
        if (!running.compareAndSet(false, true)) {
            throw new BusinessException(ErrorCode.CONFLICT, "已有一轮 LTX 替换在跑", HttpStatus.CONFLICT);
        }
        runner.execute(() -> execute(normalized));
        return view();
    }

    @Scheduled(cron = "0 40 3 * * *", zone = "Asia/Shanghai")
    public void runDaily() {
        if (readSettings().enabled()) {
            startIfIdle("DAILY");
        }
    }

    @Scheduled(cron = "0 40 4 * * MON", zone = "Asia/Shanghai")
    public void runWeekly() {
        if (readSettings().enabled()) {
            startIfIdle("WEEKLY");
        }
    }

    private void startIfIdle(String scope) {
        if (running.compareAndSet(false, true)) {
            execute(scope);
        } else {
            log.info("LTX replacement skipped because a run is already active scope={}", scope);
        }
    }

    private void execute(String scope) {
        List<String> lines = new ArrayList<>();
        int replaced = 0;
        int skipped = 0;
        int failed = 0;
        String status = "SUCCEEDED";
        Instant started = Instant.now();
        try {
            LtxReplacement.Settings config = readSettings();
            LocalDate today = LocalDate.now(ZONE);
            String adultPrefix = strip(patProperties.getAdultPrefix());
            if (adultPrefix == null || !pat.matches(adultPrefix + "/__ltx_replace__")) {
                throw new IllegalStateException("Adult PAT 未配置，未开始替换");
            }
            String strmRoot = strip(cloudDrive.getStrmPathPrefix());
            if (strmRoot == null) {
                throw new IllegalStateException("找不到 Adult STRM 目录");
            }
            Path root = Path.of(strmRoot, "Adult", "JAV");
            if (!Files.isDirectory(root)) {
                throw new IllegalStateException("找不到 Adult STRM 目录");
            }
            String cookie = settings.selectSettingValue(COOKIE_KEY);
            boolean askedJavdb = false;
            try (var dates = Files.list(root)) {
                for (Path dateDir : dates.filter(Files::isDirectory).sorted().toList()) {
                    if (!inWindow(today, dateDir.getFileName().toString(), scope, config)) {
                        continue;
                    }
                    try (var titles = Files.list(dateDir)) {
                        for (Path title : titles.filter(Files::isDirectory).sorted().toList()) {
                            if (Thread.currentThread().isInterrupted()) {
                                throw new InterruptedException("替换被中断");
                            }
                            String label = dateDir.getFileName() + "/" + title.getFileName();
                            try {
                                Outcome outcome = replaceTitle(title, adultPrefix, cookie, askedJavdb);
                                askedJavdb = askedJavdb || outcome.askedJavdb();
                                lines.add(label + " " + outcome.message());
                                if (outcome.kind() == Kind.REPLACED) {
                                    replaced++;
                                } else if (outcome.kind() == Kind.FAILED) {
                                    failed++;
                                } else {
                                    skipped++;
                                }
                                if (outcome.stop()) {
                                    status = "FAILED";
                                    break;
                                }
                            } catch (IllegalStateException restoreFailed) {
                                lines.add(label + " " + restoreFailed.getMessage());
                                failed++;
                                status = "FAILED";
                                break;
                            } catch (JavdbClientException javdbError) {
                                askedJavdb = true;
                                lines.add(label + " " + javdbError.getMessage());
                                failed++;
                                if (javdbError.reason() == JavdbClientException.Reason.AUTHENTICATION) {
                                    status = "FAILED";
                                    break;
                                }
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                throw interrupted;
                            } catch (RuntimeException | IOException failure) {
                                lines.add(label + " " + safeMessage(failure));
                                failed++;
                            }
                        }
                    }
                    if ("FAILED".equals(status)) {
                        break;
                    }
                }
            }
        } catch (Exception failure) {
            status = "FAILED";
            lines.add(safeMessage(failure));
            log.warn("LTX replacement run failed scope={}", scope, failure);
        } finally {
            persist(new Run(scope, status, started.toString(), Instant.now().toString(), replaced, skipped, failed,
                    List.copyOf(lines.size() > 40 ? lines.subList(lines.size() - 40, lines.size()) : lines)));
            running.set(false);
        }
    }

    private Outcome replaceTitle(Path title, String adultPrefix, String cookie, boolean askedJavdb)
            throws IOException, InterruptedException {
        String relative = title.getFileName().toString();
        if (LtxReplacement.alreadyLtx(relative)) {
            return Outcome.skip("已是 LTX", false);
        }
        List<Path> strms;
        try (var children = Files.list(title)) {
            strms = children.filter(path -> path.getFileName().toString().endsWith(".strm")).sorted().toList();
        }
        if (strms.size() != 1) {
            return Outcome.skip("strm 不是一个，跳过", false);
        }
        if (LtxReplacement.alreadyLtx(strms.get(0).getFileName().toString())) {
            return Outcome.skip("已是 LTX", false);
        }
        String body = Files.readString(strms.get(0)).trim();
        int newline = body.indexOf('\n');
        if (newline >= 0) {
            body = body.substring(0, newline).trim();
        }
        String mediaPrefix = strip(cloudDrive.getMediaSourcePathPrefix());
        if (mediaPrefix == null || !body.startsWith(mediaPrefix + "/")) {
            return Outcome.skip("不是原主号挂载，跳过", false);
        }
        String ingestFile = LtxReplacement.mapPrefix(body, mediaPrefix, cloudDrive.getIngestPathPrefix());
        if (ingestFile == null || !ingestFile.startsWith(adultPrefix + "/")) {
            return Outcome.skip("不在 Adult 下载前缀，跳过", false);
        }
        Optional<JavdbEdition> code = JavdbEdition.parse(relative);
        if (code.isEmpty()) {
            code = JavdbEdition.parse(strms.get(0).getFileName().toString());
        }
        if (code.isEmpty()) {
            return Outcome.skip("番号无法识别，跳过", false);
        }
        Path mount = Path.of(body);
        if (!readable(mount, null)) {
            return Outcome.skip("原文件不可读，跳过", false);
        }
        if (cookie == null || cookie.isBlank()) {
            return Outcome.fail("JAVDB Cookie 缺失", true);
        }
        if (askedJavdb) {
            Thread.sleep(JAVDB_GAP_MS);
        }
        var detail = javdb.detail(metadata.fetch(code.get().code(), null, cookie).detailUrl(), code.get().code(), cookie);
        var choice = LtxReplacement.choose(detail.magnets());
        if (choice.isEmpty()) {
            return Outcome.skip("没有单文件 LTX ED2K", true);
        }
        String message = swap(mount, ingestFile, choice.get(), adultPrefix);
        boolean restored = message.contains("恢复失败");
        Kind kind = message.startsWith("已替换") ? Kind.REPLACED
                : restored || message.startsWith("替换失败") ? Kind.FAILED : Kind.SKIPPED;
        return new Outcome(kind, message, true, restored);
    }

    private String swap(Path mountFile, String ingestFile, LtxReplacement.Choice choice, String adultPrefix)
            throws IOException {
        String cloudFile = registry.toCloudDriveMediaPath(mountFile.toString(), cloudDrive.getMediaSourcePathPrefix(),
                cloudDrive.getCloudDrivePathPrefix());
        String cloudDir = LtxReplacement.parent(cloudFile);
        String originalName = LtxReplacement.fileName(cloudFile);
        String ingestDir = LtxReplacement.parent(ingestFile);
        if (cloudDir == null || originalName == null || ingestDir == null) {
            return "路径无效，跳过";
        }
        String bakName = originalName + ".bak-ltx";
        if (listed(cloudDir, bakName).isPresent() && listed(cloudDir, originalName).isEmpty()) {
            files.rename(cloudDir + "/" + bakName, originalName);
            refreshMount(mountFile.getParent());
            return readable(mountFile, null) ? "已从备份恢复原名，本轮跳过" : "备份恢复后仍不可读";
        }
        if (listed(cloudDir, bakName).isPresent()) {
            return "已有备份，跳过";
        }
        String tempIngest = adultPrefix + "/__ltx_replace__/" + choice.link().downloadKey().substring(5, 13);
        String taskId = pat.submit(tempIngest, choice.url());
        if (taskId == null) {
            return "Adult PAT 未接住下载路径，跳过";
        }
        if (waitFor(taskId, choice.link().sizeBytes()) == null) {
            return "下载未在时限内完成，未替换";
        }
        String tempCloud = registry.toCloudDrivePath(tempIngest, cloudDrive.getIngestPathPrefix(),
                cloudDrive.getCloudDrivePathPrefix());
        CloudDrive2Files.Listed downloaded = landed(tempCloud, choice.link().sizeBytes());
        if (downloaded == null) {
            deleteQuietly(tempCloud);
            return "下载结果不是单个匹配文件，未替换";
        }
        String downloadedMount = LtxReplacement.mapPrefix(downloaded.fullPath(), cloudDrive.getCloudDrivePathPrefix(),
                cloudDrive.getMediaSourcePathPrefix());
        if (downloadedMount != null) {
            refreshMount(Path.of(downloadedMount).getParent());
        }
        if (downloadedMount == null || !readable(Path.of(downloadedMount), choice.link().sizeBytes())) {
            deleteQuietly(tempCloud);
            return "新文件不可读，未替换";
        }
        boolean renamedToBak = false;
        boolean publishedForDelivery = false;
        try {
            files.rename(cloudFile, bakName);
            renamedToBak = true;
            files.move(downloaded.fullPath(), cloudDir);
            if (!downloaded.name().equals(originalName)) {
                files.rename(cloudDir + "/" + downloaded.name(), originalName);
            }
            refreshMount(mountFile.getParent());
            if (!readable(mountFile, choice.link().sizeBytes())) {
                throw new IOException("换入后不可读");
            }
            publishedForDelivery = true;
            String deliveryId = java.util.UUID.randomUUID().toString();
            delivery.enqueue("ADULT", ingestDir,
                    List.of(new com.medianexus.orchestrator.service.StrmDeliveryService.Video(ingestFile, choice.link().sizeBytes())),
                    new com.medianexus.orchestrator.service.StrmDeliveryService.Completion("ltx", deliveryId, "SUCCEEDED", 1, 0));
            if (!awaitDelivery(deliveryId)) return "替换失败：文件已换入但交付未确认，备份保留";
            deleteQuietly(cloudDir + "/" + bakName);
            deleteQuietly(tempCloud);
            return "已替换";
        } catch (RuntimeException | IOException failure) {
            if (publishedForDelivery) return "替换失败：正式文件已换入，交付结果未确认，备份保留";
            if (renamedToBak) {
                restore(cloudDir, originalName, bakName, mountFile.getParent());
            }
            deleteQuietly(tempCloud);
            return "替换失败，已尝试恢复原名";
        }
    }

    private boolean awaitDelivery(String id) {
        long deadline = System.nanoTime() + WAIT_MS * 1_000_000L;
        while (System.nanoTime() < deadline) {
            String state = delivery.status("ltx", id);
            if (state == null) return false;
            if ("COMPLETE".equals(state)) return true;
            if ("FAILED".equals(state)) return false;
            try { Thread.sleep(POLL_MS); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return false; }
        }
        return false;
    }

    private void restore(String cloudDir, String originalName, String bakName, Path mountDir) {
        try {
            if (listed(cloudDir, originalName).isPresent()) {
                files.rename(cloudDir + "/" + originalName, originalName + ".ltx-failed");
            }
            if (listed(cloudDir, bakName).isPresent()) {
                files.rename(cloudDir + "/" + bakName, originalName);
            }
            refreshMount(mountDir);
        } catch (RuntimeException failure) {
            throw new IllegalStateException("恢复失败", failure);
        }
    }

    private CloudDrive2Files.Listed landed(String directory, long expected) throws IOException {
        long deadline = System.nanoTime() + WAIT_MS * 1_000_000L;
        while (true) {
            refreshTemp(directory);
            try {
                List<CloudDrive2Files.Listed> filesOnly = files.list(directory, true).stream()
                        .filter(entry -> !entry.directory()).toList();
                if (filesOnly.size() != 1 || filesOnly.get(0).size() != expected || junk(filesOnly.get(0).name())) {
                    return null;
                }
                return filesOnly.get(0);
            } catch (RuntimeException failure) {
                if (!hidden(failure) || System.nanoTime() >= deadline) {
                    throw failure;
                }
            }
            try {
                Thread.sleep(POLL_MS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("等待新目录被中断", interrupted);
            }
        }
    }

    /** CD2 does not see a PikPak folder in the same second it is created. */
    private void refreshTemp(String cloudDirectory) {
        String mount = LtxReplacement.mapPrefix(cloudDirectory, cloudDrive.getCloudDrivePathPrefix(),
                cloudDrive.getMediaSourcePathPrefix());
        if (mount == null) {
            return;
        }
        try {
            refreshMount(Path.of(mount).getParent());
        } catch (RuntimeException ignored) {
            // The new folder is still absent. The list retry keeps waiting.
        }
    }

    private static boolean hidden(RuntimeException failure) {
        String message = failure.getMessage();
        return message != null && message.toLowerCase(Locale.ROOT).contains("not found");
    }

    private static boolean junk(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".html") || lower.endsWith(".htm") || lower.endsWith(".txt")
                || lower.endsWith(".url") || lower.endsWith(".torrent");
    }

    private OpenListOfflineTaskInfo waitFor(String taskId, long expected) throws IOException {
        long deadline = System.nanoTime() + WAIT_MS * 1_000_000L;
        while (System.nanoTime() < deadline) {
            OpenListOfflineTaskInfo info = pat.task(taskId);
            if (info.state() != null && info.state() == 2 && Long.valueOf(expected).equals(info.totalBytes())) {
                pat.deleteTask(taskId);
                return info;
            }
            if (info.state() != null && (info.state() == 7 || info.state() == 4)) {
                pat.deleteTask(taskId);
                return null;
            }
            try {
                Thread.sleep(POLL_MS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("等待下载被中断", interrupted);
            }
        }
        return null;
    }

    private void refreshMount(Path directory) {
        if (directory != null && cloudDrive.isOrganizationEnabled()) {
            mounts.refreshMountedDirectory(cloudDrive, directory.toString());
        }
    }

    private boolean readable(Path path, Long expected) {
        for (int attempt = 0; attempt < READ_TRIES; attempt++) {
            try {
                if (Files.isRegularFile(path) && (expected == null || Files.size(path) == expected)) {
                    try (InputStream input = Files.newInputStream(path)) {
                        if (input.readNBytes(16).length == 16) {
                            return true;
                        }
                    }
                }
            } catch (IOException ignored) {
                // Mount listings lag a CD2 refresh. Retry, then treat it as unreadable.
            }
            try {
                Thread.sleep(1_000L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    private Optional<CloudDrive2Files.Listed> listed(String directory, String name) {
        return files.list(directory, true).stream().filter(entry -> name.equals(entry.name())).findFirst();
    }

    private void deleteQuietly(String path) {
        try {
            files.delete(List.of(path));
        } catch (RuntimeException ignored) {
            log.info("LTX replacement leftover delete failed");
        }
    }

    private boolean inWindow(LocalDate today, String name, String scope, LtxReplacement.Settings config) {
        Matcher matcher = DATE_DIR.matcher(name);
        if (!matcher.matches()) {
            return false;
        }
        int month = Integer.parseInt(matcher.group(1));
        int day = Integer.parseInt(matcher.group(2));
        return "WEEKLY".equals(scope)
                ? LtxReplacementWindow.inWeeklyFurther(today, month, day, config.dailyDays(), config.weeklyDays())
                : LtxReplacementWindow.inDaily(today, month, day, config.dailyDays());
    }

    private LtxReplacement.Settings readSettings() {
        String raw = settings.selectSettingValue(CONFIG_KEY);
        if (raw == null || raw.isBlank()) {
            return new LtxReplacement.Settings(false, LtxReplacement.DEFAULT_DAILY_DAYS, LtxReplacement.DEFAULT_WEEKLY_DAYS);
        }
        try {
            JsonNode node = json.readTree(raw);
            return LtxReplacement.settings(node.path("enabled").asBoolean(false),
                    node.path("dailyDays").asInt(LtxReplacement.DEFAULT_DAILY_DAYS),
                    node.path("weeklyDays").asInt(LtxReplacement.DEFAULT_WEEKLY_DAYS));
        } catch (IllegalArgumentException | IOException invalid) {
            return new LtxReplacement.Settings(false, LtxReplacement.DEFAULT_DAILY_DAYS, LtxReplacement.DEFAULT_WEEKLY_DAYS);
        }
    }

    private Run readRun() {
        String raw = settings.selectSettingValue(RUN_KEY);
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return json.readValue(raw, Run.class);
        } catch (IOException invalid) {
            return null;
        }
    }

    private void persist(Run run) {
        settings.upsertSetting(RUN_KEY, write(run));
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (IOException invalid) {
            throw new IllegalStateException("LTX 替换记录无法保存", invalid);
        }
    }

    private static String normalizeScope(String scope) {
        if ("DAILY".equals(scope) || "WEEKLY".equals(scope)) {
            return scope;
        }
        throw new BusinessException(ErrorCode.BAD_REQUEST, "运行范围只能是每日或每周", HttpStatus.BAD_REQUEST);
    }

    private static String strip(String path) {
        if (path == null) {
            return null;
        }
        String value = path.trim();
        while (value.length() > 1 && value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        return value.isEmpty() ? null : value;
    }

    private static String safeMessage(Exception failure) {
        return failure.getMessage() == null ? "替换失败" : failure.getMessage();
    }

    public record View(boolean enabled, @JsonProperty("daily_days") int dailyDays,
            @JsonProperty("weekly_days") int weeklyDays, boolean running, @JsonProperty("last_run") Run lastRun) {
    }

    public record Run(String scope, String status, @JsonProperty("started_at") String startedAt,
            @JsonProperty("finished_at") String finishedAt, int replaced, int skipped, int failed,
            List<String> lines) {
    }

    private enum Kind { REPLACED, SKIPPED, FAILED }

    private record Outcome(Kind kind, String message, boolean askedJavdb, boolean stop) {
        static Outcome skip(String message, boolean askedJavdb) {
            return new Outcome(Kind.SKIPPED, message, askedJavdb, false);
        }

        static Outcome fail(String message, boolean stop) {
            return new Outcome(Kind.FAILED, message, true, stop);
        }
    }
}
