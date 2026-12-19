package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import com.medianexus.orchestrator.mapper.MetadataReportMapper;
import com.medianexus.orchestrator.mapper.SystemSettingMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.validation.constraints.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class MetadataCompletionService {
    public record Settings(boolean ingest, boolean daily,
            @NotBlank @Pattern(regexp="(?:[01][0-9]|2[0-3]):[0-5][0-9]") String time) {}
    public record Report(String checked, List<MetadataResult> items, String error) {}
    public record Progress(String source, String itemId, int completed, int total) {}
    public record Overview(Settings settings, Report report, boolean running, Progress progress) {}
    public record Rating(@NotBlank String id, @NotNull @DecimalMin("0") @DecimalMax("10")
                         @Digits(integer=2, fraction=1) java.math.BigDecimal score) {}
    private volatile Progress progress;
    public record Action(@NotBlank String id, @NotBlank String source, String code) {}

    private static final Logger log = LoggerFactory.getLogger(MetadataCompletionService.class);
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private final SystemSettingMapper settings;
    private final MetadataReportMapper reports;
    private final ObjectMapper json;
    private final JavLibraryInspection jav;
    private final TelegramForwardScoreSync telegram;
    private final SehuatangMetadata forum;
    private final AtomicBoolean running = new AtomicBoolean();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "metadata-inspection");
        t.setDaemon(true);
        return t;
    });
    private volatile Report report = new Report(null, List.of(), null);

    public MetadataCompletionService(SystemSettingMapper settings, MetadataReportMapper reports, ObjectMapper json,
                                     JavLibraryInspection jav, TelegramForwardScoreSync telegram, SehuatangMetadata forum) {
        this.forum = forum;
        this.settings = settings;
        this.reports = reports;
        this.json = json;
        this.jav = jav;
        this.telegram = telegram;
    }

    @PostConstruct void init() throws JsonProcessingException {
        reports.createTable();
        String stored = reports.read();
        if (stored != null) report = json.readValue(stored, Report.class);
    }

    @PreDestroy void stop() { worker.shutdownNow(); }

    private Settings config() {
        String time = settings.selectSettingValue("metadata_check_time");
        return new Settings(!"false".equals(settings.selectSettingValue("metadata_on_ingest")),
                !"false".equals(settings.selectSettingValue("metadata_daily")), time == null ? "04:00" : time);
    }

    public record Execution(boolean running, Progress progress) {}

    public Execution execution() { return new Execution(running.get(), progress); }

    public Overview overview() { return new Overview(config(), report, running.get(), progress); }

    @Transactional
    public Overview configure(Settings next) {
        settings.upsertSetting("metadata_on_ingest", Boolean.toString(next.ingest()));
        settings.upsertSetting("metadata_daily", Boolean.toString(next.daily()));
        settings.upsertSetting("metadata_check_time", next.time());
        return overview();
    }

    @Scheduled(cron="0 * * * * *", zone="Asia/Shanghai")
    public void scheduled() {
        Settings current = config();
        if (current.daily() && LocalTime.now(ZONE).withSecond(0).withNano(0).equals(LocalTime.parse(current.time()))
                && !running.get()) start(null);
    }

    public synchronized Overview start(Action action) {
        if (!running.compareAndSet(false, true)) throw new BusinessException(ErrorCode.CONFLICT, "检查进行中");
        try {
            if (action != null) {
                MetadataResult selected = find(action);
                if (!Objects.equals(selected.code(), action.code()))
                    throw new BusinessException(ErrorCode.BAD_REQUEST, "来源已变化，请刷新确认");
            }
            progress = new Progress(action == null ? "全库" : action.source(), action == null ? null : action.id(), 0, 0);
            worker.execute(() -> {
                try { inspect(action); }
                catch (Exception ex) {
                    log.warn("元数据检查中断 type={}", ex.getClass().getSimpleName());
                    report = new Report(report.checked(), report.items(), "检查未完成，保留上次结果");
                } finally { running.set(false); }
            });
        } catch (RuntimeException failure) {
            running.set(false);
            throw failure;
        }
        return overview();
    }

    private MetadataResult find(Action action) {
        return report.items().stream().filter(r -> r.source().equals(action.source()) && r.id().equals(action.id()))
                .findFirst().orElseThrow(() -> new BusinessException(ErrorCode.BAD_REQUEST, "请重新检查影片"));
    }

    @Transactional
    public synchronized Overview rate(Rating rating) {
        if (running.get()) throw new BusinessException(ErrorCode.CONFLICT, "检查进行中");
        var row = find(new Action(rating.id(), "Telegram", null));
        if (!Set.of("MISSING", "LATER_MISSING").contains(row.status()) || row.identity() == null)
            throw new BusinessException(ErrorCode.BAD_REQUEST, "仅可为核验后缺少评分依据的影片补分");
        var changed = telegram.rate(row, rating.score().doubleValue());
        save(new Report(report.checked(), report.items().stream().map(i -> i.equals(row) ? changed : i).toList(), report.error()));
        return overview();
    }

    public synchronized Overview defer(Action action) {
        if (running.get()) throw new BusinessException(ErrorCode.CONFLICT, "检查进行中");
        var row = find(action);
        if (Set.of("OK", "FIXED").contains(row.status())) throw new BusinessException(ErrorCode.BAD_REQUEST, "此项已完成");
        String status = row.status().startsWith("LATER_") ? row.status().substring(6) : "LATER_" + row.status();
        var changed = row.withStatus(status);
        save(new Report(report.checked(), report.items().stream().map(i -> i.equals(row) ? changed : i).toList(), report.error()));
        return overview();
    }

    void onIngest(Set<String> ids) {
        if (ids.isEmpty() || !config().ingest()) return;
        worker.execute(() -> {
            if (!config().ingest()) return;
            try { telegram.inspect(ids); }
            catch (RuntimeException ex) { log.warn("电报入库补全待日检 type={}", ex.getClass().getSimpleName()); }
            try { forum.inspect(ids, (done, total) -> {}); }
            catch (RuntimeException ex) { log.warn("色花堂入库补全待日检 type={}", ex.getClass().getSimpleName()); }
            try { jav.inspect(ids, null); }
            catch (RuntimeException ex) { log.warn("JAV 入库补全待日检 type={}", ex.getClass().getSimpleName()); }
        });
    }

    private void inspect(Action action) {
        Set<String> ids = action == null ? null : Set.of(action.id());
        List<MetadataResult> next = new ArrayList<>(report.items());
        List<String> errors = new ArrayList<>();
        for (String source : List.of("JAVDB", "Telegram", "Sehuatang")) {
            if (action != null && !source.equals(action.source())) continue;
            try {
                java.util.function.BiConsumer<Integer,Integer> update = (done, total) ->
                        progress = new Progress(source, action == null ? null : action.id(), done, total);
                update.accept(0, 0);
                List<MetadataResult> checked = switch (source) {
                    case "JAVDB" -> jav.inspect(ids, action == null ? null : action.code(), update);
                    case "Telegram" -> telegram.inspect(ids, update);
                    default -> forum.inspect(ids, update);
                };
                update.accept(checked.size(), checked.size());
                if (action != null && checked.isEmpty()) {
                    errors.add("影片已变化，请重新检查全库");
                    continue;
                }
                Map<String, MetadataResult> deferred = new HashMap<>();
                for (var old : next)
                    if (source.equals(old.source()) && old.status().startsWith("LATER_")) deferred.put(old.id(), old);
                next.removeIf(r -> r.source().equals(source) && (ids == null || ids.contains(r.id())));
                for (var r : checked) {
                    var old = deferred.get(r.id());
                    next.add(old != null && old.status().equals("LATER_" + r.status())
                            && old.detail().equals(r.detail()) && old.name().equals(r.name()) ? r.withStatus(old.status()) : r);
                }
            } catch (RuntimeException ex) {
                log.warn("{} 补全失败 type={}", source, ex.getClass().getSimpleName());
                errors.add(source + " 检查失败，保留旧结果");
            }
        }
        save(new Report(action == null ? LocalDateTime.now(ZONE).withNano(0).toString() : report.checked(),
                List.copyOf(next), errors.isEmpty() ? null : String.join("；", errors)));
    }

    private void save(Report next) {
        try { reports.save(json.writeValueAsString(next)); }
        catch (JsonProcessingException e) { throw new IllegalStateException(e); }
        report = next;
    }
}
