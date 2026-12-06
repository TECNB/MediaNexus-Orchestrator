package com.medianexus.orchestrator.integration.smartstrm;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.integration.autosymlink.AutoSymlinkClientException;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SmartStrmTaskRunTest {
    final ObjectMapper json = new ObjectMapper();
    final SmartStrmClient client = mock(SmartStrmClient.class);
    final SmartStrmAccountClient accounts = mock(SmartStrmAccountClient.class);
    final SmartStrmGeneration generation = mock(SmartStrmGeneration.class);
    final SmartStrmTaskRun runs = new SmartStrmTaskRun(client, accounts, generation);
    final ObjectNode tasks = json.createObjectNode();
    final String legacy = "b3da792f-c45e-427c-852b-3c18b0cf627a";
    ObjectNode config;

    @BeforeEach void setup() {
        config = tasks.putObject("Quark-TV").put("running", false).putObject("config")
                .put("name", "Quark-TV").put("storage", "QuarkTV").put("storage_path", "/TV")
                .put("incremental", false).put("keep_local_asset", false);
        config.putObject("plugins").putObject("scan_filter").put("enabled", true);
        when(client.tasks()).thenReturn(tasks);
        when(client.taskLog(anyString())).thenReturn("");
    }
    SmartStrmTaskRun.Request request(String id) { return new SmartStrmTaskRun.Request(id, UUID.randomUUID().toString()); }

    @Test void rejectsUnknownAndFreshRunningOrMissingStateWithoutWrites() {
        assertThatThrownBy(() -> runs.run(request("../fake"))).isInstanceOf(BusinessException.class);
        ((ObjectNode) tasks.path("Quark-TV")).put("running", true);
        assertThatThrownBy(() -> runs.run(request("Quark-TV"))).isInstanceOf(BusinessException.class).hasMessageContaining("运行");
        ((ObjectNode) tasks.path("Quark-TV")).remove("running");
        assertThatThrownBy(() -> runs.run(request("Quark-TV"))).isInstanceOf(BusinessException.class).hasMessageContaining("状态");
        verify(client, never()).run(any(ObjectNode.class));
        verifyNoInteractions(accounts, generation);
    }

    @Test void nativePreservesReadConfigurationAndOnlyOverridesSafeRunFlags() {
        var request = request("Quark-TV");
        var before = config.deepCopy();
        assertThat(runs.run(request).status()).isEqualTo("SUBMITTED");
        assertThat(runs.run(request).status()).isEqualTo("SUBMITTED");
        var expected = before.deepCopy().put("incremental", true).put("keep_local_asset", true);
        verify(client, times(1)).run(expected);
        assertThat(config).isEqualTo(before);
        verify(client, times(1)).tasks();
        verify(client, never()).saveTask(anyString(), any());
        verify(client, never()).saveStorage(anyString(), any());
        verifyNoInteractions(accounts, generation);
    }

    @Test void futureNativeNamesAreSupportedByConfigurationRatherThanWhitelist() {
        tasks.set("future-task", tasks.get("Quark-TV").deepCopy());
        ((ObjectNode) tasks.path("future-task").path("config")).put("name", "future-task");
        assertThat(runs.run(request("future-task")).status()).isEqualTo("SUBMITTED");
        verify(client).run(argThat((ObjectNode task) -> task.path("name").asText().equals("future-task")));
    }

    @ParameterizedTest @ValueSource(strings = {"null", "storage", "path", "plugins", "legacy-null"})
    void malformedConfigurationsAreSkippedBeforeWriting(String broken) {
        switch (broken) {
            case "null" -> ((ObjectNode) tasks.path("Quark-TV")).putNull("config");
            case "storage" -> config.remove("storage");
            case "path" -> config.put("storage_path", "/TV/../Other");
            case "plugins" -> config.putNull("plugins");
            case "legacy-null" -> config.putNull("legacy_form");
            default -> throw new AssertionError(broken);
        }
        assertThat(runs.run(request("Quark-TV")).status()).isEqualTo("SKIPPED");
        verify(client, never()).run(any(ObjectNode.class));
        verify(generation, never()).submit(anyString(), any());
    }

    @Test void legacyUsesVerifiedFormAndGenerationWithoutCreatingAnything() {
        tasks.putObject(legacy).put("running", false).putObject("config").putObject("legacy_form");
        ObjectNode form = json.createObjectNode().put("media_dir", "/PikPak-Media-B-Play/Media/From-Original/Movie")
                .put("symlink_dir", "/strm/Movie");
        when(accounts.readConfiguration(legacy)).thenReturn(form);
        assertThat(runs.run(request(legacy)).status()).isEqualTo("SUBMITTED");
        verify(accounts).readConfiguration(legacy);
        verify(generation).submit(legacy, form);
        verify(client, never()).run(any(ObjectNode.class));
        verify(client, never()).saveTask(anyString(), any());
        verify(client, never()).saveStorage(anyString(), any());
    }

    @Test void legacyVerificationAndPreparationFailureAreUnsentNotSubmitted() {
        tasks.putObject(legacy).put("running", false).putObject("config").putObject("legacy_form");
        when(accounts.readConfiguration(legacy)).thenThrow(new AutoSymlinkClientException("private config"));
        var request = request(legacy);
        assertThat(runs.run(request).status()).isEqualTo("SKIPPED");
        assertThat(runs.run(request).message()).doesNotContain("private");
        verifyNoInteractions(generation);
        ObjectNode form = json.createObjectNode().put("media_dir", "/media");
        doReturn(form).when(accounts).readConfiguration(legacy);
        doThrow(new AutoSymlinkClientException.NotSubmitted(new IllegalStateException("snapshot")))
                .when(generation).submit(legacy, form);
        assertThat(runs.run(request(legacy)).status()).isEqualTo("SKIPPED");
    }

    @Test void nativeAnimeRetainsExistingNotificationSubmissionPath() {
        tasks.set("Quark-Anime", tasks.get("Quark-TV").deepCopy());
        ((ObjectNode) tasks.path("Quark-Anime").path("config")).put("name", "Quark-Anime").put("storage_path", "/Anime");
        assertThat(runs.run(request("Quark-Anime")).status()).isEqualTo("SUBMITTED");
        verify(generation).submitQuarkAnime("/Anime");
        verify(client, never()).run(any(ObjectNode.class));
    }

    @Test void unknownWriteIsRememberedAndNeverRetried() {
        doThrow(new AutoSymlinkClientException("private upstream failure")).when(client).run(any(ObjectNode.class));
        var request = request("Quark-TV");
        assertThat(runs.run(request).status()).isEqualTo("UNKNOWN");
        assertThat(runs.run(request).status()).isEqualTo("UNKNOWN");
        assertThat(runs.run(request).message()).doesNotContain("private");
        verify(client, times(1)).run(any(ObjectNode.class));
    }

    @Test void readinessFailureIsSkippedAndNotRepeated() {
        doThrow(new AutoSymlinkClientException.NotSubmitted(new IllegalStateException("settings")))
                .when(client).run(any(ObjectNode.class));
        var request = request("Quark-TV");
        assertThat(runs.run(request).status()).isEqualTo("SKIPPED");
        assertThat(runs.run(request).status()).isEqualTo("SKIPPED");
        verify(client, times(1)).run(any(ObjectNode.class));
    }

    @Test void simultaneousSameTaskAndRequestCannotWriteTwice() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(call -> { entered.countDown(); assertThat(release.await(5, TimeUnit.SECONDS)).isTrue(); return null; })
                .when(client).run(any(ObjectNode.class));
        var executor = Executors.newSingleThreadExecutor();
        var request = request("Quark-TV");
        try {
            var first = executor.submit(() -> runs.run(request));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> runs.run(request)).isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> runs.run(request("Quark-TV"))).isInstanceOf(BusinessException.class);
            release.countDown();
            assertThat(first.get(5, TimeUnit.SECONDS).status()).isEqualTo("SUBMITTED");
            assertThat(runs.run(request).status()).isEqualTo("SUBMITTED");
            verify(client, times(1)).run(any(ObjectNode.class));
        } finally { release.countDown(); executor.shutdownNow(); }
    }
    @Test void queuedAcceptedAndUnknownRunsBlockNewIdsUntilNewCompletionEvidence() {
        var first = request("Quark-TV");
        assertThat(runs.run(first).status()).isEqualTo("SUBMITTED");
        assertThatThrownBy(() -> runs.run(request("Quark-TV"))).isInstanceOf(BusinessException.class);
        verify(client, times(1)).run(any(ObjectNode.class));
        when(client.taskLog("Quark-TV")).thenReturn("12-01 02:00:00 任务完成");
        doThrow(new AutoSymlinkClientException("unknown")).when(client).run(any(ObjectNode.class));
        assertThat(runs.run(request("Quark-TV")).status()).isEqualTo("UNKNOWN");
        assertThatThrownBy(() -> runs.run(request("Quark-TV"))).isInstanceOf(BusinessException.class);
        verify(client, times(2)).run(any(ObjectNode.class));
    }


    @Test void rolledLogWithSameCountReleasesAcrossNewYear() {
        var clock = mock(java.time.Clock.class);
        when(clock.getZone()).thenReturn(java.time.ZoneOffset.UTC);
        when(clock.instant()).thenReturn(java.time.Instant.parse("2026-12-31T23:59:59Z"));
        var yearEndRuns = new SmartStrmTaskRun(client, accounts, generation, clock);
        when(client.taskLog("Quark-TV")).thenReturn("12-31 23:59:58 任务完成");
        assertThat(yearEndRuns.run(request("Quark-TV")).status()).isEqualTo("SUBMITTED");
        when(clock.instant()).thenReturn(java.time.Instant.parse("2027-01-01T00:00:02Z"));
        when(client.taskLog("Quark-TV")).thenReturn("01-01 00:00:01 任务完成");
        assertThat(yearEndRuns.run(request("Quark-TV")).status()).isEqualTo("SUBMITTED");
        verify(client, times(2)).run(any(ObjectNode.class));
    }

    @ParameterizedTest @ValueSource(strings = {"12-31 23:59:58 任务完成", "12-30 23:59:58 任务完成"})
    void oldLogRollbackDoesNotReleaseAtNewYear(String oldLog) {
        var clock = java.time.Clock.fixed(java.time.Instant.parse("2027-01-01T00:00:02Z"), java.time.ZoneOffset.UTC);
        var yearStartRuns = new SmartStrmTaskRun(client, accounts, generation, clock);
        when(client.taskLog("Quark-TV")).thenReturn("01-01 00:00:01 任务完成");
        assertThat(yearStartRuns.run(request("Quark-TV")).status()).isEqualTo("SUBMITTED");
        when(client.taskLog("Quark-TV")).thenReturn(oldLog);
        assertThatThrownBy(() -> yearStartRuns.run(request("Quark-TV")))
                .isInstanceOf(BusinessException.class).hasMessageContaining("待完成核实");
        verify(client, times(1)).run(any(ObjectNode.class));
    }

    @Test void requestIdCannotBeReusedForADifferentTask() {
        var request = request("Quark-TV");
        runs.run(request);
        assertThatThrownBy(() -> runs.run(new SmartStrmTaskRun.Request("other", request.requestId())))
                .isInstanceOf(BusinessException.class);
        verify(client, times(1)).run(any(ObjectNode.class));
    }
}
