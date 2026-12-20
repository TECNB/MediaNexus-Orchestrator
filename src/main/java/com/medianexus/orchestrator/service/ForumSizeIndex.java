package com.medianexus.orchestrator.service;

import com.medianexus.orchestrator.config.CloudDrive2Properties;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Share one completed size snapshot. File identity still requires a PAT hash match. */
@Component
final class ForumSizeIndex {
    private final LocalStrmDeletion pointers;
    private final CloudDrive2Properties cloud;
    private final ExecutorService workers = Executors.newFixedThreadPool(3);
    private final AtomicInteger checked = new AtomicInteger();
    private volatile int total;
    private volatile long completed;
    private boolean retrying;
    private CompletableFuture<Map<Long,List<String>>> current;

    ForumSizeIndex(LocalStrmDeletion pointers, CloudDrive2Properties cloud) {
        this.pointers = pointers;
        this.cloud = cloud;
    }

    @PreDestroy void stop() { workers.shutdownNow(); }

    String progress() {
        return retrying && total == 0 ? "重新读取媒体库目录" : total == 0 ? "读取媒体库目录" : "已核对 " + checked.get() + " / " + total + " 个入口";
    }

    synchronized Optional<Map<Long,List<String>>> snapshot() {
        if (current == null || (current.isDone() && !current.isCompletedExceptionally()
                && System.nanoTime() - completed > TimeUnit.MINUTES.toNanos(5))) {
            total = 0;
            checked.set(0);
            current = CompletableFuture.supplyAsync(
                    () -> pointers.strmFiles(Path.of(cloud.getStrmPathPrefix(), "Adult")), workers)
                    .thenCompose(this::scan);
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

    private CompletableFuture<Map<Long,List<String>>> scan(List<String> files) {
        if (files.isEmpty()) throw new IllegalStateException("媒体库入口不可用");
        total = files.size();
        List<CompletableFuture<Entry>> entries = files.stream()
                .map(file -> CompletableFuture.supplyAsync(() -> inspect(file), workers)).toList();
        return CompletableFuture.allOf(entries.toArray(CompletableFuture[]::new)).thenApply(done -> {
            Map<Long,List<String>> sizes = new HashMap<>();
            for (var task : entries) {
                var entry = task.join();
                if (entry != null) sizes.computeIfAbsent(entry.bytes(), ignored -> new ArrayList<>()).add(entry.path());
            }
            if (sizes.isEmpty()) throw new IllegalStateException("没有可核对的媒体源");
            completed = System.nanoTime();
            return sizes;
        });
    }

    private record Entry(long bytes, String path) {}

    private Entry inspect(String file) {
        try {
            String value = pointers.resolveMediaSourcePath(file);
            String root = cloud.getMediaSourcePathPrefix();
            if (value == null || !value.startsWith(root + "/Media/Adult/")) return null;
            Path source = Path.of(value);
            if (!source.normalize().equals(source)) throw new IllegalStateException("媒体源路径异常");
            return new Entry(Files.size(source), cloud.getIngestPathPrefix() + value.substring(root.length()));
        } catch (NoSuchFileException stale) {
            return null;
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        } finally {
            checked.incrementAndGet();
        }
    }
}
