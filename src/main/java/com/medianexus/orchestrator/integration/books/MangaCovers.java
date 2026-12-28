package com.medianexus.orchestrator.integration.books;

import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import com.medianexus.orchestrator.dto.BooksManga.Cover;
import org.springframework.http.HttpStatus;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Semaphore;

public final class MangaCovers {
    private record Key(long adminId, String work) {}
    private record Entry(String url, long created) {}

    private final Map<Key, Entry> entries = new LinkedHashMap<>();
    private final Semaphore slots = new Semaphore(3);

    public synchronized void remember(long adminId, String work, String url) {
        var key = new Key(adminId, work);
        entries.remove(key);
        if (url == null) return;
        if (entries.size() >= 512) entries.remove(entries.keySet().iterator().next());
        entries.put(key, new Entry(url, System.nanoTime()));
    }

    private synchronized String lookup(long adminId, String work) {
        var key = new Key(adminId, work);
        var entry = entries.get(key);
        if (entry == null || System.nanoTime() - entry.created() >= Duration.ofMinutes(15).toNanos()) {
            entries.remove(key);
            throw new BusinessException(ErrorCode.NOT_FOUND, "暂无封面", HttpStatus.NOT_FOUND);
        }
        return entry.url();
    }

    public Cover read(BooksWorkerClient worker, long adminId, String work) {
        var url = lookup(adminId, work);
        if (!slots.tryAcquire()) {
            throw new BusinessException(ErrorCode.TOO_MANY_REQUESTS, "封面加载繁忙", HttpStatus.TOO_MANY_REQUESTS);
        }
        try {
            return worker.call("manga", "cover", Map.of("coverUrl", url), Cover.class);
        } finally {
            slots.release();
        }
    }
}
