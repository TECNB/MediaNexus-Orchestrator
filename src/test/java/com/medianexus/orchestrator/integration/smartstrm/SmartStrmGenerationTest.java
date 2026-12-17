package com.medianexus.orchestrator.integration.smartstrm;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.medianexus.orchestrator.config.AutoSymlinkProperties;
import com.medianexus.orchestrator.config.SmartStrmProperties;
import com.medianexus.orchestrator.integration.autosymlink.AutoSymlinkClient;
import com.medianexus.orchestrator.integration.autosymlink.AutoSymlinkClientException;
import com.medianexus.orchestrator.integration.emby.EmbyClient;
import com.medianexus.orchestrator.integration.onboarding.AutoSymlinkAccountClient.TaskView;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

class SmartStrmGenerationTest {
    @TempDir Path temporary;
    final ObjectMapper json = new ObjectMapper();
    final String uuid = "b3da792f-c45e-427c-852b-3c18b0cf627a";

    class Fixture implements AutoCloseable {
        final Path root;
        final Path output;
        final SmartStrmProperties p = new SmartStrmProperties();
        final SmartStrmClient client = mock(SmartStrmClient.class);
        final SmartStrmOutputs outputs = mock(SmartStrmOutputs.class);
        final SmartStrmAccountClient accounts = mock(SmartStrmAccountClient.class);
        final EmbyClient emby = mock(EmbyClient.class);
        final ObjectNode form;
        final SmartStrmGeneration generation;
        final AtomicInteger runs = new AtomicInteger();
        Fixture() throws Exception {
            root = temporary.toRealPath(); output = Files.createDirectories(root.resolve("Movies"));
            p.setPermittedOutputRoot(root.toString()); p.setCompletionTimeout(Duration.ofSeconds(2)); p.setPollInterval(Duration.ofMillis(20));
            form = json.createObjectNode().put("media_dir", "/mount/Movies").put("symlink_dir", output.toString())
                    .put("symlink_mode", "strm").put("strm_mode", "local").put("symlink_creator", true)
                    .put("metadata_copyer", false).put("symlink_ext", ".mkv,.mp4").put("metadata_ext", ".srt,.ass,.sup")
                    .put("symlink_size", "0").put("sync_enabled", true).put("sync_scheduled", true);
            when(accounts.readConfiguration(uuid)).thenAnswer(call -> form.deepCopy());
            var mapping = new SmartStrmAccountClient(client, outputs, json);
            when(accounts.taskConfiguration(eq(uuid), any())).thenAnswer(call -> mapping.taskConfiguration(uuid, call.getArgument(1)));
            when(outputs.verify(uuid, output.toString())).thenReturn(output);
            when(client.isEnabled()).thenReturn(true);
            when(client.tasks()).thenAnswer(call -> tasks(false));
            doAnswer(call -> { runs.incrementAndGet(); return null; }).when(client).run(any(ObjectNode.class));
            when(client.taskLog(uuid)).thenAnswer(call -> "任务完成".repeat(runs.get()));
            generation = new SmartStrmGeneration(client, accounts, outputs, p, emby);
        }
        ObjectNode request() { return json.createObjectNode().put("media_dir", "/mount/Movies"); }
        ObjectNode tasks(boolean running) { var tasks = json.createObjectNode(); tasks.putObject(uuid).put("running", running); return tasks; }
        @Override public void close() { generation.close(); }
    }

