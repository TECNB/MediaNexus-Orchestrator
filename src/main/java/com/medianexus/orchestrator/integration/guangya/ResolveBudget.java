package com.medianexus.orchestrator.integration.guangya;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/** 每轮共享：总截止时间含搜索，解析截止时间含认证/排队/读体；缓存不占请求或并发槽。 */
public final class ResolveBudget {
    private final Instant totalDeadline;
    private final Instant resolveDeadline;
    private final long deadlineNanos;
    private final Semaphore concurrent;
    private final boolean continuous;

    private java.util.function.Consumer<GuangyaException> fallbackObserver = failure -> {};

    public void reportFallback(GuangyaException failure) { fallbackObserver.accept(failure); }

    private ResolveBudget() {
        continuous = true;
        concurrent = new Semaphore(4, true);
        totalDeadline = resolveDeadline = Instant.MAX;
        deadlineNanos = 0;
    }

    public static ResolveBudget continuous(java.util.function.Consumer<GuangyaException> fallbackObserver) {
        ResolveBudget budget = new ResolveBudget();
        budget.fallbackObserver = fallbackObserver;
        return budget;
    }
    private int resolveRequests;
    private int originalRequests;
    private Object authenticationRefresh;

    public ResolveBudget(Instant totalDeadline, Instant resolveDeadline) {
        continuous = false;
        concurrent = new Semaphore(2, true);
        this.totalDeadline = Objects.requireNonNull(totalDeadline);
        this.resolveDeadline = Objects.requireNonNull(resolveDeadline);
        Instant deadline = totalDeadline.isBefore(resolveDeadline) ? totalDeadline : resolveDeadline;
        long remaining = Math.max(0, Math.min(Duration.ofSeconds(30).toNanos(), Duration.between(Instant.now(), deadline).toNanos()));
        deadlineNanos = System.nanoTime() + remaining;
    }
    public static ResolveBudget start() {
        Instant now = Instant.now();
        return new ResolveBudget(now.plusSeconds(45), now.plusSeconds(30));
    }
    public Instant totalDeadline() { return totalDeadline; }
    public Instant resolveDeadline() { return resolveDeadline; }
    public synchronized int resolveRequests() { return resolveRequests; }
    public synchronized boolean authenticationRefreshUsed() { return authenticationRefresh != null; }
    public Duration remaining() {
        if (continuous) return Duration.ofDays(1); // 单次 HTTP 超时由 requestTimeout 和 ProwlarrClient 分别限定
        long nanos = deadlineNanos - System.nanoTime();
        if (nanos <= 0) throw exhausted();
        return Duration.ofNanos(nanos);
    }
    public synchronized void acquireOriginalMetadata() {
        remaining();
        if (!continuous && originalRequests >= 20) throw exhausted();
        originalRequests++;
    }
    synchronized void countResolveRequest() {
        remaining();
        if (!continuous && resolveRequests >= 20) throw exhausted();
        resolveRequests++;
    }
    synchronized void joinAuthenticationRefresh(Object sharedRefresh) {
        remaining();
        if (authenticationRefresh != null && authenticationRefresh != sharedRefresh) throw new GuangyaException(GuangyaException.Reason.AUTHENTICATION, "本轮认证刷新已使用，请重新配置凭据或继续下一轮");
        authenticationRefresh = sharedRefresh;
    }
    void acquire() {
        try {
            if (!concurrent.tryAcquire(remaining().toNanos(), TimeUnit.NANOSECONDS)) throw exhausted();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new GuangyaException(GuangyaException.Reason.UNAVAILABLE, "光鸭解析等待已中断");
        }
    }
    void release() { concurrent.release(); }
    Duration requestTimeout() { Duration remaining = remaining(); return remaining.compareTo(Duration.ofSeconds(8)) < 0 ? remaining : Duration.ofSeconds(8); }
    private GuangyaException exhausted() { return new GuangyaException(GuangyaException.Reason.BUDGET_EXHAUSTED, "本轮文件核验已达到请求次数或耗时上限，未核验的片源暂不自动使用"); }
}
