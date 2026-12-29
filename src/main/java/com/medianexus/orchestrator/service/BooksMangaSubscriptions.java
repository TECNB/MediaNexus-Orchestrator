package com.medianexus.orchestrator.service;

import com.medianexus.orchestrator.dto.BooksManga.Catalog;
import com.medianexus.orchestrator.dto.BooksManga.Group;
import com.medianexus.orchestrator.dto.BooksManga.Preference;
import com.medianexus.orchestrator.dto.BooksManga.Stock;
import com.medianexus.orchestrator.dto.BooksManga.Volume;
import com.medianexus.orchestrator.dto.books.BooksTask.Selection;
import com.medianexus.orchestrator.dto.books.BooksTask.Source;
import com.medianexus.orchestrator.integration.books.BooksWorkerClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
public class BooksMangaSubscriptions {
    private final JdbcTemplate jdbc;
    private final BooksWorkerClient worker;
    private final BooksTaskQueue queue;
    private final TransactionTemplate transaction;
    private final boolean scheduled;

    public BooksMangaSubscriptions(JdbcTemplate jdbc, BooksWorkerClient worker, BooksTaskQueue queue,
                                    TransactionTemplate transaction, @Value("${BOOKS_MANGA_CRON:-}") String cron) {
        this.jdbc = jdbc;
        this.worker = worker;
        this.queue = queue;
        this.transaction = transaction;
        this.scheduled = !"-".equals(cron);
    }

    public record Subscription(long adminId, Preference preference, List<String> baseline, String message) {}
    public record Update(List<String> itemIds, String message) {}
    public record Reminder(String bookId, boolean follow, boolean autoDownload, String message) {}

    public List<Reminder> reminders(long adminId) {
        return jdbc.query("""
                SELECT book_id, follow_enabled, auto_download, last_message FROM books_manga_subscription
                WHERE admin_id = ? AND (follow_enabled OR auto_download) ORDER BY book_id
                """, (row, index) -> new Reminder(row.getString(1), row.getBoolean(2), row.getBoolean(3),
                scheduled ? row.getString(4) : "定时检查尚未开启"), adminId);
    }

    @Scheduled(cron = "${BOOKS_MANGA_CRON:-}")
    public void checkSubscriptions() {
        if (!worker.sourceEnabled(Source.KXO)) return;
        var active = jdbc.query("""
                SELECT admin_id, book_id FROM books_manga_subscription JOIN users ON users.id = admin_id
                WHERE users.user_role = 'ADMIN' AND (follow_enabled OR auto_download)
                """, (row, index) -> Map.entry(row.getLong(1), row.getString(2)));
        for (var entry : active) {
            long admin = entry.getKey();
            String book = entry.getValue();
            try {
                Catalog catalog = worker.call("manga", "volumes", Map.of("bookId", book), Catalog.class);
                transaction.executeWithoutResult(status -> publishUpdate(admin, book, catalog));
            } catch (RuntimeException failure) {
                recordMessage(admin, book, "暂时无法核实来源或任务，请查看入库记录");
            }
        }
    }

    private void publishUpdate(long admin, String book, Catalog catalog) {
        var allowed = jdbc.queryForList("""
                SELECT book_id FROM books_manga_subscription JOIN users ON users.id = admin_id
                WHERE users.user_role = 'ADMIN' AND admin_id = ? AND book_id = ?
                    AND (follow_enabled OR auto_download) FOR UPDATE
                """, String.class, admin, book);
        if (allowed.isEmpty()) return;
        Subscription current = get(admin, book);
        Update update = evaluate(current, catalog);
        if (update.itemIds().isEmpty()) {
            recordMessage(admin, book, update.message());
            return;
        }
        if (!jdbc.queryForList("""
                SELECT task_id FROM books_task_items WHERE source = 'KXO' AND stage = 'DOWNLOAD'
                  AND state IN ('QUEUED','RUNNING','VERIFY') LIMIT 1
                """, String.class).isEmpty()) {
            recordMessage(admin, book, "其他漫画正在下载，等额度更新后再检查");
            return;
        }
        var ids = update.itemIds().stream().limit(200).toList();
        queue.submit(admin, UUID.randomUUID().toString(), new Selection(Source.KXO, ids, false));
        jdbc.update("""
                UPDATE books_manga_subscription SET baseline = CONCAT_WS(',', NULLIF(baseline,''), ?),
                  last_message = ? WHERE admin_id = ? AND book_id = ?
                """, String.join(",", ids), "已提交 " + ids.size() + " 卷，请查看入库任务", admin, book);
    }