    @ParameterizedTest
    @ValueSource(strings = {"request", "output", "timing", "snapshot", "log"})
    void requiredPreflightFailuresAreDefinitelyUnsent(String stage) throws Exception {
        try (var f = new Fixture()) {
            ObjectNode request = f.request();
            switch (stage) {
                case "request" -> request.put("media_dir", "/outside");
                case "output" -> when(f.outputs.verify(uuid, f.output.toString()))
                        .thenThrow(new AutoSymlinkClientException("alias unavailable"));
                case "timing" -> f.p.setCompletionTimeout(Duration.ZERO);
                case "snapshot" -> when(f.outputs.verify(uuid, f.output.toString())).thenReturn(f.root.getParent());
                case "log" -> when(f.client.taskLog(uuid)).thenThrow(new AutoSymlinkClientException("read unavailable"));
                default -> throw new AssertionError(stage);
            }
            assertThatThrownBy(() -> f.generation.submit(uuid, request))
                    .isInstanceOf(AutoSymlinkClientException.NotSubmitted.class);
            verify(f.client, never()).run(any(ObjectNode.class));
            assertThat((java.util.Map<?, ?>) ReflectionTestUtils.getField(f.generation, "pending")).isEmpty();
        }
    }

    @Test void ltxVideoSuffixesApplyToNormalPublishedAndScheduledRunsWithoutChangingStoredConfiguration() throws Exception {
        try (var f = new Fixture()) {
            f.generation.submit(uuid, f.request());
            f.generation.submitPublished(uuid, f.request());
            f.generation.synchronizeAll();
            when(f.accounts.migratedTaskIds()).thenReturn(List.of(uuid));
            f.generation.synchronizeAll();
            var runs = ArgumentCaptor.forClass(ObjectNode.class);
            verify(f.client, times(3)).run(runs.capture());
            for (var run : runs.getAllValues()) {
                assertThat(run.path("plugins").path("scan_filter").path("media_ext").asText())
                        .isEqualTo("mkv,mp4,mkv ltx,mp4 ltx");
                assertThat(run.path("plugins").path("scan_filter").path("copy_ext").asText())
                        .isEqualTo("medianexus-no-copy");
            }
            assertThat(f.form.path("symlink_ext").asText()).isEqualTo(".mkv,.mp4");
            verify(f.client, never()).saveTask(anyString(), any());
        }
    }

    @Test void disabledMediaAndUnknownExtensionsNeverGainLtxAllowance() throws Exception {
        try (var f = new Fixture()) {
            f.form.put("symlink_ext", ".mp4,.exe").put("symlink_creator", false);
            f.generation.submitPublished(uuid, f.request());
            f.form.put("symlink_creator", true);
            f.generation.submitPublished(uuid, f.request());
            var runs = ArgumentCaptor.forClass(ObjectNode.class);
            verify(f.client, times(2)).run(runs.capture());
            assertThat(runs.getAllValues().get(0).path("plugins").path("scan_filter").path("media_ext").asText())
                    .isEqualTo("medianexus-no-media");
            assertThat(runs.getAllValues().get(1).path("plugins").path("scan_filter").path("media_ext").asText())
                    .isEqualTo("mp4,exe,mp4 ltx");
        }
    }

    @Test void movieRunExcludesExplicitSamplesWithoutChangingStoredTask() throws Exception {
        try (var f = new Fixture()) {
            f.generation.submitPublished(uuid, f.request().put("media_exclude_regex", "(?i)[._ -]sample\\.mkv$"));
            var run = ArgumentCaptor.forClass(ObjectNode.class);
            verify(f.client).run(run.capture());
            var skip = run.getValue().path("plugins").path("skip_keyword");
            assertThat(skip.path("enabled").asBoolean()).isTrue();
            assertThat(skip.path("regex_mode").asBoolean()).isTrue();
            assertThat(skip.path("filter_mode").asBoolean()).isFalse();
            assertThat(skip.path("keywords").asText()).isEqualTo("(?i)[._ -]sample\\.mkv$");
            verify(f.client, never()).saveTask(anyString(), any());
        }
    }

