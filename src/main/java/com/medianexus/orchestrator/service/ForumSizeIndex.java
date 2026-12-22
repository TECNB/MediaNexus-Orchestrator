package com.medianexus.orchestrator.service;

import com.medianexus.orchestrator.config.CloudDrive2Properties;
import com.medianexus.orchestrator.integration.emby.EmbyClient;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Share one completed size snapshot. Uses Emby metadata first and only stats unprobed files. File identity still requires a PAT hash match. */
@Component
final class ForumSizeIndex {
    private static final long SNAPSHOT_TTL_NANOS = TimeUnit.HOURS.toNanos(6);

    private final LocalStrmDeletion pointers;
    private final CloudDrive2Properties cloud;
    private final EmbyClient emby;
    private final ExecutorService workers = Executors.newFixedThreadPool(8);
    private final AtomicInteger checked = new AtomicInteger();
    private volatile int total;
    private volatile long completed;
    private boolean retrying;
    private CompletableFuture<Map<Long, List<String>>> current;

    ForumSizeIndex(LocalStrmDeletion pointers, CloudDrive2Properties cloud) {
        this(pointers, cloud, null);
    }

    @Autowired
    ForumSizeIndex(LocalStrmDeletion pointers, CloudDrive2Properties cloud, EmbyClient emby) {
        this.pointers = pointers;
        this.cloud = cloud;
        this.emby = emby;
    }

    @PreDestroy void stop() { workers.shutdownNow(); }

    String progress() {
        return retrying && total == 0 ? "重新读取媒体库目录" : total == 0 ? "读取媒体库目录" : "已核对 " + checked.get() + " / " + total + " 个入口";
    }

    synchronized void record(long bytes, String remotePath) {
        if (bytes <= 0 || remotePath == null || remotePath.isBlank()) return;
        if (current != null && current.isDone() && !current.isCompletedExceptionally()) {
            Map<Long, List<String>> snapshot = current.join();
            List<String> paths = snapshot.computeIfAbsent(bytes, ignored -> new CopyOnWriteArrayList<>());
            if (!paths.contains(remotePath)) paths.add(remotePath);
        }
    }

    synchronized Optional<Map<Long, List<String>>> snapshot() {
        if (current == null || (current.isDone() && !current.isCompletedExceptionally()
                && System.nanoTime() - completed > SNAPSHOT_TTL_NANOS)) {
            total = 0;
            checked.set(0);
            Path adultStrmRoot = Path.of(cloud.getStrmPathPrefix(), "Adult");
            current = CompletableFuture.supplyAsync(() -> {
                Map<String, Long> embySizes = loadEmbySizes(adultStrmRoot);
                List<String> files = pointers.strmFiles(adultStrmRoot);
                return new ScanInput(files, embySizes);
            }, workers).thenCompose(this::scan);
        }
        if (!current.isDone()) return Optional.empty();
        try {
            var snapshot = current.join();
            retrying = false;
            return Optional.of(snapshot);
        } catch (RuntimeException failed) {
            current = null;
            total = 0;
            if (!retrying && failed instanceof java.util.concurrent.CompletionException) {
                retrying = true;
                org.slf4j.LoggerFactory.getLogger(getClass()).warn("跨库查重索引读取异常，下一轮重建 type={}",
                        failed.getCause() == null ? "unknown" : failed.getCause().getClass().getSimpleName());
                return Optional.empty();
            }
            retrying = false;
            throw failed;
        }
    }

    private Map<String, Long> loadEmbySizes(Path adultStrmRoot) {
        if (emby == null) return Map.of();
        try {
            return emby.listMediaSizesUnderRoot(adultStrmRoot.toString());
        } catch (RuntimeException unavailable) {
            org.slf4j.LoggerFactory.getLogger(getClass()).warn("Emby 批量体积预取不可用，回退逐项核对 type={}",
                    unavailable.getClass().getSimpleName());
            return Map.of();
        }
    }

    private record ScanInput(List<String> files, Map<String, Long> embySizes) {}

    private CompletableFuture<Map<Long, List<String>>> scan(ScanInput input) {
        List<String> files = input.files();
        if (files.isEmpty()) throw new IllegalStateException("媒体库入口不可用");
        total = files.size();
        Map<String, Long> embySizes = input.embySizes();
        List<CompletableFuture<Entry>> entries = files.stream()
                .map(file -> CompletableFuture.supplyAsync(() -> inspect(file, embySizes), workers)).toList();
        return CompletableFuture.allOf(entries.toArray(CompletableFuture[]::new)).thenApply(done -> {
            Map<Long, List<String>> sizes = new ConcurrentHashMap<>();
            for (var task : entries) {
                var entry = task.join();
                if (entry != null) sizes.computeIfAbsent(entry.bytes(), ignored -> new CopyOnWriteArrayList<>()).add(entry.path());
            }
            if (sizes.isEmpty()) throw new IllegalStateException("没有可核对的媒体源");
            completed = System.nanoTime();
            return sizes;
        });
    }

    private record Entry(long bytes, String path) {}

    private Entry inspect(String file, Map<String, Long> embySizes) {
        try {
            String value = pointers.resolveMediaSourcePath(file);
            String root = cloud.getMediaSourcePathPrefix();
            if (value == null || !value.startsWith(root + "/Media/Adult/")) return null;
            Path source = Path.of(value);
            if (!source.normalize().equals(source)) throw new IllegalStateException("媒体源路径异常");
            Long indexedSize = embySizes.get(file);
            long size = indexedSize != null && indexedSize > 0 ? indexedSize : Files.size(source);
            return new Entry(size, cloud.getIngestPathPrefix() + value.substring(root.length()));
        } catch (NoSuchFileException stale) {
            return null;
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        } finally {
            checked.incrementAndGet();
        }
    }
}