    private void recordMessage(long admin, String book, String message) {
        jdbc.update("UPDATE books_manga_subscription SET last_message = ? WHERE admin_id = ? AND book_id = ?",
                message, admin, book);
    }

    public Subscription get(long adminId, String bookId) {
        return jdbc.query("""
                SELECT follow_enabled, auto_download, baseline, last_message FROM books_manga_subscription
                WHERE admin_id = ? AND book_id = ?
                """, (row, index) -> new Subscription(adminId,
                new Preference(bookId, row.getBoolean(1), row.getBoolean(2)),
                Arrays.asList(row.getString(3).split(",")), row.getString(4)), adminId, bookId)
                .stream().findFirst().orElseGet(() -> new Subscription(adminId,
                        new Preference(bookId, false, false), List.of(), ""));
    }

    public void save(long adminId, Preference preference, Catalog catalog) {
        worker.requireSource(Source.KXO);
        String baseline = catalog.volumes().stream().filter(volume -> volume.group() == Group.VOLUME)
                .map(Volume::itemId).collect(Collectors.joining(","));
        jdbc.update("""
                INSERT INTO books_manga_subscription(admin_id, book_id, follow_enabled, auto_download, baseline)
                VALUES (?, ?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE baseline = IF(auto_download = VALUES(auto_download)
                    AND (follow_enabled OR auto_download), baseline, VALUES(baseline)),
                    follow_enabled = VALUES(follow_enabled), auto_download = VALUES(auto_download), last_message = ''
                """, adminId, preference.bookId(), preference.follow(), preference.autoDownload(), baseline);
    }

    public static Update evaluate(Subscription subscription, Catalog catalog) {
        Preference preference = subscription.preference();
        if (!preference.follow() && !preference.autoDownload()) return new Update(List.of(), "");
        if (!catalog.automaticEligible()) return new Update(List.of(), "空书架或库存未完全核实，已暂停自动下载");
        List<Volume> regular = catalog.volumes().stream().filter(volume -> volume.group() == Group.VOLUME).toList();
        if (regular.isEmpty() || regular.stream().anyMatch(volume -> volume.stock() == Stock.UNKNOWN
                || volume.stock() == Stock.AMBIGUOUS || volume.stock() == null)) {
            return new Update(List.of(), "书架库存不明或存在重复正卷，已暂停自动下载");
        }
        var fresh = regular.stream().filter(volume -> !subscription.baseline().contains(volume.itemId()))
                .filter(volume -> volume.stock() == Stock.MISSING).toList();
        if (fresh.isEmpty()) return new Update(List.of(), "暂无待补的新正卷");
        if (!preference.autoDownload()) return new Update(List.of(), "发现新正卷 " + fresh.size() + " 卷，仅提醒");
        if (catalog.remainingBytes() == null || fresh.stream().anyMatch(volume -> volume.sizeBytes() == null
                || volume.sizeBytes() <= 0)) return new Update(List.of(), "额度或大小未知，已暂停自动下载");
        long remaining = catalog.remainingBytes();
        for (Volume volume : fresh) {
            if (remaining < volume.sizeBytes()) return new Update(List.of(), "剩余额度不足，已暂停自动下载");
            remaining -= volume.sizeBytes();
        }
        return new Update(fresh.stream().map(Volume::itemId).toList(), "发现可补的新正卷 " + fresh.size() + " 卷");
    }
}