    @Test void pilotRunUsesOnlyFrozenFilenameWithinItsOwnDirectory() throws Exception {
        try (var f = new Fixture()) {
            f.form.put("sync_scheduled", false);
            String name = "ABC-123 [測試]+, cut.mkv";
            f.generation.submitPilotFile(uuid, "/mount/Movies", f.output.toString(), Path.of("/mount/Movies/Day", name));
            var run = ArgumentCaptor.forClass(ObjectNode.class);
            verify(f.client).run(run.capture());
            assertThat(run.getValue().path("storage_path").asText()).isEqualTo("/Day");
            var skip = run.getValue().path("plugins").path("skip_keyword");
            String expression = skip.path("keywords").asText();
            assertThat(expression).isEqualTo("^(?!ABC-123 \\[測試\\]\\+\\x2c cut\\.mkv$).+$");
            var regex = java.util.regex.Pattern.compile(expression);
            assertThat(regex.matcher(name).find()).isFalse();
            for (String other : List.of("ABC-123 [測試]+, cut.mp4", "ABC-123", name + ".extra", "Other directory"))
                assertThat(regex.matcher(other).find()).isTrue();
            assertThat(skip.path("filter_mode").asBoolean()).isFalse();
            verify(f.client, never()).saveTask(anyString(), any());
        }
    }

    @Test void formalSourceMustBeVisibleInTheGeneratorsOwnDirectoryView() throws Exception {
        try (var f = new Fixture()) {
            var listing = json.createObjectNode().put("success", true);
            listing.putArray("files");
            when(f.client.browse(uuid, "/Film")).thenReturn(listing);
            assertThatThrownBy(() -> f.generation.requirePublishedSources(uuid, java.util.Map.of("/mount/Movies/Film/main.mp4", 1024L)))
                    .hasMessageContaining("尚未完整可见");
            listing.withArray("files").addObject().put("name", "main.mp4").put("size", 1024L);
            f.generation.requirePublishedSources(uuid, java.util.Map.of("/mount/Movies/Film/main.mp4", 1024L));
            verify(f.client, never()).run(any(ObjectNode.class));
        }
    }

    @Test void neverNotifiesApplicationTemporaryOutputs() throws Exception {
        try (var f = new Fixture()) {
            Path formal = Files.writeString(f.output.resolve("formal.strm"), "/mount/Movies/formal.mp4");
            Path temporary = Files.createDirectories(f.output.resolve("adult-task-active"));
            Files.writeString(temporary.resolve("unpublished.strm"), "/mount/Movies/adult-task-active/unpublished.mp4");
            f.generation.submit(uuid, f.request());
            verify(f.emby, timeout(1000)).notifyMediaCreated(List.of(formal.toString()));
        }
    }

    @Test void publishedPreflightIsUnsentButLostRunReceiptIsUnknown() throws Exception {
        try (var f = new Fixture()) {
            assertThatThrownBy(() -> f.generation.submitPublished(uuid, f.request().put("media_dir", "/outside")))
                    .isInstanceOf(AutoSymlinkClientException.NotSubmitted.class);
            verify(f.client, never()).run(any(ObjectNode.class));
            var lost = new AutoSymlinkClientException("reply lost");
            doThrow(lost).when(f.client).run(any(ObjectNode.class));
            assertThatThrownBy(() -> f.generation.submitPublished(uuid, f.request())).isSameAs(lost);
            verify(f.client).run(any(ObjectNode.class));
        }
    }

    @Test void publishedManifestRunPreservesExistingAssetsAndDoesNotNotifyUnverifiedScope() throws Exception {
        try (var f = new Fixture()) {
            Files.writeString(f.output.resolve("temporary.strm"), "/mount/Movies/adult-task-old/video.mp4");
            f.generation.submitPublished(uuid, f.request());
            var task = ArgumentCaptor.forClass(ObjectNode.class);
            verify(f.client).run(task.capture());
            assertThat(task.getValue().path("incremental").asBoolean()).isTrue();
            verify(f.emby, after(100).never()).notifyMediaCreated(any());
            verify(f.client, never()).tasks();
        }
    }

