package com.medianexus.orchestrator.service;

import com.medianexus.orchestrator.integration.clouddrive.CloudDrive2MediaStorage;
import com.medianexus.orchestrator.integration.clouddrive.CloudDrive2MediaStorage.Entry;
import jakarta.annotation.PreDestroy;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;

/** Keeps Adult directory size scans off the list request. */
@Component
public class MediaCapacityIndex {
    public record Capacity(Long bytes, String status) {
        private static final Capacity PENDING = new Capacity(null, "pending");
        private static final Capacity UNKNOWN = new Capacity(null, "unknown");

        public static Capacity measured(long bytes) {
            return bytes >= 0 ? new Capacity(bytes, "complete") : UNKNOWN;
        }
    }

    private final CloudDrive2MediaStorage storage;
    // ponytail: bounded in-memory cache; use a shared index if this service runs on multiple instances.
    private final Map<ScanKey, CachedCapacity> readings = new LinkedHashMap<>(16, 0.75f, true);
    private final Set<ScanKey> queued = new HashSet<>();
    private final ThreadPoolExecutor scanner = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(12_000), task -> new Thread(task, "media-capacity"));

    public MediaCapacityIndex(CloudDrive2MediaStorage storage) {
        this.storage = storage;
    }

    Capacity entry(Entry entry) {
        if (!entry.directory()) return Capacity.measured(entry.bytes());
        return read(new ScanKey(entry.path(), entry.id()), () ->
                Capacity.measured(sum(storage.cachedFolderFiles(entry.path()).values())));
    }

    synchronized void invalidate(List<String> cloudPaths) {
        readings.keySet().removeIf(key -> {
            Path cached = Path.of(key.path());
            return cloudPaths.stream().map(Path::of)
                    .anyMatch(path -> path.startsWith(cached) || cached.startsWith(path));
        });
        // A running scan may have observed the old tree before a deletion completed.
        revision++;
    }

    private long revision;

    private synchronized Capacity read(ScanKey key, Supplier<Capacity> measure) {
        CachedCapacity cached = readings.get(key);
        if (cached != null && cached.expires().isAfter(Instant.now())) return cached.capacity();
        if (queued.add(key)) {
            try {
                scanner.execute(() -> {
                    long scanRevision;
                    synchronized (this) {
                        scanRevision = revision;
                    }
                    Capacity capacity;
                    try {
                        capacity = measure.get();
                    } catch (RuntimeException exception) {
                        capacity = Capacity.UNKNOWN;
                    }
                    synchronized (this) {
                        queued.remove(key);
                        if (scanRevision == revision) {
                            Duration ttl = capacity.bytes() == null ? Duration.ofMinutes(2) : Duration.ofMinutes(30);
                            readings.put(key, new CachedCapacity(capacity, Instant.now().plus(ttl)));
                            if (readings.size() > 20_000) readings.remove(readings.keySet().iterator().next());
                        }
                    }
                });
            } catch (RejectedExecutionException full) {
                queued.remove(key);
                return Capacity.UNKNOWN;
            }
        }
        return Capacity.PENDING;
    }

    private long sum(Iterable<Long> sizes) {
        long bytes = 0;
        for (long size : sizes) {
            if (size < 0) return -1;
            bytes = Math.addExact(bytes, size);
        }
        return bytes;
    }

    @PreDestroy
    void close() {
        scanner.shutdownNow();
    }

    private record ScanKey(String path, String identity) { }

    private record CachedCapacity(Capacity capacity, Instant expires) { }
}
