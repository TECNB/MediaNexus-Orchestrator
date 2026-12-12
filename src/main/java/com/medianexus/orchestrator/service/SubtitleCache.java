package com.medianexus.orchestrator.service;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;

/** 只合并相同请求。失败不缓存，命中不延长有效期，写入计划从不放进缓存。 */
final class SubtitleCache<K, V> {
    private record Entry<V>(V value, Instant expires, long weight) {}
    private final Map<K, Entry<V>> entries = new LinkedHashMap<>();
    private final Map<K, CompletableFuture<V>> pending = new java.util.HashMap<>();
    private final Duration ttl;
    private final long capacity;
    private final ToLongFunction<V> weight;

    SubtitleCache(Duration ttl, long capacity, ToLongFunction<V> weight) {
        this.ttl = ttl;
        this.capacity = capacity;
        this.weight = weight;
    }

    V get(K key, Supplier<V> load) {
        CompletableFuture<V> mine = new CompletableFuture<>();
        CompletableFuture<V> other;
        synchronized (this) {
            var now = Instant.now();
            entries.values().removeIf(e -> !now.isBefore(e.expires()));
            var hit = entries.get(key);
            if (hit != null) return hit.value();
            other = pending.putIfAbsent(key, mine);
        }
        if (other != null) {
            try { return other.join(); }
            catch (CompletionException e) {
                if (e.getCause() instanceof RuntimeException failure) throw failure;
                throw e;
            }
        }
        try {
            V result = load.get();
            long size = weight.applyAsLong(result);
            synchronized (this) {
                if (size > 0 && size <= capacity) {
                    long used = entries.values().stream().mapToLong(Entry::weight).sum();
                    var it = entries.values().iterator();
                    while (used + size > capacity && it.hasNext()) {
                        used -= it.next().weight();
                        it.remove();
                    }
                    entries.put(key, new Entry<>(result, Instant.now().plus(ttl), size));
                }
            }
            mine.complete(result);
            return result;
        } catch (RuntimeException | Error failure) {
            mine.completeExceptionally(failure);
            throw failure;
        } finally {
            synchronized (this) { pending.remove(key); }
        }
    }
}