    @Test void nativeScheduledCompletionNotifiesOnceWithoutSubmittingGeneration() throws Exception {
        try (var f = new Fixture()) {
            Path aliases = Files.createDirectories(f.root.resolve("SmartStrm"));
            f.p.setOutputAliasRoot(aliases.toString());
            Path output = Files.createDirectories(aliases.resolve("Quark-Anime/动漫"));
            Path strm = Files.writeString(output.resolve("S01E01.strm"), "http://example.invalid/video");
            ObjectNode tasks = json.createObjectNode();
            tasks.putObject("Quark-Anime").put("running", false).putObject("config").put("storage_path", "/Anime");
            when(f.client.tasks()).thenReturn(tasks);
            when(f.client.taskLog("Quark-Anime")).thenReturn("12-01 03:45:00 任务完成");
            f.generation.observeNativeAnime();
            verifyNoInteractions(f.emby);
            f.generation.observeNativeAnime();
            f.generation.observeNativeAnime();
            verify(f.emby, times(1)).notifyMediaCreated(List.of(strm.toString()));
            verify(f.client, never()).run(any(ObjectNode.class));
        }
    }

    @Test void nativeAnimeRunNotifiesOnlyItsOutputSubtreeAndRejectsOtherRoots() throws Exception {
        try (var f = new Fixture()) {
            Path aliases = Files.createDirectories(f.root.resolve("SmartStrm"));
            f.p.setOutputAliasRoot(aliases.toString());
            Path selected = Files.createDirectories(aliases.resolve("Quark-Anime/愚者之夜/Season 01"));
            Path strm = Files.writeString(selected.resolve("S01E01.strm"), "http://example.invalid/video");
            when(f.client.tasks()).thenAnswer(call -> {
                ObjectNode tasks = json.createObjectNode();
                ObjectNode t = tasks.putObject("Quark-Anime").put("running", false);
                t.putObject("config").put("storage", "QuarkTV").put("storage_path", "/Anime");
                return tasks;
            });
            when(f.client.taskLog("Quark-Anime")).thenAnswer(call -> "任务完成".repeat(f.runs.get()));
            f.generation.submitQuarkAnime("/Anime/愚者之夜/Season 01");
            verify(f.emby, timeout(1000)).notifyMediaCreated(List.of(strm.toString()));
            var run = ArgumentCaptor.forClass(ObjectNode.class); verify(f.client).run(run.capture());
            assertThat(run.getValue().path("name").asText()).isEqualTo("Quark-Anime");
            assertThat(run.getValue().path("storage_path").asText()).isEqualTo("/Anime/愚者之夜/Season 01");
            assertThatThrownBy(() -> f.generation.submitQuarkAnime("/TV/Other")).hasMessageContaining("动漫");
            assertThatThrownBy(() -> f.generation.submitQuarkAnime("/Anime/../TV")).hasMessageContaining("动漫");
            verify(f.client, times(1)).run(any(ObjectNode.class));
        }
    }

    @Test void submitsLocalSubdirectoryOnceAndNotifiesExistingAndNewOriginalPathsAfterUnknownWrite() throws Exception {
        try (var f = new Fixture()) {
            Path selected = Files.createDirectories(f.output.resolve("Film (2026)"));
            Path old = Files.writeString(selected.resolve("old.strm"), "/mount/old.mkv");
            Files.writeString(f.output.resolve("outside.strm"), "/mount/outside.mkv");
            var legacyProperties = new AutoSymlinkProperties(); legacyProperties.setDisabled(true); legacyProperties.setTimeout(Duration.ofSeconds(1));
            var legacy = new AutoSymlinkClient(legacyProperties, json); ReflectionTestUtils.setField(legacy, "smartStrm", f.generation);
            doAnswer(call -> {
                f.runs.incrementAndGet();
                Files.writeString(selected.resolve("Film (2026) Extended.strm"), "/mount/Film.mkv");
                throw new AutoSymlinkClientException("unknown run response");
            }).when(f.client).run(any(ObjectNode.class));
            assertThatThrownBy(() -> legacy.submitSyncTask(uuid, f.request().put("media_dir", "/mount/Movies/Film (2026)")))
                    .hasMessage("unknown run response");
            verify(f.emby, timeout(1000)).notifyMediaCreated(List.of(selected.resolve("Film (2026) Extended.strm").toString(), old.toString()));
            var task = ArgumentCaptor.forClass(ObjectNode.class); verify(f.client, times(1)).run(task.capture());
            assertThat(task.getValue().path("storage_path").asText()).isEqualTo("/Film (2026)");
            assertThat(task.getValue().path("incremental").asBoolean()).isTrue();
            assertThatThrownBy(() -> f.generation.submit(uuid, f.request().put("media_dir", "/mount/Movies/../Other"))).hasMessageContaining("相对跳转");
            assertThatThrownBy(() -> f.generation.submit(uuid, f.request().put("media_dir", "/mount/Movies-other"))).hasMessageContaining("超出");
            verify(f.client, times(1)).run(any(ObjectNode.class));
        }
    }

