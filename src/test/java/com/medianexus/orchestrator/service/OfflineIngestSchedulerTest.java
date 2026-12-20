package com.medianexus.orchestrator.service;

import com.medianexus.orchestrator.integration.openlist.OpenListClient;
import com.medianexus.orchestrator.integration.openlist.OpenListOfflineTaskInfo;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class OfflineIngestSchedulerTest {
    @Test void sixIndependentDownloadsRemainActiveWithoutWaitingForCompletion() throws Exception {
        var client = mappedClient();
        when(client.offlineTaskInfo(anyString())).thenAnswer(call -> snapshot(call.getArgument(0), 1));
        var started = new CountDownLatch(6);
        try (var scheduler = new OfflineIngestScheduler(client)) {
            for (int i = 0; i < 6; i++) {
                scheduler.enqueue("/item-" + i, "hash-" + i, Duration.ofSeconds(10), Duration.ofMillis(20),
                        submission("id-" + i, started));
            }
            assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
            for (int i = 0; i < 6; i++) {
                verify(client, timeout(2000).atLeastOnce()).offlineTaskInfo("id-" + i);
                assertThat(scheduler.alternativeReleaseAvailable("/item-" + i, "other")).isFalse();
            }
        }
    }

    @Test void manualCancelRetriesUpstreamFailureAndStopsScheduledPolls() throws Exception {
        var client = mappedClient();
        var download = mock(OfflineIngestScheduler.Download.class);
        var checkpoint = mock(Runnable.class);
        String id = "pat:media-b:one";
        when(client.offlineTaskInfo(id)).thenReturn(snapshot(id, 1));
        doThrow(new com.medianexus.orchestrator.integration.openlist.OpenListClientException("unavailable"))
                .doNothing().when(client).cancelActiveDownload(id);
        try (var scheduler = new OfflineIngestScheduler(client);
             var binding = IngestStageTiming.task("MOVIE", "m")) {
            scheduler.scheduleTask("DOWNLOADING", id, "/library", "hash",
                    Duration.ofMinutes(1), Duration.ofMillis(30), download);
            verify(download, timeout(2000).atLeastOnce()).progress(any());
            assertThatThrownBy(() -> scheduler.cancelDownload("movie:m", id, checkpoint)).hasMessage("unavailable");
            verifyNoInteractions(checkpoint);
            scheduler.cancelDownload("movie:m", id, checkpoint);
            assertThatThrownBy(() -> scheduler.cancelDownload("movie:m", id, checkpoint))
                    .isInstanceOf(IllegalStateException.class);
            verify(checkpoint).run();
            verify(client, times(2)).cancelActiveDownload(id);
            clearInvocations(client);
            verify(client, after(120).never()).offlineTaskInfo(id);
            verify(download, never()).organize(any());
            verify(download, never()).failed(any());
        }
    }

    @Test void completedStagedDownloadResumesOnlyOrganizationAcrossIsolatedClaim() throws Exception {
        var client = mappedClient();
        var directory = client.offlineDirectoryForPath("/library");
        try (var scheduler = new OfflineIngestScheduler(client)) {
            scheduler.retainOrganizationRecovery("series:old", directory, "hash");
            var target = new OfflineIngestScheduler.ReplacementTarget(42, 1, "/library", directory);
            scheduler.markRecoveryIsolated("series:old", target);
            var download = mock(OfflineIngestScheduler.Download.class);
            when(download.replacementTarget(directory)).thenReturn(target);
            scheduler.scheduleTask("ORGANIZING", "receipt", "/library", "hash",
                    Duration.ofMinutes(1), Duration.ofSeconds(1), download);
            verify(download, timeout(2000)).organize("receipt");
            verify(download, never()).submit();
            verify(download, never()).prepare();
            assertThat(scheduler.alternativeReleaseAvailable("/library", "hash")).isFalse();
        }
    }

    @Test void prewriteRefusalCannotReleaseOldOrDurableOwners() throws Exception {
        var client = mappedClient();
        try (var scheduler = new OfflineIngestScheduler(client)) {
            scheduler.retainOrganizationRecovery("movie:old", "/old", "hash");
            scheduler.refuseOrganizationAdmission("movie:old", "/old", "hash");
            assertThatThrownBy(() -> scheduler.enqueueOrganizationRecovery("movie:other", "other", "/old", "hash", () -> {}))
                    .isInstanceOf(java.util.concurrent.RejectedExecutionException.class);
            var refused = new CountDownLatch(1);
            scheduler.enqueueOrganizationRecovery("movie:new", "new", "/new", "newhash", () -> {
                scheduler.refuseOrganizationAdmission("movie:new", "/new", "newhash"); refused.countDown();
            });
            assertThat(refused.await(2, TimeUnit.SECONDS)).isTrue();
            var accepted = new CountDownLatch(1);
            scheduler.enqueueOrganizationRecovery("movie:next", "next", "/new", "newhash", accepted::countDown);
            assertThat(accepted.await(2, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test void exactLateCompletedOwnerCanResumeItsRetainedClaim() throws Exception {
        try (var scheduler = new OfflineIngestScheduler(mappedClient())) {
            scheduler.retainOrganizationRecovery("movie:original", "/old", "hash");
            var ran = new CountDownLatch(1);
            scheduler.enqueueOrganizationRecovery("movie:original", "original", "/old", "hash", ran::countDown);
            assertThat(ran.await(2, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test void queuedDownloadWaitsForOriginalRecoveryWithoutBlockingIt() throws Exception {
        var client = mappedClient();
        when(client.offlineTaskInfo("next")).thenReturn(snapshot("next", 2));
        try (var scheduler = new OfflineIngestScheduler(client)) {
            scheduler.retainOrganizationRecovery("movie:original", "/same", "original");
            var submitted = new CountDownLatch(1);
            var queued = scheduler.enqueue("/same", "next", Duration.ofSeconds(5), Duration.ofMillis(5), submission("next", submitted));
            var recovered = new CountDownLatch(1);
            scheduler.enqueueOrganizationRecovery("movie:original", "original", "/same", "original", recovered::countDown);
            assertThat(recovered.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(submitted.getCount()).isOne();
            scheduler.completeOrganizationRecovery("movie:original", "/same", "original");
            queued.get(2, TimeUnit.SECONDS);
            assertThat(submitted.getCount()).isZero();
        }
    }

    @Test void resumedTerminalDownloadReleasesOnlyItsOwnRestartClaimWithoutResubmitting() throws Exception {
        var client = mappedClient();
        when(client.offlineTaskInfo("saved")).thenReturn(snapshot("saved", 7));
        when(client.offlineTaskInfo("next")).thenReturn(snapshot("next", 2));
        var submitted = new CountDownLatch(1);
        try (var scheduler = new OfflineIngestScheduler(client)) {
            scheduler.retainRestartClaim("movie:original", "/same", "original");
            try (var ignored = IngestStageTiming.task("MOVIE", "original")) {
                scheduler.scheduleTask("DOWNLOADING", "saved", "/same", "original", Duration.ofSeconds(5),
                        Duration.ofMillis(5), submission("forbidden", submitted));
                assertThatThrownBy(() -> scheduler.scheduleTask("DOWNLOADING", "", "/same", "original",
                        Duration.ofSeconds(5), Duration.ofMillis(5), submission("forbidden", submitted)))
                        .isInstanceOf(IllegalStateException.class);
            }
            scheduler.enqueue("/same", "next", Duration.ofSeconds(5), Duration.ofMillis(5),
                    submission("next", new CountDownLatch(1))).get(2, TimeUnit.SECONDS);
            assertThat(submitted.getCount()).isOne();
            verify(client).offlineTaskInfo("saved");
        }
    }

    @Test void quiescenceNeverProvesRetirementOrInterruptsAnActiveWriter() throws Exception {
        var scheduler = new OfflineIngestScheduler(mappedClient());
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var interrupted = new java.util.concurrent.atomic.AtomicBoolean();
        scheduler.enqueueOrganizationRecovery("movie:one", "one", "/one", "hash", () -> {
            entered.countDown();
            try { release.await(); }
            catch (InterruptedException unexpected) { interrupted.set(true); Thread.currentThread().interrupt(); }
        });
        try {
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(scheduler.quiesceOrganizationRecovery()).isFalse();
            assertThat(interrupted.get()).isFalse();
            assertThatThrownBy(() -> scheduler.enqueueOrganizationRecovery("movie:two", "two", "/two", "other", () -> {}))
                    .isInstanceOf(java.util.concurrent.RejectedExecutionException.class);
            release.countDown();
            assertThat(scheduler.quiesceOrganizationRecovery()).isTrue();
        } finally { release.countDown(); scheduler.close(); }
    }

    @Test void idleQuiescenceClosesAdmissionWithoutConsumingShutdownGrace() {
        try (var scheduler = new OfflineIngestScheduler(mappedClient())) {
            long started = System.nanoTime();
            assertThat(scheduler.quiesceOrganizationRecovery()).isTrue();
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).isLessThan(1000);
            assertThatThrownBy(() -> scheduler.enqueue("/one", "hash", Duration.ofSeconds(1), Duration.ofMillis(10), new DownloadStub()))
                    .isInstanceOf(java.util.concurrent.RejectedExecutionException.class);
        }
    }

    @Test void durableRecoveryTicksCoalesceAndKeepOtherOwnerClaims() throws Exception {
        OpenListClient client = mappedClient();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (OfflineIngestScheduler scheduler = new OfflineIngestScheduler(client)) {
            scheduler.enqueueOrganizationRecovery("movie:one", "one", "/one", "hash", () -> {
                entered.countDown(); await(release);
            });
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> scheduler.enqueueOrganizationRecovery("movie:one", "one", "/one", "hash", () -> {}))
                    .isInstanceOf(java.util.concurrent.RejectedExecutionException.class);
            scheduler.completeOrganizationRecovery("movie:other", "/one", "hash");
            assertThatThrownBy(() -> scheduler.enqueueOrganizationRecovery("movie:two", "two", "/one", "hash", () -> {}))
                    .isInstanceOf(java.util.concurrent.RejectedExecutionException.class);
            release.countDown();
        } finally { release.countDown(); }
    }

    @Test void unknownRestartIdentityProtectsItsPathAndHashWithoutPausingOtherWork() throws Exception {
        var client = mappedClient();
        when(client.offlineDirectoryForPath("/old")).thenReturn(new OpenListClient.OfflineDirectory("unknown", "", "/"));
        when(client.offlineTaskInfo("fresh")).thenReturn(snapshot("fresh", 2));
        try (var scheduler = new OfflineIngestScheduler(client)) {
            scheduler.retainRestartClaim("movie:original", "/old", "old-hash");
            var wronglySubmitted = new CountDownLatch(1);
            scheduler.enqueue("/old/child", "other-hash", Duration.ofSeconds(5), Duration.ofMillis(5), submission("blocked", wronglySubmitted));
            scheduler.enqueue("/alias", "old-hash", Duration.ofSeconds(5), Duration.ofMillis(5), submission("blocked", wronglySubmitted));
            assertThatThrownBy(() -> scheduler.enqueueOrganizationRecovery("movie:other", "other", "/old/other", "write", () -> {}))
                    .isInstanceOf(java.util.concurrent.RejectedExecutionException.class);
            var recovered = new CountDownLatch(1);
            scheduler.enqueueOrganizationRecovery("anime:other", "other", "/anime", "anime-hash", recovered::countDown);
            scheduler.enqueue("/new", "new-hash", Duration.ofSeconds(5), Duration.ofMillis(5), new DownloadStub() {
                public String submit() { return "fresh"; }
            }).get(2, TimeUnit.SECONDS);
            assertThat(recovered.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(wronglySubmitted.getCount()).isEqualTo(1);
        }
    }

    @Test
    void blockedFirstSubmissionDoesNotBlockSecondDistinctDirectory() throws Exception {
        OpenListClient client = mappedClient();
        CountDownLatch firstEntered = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch secondEntered = new CountDownLatch(1);
        try (OfflineIngestScheduler scheduler = new OfflineIngestScheduler(client)) {
            scheduler.enqueue("/one", "hash-one", Duration.ofSeconds(5), Duration.ofMillis(10), new DownloadStub() {
                @Override public String submit() {
                    firstEntered.countDown();
                    await(releaseFirst);
                    return "one";
                }
            });
            assertThat(firstEntered.await(2, TimeUnit.SECONDS)).isTrue();
            scheduler.enqueue("/two", "hash-two", Duration.ofSeconds(5), Duration.ofMillis(10), new DownloadStub() {
                @Override public String submit() { secondEntered.countDown(); return "two"; }
            });
            assertThat(secondEntered.await(2, TimeUnit.SECONDS)).isTrue();
            releaseFirst.countDown();
        } finally { releaseFirst.countDown(); }
    }

    @Test
    void blockedOrganizationOnlyBlocksConflictingDirectoryAndHash() throws Exception {
        OpenListClient client = mappedClient();
        when(client.offlineTaskInfo("first")).thenReturn(snapshot("first", 2));
        when(client.offlineTaskInfo("second")).thenReturn(snapshot("second", 1));
        when(client.offlineTaskInfo("third")).thenReturn(snapshot("third", 1));
        CountDownLatch organizing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch second = new CountDownLatch(1);
        CountDownLatch third = new CountDownLatch(1);
        CountDownLatch sameDirectory = new CountDownLatch(1);
        CountDownLatch sameHash = new CountDownLatch(1);
        CountDownLatch fourth = new CountDownLatch(1);
        try (OfflineIngestScheduler scheduler = new OfflineIngestScheduler(client)) {
            scheduler.enqueue("/first", "a", Duration.ofSeconds(5), Duration.ofMillis(5), new DownloadStub() {
                public String submit() { return "first"; }
                public void organize(String id) { organizing.countDown(); await(release); }
            });
            assertThat(organizing.await(2, TimeUnit.SECONDS)).isTrue();
            scheduler.enqueue("/first/season", "b", Duration.ofSeconds(5), Duration.ofMillis(5), submission("blocked", sameDirectory));
            scheduler.enqueue("/alias", "a", Duration.ofSeconds(5), Duration.ofMillis(5), submission("blocked", sameHash));
            scheduler.enqueue("/second", "c", Duration.ofSeconds(5), Duration.ofMillis(5), submission("second", second));
            scheduler.enqueue("/third", "d", Duration.ofSeconds(5), Duration.ofMillis(5), submission("third", third));
            scheduler.enqueue("/fourth", "e", Duration.ofSeconds(5), Duration.ofMillis(5), submission("fourth", fourth));
            assertThat(second.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(third.await(2, TimeUnit.SECONDS)).isTrue();
            verify(client, timeout(2000).atLeast(2)).offlineTaskInfo("second");
            verify(client, timeout(2000).atLeast(2)).offlineTaskInfo("third");
            assertThat(sameDirectory.getCount()).isEqualTo(1);
            assertThat(sameHash.getCount()).isEqualTo(1);
            assertThat(fourth.await(2, TimeUnit.SECONDS)).isTrue();
            release.countDown();
        } finally { release.countDown(); }
    }

    @Test
    void accountRootAllowsTwoDownloadsButOrganizationsRemainSerial() throws Exception {
        var client = mappedClient();
        var submitted = new CountDownLatch(2);
        var organizing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var active = new java.util.concurrent.atomic.AtomicInteger();
        var maximum = new java.util.concurrent.atomic.AtomicInteger();
        var completed = new java.util.concurrent.atomic.AtomicInteger();
        when(client.offlineTaskInfo(anyString())).thenAnswer(call -> snapshot(call.getArgument(0), 2));
        try (var scheduler = new OfflineIngestScheduler(client)) {
            java.util.function.Consumer<String> organize = ignored -> {
                maximum.accumulateAndGet(active.incrementAndGet(), Math::max);
                organizing.countDown(); await(release);
                completed.incrementAndGet(); active.decrementAndGet();
            };
            var first = scheduler.enqueue("/one", "one-hash", Duration.ofSeconds(5), Duration.ofMillis(5), new DownloadStub() {
                public String submit() { submitted.countDown(); await(submitted); return "one"; }
                public void organize(String id) { organize.accept(id); }
            });
            var second = scheduler.enqueue("/two", "two-hash", Duration.ofSeconds(5), Duration.ofMillis(5), new DownloadStub() {
                public String submit() { submitted.countDown(); await(submitted); return "two"; }
                public void organize(String id) { organize.accept(id); }
            });
            assertThat(submitted.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(organizing.await(2, TimeUnit.SECONDS)).isTrue();
            Thread.sleep(50);
            assertThat(active.get()).isEqualTo(1);
            release.countDown(); first.get(2, TimeUnit.SECONDS); second.get(2, TimeUnit.SECONDS);
            assertThat(maximum.get()).isEqualTo(1); assertThat(completed.get()).isEqualTo(2);
        } finally { release.countDown(); }
    }

    @Test
    void earlyPatPollsUseReceiptOffsetsThenResumeRegularDelay() {
        long second = TimeUnit.SECONDS.toNanos(1);
        long interval = 10 * second;
        assertThat(OfflineIngestScheduler.nextPatPollDelay(0, interval)).isEqualTo(2 * second);
        assertThat(OfflineIngestScheduler.nextPatPollDelay(2 * second + 1, interval)).isEqualTo(3 * second - 1);
        assertThat(OfflineIngestScheduler.nextPatPollDelay(6 * second, interval)).isEqualTo(4 * second);
        assertThat(OfflineIngestScheduler.nextPatPollDelay(10 * second, interval)).isEqualTo(interval);
        assertThat(OfflineIngestScheduler.nextPatPollDelay(24 * second, interval)).isEqualTo(interval);
        assertThat(OfflineIngestScheduler.nextPatPollDelay(0, second)).isEqualTo(second);
    }

    @Test
    void newlyAcceptedPatDownloadStopsAtFirstCompletePoll() throws Exception {
        OpenListClient client = mappedClient();
        String id = "pat:adult:upstream";
        when(client.offlineTaskInfo(id)).thenReturn(snapshot(id, 2));
        try (OfflineIngestScheduler scheduler = new OfflineIngestScheduler(client)) {
            long start = System.nanoTime();
            scheduler.enqueue("/one", "a", Duration.ofMinutes(2), Duration.ofSeconds(10),
                    new DownloadStub() {
                        public String submit() { return id; }
                        final java.util.List<String> logs = new java.util.ArrayList<>();
                        public void stage(String message) { logs.add(message); }
                        public void organize(String upstream) {
                            assertThat(logs).contains("第一次查询 · 下载进度 100%");
                            assertThat(logs).anyMatch(line -> line.startsWith("确认下载成功"));
                        }
                    }).get(6, TimeUnit.SECONDS);
            assertThat(System.nanoTime() - start).isGreaterThanOrEqualTo(TimeUnit.SECONDS.toNanos(2));
            verify(client, times(1)).offlineTaskInfo(id);
        }
    }

    @Test
    void periodicQueriesNeverOverlapAndOnlyConfirmedCompletionOrganizes() throws Exception {
        OpenListClient client = mappedClient();
        java.util.concurrent.atomic.AtomicInteger active = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger maximum = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger queries = new java.util.concurrent.atomic.AtomicInteger();
        when(client.offlineTaskInfo("upstream")).thenAnswer(call -> {
            maximum.accumulateAndGet(active.incrementAndGet(), Math::max);
            Thread.sleep(20);
            int count = queries.incrementAndGet();
            active.decrementAndGet();
            return snapshot("upstream", count < 4 ? 5 : 2);
        });
        CountDownLatch organized = new CountDownLatch(1);
        try (OfflineIngestScheduler scheduler = new OfflineIngestScheduler(client)) {
            scheduler.enqueue("/one", "a", Duration.ofSeconds(5), Duration.ofMillis(2), new DownloadStub() {
                final java.util.List<String> logs = new java.util.ArrayList<>();
                public void stage(String message) { logs.add(message); }
                public void organize(String id) {
                    assertThat(queries.get()).isEqualTo(4);
                    assertThat(logs).containsSequence("第一次查询 · 下载进度 10%", "第二次查询 · 下载进度 10%",
                            "第三次查询 · 下载进度 10%", "第四次查询 · 下载进度 100%");
                    organized.countDown();
                }
            }).get(2, TimeUnit.SECONDS);
            assertThat(organized.getCount()).isZero();
            assertThat(maximum.get()).isEqualTo(1);
            verify(client, never()).retryOfflineTask(anyString());
        }
    }

    @Test
    void unknownSubmissionAndUnconfirmedCancellationNeverReplayOrFreeClaims() throws Exception {
        OpenListClient client = mappedClient();
        when(client.offlineTaskInfo("canceling")).thenReturn(snapshot("canceling", 3));
        CountDownLatch unknown = new CountDownLatch(1);
        CountDownLatch cancelled = new CountDownLatch(1);
        CountDownLatch third = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger attempts = new java.util.concurrent.atomic.AtomicInteger();
        try (OfflineIngestScheduler scheduler = new OfflineIngestScheduler(client)) {
            scheduler.enqueue("/unknown", "unknown", Duration.ofMillis(30), Duration.ofMillis(5), new DownloadStub() {
                public String submit() { attempts.incrementAndGet(); throw new IllegalStateException("response lost"); }
                public void failed(RuntimeException failure) { unknown.countDown(); }
            });
            scheduler.enqueue("/canceling", "canceling", Duration.ofMillis(30), Duration.ofMillis(5), new DownloadStub() {
                public String submit() { return "canceling"; }
                public void organize(String id) { throw new AssertionError("unconfirmed download must not organize"); }
                public void failed(RuntimeException failure) { cancelled.countDown(); }
            });
            assertThat(unknown.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(cancelled.await(2, TimeUnit.SECONDS)).isTrue();
            scheduler.enqueue("/third", "third", Duration.ofSeconds(5), Duration.ofMillis(5), submission("third", third));
            assertThat(third.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(scheduler.alternativeReleaseAvailable("/unknown", "different")).isFalse();
            assertThat(scheduler.alternativeReleaseAvailable("/alias", "unknown")).isFalse();
            assertThat(attempts.get()).isEqualTo(1);
            verify(client, times(1)).cancelOfflineTask("canceling");
            verify(client, never()).deleteOfflineTask(anyString());
            verify(client, never()).remove(anyString(), any());
        }
    }

    @Test
    void resourceConflictIsPreSubmissionAndReleasesCapacityAfterItsFailureCheckpoint() throws Exception {
        OpenListClient client = mappedClient();
        doThrow(new IllegalStateException("PAT 相同资源")).when(client).requireOfflineResourceAvailable("/first", "a");
        var refused = new java.util.concurrent.atomic.AtomicInteger();
        CountDownLatch next = new CountDownLatch(1);
        try (OfflineIngestScheduler scheduler = new OfflineIngestScheduler(client)) {
            var failed = scheduler.enqueue("/first", "a", Duration.ofSeconds(5), Duration.ofMillis(5), new DownloadStub() {
                public void prepare() { throw new AssertionError("refusal precedes directory writes"); }
                public String submit() { refused.incrementAndGet(); return "must-not-submit"; }
            });
            assertThatThrownBy(() -> failed.get(2, TimeUnit.SECONDS)).hasCauseInstanceOf(IllegalStateException.class);
            scheduler.enqueue("/first", "b", Duration.ofSeconds(5), Duration.ofMillis(5), submission("next", next));
            assertThat(next.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(refused.get()).isZero();
        }
    }

    @Test
    void preparationFailureDoesNotStallOtherJobsAndExternalPatActivityDoesNotBlockAdmission() throws Exception {
        OpenListClient client = mappedClient();
        CountDownLatch second = new CountDownLatch(1);
        try (OfflineIngestScheduler scheduler = new OfflineIngestScheduler(client)) {
            scheduler.enqueue("/first", "a", Duration.ofSeconds(5), Duration.ofMillis(5), new DownloadStub() {
                public void prepare() { throw new IllegalStateException("bad directory"); }
            });
            scheduler.enqueue("/second", "b", Duration.ofSeconds(5), Duration.ofMillis(5), submission("second", second));
            assertThat(second.await(2, TimeUnit.SECONDS)).isTrue();
        }
        when(client.unfinishedOfflineTaskCount()).thenReturn(793);
        when(client.usesPat("/third")).thenReturn(true);
        CountDownLatch submitted = new CountDownLatch(1);
        try (OfflineIngestScheduler scheduler = new OfflineIngestScheduler(client)) {
            scheduler.enqueue("/third", "c", Duration.ofSeconds(5), Duration.ofMillis(5), submission("third", submitted));
            assertThat(submitted.await(2, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void mountAliasesAndUnresolvedMappingsCannotBypassLifecycleExclusion() throws Exception {
        OpenListClient client = mappedClient();
        when(client.offlineDirectoryForPath("/mount-a/show")).thenReturn(new OpenListClient.OfflineDirectory("same", "root", "/show"));
        when(client.offlineDirectoryForPath("/mount-b/show")).thenReturn(new OpenListClient.OfflineDirectory("same", "root", "/show"));
        when(client.offlineDirectoryForPath("/unknown")).thenReturn(new OpenListClient.OfflineDirectory("unknown", "", "/"));
        when(client.offlineDirectoryForPath("/different-root")).thenReturn(new OpenListClient.OfflineDirectory("same", "another-root", "/other"));
        when(client.offlineDirectoryForPath("/blank-root")).thenReturn(new OpenListClient.OfflineDirectory("same", "", "/other"));
        when(client.offlineTaskInfo("first")).thenReturn(snapshot("first", 1));
        CountDownLatch first = new CountDownLatch(1);
        CountDownLatch alias = new CountDownLatch(1);
        CountDownLatch unknown = new CountDownLatch(1);
        CountDownLatch differentRoot = new CountDownLatch(1);
        CountDownLatch blankRoot = new CountDownLatch(1);
        try (OfflineIngestScheduler scheduler = new OfflineIngestScheduler(client)) {
            scheduler.enqueue("/mount-a/show", "a", Duration.ofSeconds(5), Duration.ofMillis(5), submission("first", first));
            assertThat(first.await(2, TimeUnit.SECONDS)).isTrue();
            scheduler.enqueue("/mount-b/show", "b", Duration.ofSeconds(5), Duration.ofMillis(5), submission("alias", alias));
            scheduler.enqueue("/unknown", "c", Duration.ofSeconds(5), Duration.ofMillis(5), submission("unknown", unknown));
            scheduler.enqueue("/different-root", "d", Duration.ofSeconds(5), Duration.ofMillis(5), submission("different", differentRoot));
            scheduler.enqueue("/blank-root", "e", Duration.ofSeconds(5), Duration.ofMillis(5), submission("blank", blankRoot));
            verify(client, timeout(2000).atLeast(2)).offlineTaskInfo("first");
            assertThat(alias.getCount()).isEqualTo(1);
            assertThat(unknown.getCount()).isEqualTo(1);
            assertThat(differentRoot.getCount()).isEqualTo(1);
            assertThat(blankRoot.getCount()).isEqualTo(1);
        }
    }

    @Test
    void batchKeepsDirectoryUntilAllItemsFinishAndQueueRejectsOverflow() throws Exception {
        OpenListClient client = mappedClient();
        when(client.offlineTaskInfo("one")).thenReturn(snapshot("one", 2));
        when(client.offlineTaskInfo("two")).thenReturn(snapshot("two", 1));
        CountDownLatch one = new CountDownLatch(1);
        CountDownLatch two = new CountDownLatch(1);
        CountDownLatch outside = new CountDownLatch(1);
        try (OfflineIngestScheduler scheduler = new OfflineIngestScheduler(client)) {
            var batch = scheduler.enqueueBatch(java.util.List.of(
                    new OfflineIngestScheduler.DownloadRequest("/batch", "a", Duration.ofSeconds(5), Duration.ofMillis(5), submission("one", one)),
                    new OfflineIngestScheduler.DownloadRequest("/batch", "b", Duration.ofSeconds(5), Duration.ofMillis(5), submission("two", two))));
            assertThat(one.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(two.await(2, TimeUnit.SECONDS)).isTrue();
            batch.get(0).get(2, TimeUnit.SECONDS);
            scheduler.enqueue("/batch", "outside", Duration.ofSeconds(5), Duration.ofMillis(5), submission("outside", outside));
            verify(client, timeout(2000).atLeast(2)).offlineTaskInfo("two");
            assertThat(outside.getCount()).isEqualTo(1);
        }
        CountDownLatch blocked = new CountDownLatch(1);
        try (OfflineIngestScheduler scheduler = new OfflineIngestScheduler(client)) {
            for (int i = 0; i < 128; i++) {
                scheduler.enqueue("/same", "same", Duration.ofSeconds(5), Duration.ofMillis(5), new DownloadStub() {
                    public String submit() { await(blocked); return "blocked"; }
                });
            }
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> scheduler.enqueue("/overflow", "overflow",
                    Duration.ofSeconds(5), Duration.ofMillis(5), new DownloadStub()))
                    .isInstanceOf(java.util.concurrent.RejectedExecutionException.class);
            blocked.countDown();
        } finally { blocked.countDown(); }
    }

    @Test void discardedTimeoutReleasesBatchWithoutPollingCancellationOrReplayingCleanup() throws Exception {
        var client = mappedClient();
        when(client.offlineTaskInfo(eq("upstream"), any(Duration.class))).thenReturn(snapshot("upstream", 1));
        var discarded = new java.util.concurrent.atomic.AtomicInteger();
        var failed = new java.util.concurrent.atomic.AtomicInteger();
        try (var scheduler = new OfflineIngestScheduler(client)) {
            var download = new OfflineIngestScheduler.DiscardableDownload() {
                public void prepare() { }
                public String submit() { return "upstream"; }
                public void submitted(String id) { }
                public void progress(OpenListOfflineTaskInfo snapshot) { }
                public void organize(String id) { throw new AssertionError("timed out item must not organize"); }
                public void failed(RuntimeException failure) {
                    failed.incrementAndGet();
                    assertThat(failure.getMessage()).contains("DOWNLOAD_TIMEOUT", "cleanup=FAILED");
                }
                public void stage(String message) { }
                public String discard(String id) {
                    assertThat(id).isEqualTo("upstream");
                    discarded.incrementAndGet();
                    return "cancel=ACKNOWLEDGED; cleanup=FAILED";
                }
            };
            assertThatThrownBy(() -> scheduler.enqueue("/same", "first", Duration.ofMillis(30),
                    Duration.ofSeconds(10), download).get(2, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(com.medianexus.orchestrator.integration.openlist.OpenListClientException.class);
            assertThat(discarded.get()).isEqualTo(1);
            assertThat(failed.get()).isEqualTo(1);
            assertThat(scheduler.alternativeReleaseAvailable("/same", "first")).isTrue();
            when(client.offlineTaskInfo("next")).thenReturn(snapshot("next", 2));
            scheduler.enqueue("/same", "next", Duration.ofSeconds(2), Duration.ofMillis(5),
                    new DownloadStub() { public String submit() { return "next"; } }).get(2, TimeUnit.SECONDS);
            verify(client, never()).offlineTaskInfo("upstream");
            verify(client, never()).cancelOfflineTask(anyString());
        }
    }

    @Test
    void confirmedCancellationReleasesCapacityAndOrganizationFailureDoesNotStallQueue() throws Exception {
        OpenListClient client = mappedClient();
        java.util.concurrent.atomic.AtomicBoolean cancellationRequested = new java.util.concurrent.atomic.AtomicBoolean();
        doAnswer(call -> { cancellationRequested.set(true); return null; }).when(client).cancelOfflineTask("upstream");
        when(client.offlineTaskInfo("upstream")).thenAnswer(call -> snapshot("upstream", cancellationRequested.get() ? 4 : 1));
        try (OfflineIngestScheduler scheduler = new OfflineIngestScheduler(client)) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> scheduler.enqueue("/same", "a",
                    Duration.ofMillis(20), Duration.ofMillis(5), new DownloadStub()).get(2, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(com.medianexus.orchestrator.integration.openlist.OpenListClientException.class);
            when(client.offlineTaskInfo("next")).thenReturn(snapshot("next", 2));
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> scheduler.enqueue("/same", "b",
                    Duration.ofSeconds(2), Duration.ofMillis(5), new DownloadStub() {
                        public String submit() { return "next"; }
                        public void organize(String id) { throw new IllegalStateException("organizer failed"); }
                    }).get(2, TimeUnit.SECONDS)).hasCauseInstanceOf(IllegalStateException.class);
            scheduler.enqueue("/same", "c", Duration.ofSeconds(2), Duration.ofMillis(5), new DownloadStub() {
                public String submit() { return "next"; }
            }).get(2, TimeUnit.SECONDS);
            verify(client, never()).remove(anyString(), any());
        }
    }

    @Test void cancellationReturningTerminalIncompleteNeverOrganizesAndReleasesClaims() throws Exception {
        OpenListClient client = mappedClient();
        var cancelRequested = new java.util.concurrent.atomic.AtomicBoolean();
        doAnswer(call -> { cancelRequested.set(true); return null; }).when(client).cancelOfflineTask("upstream");
        when(client.offlineTaskInfo("upstream")).thenAnswer(call -> new OpenListOfflineTaskInfo(
                "upstream", cancelRequested.get() ? 2 : 1, "Saving", 88, null, null));
        try (var scheduler = new OfflineIngestScheduler(client)) {
            assertThatThrownBy(() -> scheduler.enqueue("/same", "first", Duration.ofMillis(25), Duration.ofMillis(5),
                    new DownloadStub() { public void organize(String id) { throw new AssertionError("partial canceled task must not organize"); } })
                    .get(2, TimeUnit.SECONDS)).hasCauseInstanceOf(com.medianexus.orchestrator.integration.openlist.OpenListClientException.class);
            when(client.offlineTaskInfo("next")).thenReturn(snapshot("next", 2));
            scheduler.enqueue("/same", "second", Duration.ofSeconds(2), Duration.ofMillis(5),
                    new DownloadStub() { public String submit() { return "next"; } }).get(2, TimeUnit.SECONDS);
            verify(client, times(1)).cancelOfflineTask("upstream");
            verify(client, never()).retryOfflineTask(anyString());
        }
    }

    @Test
    void cancellationResponseFailureStillRechecksAndReleasesExactlyOnce() throws Exception {
        var client = mappedClient();
        var stopped = new java.util.concurrent.atomic.AtomicBoolean();
        doThrow(new IllegalStateException("response lost")).when(client).cancelOfflineTask("upstream");
        when(client.offlineTaskInfo("upstream")).thenAnswer(call -> snapshot("upstream", stopped.get() ? 4 : 1));
        var next = new CountDownLatch(1);
        try (var scheduler = new OfflineIngestScheduler(client)) {
            assertThatThrownBy(() -> scheduler.enqueue("/same", "same", Duration.ofMillis(20), Duration.ofMillis(5),
                    new DownloadStub() { public void organize(String id) { throw new AssertionError("must not organize canceled job"); } })
                    .get(2, TimeUnit.SECONDS)).hasCauseInstanceOf(com.medianexus.orchestrator.integration.openlist.OpenListClientException.class);
            scheduler.enqueue("/same", "same", Duration.ofSeconds(5), Duration.ofMillis(5), submission("next", next));
            assertThat(next.await(80, TimeUnit.MILLISECONDS)).isFalse();
            stopped.set(true);
            assertThat(next.await(2, TimeUnit.SECONDS)).isTrue();
            verify(client, times(1)).cancelOfflineTask("upstream");
            verify(client, never()).retryOfflineTask(anyString());
        }
    }

    @Test
    void failedSettlementPersistenceKeepsClaimsUntilItSucceeds() throws Exception {
        var client = mappedClient();
        var canceled = new java.util.concurrent.atomic.AtomicBoolean();
        var persisted = new java.util.concurrent.atomic.AtomicBoolean();
        doAnswer(call -> { canceled.set(true); return null; }).when(client).cancelOfflineTask("upstream");
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        when(client.offlineTaskInfo("upstream")).thenAnswer(call -> {
            if (canceled.get() && reads.incrementAndGet() == 1) throw new IllegalStateException("read unavailable");
            return snapshot("upstream", canceled.get() ? 4 : 1);
        });
        var next = new CountDownLatch(1);
        try (var scheduler = new OfflineIngestScheduler(client)) {
            assertThatThrownBy(() -> scheduler.enqueue("/same", "same", Duration.ofMillis(20), Duration.ofMillis(5), new DownloadStub() {
                public void cancellationSettled(OpenListOfflineTaskInfo snapshot) {
                    if (!persisted.get()) throw new IllegalStateException("database unavailable");
                }
            }).get(2, TimeUnit.SECONDS)).hasCauseInstanceOf(com.medianexus.orchestrator.integration.openlist.OpenListClientException.class);
            scheduler.enqueue("/same", "same", Duration.ofSeconds(5), Duration.ofMillis(5), submission("next", next));
            assertThat(next.await(80, TimeUnit.MILLISECONDS)).isFalse();
            persisted.set(true);
            assertThat(next.await(2, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void terminalIncompleteNeverOrganizesWithoutCancellationAndMismatchedIdCannotRelease() throws Exception {
        var client = mappedClient();
        var canceled = new java.util.concurrent.atomic.AtomicBoolean();
        doAnswer(call -> { canceled.set(true); return null; }).when(client).cancelOfflineTask("upstream");
        when(client.offlineTaskInfo("upstream")).thenAnswer(call -> new OpenListOfflineTaskInfo(
                canceled.get() ? "another-id" : "upstream", 2, "Saving", 1, null, null));
        var next = new CountDownLatch(1);
        try (var scheduler = new OfflineIngestScheduler(client)) {
            assertThatThrownBy(() -> scheduler.enqueue("/same", "same", Duration.ofMillis(20), Duration.ofMillis(5),
                    new DownloadStub() { public void organize(String id) { throw new AssertionError("incomplete task must not organize"); } })
                    .get(2, TimeUnit.SECONDS)).hasCauseInstanceOf(com.medianexus.orchestrator.integration.openlist.OpenListClientException.class);
            scheduler.enqueue("/same", "same", Duration.ofSeconds(5), Duration.ofMillis(5), submission("next", next));
            assertThat(next.await(100, TimeUnit.MILLISECONDS)).isFalse();
        }
    }

    @Test
    void recoveredOrganizationRetainsPathAndHashButConsumesNoDownloadSlot() throws Exception {
        var client = mappedClient();
        var independent = new CountDownLatch(2);
        var blocked = new CountDownLatch(1);
        try (var scheduler = new OfflineIngestScheduler(client)) {
            scheduler.retainOrganizationRecovery("/old", "old-hash");
            scheduler.retainOrganizationRecovery("/old", "old-hash");
            scheduler.enqueue("/old/season", "new-hash", Duration.ofSeconds(5), Duration.ofMillis(10), submission("blocked", blocked));
            scheduler.enqueue("/alias", "old-hash", Duration.ofSeconds(5), Duration.ofMillis(10), submission("blocked", blocked));
            scheduler.enqueue("/one", "one", Duration.ofSeconds(5), Duration.ofMillis(10), submission("one", independent));
            scheduler.enqueue("/two", "two", Duration.ofSeconds(5), Duration.ofMillis(10), submission("two", independent));
            assertThat(independent.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(blocked.getCount()).isEqualTo(1);
            verify(client, never()).retryOfflineTask(anyString());
        }
    }

    @Test
    void heldCancellationCompletingLateRetainsRecoveryClaimsUntilDurableSettlement() throws Exception {
        var client = mappedClient();
        var observed = new java.util.concurrent.atomic.AtomicReference<OpenListOfflineTaskInfo>(snapshot("upstream", 3));
        var persisted = new java.util.concurrent.atomic.AtomicBoolean();
        var settlementAttempted = new CountDownLatch(1);
        var settled = new CountDownLatch(1);
        when(client.offlineTaskInfo("upstream")).thenAnswer(call -> observed.get());
        when(client.offlineTaskInfo("one")).thenReturn(snapshot("one", 1));
        when(client.offlineTaskInfo("two")).thenReturn(snapshot("two", 1));
        var one = new CountDownLatch(1);
        var two = new CountDownLatch(1);
        var blocked = new CountDownLatch(1);
        var original = new DownloadStub() {
            public void organize(String id) { throw new AssertionError("canceled completion must not organize"); }
            public void cancellationSettled(OpenListOfflineTaskInfo snapshot) {
                assertThat(snapshot.state()).isEqualTo(2);
                assertThat(snapshot.progress()).isEqualTo(100);
                settlementAttempted.countDown();
                if (!persisted.get()) throw new IllegalStateException("database unavailable");
                settled.countDown();
            }
        };
        try (var scheduler = new OfflineIngestScheduler(client)) {
            assertThatThrownBy(() -> scheduler.enqueue("/old", "old-hash", Duration.ofMillis(20), Duration.ofMillis(5), original)
                    .get(2, TimeUnit.SECONDS)).hasCauseInstanceOf(com.medianexus.orchestrator.integration.openlist.OpenListClientException.class);
            scheduler.enqueue("/old/child", "other", Duration.ofSeconds(5), Duration.ofMillis(5), submission("blocked", blocked));
            scheduler.enqueue("/alias", "old-hash", Duration.ofSeconds(5), Duration.ofMillis(5), submission("blocked", blocked));
            scheduler.enqueue("/one", "one", Duration.ofSeconds(5), Duration.ofMillis(5), submission("one", one));
            scheduler.enqueue("/two", "two", Duration.ofSeconds(5), Duration.ofMillis(5), submission("two", two));
            assertThat(one.await(2, TimeUnit.SECONDS)).isTrue();
            for (var invalid : java.util.Arrays.asList(null, snapshot("another-id", 2),
                    new OpenListOfflineTaskInfo("upstream", null, "unknown", 100, null, null),
                    new OpenListOfflineTaskInfo("upstream", 2, "unknown", null, null, null),
                    snapshot("upstream", 1))) {
                observed.set(invalid);
                assertThat(settlementAttempted.await(40, TimeUnit.MILLISECONDS)).isFalse();
            }
            observed.set(snapshot("upstream", 2));
            assertThat(settlementAttempted.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(two.await(2, TimeUnit.SECONDS)).isTrue();
            persisted.set(true);
            assertThat(settled.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(blocked.await(80, TimeUnit.MILLISECONDS)).isFalse();
            verify(client, times(1)).offlineDirectoryForPath("/old");
            verify(client, times(1)).cancelOfflineTask("upstream");
            verify(client, never()).retryOfflineTask(anyString());
            verify(client, never()).remove(anyString(), any());
        }
    }

    @Test
    void missingAnimeEpisodeTransfersOnlyItsOwnClaimForRepeatedChecks() throws Exception {
        var client = mappedClient();
        var id = java.util.UUID.randomUUID().toString();
        var upstream = "pat:media:original";
        var path = "/season/autobangumi-" + id;
        when(client.offlineTaskInfo(upstream)).thenReturn(new OpenListOfflineTaskInfo(upstream, 4, "missing", 0, null, ""));
        try (var scheduler = new OfflineIngestScheduler(client);
             var context = IngestStageTiming.task("anime", id)) {
            var future = scheduler.enqueue(path, "resource", Duration.ofMillis(30), Duration.ofMillis(10),
                    submission(upstream, new CountDownLatch(1)));
            assertThatThrownBy(() -> future.get(2, TimeUnit.SECONDS)).hasMessageContaining("OFFLINE_UNRESOLVED");
            verify(client, never()).cancelOfflineTask(anyString());
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (scheduler.occupant(client.offlineDirectoryForPath(path)) != null && System.nanoTime() < deadline)
                TimeUnit.MILLISECONDS.sleep(5);
            assertThat(scheduler.alternativeReleaseAvailable(path, "other")).isFalse();
            scheduler.completeRestartClaim("anime:unrelated", "resource");
            assertThat(scheduler.alternativeReleaseAvailable("/alias", "resource")).isFalse();
            scheduler.completeRestartClaim("anime:" + id, "resource");
            assertThat(scheduler.alternativeReleaseAvailable(path, "resource")).isTrue();
        }
    }

    @Test
    void immediateCancelCompletionRetainsClaimsWithoutBlockingOtherDownloads() throws Exception {
        var client = mappedClient();
        var canceled = new java.util.concurrent.atomic.AtomicBoolean();
        var persisted = new java.util.concurrent.atomic.AtomicBoolean();
        var callback = new CountDownLatch(1);
        doAnswer(call -> { canceled.set(true); return null; }).when(client).cancelOfflineTask("upstream");
        when(client.offlineTaskInfo("upstream")).thenAnswer(call -> snapshot("upstream", canceled.get() ? 2 : 1));
        when(client.offlineTaskInfo("one")).thenReturn(snapshot("one", 1));
        when(client.offlineTaskInfo("two")).thenReturn(snapshot("two", 1));
        var one = new CountDownLatch(1);
        var two = new CountDownLatch(1);
        try (var scheduler = new OfflineIngestScheduler(client)) {
            assertThatThrownBy(() -> scheduler.enqueue("/old", "old", Duration.ofMillis(20), Duration.ofMillis(5), new DownloadStub() {
                public void organize(String id) { throw new AssertionError("must not organize"); }
                public void cancellationSettled(OpenListOfflineTaskInfo snapshot) {
                    callback.countDown();
                    if (!persisted.get()) throw new IllegalStateException("database unavailable");
                }
            }).get(2, TimeUnit.SECONDS)).hasCauseInstanceOf(com.medianexus.orchestrator.integration.openlist.OpenListClientException.class);
            assertThat(callback.await(2, TimeUnit.SECONDS)).isTrue();
            scheduler.enqueue("/one", "one", Duration.ofSeconds(5), Duration.ofMillis(5), submission("one", one));
            scheduler.enqueue("/two", "two", Duration.ofSeconds(5), Duration.ofMillis(5), submission("two", two));
            assertThat(one.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(two.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(scheduler.alternativeReleaseAvailable("/old", "other")).isFalse();
            persisted.set(true);
            verify(client, times(1)).cancelOfflineTask("upstream");
        }
    }

    @Test
    void acceptedIdCheckpointRetriesWithoutResubmissionPollingOrReleasingClaims() throws Exception {
        var client = mappedClient();
        var checkpointEntered = new CountDownLatch(1);
        var allowCheckpoint = new CountDownLatch(1);
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        var submits = new java.util.concurrent.atomic.AtomicInteger();
        var blocked = new CountDownLatch(1);
        when(client.offlineTaskInfo("upstream")).thenReturn(snapshot("upstream", 2));
        try (var scheduler = new OfflineIngestScheduler(client)) {
            var completion = scheduler.enqueue("/old", "old-hash", Duration.ofSeconds(5), Duration.ofMillis(5), new DownloadStub() {
                public String submit() { submits.incrementAndGet(); return "upstream"; }
                public void submitted(String id) {
                    assertThat(id).isEqualTo("upstream");
                    if (attempts.incrementAndGet() == 1) {
                        checkpointEntered.countDown(); await(allowCheckpoint);
                        throw new org.mybatis.spring.MyBatisSystemException(jdbcUnavailable());
                    }
                }
            });
            assertThat(checkpointEntered.await(2, TimeUnit.SECONDS)).isTrue();
            scheduler.enqueue("/old/child", "other", Duration.ofSeconds(5), Duration.ofMillis(5), submission("blocked", blocked));
            scheduler.enqueue("/alias", "old-hash", Duration.ofSeconds(5), Duration.ofMillis(5), submission("blocked", blocked));
            assertThat(blocked.await(60, TimeUnit.MILLISECONDS)).isFalse();
            verify(client, never()).offlineTaskInfo(anyString());
            allowCheckpoint.countDown();
            completion.get(2, TimeUnit.SECONDS);
            assertThat(submits.get()).isEqualTo(1);
            assertThat(attempts.get()).isEqualTo(2);
        } finally { allowCheckpoint.countDown(); }
    }

    @Test
    void exhaustedAcceptedCheckpointHoldsClaimsAndNeverPolls() throws Exception {
        var client = mappedClient();
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        var submits = new java.util.concurrent.atomic.AtomicInteger();
        var blocked = new CountDownLatch(1);
        try (var scheduler = new OfflineIngestScheduler(client)) {
            assertThatThrownBy(() -> scheduler.enqueue("/old", "old-hash", Duration.ofSeconds(5), Duration.ofMillis(5), new DownloadStub() {
                public String submit() { submits.incrementAndGet(); return "upstream"; }
                public void submitted(String id) { attempts.incrementAndGet(); throw jdbcUnavailable(); }
            }).get(2, TimeUnit.SECONDS)).hasCauseInstanceOf(com.medianexus.orchestrator.integration.openlist.OpenListClientException.class);
            scheduler.enqueue("/old/child", "other", Duration.ofSeconds(5), Duration.ofMillis(5), submission("blocked", blocked));
            scheduler.enqueue("/alias", "old-hash", Duration.ofSeconds(5), Duration.ofMillis(5), submission("blocked", blocked));
            assertThat(blocked.await(150, TimeUnit.MILLISECONDS)).isFalse();
            assertThat(attempts.get()).isEqualTo(3);
            assertThat(submits.get()).isEqualTo(1);
            verify(client, never()).offlineTaskInfo(anyString());
            verify(client, never()).cancelOfflineTask(anyString());

            var independent = new CountDownLatch(2);
            for (String path : List.of("/independent/a", "/independent/b")) {
                scheduler.enqueue(path, path, Duration.ofSeconds(5), Duration.ofSeconds(4), submission(path, independent));
            }
            assertThat(independent.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(blocked.getCount()).isEqualTo(1);
        }
    }

    @Test
    void nonTransientAcceptedCheckpointIsNotRetried() throws Exception {
        var client = mappedClient();
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        try (var scheduler = new OfflineIngestScheduler(client)) {
            assertThatThrownBy(() -> scheduler.enqueue("/old", "a", Duration.ofSeconds(5), Duration.ofMillis(5), new DownloadStub() {
                public void submitted(String id) { attempts.incrementAndGet(); throw new IllegalArgumentException("bad SQL"); }
            }).get(2, TimeUnit.SECONDS)).hasCauseInstanceOf(com.medianexus.orchestrator.integration.openlist.OpenListClientException.class);
            assertThat(attempts.get()).isEqualTo(1);
            verify(client, never()).offlineTaskInfo(anyString());
        }
    }

    @Test
    void completedSnapshotAfterDeadlineSurvivesStageConnectionFailureAndOrganizesOnce() throws Exception {
        var client = mappedClient();
        var organizes = new java.util.concurrent.atomic.AtomicInteger();
        when(client.offlineTaskInfo("upstream")).thenReturn(snapshot("upstream", 2));
        try (var scheduler = new OfflineIngestScheduler(client)) {
            scheduler.enqueue("/old", "a", Duration.ofMillis(1), Duration.ofMillis(15), new DownloadStub() {
                public void stage(String message) {
                    if (message.startsWith("确认下载成功")) throw jdbcUnavailable();
                }
                public void organize(String id) { organizes.incrementAndGet(); }
            }).get(2, TimeUnit.SECONDS);
            assertThat(organizes.get()).isEqualTo(1);
            verify(client, never()).cancelOfflineTask(anyString());
            verify(client, times(1)).offlineTaskInfo("upstream");
        }
    }

    @Test
    void progressConnectionFailureDoesNotDisableActiveDeadline() throws Exception {
        var client = mappedClient();
        var canceled = new java.util.concurrent.atomic.AtomicBoolean();
        var progresses = new java.util.concurrent.atomic.AtomicInteger();
        when(client.offlineTaskInfo("upstream")).thenAnswer(call -> snapshot("upstream", canceled.get() ? 4 : 1));
        doAnswer(call -> { canceled.set(true); return null; }).when(client).cancelOfflineTask("upstream");
        try (var scheduler = new OfflineIngestScheduler(client)) {
            assertThatThrownBy(() -> scheduler.enqueue("/old", "a", Duration.ofMillis(50), Duration.ofMillis(5), new DownloadStub() {
                public void progress(OpenListOfflineTaskInfo snapshot) { progresses.incrementAndGet(); throw jdbcUnavailable(); }
                public void organize(String id) { throw new AssertionError("active timeout must not organize"); }
            }).get(2, TimeUnit.SECONDS)).hasCauseInstanceOf(com.medianexus.orchestrator.integration.openlist.OpenListClientException.class);
            assertThat(progresses.get()).isPositive();
            verify(client, times(1)).cancelOfflineTask("upstream");
        }
    }

    @Test
    void failureCheckpointRetriesKeepPathAndHashUntilDurableWithoutReplay() throws Exception {
        var client = mappedClient();
        var failedEntered = new CountDownLatch(1);
        var allowRetry = new CountDownLatch(1);
        var failedAttempts = new java.util.concurrent.atomic.AtomicInteger();
        var prepares = new java.util.concurrent.atomic.AtomicInteger();
        var submits = new java.util.concurrent.atomic.AtomicInteger();
        var blocked = new CountDownLatch(2);
        when(client.offlineTaskInfo("next")).thenReturn(snapshot("next", 2));
        try (var scheduler = new OfflineIngestScheduler(client)) {
            var completion = scheduler.enqueue("/old", "old-hash", Duration.ofSeconds(5), Duration.ofMillis(5), new DownloadStub() {
                public void prepare() { prepares.incrementAndGet(); throw new IllegalStateException("preparation failed"); }
                public String submit() { submits.incrementAndGet(); return "upstream"; }
                public void failed(RuntimeException failure) {
                    assertThat(failure).hasMessage("preparation failed");
                    if (failedAttempts.incrementAndGet() == 1) { failedEntered.countDown(); throw jdbcUnavailable(); }
                    await(allowRetry);
                }
            });
            assertThat(failedEntered.await(2, TimeUnit.SECONDS)).isTrue();
            scheduler.enqueue("/old/child", "other", Duration.ofSeconds(5), Duration.ofMillis(5), submission("next", blocked));
            scheduler.enqueue("/alias", "old-hash", Duration.ofSeconds(5), Duration.ofMillis(5), submission("next", blocked));
            assertThat(blocked.await(80, TimeUnit.MILLISECONDS)).isFalse();
            assertThat(blocked.getCount()).isEqualTo(2);
            allowRetry.countDown();
            assertThatThrownBy(() -> completion.get(2, TimeUnit.SECONDS)).hasCauseInstanceOf(IllegalStateException.class);
            assertThat(blocked.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(failedAttempts.get()).isEqualTo(2);
            assertThat(prepares.get()).isEqualTo(1);
            assertThat(submits.get()).isZero();
        } finally { allowRetry.countDown(); }
    }

    @Test
    void organizationDatabaseFailurePersistsRecoveryMarkerAndNeverReplaysOrReleasesExclusions() throws Exception {
        var client = mappedClient();
        var organizes = new java.util.concurrent.atomic.AtomicInteger();
        var failures = new java.util.concurrent.atomic.AtomicInteger();
        var blocked = new CountDownLatch(1);
        when(client.offlineTaskInfo("upstream")).thenReturn(snapshot("upstream", 2));
        try (var scheduler = new OfflineIngestScheduler(client)) {
            assertThatThrownBy(() -> scheduler.enqueue("/old", "old-hash", Duration.ofSeconds(5), Duration.ofMillis(5), new DownloadStub() {
                public void organize(String id) { organizes.incrementAndGet(); throw jdbcUnavailable(); }
                public void failed(RuntimeException failure) {
                    assertThat(failure).hasMessageContaining("[ORGANIZATION_UNRESOLVED]");
                    if (failures.incrementAndGet() < 2) throw jdbcUnavailable();
                }
            }).get(2, TimeUnit.SECONDS)).hasCauseInstanceOf(com.medianexus.orchestrator.integration.openlist.OpenListClientException.class);
            scheduler.enqueue("/old/child", "other", Duration.ofSeconds(5), Duration.ofMillis(5), submission("blocked", blocked));
            scheduler.enqueue("/alias", "old-hash", Duration.ofSeconds(5), Duration.ofMillis(5), submission("blocked", blocked));
            assertThat(blocked.await(120, TimeUnit.MILLISECONDS)).isFalse();
            assertThat(organizes.get()).isEqualTo(1);
            assertThat(failures.get()).isEqualTo(2);
        }
    }

    @Test
    void exhaustedFailureCheckpointRetainsClaims() throws Exception {
        var client = mappedClient();
        var failures = new java.util.concurrent.atomic.AtomicInteger();
        var blocked = new CountDownLatch(1);
        try (var scheduler = new OfflineIngestScheduler(client)) {
            assertThatThrownBy(() -> scheduler.enqueue("/old", "old-hash", Duration.ofSeconds(5), Duration.ofMillis(5), new DownloadStub() {
                public void prepare() { throw new IllegalStateException("prepare failed"); }
                public void failed(RuntimeException failure) { failures.incrementAndGet(); throw jdbcUnavailable(); }
            }).get(2, TimeUnit.SECONDS)).hasCauseInstanceOf(IllegalStateException.class);
            scheduler.enqueue("/old/child", "other", Duration.ofSeconds(5), Duration.ofMillis(5), submission("blocked", blocked));
            scheduler.enqueue("/alias", "old-hash", Duration.ofSeconds(5), Duration.ofMillis(5), submission("blocked", blocked));
            assertThat(blocked.await(120, TimeUnit.MILLISECONDS)).isFalse();
            assertThat(failures.get()).isEqualTo(3);
        }
    }

    @Test
    void organizationRuntimeFailureCapturesOriginalCauseWhenFailureCheckpointNeedsRecovery() throws Exception {
        var client = mappedClient();
        var organizes = new java.util.concurrent.atomic.AtomicInteger();
        var failures = new java.util.concurrent.atomic.AtomicInteger();
        var original = new IllegalStateException("organization may have written");
        var blocked = new CountDownLatch(1);
        when(client.offlineTaskInfo("upstream")).thenReturn(snapshot("upstream", 2));
        try (var scheduler = new OfflineIngestScheduler(client)) {
            assertThatThrownBy(() -> scheduler.enqueue("/old", "old-hash", Duration.ofSeconds(5), Duration.ofMillis(5), new DownloadStub() {
                public void organize(String id) { organizes.incrementAndGet(); throw original; }
                public void failed(RuntimeException failure) {
                    if (failures.incrementAndGet() == 1) {
                        assertThat(failure).isSameAs(original);
                        throw jdbcUnavailable();
                    }
                    assertThat(failure).hasMessageContaining("[ORGANIZATION_UNRESOLVED]").hasCause(original);
                }
            }).get(2, TimeUnit.SECONDS)).hasCauseInstanceOf(com.medianexus.orchestrator.integration.openlist.OpenListClientException.class);
            scheduler.enqueue("/old/child", "other", Duration.ofSeconds(5), Duration.ofMillis(5), submission("blocked", blocked));
            scheduler.enqueue("/alias", "old-hash", Duration.ofSeconds(5), Duration.ofMillis(5), submission("blocked", blocked));
            assertThat(blocked.await(120, TimeUnit.MILLISECONDS)).isFalse();
            assertThat(organizes.get()).isEqualTo(1);
            assertThat(failures.get()).isEqualTo(2);
        }
    }

    @Test
    void batchSiblingCannotReleaseExhaustedFailureCheckpointClaims() throws Exception {
        var client = mappedClient();
        var failures = new java.util.concurrent.atomic.AtomicInteger();
        var releaseSibling = new CountDownLatch(1);
        var blocked = new CountDownLatch(1);
        when(client.offlineTaskInfo("sibling")).thenAnswer(call -> {
            await(releaseSibling); return snapshot("sibling", 2);
        });
        try (var scheduler = new OfflineIngestScheduler(client)) {
            var batch = scheduler.enqueueBatch(java.util.List.of(
                    new OfflineIngestScheduler.DownloadRequest("/old", "old-hash", Duration.ofSeconds(5), Duration.ofMillis(5), new DownloadStub() {
                        public void prepare() { throw new IllegalStateException("prepare failed"); }
                        public void failed(RuntimeException failure) { failures.incrementAndGet(); throw jdbcUnavailable(); }
                    }),
                    new OfflineIngestScheduler.DownloadRequest("/old", "sibling-hash", Duration.ofSeconds(5), Duration.ofMillis(5), new DownloadStub() {
                        public String submit() { return "sibling"; }
                    })));
            assertThatThrownBy(() -> batch.get(0).get(2, TimeUnit.SECONDS)).hasCauseInstanceOf(IllegalStateException.class);
            releaseSibling.countDown(); batch.get(1).get(2, TimeUnit.SECONDS);
            scheduler.enqueue("/old/child", "other", Duration.ofSeconds(5), Duration.ofMillis(5), submission("blocked", blocked));
            scheduler.enqueue("/alias", "old-hash", Duration.ofSeconds(5), Duration.ofMillis(5), submission("blocked", blocked));
            assertThat(blocked.await(120, TimeUnit.MILLISECONDS)).isFalse();
            assertThat(failures.get()).isEqualTo(3);
        } finally { releaseSibling.countDown(); }
    }

    @Test
    void unsupportedSubmittedRecoveryNeverReplaysNonIdempotentCallbacks() throws Exception {
        var client = mappedClient();
        var download = new NonIdempotentDownload();
        var blocked = new CountDownLatch(1);
        try (var scheduler = new OfflineIngestScheduler(client)) {
            assertThatThrownBy(() -> scheduler.enqueue("/old", "old-hash", Duration.ofSeconds(5), Duration.ofMillis(5), download)
                    .get(2, TimeUnit.SECONDS)).hasCauseInstanceOf(com.medianexus.orchestrator.integration.openlist.OpenListClientException.class);
            scheduler.enqueue("/old/child", "other", Duration.ofSeconds(5), Duration.ofMillis(5), submission("blocked", blocked));
            scheduler.enqueue("/alias", "old-hash", Duration.ofSeconds(5), Duration.ofMillis(5), submission("blocked", blocked));
            assertThat(blocked.await(120, TimeUnit.MILLISECONDS)).isFalse();
            assertThat(download.submitted.get()).isEqualTo(1);
            assertThat(download.failed.get()).isEqualTo(1);
            verify(client, never()).offlineTaskInfo(anyString());
        }
    }

    @Test
    void unsupportedFailureRecoveryNeverReplaysNonIdempotentFailureOrReleasesClaims() throws Exception {
        var client = mappedClient();
        var download = new NonIdempotentDownload() {
            public void prepare() { throw new IllegalStateException("prepare failed"); }
        };
        var blocked = new CountDownLatch(1);
        try (var scheduler = new OfflineIngestScheduler(client)) {
            assertThatThrownBy(() -> scheduler.enqueue("/old", "old-hash", Duration.ofSeconds(5), Duration.ofMillis(5), download)
                    .get(2, TimeUnit.SECONDS)).hasCauseInstanceOf(IllegalStateException.class);
            scheduler.enqueue("/old/child", "other", Duration.ofSeconds(5), Duration.ofMillis(5), submission("blocked", blocked));
            scheduler.enqueue("/alias", "old-hash", Duration.ofSeconds(5), Duration.ofMillis(5), submission("blocked", blocked));
            assertThat(blocked.await(120, TimeUnit.MILLISECONDS)).isFalse();
            assertThat(download.submitted.get()).isZero();
            assertThat(download.failed.get()).isEqualTo(1);
            verify(client, never()).offlineTaskInfo(anyString());
        }
    }

    @Test void elevenSiblingDownloadsOrganizeWhileVerificationNeverCompletes() throws Exception {
        var client = mappedClient();
        when(client.offlineTaskInfo(anyString())).thenAnswer(call -> snapshot(call.getArgument(0), 2));
        try (var scheduler = new OfflineIngestScheduler(client)) {
            var completions = new java.util.ArrayList<java.util.concurrent.CompletableFuture<Void>>();
            var parent = new OpenListClient.OfflineDirectory("account", "/", "/show/season");
            for (int episode = 1; episode <= 11; episode++) {
                int number = episode;
                try (var context = IngestStageTiming.task("anime", "episode-" + number)) {
                    completions.add(scheduler.enqueue("/show/season/temp-" + number, "hash-" + number,
                            Duration.ofSeconds(5), Duration.ofMillis(5), new DownloadStub() {
                                public String submit() { return "upstream-" + number; }
                                public void organize(String id) {
                                    String owner = "anime:episode-" + number;
                                    scheduler.retainOrganizationRecovery(owner, parent, "hash-" + number);
                                    scheduler.narrowOrganizationRecovery(owner, parent, "hash-" + number,
                                            java.util.List.of(new OpenListClient.OfflineDirectory("account", "/", "/show/season/E" + number + ".mkv")));
                                }
                            }));
                }
            }
            java.util.concurrent.CompletableFuture.allOf(completions.toArray(java.util.concurrent.CompletableFuture[]::new)).get(3, TimeUnit.SECONDS);
            var observations = new CountDownLatch(11);
            // Workers never report completion or release a claim; all eleven hashes/files remain fenced.
            for (int episode = 1; episode <= 11; episode++) {
                int number = episode;
                var observed = new CountDownLatch(1);
                scheduler.enqueueOrganizationVerification("anime:episode-" + number, "episode-" + number,
                        java.util.List.of(new OpenListClient.OfflineDirectory("account", "/", "/show/season/E" + number + ".mkv")),
                        "hash-" + number, () -> { observations.countDown(); observed.countDown(); });
                assertThat(observed.await(2, TimeUnit.SECONDS)).isTrue();
            }
            assertThat(observations.getCount()).isZero();
            assertThat(scheduler.alternativeReleaseAvailable("/show/season/temp-12", "hash-12")).isTrue();
            for (int episode = 1; episode <= 11; episode++) {
                assertThat(scheduler.alternativeReleaseAvailable("/unrelated", "hash-" + episode)).isFalse();
                assertThat(scheduler.alternativeReleaseAvailable("/show/season/E" + episode + ".mkv", "other")).isFalse();
            }
            assertThatThrownBy(() -> scheduler.enqueueOrganizationVerification("anime:duplicate", "duplicate",
                    java.util.List.of(new OpenListClient.OfflineDirectory("account", "/", "/show/season/E1.mkv")), "other", () -> {}))
                    .isInstanceOf(java.util.concurrent.RejectedExecutionException.class);
            assertThatThrownBy(() -> scheduler.enqueueOrganizationRecovery("anime:duplicate", "duplicate", "/unrelated", "hash-1", () -> {}))
                    .isInstanceOf(java.util.concurrent.RejectedExecutionException.class);
        }
    }

    @Test void narrowingAtomicallyReplacesActiveParentJobAndPreservesForeignOwners() throws Exception {
        var client = mappedClient();
        when(client.offlineTaskInfo(anyString())).thenAnswer(call -> snapshot(call.getArgument(0), 2));
        var narrowed = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var sibling = new CountDownLatch(1);
        try (var scheduler = new OfflineIngestScheduler(client)) {
            var parent = new OpenListClient.OfflineDirectory("account", "/", "/show");
            var file = new OpenListClient.OfflineDirectory("account", "/", "/show/E11.mkv");
            java.util.concurrent.CompletableFuture<Void> first;
            try (var context = IngestStageTiming.task("anime", "11")) {
                first = scheduler.enqueue("/show", "hash-11", Duration.ofSeconds(5), Duration.ofMillis(5), new DownloadStub() {
                    public void organize(String id) {
                        scheduler.retainOrganizationRecovery("anime:11", parent, "hash-11");
                        scheduler.narrowOrganizationRecovery("anime:11", parent, "hash-11", java.util.List.of(file));
                        narrowed.countDown(); await(release);
                    }
                });
            }
            assertThat(narrowed.await(2, TimeUnit.SECONDS)).isTrue();
            var second = scheduler.enqueue("/show/temp-1", "hash-1", Duration.ofSeconds(5), Duration.ofMillis(5), submission("one", sibling));
            assertThat(sibling.await(2, TimeUnit.SECONDS)).isTrue();
            scheduler.retainOrganizationRecovery("anime:foreign", "/show/foreign", "foreign-hash");
            scheduler.narrowOrganizationRecovery("anime:11", parent, "HASH-11", java.util.List.of(file));
            assertThat(scheduler.alternativeReleaseAvailable("/show/foreign/child", "new")).isFalse();
            assertThat(scheduler.alternativeReleaseAvailable("/alias", "hash-11")).isFalse();
            assertThat(scheduler.alternativeReleaseAvailable("/show/E11.mkv", "new")).isFalse();
            release.countDown(); first.get(2, TimeUnit.SECONDS); second.get(2, TimeUnit.SECONDS);
        } finally { release.countDown(); }
    }

    @Test void unknownWriteReconcilesOwnActionPathsWithoutReleasingParentOrSiblingClaims() throws Exception {
        var client=mappedClient();
        try(var scheduler=new OfflineIngestScheduler(client)) {
            var parent=new OpenListClient.OfflineDirectory("account","/","/show");
            var sibling=new OpenListClient.OfflineDirectory("account","/","/show/E8.mkv");
            var own=new OpenListClient.OfflineDirectory("account","/","/show/E9.mkv");
            scheduler.retainOrganizationRecovery("anime:8",sibling,"hash8");
            scheduler.retainOrganizationRecovery("anime:9",parent,"hash9");
            var ran=new CountDownLatch(1);
            scheduler.enqueueOrganizationReconciliation("anime:9","9",parent,java.util.List.of(own),"hash9",ran::countDown);
            assertThat(ran.await(2,TimeUnit.SECONDS)).isTrue();
            assertThat(scheduler.alternativeReleaseAvailable("/show/temp10","hash10")).isFalse();
            assertThat(scheduler.alternativeReleaseAvailable("/elsewhere","hash8")).isFalse();
        }
    }

    // Models owners whose callback mutates counters before a trailing JDBC log failure.
    private static class NonIdempotentDownload implements OfflineIngestScheduler.Download {
        final java.util.concurrent.atomic.AtomicInteger submitted = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicInteger failed = new java.util.concurrent.atomic.AtomicInteger();
        public void prepare() { }
        public String submit() { return "upstream"; }
        public void submitted(String id) { submitted.incrementAndGet(); throw jdbcUnavailable(); }
        public void progress(OpenListOfflineTaskInfo snapshot) { }
        public void organize(String id) { throw new AssertionError("unknown checkpoint must not organize"); }
        public void failed(RuntimeException failure) { failed.incrementAndGet(); throw jdbcUnavailable(); }
        public void stage(String message) { }
    }

    private static org.springframework.jdbc.CannotGetJdbcConnectionException jdbcUnavailable() {
        return new org.springframework.jdbc.CannotGetJdbcConnectionException("test connection unavailable");
    }

    private static OpenListClient mappedClient() {
        OpenListClient client = mock(OpenListClient.class);
        when(client.offlineDirectoryForPath(anyString())).thenAnswer(call ->
                new OpenListClient.OfflineDirectory("account", "/", call.getArgument(0)));
        return client;
    }

    private static DownloadStub submission(String id, CountDownLatch submitted) {
        return new DownloadStub() {
            public String submit() { submitted.countDown(); return id; }
        };
    }

    private static OpenListOfflineTaskInfo snapshot(String id, int state) {
        return new OpenListOfflineTaskInfo(id, state, "status", state == 2 ? 100 : 10, 100L, null);
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(3, TimeUnit.SECONDS)) throw new IllegalStateException("latch timed out");
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(exception);
        }
    }

    private static class DownloadStub implements OfflineIngestScheduler.Download {
        public void prepare() { }
        public String submit() { return "upstream"; }
        public void submitted(String id) { }
        // This fixture explicitly models verified idempotent checkpoints; unverified owners use interface defaults.
        public void recoverSubmittedCheckpoint(String id) { submitted(id); }
        public void recoverFailureCheckpoint(RuntimeException failure) { failed(failure); }
        public void progress(OpenListOfflineTaskInfo snapshot) { }
        public void organize(String id) { }
        public void failed(RuntimeException failure) { }
        public void cancellationSettled(OpenListOfflineTaskInfo snapshot) { }
        public void stage(String message) { }
    }
}
