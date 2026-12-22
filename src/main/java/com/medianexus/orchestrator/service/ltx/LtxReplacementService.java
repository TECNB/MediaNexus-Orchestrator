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
import com.medianexus.orchestrator.service.ltx.LtxRunLedger.RunRow;
import com.medianexus.orchestrator.service.ltx.LtxRunLedger.ItemRow;
import com.medianexus.orchestrator.service.ltx.LtxRunLedger.Progress;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.Comparator;
import java.util.Set;
import java.util.UUID;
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
    @org.springframework.beans.factory.annotation.Autowired
    private LtxRunLedger ledger;
    @org.springframework.beans.factory.annotation.Autowired
    private LtxReadback readback;
    private final AtomicBoolean pauseRequested = new AtomicBoolean();
    private volatile String activeRun;
    private volatile String resumedAt;
    private int consecutiveUnreadable;
    private final AtomicBoolean running = new AtomicBoolean();
    private ExecutorService runner = Executors.newSingleThreadExecutor(task -> {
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
        Run last = ledger.summary(ledger.last());
        return new View(config.enabled(), config.dailyDays(), config.weeklyDays(), running.get(),
                last == null ? readRun() : last, ledger.summary(ledger.current()), pauseRequested.get(), resumedAt);
    }

    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    public LtxRunReport report(String id) {
        RunRow row = ledger.find(id);
        if (row == null) throw new BusinessException(ErrorCode.NOT_FOUND, "该轮次不存在", HttpStatus.NOT_FOUND);
        return ledger.report(row);
    }

    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    public LtxRunReport.History history(int page) {
        if (page < 1) throw new BusinessException(ErrorCode.BAD_REQUEST, "历史页码必须为正整数", HttpStatus.BAD_REQUEST);
        return ledger.history(page);
    }

    public ItemsPage items(String runId, String outcome, String reason, String query, int page, int pageSize) {
        if (page < 1 || !Set.of(10, 20, 50).contains(pageSize)
                || (outcome != null && !outcome.isBlank() && !Set.of("REPLACED", "FAILED", "SKIPPED", "PROCESSING").contains(outcome))) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "明细筛选或分页参数无效", HttpStatus.BAD_REQUEST);
        }
        if (ledger.find(runId) == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "该轮明细不可用或不存在", HttpStatus.NOT_FOUND);
        }
        List<ItemRow> all = ledger.items(runId);
        Map<String, Long> counts = new LinkedHashMap<>();
        all.stream().filter(i -> "SKIPPED".equals(i.outcome))
                .forEach(i -> counts.merge(i.reasonCode, 1L, Long::sum));
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        List<ItemRow> filtered = all.stream()
                .filter(i -> outcome == null || outcome.isBlank() || outcome.equals(i.outcome))
                .filter(i -> reason == null || reason.isBlank() || reason.equals(i.reasonCode))
                .filter(i -> (i.dateDir + "/" + i.folder + " " + i.reasonLabel + " " + i.detail).toLowerCase(Locale.ROOT).contains(q))
                .sorted(Comparator.comparing((ItemRow i) -> i.dateDir).thenComparing(i -> i.folder).thenComparing(i -> i.id))
                .toList();
        List<Item> rows = filtered.stream().skip((long) (page - 1) * pageSize).limit(pageSize)
                .map(i -> new Item(i.id, i.dateDir, i.folder, i.isTemp, i.outcome, i.reasonCode, i.reasonLabel,
                        i.detail, i.taskId, i.taskStatus, i.taskId == null ? null : "/tasks/adult/" + i.taskId)).toList();
        return new ItemsPage(rows, filtered.size(), page, pageSize, counts);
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

    public synchronized View start(String scope) {
        return launch(scope, "MANUAL");
    }

    public synchronized View pause(String id) {
        if (!running.get() || !id.equals(activeRun))
            throw new BusinessException(ErrorCode.CONFLICT, "当前轮次已变化，请刷新后操作", HttpStatus.CONFLICT);
        pauseRequested.set(true);
        RunRow row = ledger.find(id);
        row.status = "PAUSED_MANUAL";
        ledger.save(row);
        return view();
    }

    private View launch(String scope, String trigger) {
        String normalized = normalizeScope(scope);
        if (!running.compareAndSet(false, true)) {
            throw new BusinessException(ErrorCode.CONFLICT, "已有一轮 LTX 替换在跑", HttpStatus.CONFLICT);
        }
        try {
            RunRow current = ledger.current();
            if (current != null && !normalized.equals(current.scope)) {
                throw new BusinessException(ErrorCode.CONFLICT, "已有未完成轮次，请按原范围继续核实", HttpStatus.CONFLICT);
            }
            RunRow run = current == null ? ledger.begin(normalized, readSettings(), trigger) : current;
            pauseRequested.set(false);
            consecutiveUnreadable = 0;
            activeRun = run.id;
            resumedAt = Instant.now().toString();
            run.status = "PENDING"; ledger.save(run);
            View accepted = view();
            runner.execute(() -> execute(run));
            return accepted;
        } catch (RuntimeException failure) {
            activeRun = null;
            resumedAt = null;
            running.set(false);
            throw failure;
        }
    }

    public synchronized View resumeTask(String taskId) {
        ItemRow item = ledger.taskItem(taskId);
        if (item == null) throw new BusinessException(ErrorCode.NOT_FOUND, "LTX 任务不存在", HttpStatus.NOT_FOUND);
        if ("DONE".equals(item.stage)) return view();
        RunRow owner = ledger.find(item.runId);
        if (owner == null) throw new BusinessException(ErrorCode.NOT_FOUND, "LTX 轮次不存在", HttpStatus.NOT_FOUND);
        if (!running.compareAndSet(false, true))
            throw new BusinessException(ErrorCode.CONFLICT, "已有一轮 LTX 替换在跑", HttpStatus.CONFLICT);
        try {
            View accepted = view();
            runner.execute(() -> {
                try { resumeSwap(item); }
                finally { try { ledger.complete(owner); } finally { running.set(false); } }
            });
            return accepted;
        } catch (RuntimeException failure) { running.set(false); throw failure; }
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

    @jakarta.annotation.PreDestroy
    public void shutdown() { runner.shutdownNow(); }

    private synchronized void startIfIdle(String scope) {
        // Startup never submits work. Persisted progress is resumed by a later explicit run or enabled schedule.
        if (!ledger.isReady() || running.get()) return;
        RunRow current = ledger.current();
        if (current == null || current.scope.equals(scope) && !current.status.startsWith("PAUSED")) launch(scope, "SCHEDULED");
    }

    private synchronized boolean paused(RunRow run) {
        if (!pauseRequested.get() && consecutiveUnreadable < 2) return false;
        run.status = pauseRequested.get() ? "PAUSED_MANUAL" : "PAUSED_READ";
        ledger.save(run);
        return true;
    }

    private synchronized void finishExecution(RunRow run) {
        try {
            if (!paused(run)) ledger.complete(run);
        } finally {
            activeRun = null;
            resumedAt = null;
            pauseRequested.set(false);
            running.set(false);
        }
    }

    private void execute(RunRow run) {
        try {
            synchronized (this) {
                if (paused(run)) return;
                run.status = "ORGANIZING"; ledger.save(run);
            }
            String adultPrefix = strip(patProperties.getAdultPrefix());
            String strmRoot = strip(cloudDrive.getStrmPathPrefix());
            if (strmRoot == null || !Files.isDirectory(Path.of(strmRoot, "Adult", "JAV")))
                throw new IllegalStateException("找不到 Adult STRM 目录");
            if (adultPrefix == null || !pat.matches(adultPrefix + "/__ltx_replace__"))
                throw new IllegalStateException("Adult PAT 未配置，未开始替换");
            Path root = Path.of(strmRoot, "Adult", "JAV");
            String cookie = settings.selectSettingValue(COOKIE_KEY);
            LtxReplacement.Settings config = new LtxReplacement.Settings(false, run.dailyDays, run.weeklyDays);
            boolean askedJavdb = false;
            // Continue persisted per-title work first, using its original task and remote operation evidence.
            for (ItemRow item : ledger.unresolved()) {
                if (paused(run)) return;
                RunRow owner = ledger.find(item.runId);
                if (owner == null || owner.finishedAt != null || !owner.scope.equals(run.scope)) continue;
                resumeSwap(item);
                if (!owner.id.equals(run.id)) ledger.complete(owner);
            }
            for (ItemRow item : ledger.items(run.id)) {
                if (paused(run)) return;
                if (!"PROCESSING".equals(item.outcome)) continue;
                if (item.taskId != null) resumeSwap(item);
                else askedJavdb = inspectTitle(root.resolve(item.dateDir).resolve(item.folder), adultPrefix, cookie, askedJavdb, item);
            }
            if (!run.scanComplete) {
                LocalDate today = Instant.parse(run.startedAt).atZone(ZONE).toLocalDate();
                var known = ledger.items(run.id);
                Set<Path> inspected = new java.util.HashSet<>();
                for (var item : known) inspected.add(root.resolve(item.dateDir).resolve(item.folder));
                List<Path> pending = new ArrayList<>();
                try (var dates = Files.list(root)) {
                    for (Path date : dates.filter(Files::isDirectory).sorted().toList()) {
                        if (!inWindow(today, date.getFileName().toString(), run.scope, config)) continue;
                        try (var titles = Files.list(date)) {
                            for (Path title : titles.filter(Files::isDirectory).sorted().toList()) {
                                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                                String folder = title.getFileName().toString();
                                if (folder.startsWith("adult-task-") || folder.startsWith("__ltx_replace__")) continue;
                                if (!inspected.contains(title)) pending.add(title);
                            }
                        }
                    }
                }
                ledger.scanned(run, known.size() + pending.size());
                for (Path title : pending) {
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                    if (paused(run)) return;
                    ItemRow item = ledger.inspect(run, title.getParent().getFileName().toString(),
                            title.getFileName().toString(), false);
                    askedJavdb = inspectTitle(title, adultPrefix, cookie, askedJavdb, item);
                }
                if (paused(run)) return;
                run.scanComplete = true; ledger.save(run);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Exception failure) {
            if (ledger.items(run.id).stream().noneMatch(i -> "PROCESSING".equals(i.outcome))) {
                run.scanComplete = true;
                ItemRow item = ledger.inspect(run, "", "运行前置检查", false);
                ledger.finish(item, "FAILED", "PREFLIGHT_FAILED", "前置检查失败", "运行条件不满足，未进入任务中心；请检查 STRM 目录与 Adult PAT 配置");
            }
        } finally {
            finishExecution(run);
        }
    }

    private boolean inspectTitle(Path title, String adultPrefix, String cookie, boolean askedJavdb, ItemRow item)
            throws InterruptedException {
        try {
            Outcome outcome = replaceTitle(title, adultPrefix, cookie, askedJavdb, item);
            if (outcome != null) {
                String code = reasonCode(outcome.message());
                ledger.finish(item, outcome.kind().name(), code, reasonLabel(code), normalizedDetail(outcome.message()));
                return askedJavdb || outcome.askedJavdb();
            }
            return true;
        } catch (InterruptedException interrupted) {
            throw interrupted;
        } catch (Exception failure) {
            if (item.taskId != null) ledger.pause(item, "远端操作结果待核实；请按原范围继续，系统不会重放未知写入");
            else ledger.finish(item, "FAILED", "PREFLIGHT_FAILED", "前置检查失败", "检查源文件或 JAVDB 失败，未进入任务中心");
            return true;
        }
    }

    private Outcome replaceTitle(Path title, String adultPrefix, String cookie, boolean askedJavdb, ItemRow item)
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
        prepareSwap(item, mount, ingestFile, choice.get(), adultPrefix);
        return null;
    }

    private void prepareSwap(ItemRow item, Path mountFile, String ingestFile, LtxReplacement.Choice choice, String adultPrefix)
            throws IOException {
        Progress p = new Progress(); p.mountFile = mountFile.toString(); p.ingestFile = ingestFile;
        p.cloudFile = registry.toCloudDriveMediaPath(p.mountFile, cloudDrive.getMediaSourcePathPrefix(), cloudDrive.getCloudDrivePathPrefix());
        if (LtxReplacement.parent(p.cloudFile) == null || LtxReplacement.parent(ingestFile) == null) {
            ledger.finish(item, "SKIPPED", "OTHER_SKIP", "其他条件跳过", "目标路径无法映射，未执行替换"); return;
        }
        p.expectedBytes = choice.link().sizeBytes();
        p.sourceUrl = "ed2k://|file|" + java.net.URLEncoder.encode(choice.link().filename(), java.nio.charset.StandardCharsets.UTF_8)
                .replace("+", "%20") + "|" + p.expectedBytes + "|" + choice.link().downloadKey().substring(5) + "|/";
        p.candidateKey = candidateKey(ingestFile, choice.link().downloadKey()); item.candidateKey = p.candidateKey;
        boolean unresolvedTarget = ledger.unresolved().stream().filter(i -> !i.id.equals(item.id))
                .map(ledger::progress).anyMatch(prior -> prior != null && ingestFile.equals(prior.ingestFile));
        if (unresolvedTarget) {
            ledger.finish(item, "SKIPPED", "OTHER_SKIP", "其他条件跳过", "同一目标仍有待核实操作，保留原任务证据，未提交新下载"); return;
        }
        ItemRow prior = ledger.previousCandidate(p.candidateKey, item.id);
        if (prior != null) {
            String code = "REPLACED".equals(prior.outcome) ? "ALREADY_LTX" : "OTHER_SKIP";
            ledger.finish(item, "SKIPPED", code, reasonLabel(code), "同目标候选已完成或仍有待核实操作，不重复提交"); return;
        }
        String dir = LtxReplacement.parent(p.cloudFile), name = LtxReplacement.fileName(p.cloudFile);
        if (listed(dir, name + ".bak-ltx").isPresent()) {
            ledger.finish(item, "SKIPPED", "OTHER_SKIP", "其他条件跳过", "检测到原文件备份，需先核实既有替换；未修改备份"); return;
        }
        var current = listed(dir, name).filter(f -> !f.directory() && p.cloudFile.equals(f.fullPath())
                && !f.identity().isBlank() && f.size() > 0).orElseThrow(() -> new IOException("原版身份不明"));
        p.oldIdentity = current.identity();
        p.originalBytes = current.size();
        if (p.originalBytes == p.expectedBytes) {
            ledger.finish(item, "SKIPPED", "OTHER_SKIP", "其他条件跳过", "新旧大小相同，挂载元数据无法区分"); return;
        }
        p.tempIngest = adultPrefix + "/__ltx_replace__/" + item.id;
        p.tempCloud = registry.toCloudDrivePath(p.tempIngest, cloudDrive.getIngestPathPrefix(), cloudDrive.getCloudDrivePathPrefix());
        if (p.tempCloud == null) throw new IOException("下载路径无法映射");
        p.deliveryId = UUID.randomUUID().toString();
        ledger.attachTask(item, p);
        resumeSwap(item);
    }

    /** Each *_INTENT is committed before the request. Recovery accepts only evidence of completion, never replays it. */
    private void resumeSwap(ItemRow item) {
        try {
            Progress p = ledger.progress(item);
            if (p == null) throw new IOException("恢复证据缺失");
            ledger.checkpoint(item, p, item.stage, "DOWNLOADING".equals(item.stage) ? "DOWNLOADING" : "ORGANIZING", "沿原任务核实并续接持久进度");
            String dir = LtxReplacement.parent(p.cloudFile), name = LtxReplacement.fileName(p.cloudFile);
            Path mount = Path.of(p.mountFile);
            if (p.oldIdentity == null || p.oldIdentity.isBlank() || p.originalBytes == null
                    || p.originalBytes == p.expectedBytes || !p.cloudFile.equals(registry.toCloudDriveMediaPath(
                    p.mountFile, cloudDrive.getMediaSourcePathPrefix(), cloudDrive.getCloudDrivePathPrefix()))
                    || !p.tempCloud.equals(registry.toCloudDrivePath(p.tempIngest, cloudDrive.getIngestPathPrefix(),
                    cloudDrive.getCloudDrivePathPrefix())))
                throw new IOException("历史换源或映射已变化，保留现场");
            if ("READY".equals(item.stage)) {
                ledger.checkpoint(item, p, "SUBMIT_INTENT", "SUBMITTED", "正在提交离线下载");
                p.remoteTaskId = pat.submit(p.tempIngest, p.sourceUrl);
                if (p.remoteTaskId == null) throw new IOException("下载提交结果不明");
                ledger.checkpoint(item, p, "DOWNLOADING", "DOWNLOADING", "已关联原离线任务，等待下载");
            }
            if ("SUBMIT_INTENT".equals(item.stage)) throw new IOException("原下载提交结果待核实，禁止重复提交");
            if ("DOWNLOADING".equals(item.stage)) {
                OpenListOfflineTaskInfo info = waitFor(p.remoteTaskId, p.expectedBytes);
                if (info == null) {
                    ledger.finish(item, "FAILED", "DOWNLOAD_FAILED", "下载失败", "原离线任务明确失败，未替换；保留下载证据"); return;
                }
                ledger.checkpoint(item, p, "DOWNLOADED", "ORGANIZING", "原离线任务下载完成，检查文件");
            }
            if ("DOWNLOADED".equals(item.stage)) {
                var downloaded = landed(p.tempCloud, p.expectedBytes);
                if (downloaded == null) {
                    ledger.finish(item, "FAILED", "FILE_CHECK_FAILED", "文件检查失败", "下载结果不是单个匹配文件，原文件未修改"); return;
                }
                p.downloadedPath = downloaded.fullPath(); p.downloadedName = downloaded.name();
                String downloadedMount = LtxReplacement.mapPrefix(p.downloadedPath, cloudDrive.getCloudDrivePathPrefix(), cloudDrive.getMediaSourcePathPrefix());
                if (downloadedMount == null) throw new IOException("文件路径无法映射");
                refreshMount(Path.of(downloadedMount).getParent());
                readback.metadata(Path.of(downloadedMount), p.expectedBytes);
                if (!p.downloadedPath.equals(p.tempCloud + "/" + p.downloadedName) || downloaded.identity().isBlank())
                    throw new IOException("暂存文件身份不明");
                p.stagedHash = downloaded.hash();
                if (!p.downloadedName.equals(name)) {
                    if (listed(p.tempCloud, name).isPresent()) throw new IOException("暂存改名冲突");
                    ledger.checkpoint(item, p, "STAGE_RENAME", "ORGANIZING", "正在暂存区改名");
                    files.rename(p.downloadedPath, name);
                } else ledger.checkpoint(item, p, "STAGE_RENAME", "ORGANIZING", "暂存名称已符合");
            }
            if ("STAGE_RENAME".equals(item.stage)) {
                var ready = staged(p, name);
                p.stagedIdentity = ready.identity();
                ledger.checkpoint(item, p, "STAGED", "ORGANIZING", "暂存文件已核对");
            }
            if ("STAGED".equals(item.stage)) {
                readback.metadata(mount, p.originalBytes);
                requireOriginal(p, dir, name);
                ledger.checkpoint(item, p, "REMOVE_INTENT", "ORGANIZING", "移除指定旧版");
                requireOriginal(p, dir, name);
                files.delete(List.of(p.cloudFile));
            }
            if ("REMOVE_INTENT".equals(item.stage)) {
                if (listed(dir, name).isPresent()) throw new IOException("原删除结果待核查，禁止重发");
                staged(p, name);
                ledger.checkpoint(item, p, "PUBLISH_INTENT", "ORGANIZING", "移入已核实的新版");
                if (listed(dir, name).isPresent()) throw new IOException("目标已占用");
                staged(p, name);
                files.move(p.tempCloud + "/" + name, dir);
            }
            if ("PUBLISH_INTENT".equals(item.stage)) {
                awaitMovedFile(dir, name, p.expectedBytes);
                var target = listed(dir, name).orElseThrow();
                if (!p.cloudFile.equals(target.fullPath()) || target.directory() || target.size() != p.expectedBytes
                        || p.stagedHash != null && !p.stagedHash.equals(target.hash()) || !files.list(p.tempCloud, true).isEmpty())
                    throw new IOException("移动两端结果待核实");
                ledger.checkpoint(item, p, "PUBLISHED", "ORGANIZING", "新文件已换入，等待交付确认");
            }
            if ("DELIVERY_INTENT".equals(item.stage)) {
                // enqueue only persists a local manifest under this identity; the delivery worker owns remote effects.
                if (delivery.status("ltx", p.deliveryId) == null) {
                    delivery.enqueue("ADULT", LtxReplacement.parent(p.ingestFile),
                            List.of(new com.medianexus.orchestrator.service.StrmDeliveryService.Video(p.ingestFile, p.expectedBytes)),
                            new com.medianexus.orchestrator.service.StrmDeliveryService.Completion("ltx", p.deliveryId, "SUCCEEDED", 1, 0));
                }
                ledger.checkpoint(item, p, "DELIVERING", "ORGANIZING", "续接原交付任务");
            }
            if ("PUBLISHED".equals(item.stage)) {
                awaitReadback(item, p);
                ledger.checkpoint(item, p, "DELIVERY_INTENT", "ORGANIZING", "提交交付确认，保留断点");
                delivery.enqueue("ADULT", LtxReplacement.parent(p.ingestFile),
                        List.of(new com.medianexus.orchestrator.service.StrmDeliveryService.Video(p.ingestFile, p.expectedBytes)),
                        new com.medianexus.orchestrator.service.StrmDeliveryService.Completion("ltx", p.deliveryId, "SUCCEEDED", 1, 0));
                ledger.checkpoint(item, p, "DELIVERING", "ORGANIZING", "等待原交付任务确认，保留断点");
            }
            if ("DELIVERING".equals(item.stage)) {
                if ("FAILED".equals(delivery.status("ltx", p.deliveryId))) {
                    delivery.resume("ADULT", LtxReplacement.parent(p.ingestFile),
                            List.of(new com.medianexus.orchestrator.service.StrmDeliveryService.Video(p.ingestFile, p.expectedBytes)),
                            new com.medianexus.orchestrator.service.StrmDeliveryService.Completion("ltx", p.deliveryId, "SUCCEEDED", 1, 0));
                }
                if (!awaitDelivery(p.deliveryId)) throw new IOException("交付未确认，保留断点");
                ledger.checkpoint(item, p, "DELIVERED", "ORGANIZING", "索引已确认，核对目标与播放入口元数据");
            }
            if ("DELIVERED".equals(item.stage)) {
                awaitReadback(item, p);
                consecutiveUnreadable = 0;
                ledger.finish(item, "REPLACED", "REPLACED", "已替换",
                        "已核对目标大小、STRM 指向及 Emby 收录");
                return;
            }
            throw new IOException("历史换源阶段保留现场");
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            if (Set.of("PUBLISHED", "DELIVERED", "DELIVERING", "BACKED_UP").contains(item.stage))
                consecutiveUnreadable++;
            String cause = safeFailure(failure);
            log.warn("LTX task paused taskId={} stage={} cause={}", item.taskId, item.stage, cause);
            ledger.pause(item, "原任务暂停（" + item.stage + "）：" + cause
                    + "；保留现场，可核实续接，不重放未知写入");
        }
    }

    private void awaitReadback(ItemRow item, Progress p) throws IOException, InterruptedException {
        for (int delay : new int[]{0, 5, 15, 45}) {
            if (delay > 0) Thread.sleep(delay * 1000L);
            try {
                refreshMount(Path.of(p.mountFile).getParent());
                readback.verifyPublished(p);
                return;
            } catch (RuntimeException | IOException unavailable) {
                String reason = safeFailure(unavailable);
                if (delay == 45) throw new IOException("延迟复核仍未通过 · " + reason);
                int next = delay == 0 ? 5 : delay == 5 ? 15 : 45;
                ledger.checkpoint(item, p, item.stage, "ORGANIZING",
                        reason + "，保留断点，" + next + " 秒后仅复读");
            }
        }
    }

    private CloudDrive2Files.Listed staged(Progress p, String name) throws IOException {
        var list = files.list(p.tempCloud, true);
        if (list.size() != 1) throw new IOException("暂存区清单变化");
        var f = list.get(0);
        if (f.directory() || !name.equals(f.name()) || !(p.tempCloud + "/" + name).equals(f.fullPath())
                || f.size() != p.expectedBytes || f.identity().isBlank()
                || p.stagedHash != null && !p.stagedHash.equals(f.hash())
                || p.stagedIdentity != null && !p.stagedIdentity.equals(f.identity()))
            throw new IOException("暂存文件变化");
        return f;
    }

    private void requireOriginal(Progress p, String dir, String name) throws IOException {
        staged(p, name);
        var current = listed(dir, name).orElseThrow();
        if (current.directory() || !p.cloudFile.equals(current.fullPath()) || current.size() != p.originalBytes
                || !p.oldIdentity.equals(current.identity()) || listed(dir, name + ".bak-ltx").isPresent())
            throw new IOException("原文件状态冲突");
    }

    private void awaitMovedFile(String directory, String name, long expectedBytes) throws IOException {
        long deadline = System.nanoTime() + cloudDrive.getVisibilityTimeout().toNanos();
        while (true) {
            try {
                if (matchesFile(directory, name, expectedBytes)) return;
            } catch (com.medianexus.orchestrator.integration.clouddrive.CloudDrive2ClientException failure) {
                if (!transientDavList(failure) || System.nanoTime() >= deadline) throw failure;
            }
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) break;
            try { java.util.concurrent.TimeUnit.NANOSECONDS.sleep(Math.min(remaining, cloudDrive.getVisibilityPollInterval().toNanos())); }
            catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("等待移动目标可见被中断", interrupted);
            }
        }
        throw new IOException("移动目标尚未以预期名称和大小可见，未发送重命名请求");
    }

    private static boolean transientDavList(com.medianexus.orchestrator.integration.clouddrive.CloudDrive2ClientException failure) {
        return (failure.getStatusCode() == io.grpc.Status.Code.INTERNAL
                || failure.getStatusCode() == io.grpc.Status.Code.UNKNOWN)
                && failure.getMessage() != null && failure.getMessage().contains("list response code not 207");
    }

    private static String safeFailure(Exception failure) {
        String message = failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();
        message = message.replaceAll("(?i)(?:https?://|magnet:|ed2k:)[^\\s，；]*", "[链接已隐藏]")
                .replaceAll("(?i)bearer\\s+[^\\s，；]+", "Bearer [已隐藏]")
                .replaceAll("(?i)(?:token|authorization|cookie|password|api[_-]?key|secret|sign)[\\\"']?\\s*[=:]\\s*[^，；\\r\\n]*", "[凭据已隐藏]")
                .replaceAll("[\\r\\n\\p{Cntrl}]", " ");
        return message.length() > 600 ? message.substring(0, 600) + "…" : message;
    }

    private boolean matchesFile(String dir, String name, long bytes) {
        return listed(dir, name).filter(f -> !f.directory() && f.size() == bytes).isPresent();
    }

    private static String candidateKey(String target, String source) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest((target + "\n" + source).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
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
                return info;
            }
            if (info.state() != null && (info.state() == 7 || info.state() == 4)) {
                return null;
            }
            try {
                Thread.sleep(POLL_MS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("等待下载被中断", interrupted);
            }
        }
        throw new IOException("下载仍未完成，保留原任务等待续接");
    }

    private void refreshMount(Path directory) {
        if (directory != null && cloudDrive.isOrganizationEnabled()) {
            mounts.refreshMountedDirectory(cloudDrive, directory.toString());
        }
    }

    private boolean readable(Path path, Long expected) {
        for (int attempt = 0; attempt < READ_TRIES; attempt++) {
            try {
                var attrs = Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes.class,
                        java.nio.file.LinkOption.NOFOLLOW_LINKS);
                if (attrs.isRegularFile() && attrs.size() > 0 && (expected == null || attrs.size() == expected)) return true;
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
            JsonNode node = json.readTree(raw);
            String started = node.path("started_at").asText("");
            return new Run("legacy-" + UUID.nameUUIDFromBytes(raw.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                    node.path("scope").asText(), node.path("status").asText(), started,
                    node.path("finished_at").asText(null), node.path("replaced").asInt(),
                    node.path("skipped").asInt(), node.path("failed").asInt(), false, List.of());
        } catch (IOException invalid) {
            return null;
        }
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

    private static String reasonCode(String message) {
        if (message.equals("已是 LTX")) return "ALREADY_LTX";
        if (message.startsWith("strm 不是")) return "STRM_COUNT";
        if (message.startsWith("没有单文件")) return "NO_LTX_SOURCE";
        if (message.contains("Cookie")) return "PREFLIGHT_FAILED";
        return "OTHER_SKIP";
    }

    private static String reasonLabel(String code) {
        return switch (code) {
            case "ALREADY_LTX" -> "已是 LTX 版本";
            case "STRM_COUNT" -> "STRM 数量异常";
            case "NO_LTX_SOURCE" -> "暂无单文件 LTX 源";
            case "PREFLIGHT_FAILED" -> "前置检查失败";
            default -> "其他条件跳过";
        };
    }

    private static String normalizedDetail(String message) {
        return switch (reasonCode(message)) {
            case "ALREADY_LTX" -> "当前目录或媒体文件已标记为 LTX 版本，无需替换";
            case "STRM_COUNT" -> "该目录需且仅能包含一个 STRM 文件，当前数量不满足替换条件";
            case "NO_LTX_SOURCE" -> "当前未找到可用于原位替换的单文件 LTX ED2K 源";
            case "PREFLIGHT_FAILED" -> "JAVDB 凭据未配置，未进入任务中心";
            default -> "源路径、文件可读性或番号不满足原位替换条件，未执行远端写入";
        };
    }

    @io.swagger.v3.oas.annotations.media.Schema(description = "LTX 策略与独立的当前轮、最近完成轮")
    public record View(boolean enabled, @JsonProperty("daily_days") int dailyDays,
            @JsonProperty("weekly_days") int weeklyDays, boolean running, @JsonProperty("last_run") Run lastRun,
            @JsonProperty("current_run") Run currentRun,
            @JsonProperty("pause_requested") boolean pauseRequested,
            @JsonProperty("resumed_at") String resumedAt) { }

    @io.swagger.v3.oas.annotations.media.Schema(description = "LTX 轮次；历史摘要 details_available 为 false，不补造已丢失明细")
    public record Run(String id, String scope, String status, @JsonProperty("started_at") String startedAt,
            @JsonProperty("finished_at") String finishedAt, int replaced, int skipped, int failed,
            @JsonProperty("details_available") boolean detailsAvailable, List<String> lines) { }

    @io.swagger.v3.oas.annotations.media.Schema(description = "LTX 全量明细分页；reason_counts 为整轮跳过原因计数，不受筛选影响")
    public record ItemsPage(List<Item> items, int total, int page, @JsonProperty("page_size") int pageSize,
            @JsonProperty("reason_counts") Map<String, Long> reasonCounts) { }

    @io.swagger.v3.oas.annotations.media.Schema(description = "LTX 单项；前置检查未进入任务中心时任务关联为 null")
    public record Item(String id, @JsonProperty("date_dir") String dateDir, String folder,
            @JsonProperty("is_temp") boolean isTemp, String outcome,
            @JsonProperty("reason_code") String reasonCode, @JsonProperty("reason_label") String reasonLabel,
            String detail, @JsonProperty("task_id") String taskId, @JsonProperty("task_status") String taskStatus,
            @JsonProperty("detail_path") String detailPath) { }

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