    @Test void idempotentAndSubtitleOnlyRunsNotifyExistingMediaAndFinish() throws Exception {
        try (var f = new Fixture()) {
            Path existing = Files.writeString(f.output.resolve("old.strm"), "/mount/old.mkv");
            Files.setLastModifiedTime(existing, java.nio.file.attribute.FileTime.fromMillis(1));
            f.generation.submit(uuid, f.request().put("metadata_copyer", true));
            verify(f.emby, timeout(1000)).notifyMediaCreated(List.of(existing.toString()));
            verify(f.client, after(100).times(2)).tasks();
            verify(f.emby, times(1)).notifyMediaCreated(any());
            var task = ArgumentCaptor.forClass(ObjectNode.class); verify(f.client).run(task.capture());
            assertThat(task.getValue().path("plugins").path("scan_filter").path("copy_ext").asText()).isEqualTo("srt,ass,sup");
            assertThat(f.form.path("metadata_copyer").asBoolean()).isFalse();
            verify(f.client, never()).saveTask(anyString(), any());
        }
    }

    @Test void idleWithOnlyHistoricalLogDoesNotNotifyQueuedWork() throws Exception {
        try (var f = new Fixture()) {
            Files.writeString(f.output.resolve("existing.strm"), "/mount/existing.mkv");
            when(f.client.taskLog(uuid)).thenReturn("11-28 01:00:00 任务完成");
            f.generation.submit(uuid, f.request());
            verify(f.client, timeout(1000).atLeast(4)).tasks();
            verifyNoInteractions(f.emby);
        }
    }

    @Test void doesNotFinishWhileAcceptedTaskIsStillQueued() throws Exception {
        try (var f = new Fixture()) {
            Path strm = Files.writeString(f.output.resolve("queued.strm"), "/mount/queued.mkv");
            AtomicInteger queuedPolls = new AtomicInteger();
            when(f.client.taskLog(uuid)).thenAnswer(call -> queuedPolls.get() >= 6 ? "旧任务完成\n新任务完成\n" : "旧任务完成\n");
            when(f.client.tasks()).thenAnswer(call -> {
                int poll = queuedPolls.incrementAndGet();
                if (poll < 5) { verifyNoInteractions(f.emby); return f.tasks(false); }
                if (poll == 5) return f.tasks(true);
                return f.tasks(false);
            });
            f.generation.submit(uuid, f.request());
            verify(f.emby, timeout(1000)).notifyMediaCreated(List.of(strm.toString()));
            assertThat(queuedPolls.get()).isGreaterThanOrEqualTo(7);
        }
    }

