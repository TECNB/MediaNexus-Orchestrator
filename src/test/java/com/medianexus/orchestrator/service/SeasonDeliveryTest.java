package com.medianexus.orchestrator.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.config.CloudDrive2Properties;
import com.medianexus.orchestrator.integration.emby.EmbyClient;
import com.medianexus.orchestrator.integration.openlist.OpenListClient;
import com.medianexus.orchestrator.integration.clouddrive.MediaInventory;
import com.medianexus.orchestrator.integration.pikpak.PikPakPatClient;
import com.medianexus.orchestrator.mapper.OrganizationJournalMapper;
import com.medianexus.orchestrator.service.settings.targets.IngestTargetRegistry;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class SeasonDeliveryTest {
    @TempDir Path root;
    final OfflineIngestScheduler scheduler = mock(OfflineIngestScheduler.class);
    final EmbyClient emby = mock(EmbyClient.class);
    final MediaInventory cloud = mock(MediaInventory.class);
    final SeasonDelivery.Target target = new SeasonDelivery.Target(42, 1, "TV", "Show", null);
    final String dir = "/TV/Show/Season 1";
    final OpenListClient.OfflineDirectory account = new OpenListClient.OfflineDirectory("account", "root", dir);
    final OrganizationJournalMapper journal = mock(OrganizationJournalMapper.class);
    SeasonDelivery service;
    Path first, second;

    @BeforeEach void setup() throws Exception {
        root = root.toRealPath();
        var ingest = mock(MagnetIngestService.class);
        var targets = mock(IngestTargetRegistry.class);
        var client = mock(OpenListClient.class);
        var names = mock(AnimeEpisodeRenameService.class);
        var props = new CloudDrive2Properties();
        props.setStrmPathPrefix(root.toString());
        var binding = new IngestTargetRegistry.CategoryBinding("target", "name", "TV", "/TV", "as",
                "{\"media_dir\":\"/source\"}", root.toString(), "lib");
        when(ingest.seasonDirectory("TV", "Show", null, 1)).thenReturn(dir);
        when(targets.bindingForPath("TV", dir)).thenReturn(Optional.of(binding));
        when(names.isVideo(anyString())).thenReturn(true);
        when(client.offlineDirectoryForPath(dir)).thenReturn(account);
        when(cloud.offlineDirectory(dir)).thenReturn(account);
        when(cloud.directoryId(anyString())).thenReturn("id");
        when(cloud.children(dir)).thenReturn(List.of(
                new PikPakPatClient.FileEntry("one", "Show S01E01.mkv", "id", 100L, false, null),
                new PikPakPatClient.FileEntry("two", "Show S01E02.mkv", "id", 200L, false, null)));
        first = Files.createDirectories(root.resolve("Show/Season 1")).resolve("Show S01E01.strm");
        second = first.resolveSibling("Show S01E02.strm");
        Files.writeString(first, "/source/Show/Season 1/Show S01E01.mkv");
        when(emby.seasonPaths(42, 1)).thenReturn(Map.of(1, Set.of(first.toString()), 3, Set.of("/other.strm")));
        service = new SeasonDelivery(ingest, targets, client, cloud, scheduler, emby, names,
                new LocalStrmDeletion(props), mock(MountedVideoMetadata.class), new ObjectMapper(), journal);
    }

    @Test void groupedSourcesStayOccupiedAndAreNotRepairedAsMissing() throws Exception {
        String name = "Show - S01E01 - 1080p";
        var other = Files.writeString(first.resolveSibling(name + ".strm"), "/source/Show/Season 1/" + name + ".mkv");
        when(cloud.children(dir)).thenReturn(List.of(
                new PikPakPatClient.FileEntry("one", "Show S01E01.mkv", "id", 100L, false, null),
                new PikPakPatClient.FileEntry("other", name + ".mkv", "id", 200L, false, null)));
        when(emby.seasonPaths(42, 1)).thenReturn(Map.of(1, Set.of(first.toString(), other.toString())));
        assertThat(service.check(target).reason(1)).isEqualTo("已收录");
        assertThat(service.check(target).reason(2)).isNull();
        assertThatThrownBy(() -> service.repair(target, 1)).isInstanceOf(BusinessException.class);
        Files.delete(other);
        assertThat(service.check(target).reason(1)).contains("冲突");
        verify(emby, never()).notifyMediaCreated(any());
    }

    @Test void repairsOnlyMissingEntryAndRefreshesWithoutOverwriting() throws Exception {
        var observed = service.check(target);
        assertThat(observed.reason(1)).isEqualTo("已收录");
        assertThat(observed.reason(2)).isEqualTo("缺少播放入口");
        assertThat(observed.reason(3)).contains("合并库存");
        assertThat(observed.reason(4)).isNull();
        assertThat(service.repair(target, 2).reason(2)).isEqualTo("等待收录");
        assertThat(Files.readString(second)).isEqualTo("/source/Show/Season 1/Show S01E02.mkv");
        service.repair(target, 2);
        verify(emby, times(2)).notifyMediaCreated(List.of(second.toString()));
        Files.writeString(second, "/unrelated.mkv");
        assertThatThrownBy(() -> service.repair(target, 2)).isInstanceOf(BusinessException.class);
        assertThat(Files.readString(second)).isEqualTo("/unrelated.mkv");
    }

    @Test void pausedTaskKeepsItsClaimUntilItFinishes() {
        when(scheduler.occupant(account)).thenReturn(new OfflineIngestScheduler.Occupant("series:test", false));
        when(journal.get("series", "test")).thenReturn(
                new OrganizationJournalMapper.Row("series", "test", "{\"phase\":\"REVIEW\"}", "MANUAL", "WAITING", 1, "", 0, 0, null),
                new OrganizationJournalMapper.Row("series", "test", "{}", "MANUAL", "RUNNING", 2, "", 0, 0, null));
        var paused = service.check(target);
        assertThat(paused.owner()).isEqualTo("series:test");
        assertThat(paused.reason(4)).contains("暂停", "等待核查", "占用").doesNotContain("在途");
        assertThat(service.check(target).blocked()).contains("在途");
    }

    @Test void isolationAndUnknownAccountPreventCreation() {
        when(scheduler.occupant(account)).thenReturn(new OfflineIngestScheduler.Occupant("series:test", true));
        assertThat(service.check(target).blocked()).contains("隔离");
        assertThatThrownBy(() -> service.repair(target, 2)).isInstanceOf(BusinessException.class);
        when(cloud.offlineDirectory(dir)).thenReturn(null);
        assertThat(service.check(target).blocked()).contains("未核实");
        assertThat(second).doesNotExist();
        verify(emby, never()).notifyMediaCreated(any());
    }
}
