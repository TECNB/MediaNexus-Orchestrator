package com.medianexus.orchestrator.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.config.CloudDrive2Properties;
import com.medianexus.orchestrator.integration.clouddrive.CloudDrive2Files;
import com.medianexus.orchestrator.integration.clouddrive.CloudDrive2Files.Listed;
import com.medianexus.orchestrator.integration.clouddrive.CloudDrive2LibraryOrganizer;
import com.medianexus.orchestrator.integration.emby.EmbyClient;
import com.medianexus.orchestrator.integration.emby.EmbyClient.ReplacementItem;
import com.medianexus.orchestrator.service.ManualReplacement.Conflict;
import com.medianexus.orchestrator.service.ManualReplacement.Existing;
import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.ActionState;
import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.Snapshot;
import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.FileEvidence;
import com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan;
import com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.Entry;
import com.medianexus.orchestrator.service.settings.targets.IngestTargetRegistry.CategoryBinding;
import com.medianexus.orchestrator.support.IngestTargetFixtures;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.ArrayList;
import com.medianexus.orchestrator.integration.openlist.OpenListClient;
import com.medianexus.orchestrator.integration.openlist.OpenListFileInfo;
import com.medianexus.orchestrator.integration.tmdb.TmdbClient;
import org.springframework.test.util.ReflectionTestUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ManualReplacementTest {
    private static final String STAGE = "/new/MediaNexus-Ingest/task";
    private static final String TARGET = "/new/TV/Show/Season 01";
    private static final String SOURCE = "/NewCloud/TV/Show/Season 01";
    private static final String ROOT = "/NewCloud/MediaNexus-Backup";
    private static final String TASK = ROOT + "/task";
    private static final String BACKUP = TASK + "/Season 01";
    private final EmbyClient emby = mock(EmbyClient.class);
    private final CloudDrive2Files cd2 = mock(CloudDrive2Files.class);
    private final CloudDrive2LibraryOrganizer organizer = mock(CloudDrive2LibraryOrganizer.class);
    private final MountedVideoMetadata mountedVideos = mock(MountedVideoMetadata.class);
    private final Map<String, List<Listed>> directories = new HashMap<>();
    private final Map<String, ActionState> actions = new HashMap<>();
    private final ObjectMapper json = new ObjectMapper();
    private final LibraryOrganizationPlan plan = LibraryOrganizationPlan.publish(STAGE, TARGET, List.of(
            new Entry(1, STAGE + "/a.mkv", "01.mkv", 101, 1, "VIDEO", ""),
            new Entry(2, STAGE + "/sub/b.mkv", "03.mkv", 102, 3, "VIDEO", ""),
            new Entry(3, STAGE + "/two.srt", "02.srt", 50, 2, "SUBTITLE", "")));
    @TempDir Path output;
    private Path folder;
    private ManualReplacement replacement;
    private ManualReplacementArchive archive;

    @BeforeEach
    void setup() throws IOException {
        output = output.toRealPath();
        var fixtures = new IngestTargetFixtures();
        fixtures.useDefault("new");
        var targets = spy(fixtures.registry);
        var binding = targets.bindingForPath("TV", TARGET).orElseThrow();
        doReturn(Optional.of(new CategoryBinding(binding.targetId(), binding.targetName(), "TV", binding.rootPath(),
                binding.asUuid(), binding.asRequestBodyJson(), output.toString(), binding.embyLibraryId())))
                .when(targets).bindingForPath("TV", TARGET);
        doReturn(targets.bindingForPath("TV", TARGET)).when(targets).bindingForPath("TV", binding.rootPath());
        var movie = targets.bindingForPath("MOVIE", "/new/Movies/Film").orElseThrow();
        doReturn(Optional.of(new CategoryBinding(movie.targetId(), movie.targetName(), "MOVIE", movie.rootPath(),
                movie.asUuid(), movie.asRequestBodyJson(), output.toString(), movie.embyLibraryId())))
                .when(targets).bindingForPath("MOVIE", "/new/Movies/Film");
        var properties = new CloudDrive2Properties();
        properties.setStrmPathPrefix(output.toString());
        var strm = new LocalStrmDeletion(properties);
        archive = new ManualReplacementArchive(cd2, targets, properties, new MovieSeriesFileRenameService(), strm);
        replacement = new ManualReplacement(emby, targets, properties, json, mountedVideos, strm, archive);
        folder = output.resolve("Show/Season 01");
        when(cd2.list(anyString(), eq(true))).thenAnswer(call -> {
            String path = call.getArgument(0);
            if (!directories.containsKey(path)) throw new AssertionError("Unexpected list " + path);
            return directories.get(path);
        });
        directories.put("/NewCloud/TV", List.of(directory("/NewCloud/TV/Show")));
        directories.put("/NewCloud/TV/Show", List.of());
    }

    private static Listed directory(String path) {
        return new Listed(Path.of(path).getFileName().toString(), path, 0, true);
    }

    private static List<Listed> files(String parent) {
        return List.of(new Listed("one.mkv", parent + "/one.mkv", 111, false),
                new Listed("two.mkv", parent + "/two.mkv", 222, false),
                new Listed("two.srt", parent + "/two.srt", 30, false));
    }

    private ReplacementItem episode(String name, int index) throws IOException {
        Path pointer = Files.writeString(folder.resolve(name + ".strm"), "/mount/new/TV/Show/Season 01/" + name + ".mkv\n");
        return new ReplacementItem(name, pointer.toString(), index, null, List.of(pointer.toString()));
    }

    private void oldSeason() throws IOException {
        Files.createDirectories(folder);
        var show = new ReplacementItem("show", folder.getParent().toString(), null, null, List.of());
        var season = new ReplacementItem("season", folder.toString(), 1, null, List.of());
        var one = episode("one", 1);
        var two = episode("two", 2);
        when(emby.replacementSeries(42)).thenReturn(List.of(show));
        when(emby.replacementSeasons("show")).thenReturn(List.of(season));
        when(emby.replacementEpisodes("season", 1)).thenReturn(List.of(two, one), List.of(one, two));
        directories.put("/NewCloud/TV/Show", List.of(directory(SOURCE)));
        directories.put(SOURCE, files(SOURCE));
        directories.put("/NewCloud", List.of(directory(ROOT)));
        directories.put(ROOT, List.of(directory(TASK)));
        directories.put(TASK, List.of());
    }

    @Test void splitSeasonSupportsAnotherVersionAndProtectsEverySibling() throws Exception {
        oldSeason();
        Files.delete(folder.resolve("one.strm"));
        Files.delete(folder.resolve("two.strm"));
        var storage = mock(OpenListClient.class);
        ReflectionTestUtils.setField(replacement, "storage", storage);
        ReflectionTestUtils.setField(replacement, "timing", mock(TmdbClient.class));
        var rows = new ArrayList<ReplacementItem>();
        var files = new ArrayList<OpenListFileInfo>();
        var mounted = new ArrayList<Listed>();
        var incoming = new ArrayList<MediaVersion.Part>();
        var entries = new ArrayList<Entry>();
        for (int n = 1; n <= 8; n++) {
            String base = MediaVersion.base(TARGET, 1, n);
            for (String label : List.of("1080p 3.0Mbps", "2160p 13.5Mbps HDR")) {
                String stem = base + " - " + label;
                String name = stem + ".mkv";
                String id = "episode-" + rows.size();
                String source = "/mount/new/TV/Show/Season 01/" + name;
                rows.add(new ReplacementItem(id, episode(stem, n).path(), n, null, List.of(source)));
                var item = json.createObjectNode().put("Id", id);
                item.putArray("MediaSources").addObject().put("Path", source).put("Id", "source-" + id);
                when(emby.subtitleMovie(null, id)).thenReturn(item);
                files.add(new OpenListFileInfo(name, 111L, false, TARGET, "file-" + id));
                mounted.add(new Listed(name, SOURCE + "/" + name, 111, false));
            }
            String path = STAGE + "/" + n + ".mkv";
            incoming.add(new MediaVersion.Part(n, path, "new-" + n, null, 101, null, "UNKNOWN"));
            entries.add(new Entry(n, path, base + " - 720p.mkv", 101, n, "VIDEO", ""));
        }
        directories.put(SOURCE, mounted);
        when(storage.listFiles(TARGET, true)).thenReturn(files);
        when(emby.replacementEpisodes("season", 1)).thenReturn(rows);
        var stock = replacement.inventory("TV", 42, 1, null);
        assertThat(stock.versions()).extracting(MediaVersion.Stock::label)
                .containsExactly("1080p 3.0Mbps", "2160p 13.5Mbps HDR");
        stock.versions().forEach(v -> assertThat(v.parts()).hasSize(8));
        var chosen = stock.versions().get(0);
        var kept = stock.versions().get(1).parts().stream().map(MediaVersion.Part::path).toList();
        var input = new ManualIngestPlanner.Input("TV", 42, "Show", null, 2024, 1, null, null);
        var plan = LibraryOrganizationPlan.publish(STAGE, TARGET, entries);
        assertThatThrownBy(() -> replacement.inspect("TV", 42, 1, plan)).isInstanceOf(Conflict.class);
        assertThatThrownBy(() -> replacement.existingAt("TV", 42, 1, TARGET)).isInstanceOf(Conflict.class);
        var old = replacement.inspectVersions(input, plan);
        var media = new MediaVersion("incoming", incoming, "720p", null, "");
        var add = VersionPublication.plan(old, stock, "add:" + stock.revision(), media, plan);
        assertThat(add.replaced()).isEmpty();
        assertThat(add.videos(plan)).hasSize(24);
        archive.migrate(add, actions, actions::put);
        var replace = VersionPublication.plan(old, stock, "replace:" + stock.revision() + ":" + chosen.id(), media, plan);
        assertThat(replace.retained().keySet()).containsExactlyInAnyOrderElementsOf(kept);
        assertThat(replace.replaced()).containsExactlyInAnyOrderElementsOf(chosen.parts().stream().map(MediaVersion.Part::path).toList());
        assertThat(replace.videos(plan)).hasSize(16);
        var deletion = replacement.removal("TV", 42, 1, stock.revision(), chosen.id());
        assertThat(deletion.identities().keySet()).isEqualTo(replace.replaced());
        assertThat(deletion.pointers()).hasSize(8).allMatch(p -> p.source().contains("1080p"));
        var frozen = json.readValue(json.writeValueAsBytes(deletion.evidence()), VersionRemoval.class);
        assertThat(frozen.confirmed(emby)).isFalse();
        rows.add(rows.get(0));
        assertThatThrownBy(() -> replacement.inventory("TV", 42, 1, null)).hasMessageContaining("指针重复");
        rows.remove(rows.size() - 1);
        var removed = rows.remove(0);
        assertThatThrownBy(() -> replacement.inventory("TV", 42, 1, null)).isInstanceOf(Conflict.class);
        rows.add(removed);
        var file = files.get(0);
        files.set(0, new OpenListFileInfo(file.name(), 111L, false, TARGET, "changed"));
        assertThatThrownBy(() -> replacement.removal("TV", 42, 1, stock.revision(), chosen.id())).hasMessageContaining("库存已变化");
        rows.removeIf(row -> row.path().contains("1080p"));
        assertThat(frozen.confirmed(emby)).isTrue();
        when(emby.itemExists(removed.id())).thenReturn(true);
        assertThat(frozen.confirmed(emby)).isFalse();
        when(emby.itemExists(removed.id())).thenReturn(false);
        var sibling = rows.remove(0);
        assertThat(frozen.confirmed(emby)).isFalse();
        rows.add(sibling);
        var changed = json.createObjectNode().put("Id", sibling.id());
        changed.putArray("MediaSources").addObject().put("Path", sibling.sources().get(0)).put("Id", "changed");
        when(emby.subtitleMovie(null, sibling.id())).thenReturn(changed);
        assertThat(frozen.confirmed(emby)).isFalse();

        assertThat(replace.oldVideos().keySet()).isEqualTo(replace.replaced());
        assertThatThrownBy(() -> archive.migrate(replace, actions, actions::put)).isInstanceOf(Conflict.class);
        verify(cd2, never()).move(anyString(), anyString());
    }

    @Test void acceptsOnlyGroupedMovieRowsMatchingPublication() throws Exception {
        String target = "/new/Movies/Film", dir = "/mount/new/Movies/Film/";
        var film = Files.createDirectories(output.resolve("Film"));
        String a = Files.writeString(film.resolve("a.strm"), dir + "a.mkv").toString();
        String b = Files.writeString(film.resolve("b.strm"), dir + "b.mkv").toString();
        var one = new ReplacementItem("one", a, null, null, List.of(dir + "a.mkv"));
        var two = new ReplacementItem("two", b, null, null, List.of(dir + "b.mkv"));
        var old = new Existing("one", target, BACKUP, "proof", Map.of("a.mkv", 111L),
                List.of(new ManualReplacement.Pointer("one", a, dir + "a.mkv", null, null)), List.of());
        var publication = new VersionPublication(old, new MediaVersion.Choice("新增", "2160p", null),
                old.files(), java.util.Set.of(), Map.of(), List.of());
        var frozen = LibraryOrganizationPlan.publish(STAGE, target, List.of(
                new Entry(1, STAGE + "/b.mkv", "b.mkv", 101, null, "VIDEO", "")));
        var input = new ManualIngestPlanner.Input("MOVIE", 42, "Film", null, 2026, null, null, null);
        when(emby.replacementMovies(42)).thenReturn(List.of(one, two), List.of(one, two), List.of(one),
                List.of(one, one));
        when(emby.listUsers()).thenReturn(List.of(new com.medianexus.orchestrator.integration.emby.EmbyUserAccount(
                "admin", "admin", true, false)));
        var sources = json.createArrayNode();
        sources.addObject().put("Id", "b").put("Path", dir + "b.mkv");
        sources.addObject().put("Id", "a").put("Path", dir + "a.mkv");
        when(emby.playbackSources("admin", "one")).thenReturn(sources);
        replacement.verifyVersions(input, publication, frozen);
        verify(emby).requireOrganizationIdentity("two", 42, null);
        sources.remove(0);
        assertThatThrownBy(() -> replacement.verifyVersions(input, publication, frozen)).hasMessageContaining("归组");
        assertThatThrownBy(() -> replacement.verifyVersions(input, publication, frozen)).hasMessageContaining("清单不一致");
        assertThatThrownBy(() -> replacement.verifyVersions(input, publication, frozen)).hasMessageContaining("重复");
    }

    @Test void versionAcceptanceRequiresBothExactEpisodeSourcesAndSeasonIdentity() throws Exception {
        oldSeason();
        String a = "Show - S01E01 - 1080p", b = "Show - S01E01 - 2160p";
        var one = episode(a, 1);
        var two = episode(b, 1);
        String dir = "/mount/new/TV/Show/Season 01/";
        var old = new Existing("season", TARGET, BACKUP, "proof", Map.of(a + ".mkv", 111L),
                List.of(new ManualReplacement.Pointer("one", one.path(), dir + a + ".mkv", 1, null)), List.of());
        var publication = new VersionPublication(old, new MediaVersion.Choice("新增", "2160p", null),
                old.files(), java.util.Set.of(), Map.of(), List.of());
        var frozen = LibraryOrganizationPlan.publish(STAGE, TARGET, List.of(
                new Entry(1, STAGE + "/a.mkv", b + ".mkv", 101, 1, "VIDEO", "")));
        var input = new ManualIngestPlanner.Input("TV", 42, "Show", null, 2024, 1, null, null);
        var first = new ReplacementItem("one", one.path(), 1, null, List.of(dir + a + ".mkv"));
        var second = new ReplacementItem("two", two.path(), 1, null, List.of(dir + b + ".mkv"));
        when(emby.replacementEpisodes("season", 1)).thenReturn(List.of(first, second), List.of(first),
                List.of(first, new ReplacementItem("two", two.path(), 2, null, second.sources())));
        replacement.verifyVersions(input, publication, frozen);
        verify(emby).requireOrganizationIdentity("season", 42, 1);
        assertThatThrownBy(() -> replacement.verifyVersions(input, publication, frozen)).isInstanceOf(Conflict.class);
        assertThatThrownBy(() -> replacement.verifyVersions(input, publication, frozen)).isInstanceOf(Conflict.class);
    }

    private Existing inspect() { return replacement.inspect("TV", 42, 1, plan); }

    @Test
    void checksOnlySelectedSeasonBeforeDownloadAndValidatesEpisodeMappingBeforeCleanup() throws Exception {
        oldSeason();
        assertThat(replacement.existingAt("TV", 42, 1, TARGET)).isTrue();
        assertThat(replacement.existingAt("TV", 42, 2, TARGET)).isFalse();
        var input = new ManualIngestPlanner.Input("TV", 42, "Show", null, null, 1, null, null);
        var published = LibraryOrganizationPlan.publish(STAGE, TARGET, List.of(
                new Entry(1, STAGE + "/a.mkv", "one.mkv", 101, 1, "VIDEO", ""),
                new Entry(2, STAGE + "/b.mkv", "two.mkv", 102, 2, "VIDEO", "")));
        replacement.verifyPublished(input, published);
        when(emby.replacementEpisodes("season", 1)).thenReturn(List.of(episode("two", 1), episode("one", 2)));
        assertThatThrownBy(() -> replacement.verifyPublished(input, published)).hasMessageContaining("集号");
        verifyNoInteractions(cd2, organizer, mountedVideos);
    }

    @Test
    void rejectsCrossDriveAndAmbiguousMoviesAtAdmission() {
        var movie = new ReplacementItem("m", "/strm/old/Movies/Film/v.strm", null, null, List.of("/mount/old/Movies/Film/v.mkv"));
        when(emby.replacementMovies(42)).thenReturn(List.of(), List.of(movie), List.of(movie, movie));
        assertThat(replacement.previewVersion("MOVIE", 42, null)).isNull();
        assertThatThrownBy(() -> replacement.previewVersion("MOVIE", 42, null)).hasMessageContaining("跨盘");
        assertThatThrownBy(() -> replacement.existingAt("MOVIE", 42, null, "/new/Movies/Film")).hasMessageContaining("多个");
        verifyNoInteractions(cd2, organizer, mountedVideos);
    }

    @Test void isolatedDirectoryRequiresFrozenFilesAndTracksMissingEpisodes() throws Exception {
        Files.createDirectories(folder);
        episode("Show.S01E02", 2);
        String name = "Show.S01E02.mkv";
        String path = TARGET + "/" + name;
        var input = new ManualIngestPlanner.Input("TV", 42, "Show", null, null, 1, null, null);
        var previous = new Snapshot(plan, "mapping", Map.of(), List.of(new FileEvidence(path, path, path, "id", "", 222)));
        directories.put("/NewCloud/TV/Show", List.of(directory(SOURCE)));
        var video = new Listed(name, SOURCE + "/" + name, 222, false);
        directories.put(SOURCE, List.of(video, directory(SOURCE + "/release")));
        directories.put(SOURCE + "/release", List.of());
        Existing existing = replacement.inspectIsolated(input, plan, previous);
        assertThat(existing.missingEpisodes()).containsExactly(2);
        assertThat(existing.directory()).isEqualTo(TARGET);
        directories.put(SOURCE + "/release", files(SOURCE + "/release"));
        assertThatThrownBy(() -> replacement.inspectIsolated(input, plan, previous)).isInstanceOf(Conflict.class);
        directories.put(SOURCE, List.of(new Listed(name, SOURCE + "/" + name, 333, false)));
        assertThatThrownBy(() -> replacement.inspectIsolated(input, plan, previous)).hasMessageContaining("快照");
        verify(cd2, never()).move(anyString(), anyString());
    }

    @Test
    void checksAllStagedVideoSizesBeforeAllowingAdditionAndRejectsOccupiedTargets() {
        assertThat(inspect()).isNull();
        verify(mountedVideos).requireRegularFile("/mount/new/MediaNexus-Ingest/task/a.mkv", 101);
        verify(mountedVideos).requireRegularFile("/mount/new/MediaNexus-Ingest/task/sub/b.mkv", 102);
        directories.put("/NewCloud/TV/Show", List.of(directory(SOURCE)));
        directories.put(SOURCE, files(SOURCE));
        assertThatThrownBy(this::inspect).isInstanceOf(Conflict.class);
        verifyNoInteractions(organizer);
    }

    @Test
    void stagingMetadataMismatchStopsBeforeReplacementWithoutRetry() {
        doThrow(new IllegalStateException("MEDIA_METADATA_NOT_READY")).when(mountedVideos)
                .requireRegularFile("/mount/new/MediaNexus-Ingest/task/sub/b.mkv", 102);
        assertThatThrownBy(this::inspect).hasMessageContaining("MEDIA_METADATA_NOT_READY");
        verify(mountedVideos).requireRegularFile("/mount/new/MediaNexus-Ingest/task/sub/b.mkv", 102);
        verifyNoInteractions(emby, cd2, organizer);
    }

    @Test
    void rejectsOrphanPointersAndChangedContentsBeforeMovingAnything() throws Exception {
        oldSeason();
        Existing old = inspect();
        Files.writeString(folder.resolve("one.strm"), "/mount/new/TV/Show/Season 01/one.mkv\n/other.mkv");
        assertThatThrownBy(() -> archive.requireOriginal(old)).isInstanceOf(Conflict.class);
        when(emby.replacementSeries(42)).thenReturn(List.of());
        directories.put("/NewCloud/TV/Show", List.of());
        assertThatThrownBy(this::inspect).isInstanceOf(Conflict.class);
        verify(cd2, never()).move(anyString(), anyString());
    }

    @Test
    void bangumiOnlyAnimeAllowsOnlyVacantAdditionAfterAdmission() {
        var anime = LibraryOrganizationPlan.publish(STAGE, "/new/Anime/Show/Season 01", plan.publication().entries());
        directories.put("/NewCloud/Anime", List.of());
        assertThat(replacement.inspect("ANIME", null, 1, anime)).isNull();
        directories.put("/NewCloud/Anime", List.of(directory("/NewCloud/Anime/Show")));
        directories.put("/NewCloud/Anime/Show", List.of(directory("/NewCloud/Anime/Show/Season 01")));
        assertThatThrownBy(() -> replacement.inspect("ANIME", null, 1, anime)).isInstanceOf(Conflict.class);
        verifyNoInteractions(emby, organizer);
    }

    @Test
    void rejectsCrossDriveOrMultipleMovieTargets() {
        var movie = new ReplacementItem("m", "/strm/old/Movies/Film/v.strm", null, null, List.of("/mount/old/Movies/Film/v.mkv"));
        when(emby.replacementMovies(42)).thenReturn(List.of(movie), List.of(movie, movie));
        var film = LibraryOrganizationPlan.publish(STAGE, "/new/Movies/Film", List.of(plan.publication().entries().get(0)));
        assertThatThrownBy(() -> replacement.inspect("MOVIE", 42, null, film)).isInstanceOf(Conflict.class).hasMessageContaining("跨盘");
        assertThatThrownBy(() -> replacement.inspect("MOVIE", 42, null, film)).isInstanceOf(Conflict.class).hasMessageContaining("多个");
        verifyNoInteractions(cd2, organizer);
    }

    @Test
    void preservesExactDifferenceAndStableEvidenceAcrossReorderingAndPersistence() throws Exception {
        oldSeason();
        Existing old = inspect();
        assertThat(old.missingEpisodes()).containsExactly(2);
        assertThat(json.readValue(json.writeValueAsString(old), Existing.class)).isEqualTo(inspect());
        Files.writeString(folder.resolve("other.strm"), "/mount/new/TV/unrelated.mkv");
        assertThatThrownBy(this::inspect).isInstanceOf(Conflict.class);
        verify(cd2, never()).move(anyString(), anyString());
    }

    @Test void vacantSeasonShellPermitsAdditionOnlyWithoutCloudFilesOrPointers() throws Exception {
        oldSeason();
        when(emby.replacementEpisodes("season", 1)).thenReturn(List.of());
        assertThatThrownBy(() -> replacement.existingAt("TV", 42, 1, TARGET)).isInstanceOf(ManualReplacement.Conflict.class);
        Files.delete(folder.resolve("one.strm"));
        Files.delete(folder.resolve("two.strm"));
        assertThatThrownBy(() -> replacement.existingAt("TV", 42, 1, TARGET)).isInstanceOf(ManualReplacement.Conflict.class);
        directories.put(SOURCE, List.of());
        assertThat(replacement.existingAt("TV", 42, 1, TARGET)).isFalse();
    }
}