    @Test void waitsThroughInitialIdleAndRunningBeforeCreatedAndDeletedNotifications() throws Exception {
        try (var f = new Fixture()) {
            Path removed = Files.writeString(f.output.resolve("removed.strm"), "/mount/removed.mkv");
            Path kept = Files.writeString(f.output.resolve("kept.strm"), "/mount/kept.mkv");
            AtomicInteger polls = new AtomicInteger();
            when(f.client.tasks()).thenAnswer(call -> {
                int poll = polls.incrementAndGet();
                if (poll == 1) return f.tasks(false);
                if (poll == 2) { verifyNoInteractions(f.emby); Files.delete(removed); return f.tasks(true); }
                return f.tasks(false);
            });
            f.generation.submit(uuid, f.request());
            verify(f.emby, timeout(1000)).notifyMediaDeleted(List.of(removed.toString()));
            verify(f.emby).notifyMediaCreated(List.of(kept.toString()));
            assertThat(polls.get()).isEqualTo(4);
        }
    }
    @Test void subtitleOnlyRunRepairsBothLinksBeforeNotification() throws Exception {
        try (var f = new Fixture()) {
            Path dir = Files.createDirectories(f.output.resolve("Film"));
            Path a = Files.writeString(dir.resolve("Film - 1080p.strm"), "/mount/a.mkv");
            Path b = Files.writeString(dir.resolve("Film - 720p.strm"), "/mount/b.mkv");
            doAnswer(call -> {
                Files.writeString(dir.resolve("Film.zh.srt"), "new");
                f.runs.incrementAndGet();
                return null;
            }).when(f.client).run(any(ObjectNode.class));
            var details = json.createObjectNode();
            var sources = details.putArray("MediaSources");
            sources.addObject().put("Id", "a").put("Path", a.toString());
            sources.addObject().put("Id", "b").put("Path", b.toString());
            when(f.emby.findVideoItemsByPath(a.toString())).thenReturn(List.of(
                    new com.medianexus.orchestrator.integration.emby.EmbyItem("movie", "Film", "Movie", a.toString(), null, null)));
            when(f.emby.subtitleMovie(null, "movie")).thenReturn(details);
            var ready = new java.util.concurrent.atomic.AtomicBoolean();
            doAnswer(call -> {
                try (var files = Files.list(dir)) {
                    var links = files.filter(Files::isSymbolicLink).toList();
                    ready.set(links.size() == 2 && Files.readString(links.get(0)).equals("new")
                            && Files.readString(links.get(1)).equals("new"));
                }
                return null;
            }).when(f.emby).notifyMediaCreated(any());
            f.generation.submit(uuid, f.request());
            verify(f.emby, timeout(1500)).notifyMediaCreated(List.of(a.toString(), b.toString()));
            verify(f.emby, timeout(1500)).verifyLinkedSubtitles(eq("movie"), any(), eq(SubtitleLinkService.expected(b)));
            verify(f.emby, timeout(1500)).verifyLinkedSubtitles(eq("movie"), any(), eq(SubtitleLinkService.expected(a)));
            assertThat(ready.get()).isTrue();
        }
    }

    @Test void emptyRunsFinishAndOverlappingSubmissionsShareOneObserver() throws Exception {
        try (var f = new Fixture()) {
            f.generation.submit(uuid, f.request());
            f.generation.submit(uuid, f.request());
            verify(f.client, timeout(1000).times(2)).tasks();
            verify(f.client, times(2)).run(any(ObjectNode.class));
            verify(f.client, after(100).times(2)).tasks();
            verifyNoInteractions(f.emby);
        }
    }

    @Test void chunksNotificationsAndNeverReplaysUnknownEmbyResponse() throws Exception {
        try (var f = new Fixture()) {
            for (int i = 0; i < 405; i++) Files.writeString(f.output.resolve(i + ".strm"), "/mount/" + i + ".mkv");
            doThrow(new IllegalStateException("unknown")).when(f.emby).notifyMediaCreated(any());
            f.generation.submit(uuid, f.request());
            verify(f.emby, timeout(1000).times(3)).notifyMediaCreated(any());
            verify(f.emby, after(100).times(3)).notifyMediaCreated(any());
            var chunks = ArgumentCaptor.forClass(List.class); verify(f.emby, times(3)).notifyMediaCreated(chunks.capture());
            assertThat(chunks.getAllValues()).extracting(List::size).containsExactly(200, 200, 5);
            verify(f.client, times(2)).tasks();
        }
    }

    @Test void overlappingScopesNotifyEachExistingMediaOnce() throws Exception {
        try (var f = new Fixture()) {
            Path film = Files.createDirectories(f.output.resolve("Film"));
            Path strm = Files.writeString(film.resolve("film.strm"), "/mount/film.mkv");
            f.generation.submit(uuid, f.request());
            f.generation.submit(uuid, f.request().put("media_dir", "/mount/Movies/Film"));
            verify(f.emby, timeout(1000)).notifyMediaCreated(List.of(strm.toString()));
            verify(f.emby, after(100).times(1)).notifyMediaCreated(any());
            verify(f.client, times(2)).run(any(ObjectNode.class));
            verify(f.client, times(2)).tasks();
        }
    }

    @Test void scheduledSyncOnlyRunsEligibleMigratedTasksWithCleanupAndPreservesAssets() throws Exception {
        try (var f = new Fixture()) {
            String disabled = "165ce086-ea8f-438e-83ae-a7b5e2d34d30";
            when(f.accounts.migratedTaskIds()).thenReturn(List.of(disabled, uuid));
            when(f.accounts.readConfiguration(disabled)).thenThrow(new AutoSymlinkClientException("配置漂移"));
            Path removed = Files.writeString(f.output.resolve("stale.strm"), "/mount/stale.mkv");
            Path asset = Files.writeString(f.output.resolve("poster.jpg"), "local asset");
            doAnswer(call -> { f.runs.incrementAndGet(); Files.delete(removed); return null; }).when(f.client).run(any(ObjectNode.class));
            f.generation.synchronizeAll();
            var task = ArgumentCaptor.forClass(ObjectNode.class); verify(f.client).run(task.capture());
            assertThat(task.getValue().path("name").asText()).isEqualTo(uuid);
            assertThat(task.getValue().path("storage_path").asText()).isEqualTo("/");
            assertThat(task.getValue().path("incremental").asBoolean()).isFalse();
            assertThat(task.getValue().path("keep_local_asset").asBoolean()).isTrue();
            verify(f.client, timeout(1000).times(2)).tasks();
            verify(f.emby, timeout(1000)).notifyMediaDeleted(List.of(removed.toString()));
            verify(f.emby, never()).notifyMediaCreated(any());
            assertThat(Files.readString(asset)).isEqualTo("local asset");
            when(f.client.isEnabled()).thenReturn(false); clearInvocations(f.accounts);
            f.generation.synchronizeAll(); verifyNoInteractions(f.accounts);
            var schedule = SmartStrmGeneration.class.getMethod("synchronizeAll").getAnnotation(org.springframework.scheduling.annotation.Scheduled.class);
            assertThat(schedule.cron()).isEqualTo("${medianexus.smartstrm.sync-cron}");
            assertThat(schedule.zone()).isEqualTo("${medianexus.smartstrm.sync-zone}");
        }
    }
    @Test void allowsAccountAliasInsidePermittedRootAndNotifiesOriginalPath() throws Exception {
        try (var f = new Fixture()) {
            Path alias = Files.createSymbolicLink(f.root.resolve("account-uuid"), f.output);
            f.form.put("symlink_dir", alias.toString());
            when(f.outputs.verify(uuid, alias.toString())).thenReturn(alias);
            doAnswer(call -> {
                f.runs.incrementAndGet();
                Files.createDirectories(f.output.resolve("Film"));
                Files.writeString(f.output.resolve("Film/film.strm"), "/mount/Movies/Film/film.mp4");
                return null;
            }).when(f.client).run(any(ObjectNode.class));
            f.generation.submit(uuid, f.request().put("media_dir", "/mount/Movies/Film"));
            verify(f.emby, timeout(1000)).notifyMediaCreated(List.of(alias.resolve("Film/film.strm").toString()));
            verify(f.client, times(1)).run(any(ObjectNode.class));
        }
    }
}
