package com.medianexus.orchestrator.integration.clouddrive;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.medianexus.orchestrator.config.CloudDrive2Properties;
import com.medianexus.orchestrator.integration.pikpak.PikPakPatClient;
import com.medianexus.orchestrator.service.settings.targets.IngestTargetRegistry;
import com.medianexus.orchestrator.service.settings.targets.IngestTargetRegistry.OrganizationPaths;
import io.grpc.Status;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class MediaInventoryTest {

    private static final String ROOT = "/WebDAV(test@dav.pikpak.ai)";
    private static final String INGEST_PREFIX = "/pikpak";

    private CloudDrive2FileOperations files;
    private CloudDrive2Properties properties;
    private IngestTargetRegistry targets;
    private PikPakPatClient routes;
    private MediaInventory inventory;

    @BeforeEach
    void setUp() {
        files = mock(CloudDrive2FileOperations.class);
        properties = new CloudDrive2Properties();
        targets = mock(IngestTargetRegistry.class);
        routes = mock(PikPakPatClient.class);
        inventory = new MediaInventory(files, properties, targets, routes);

        when(routes.usesAdultAccount("/pikpak/Media/Anime/Show/Season 6")).thenReturn(false);
        when(routes.matches("/pikpak/Media/Anime/Show/Season 6")).thenReturn(true);
        when(targets.organizationPaths("/pikpak/Media/Anime/Show/Season 6", properties))
                .thenReturn(new OrganizationPaths(INGEST_PREFIX, "/srv/media/CloudNAS/PikPak-Media-B-Play", ROOT));
    }

    @Test
    void refreshesAncestorsWhenForcedListHitsStaleNotFound() {
        String mapped = ROOT + "/Media/Anime/Show/Season 6";
        var notFound = new CloudDrive2ClientException("not found", Status.Code.NOT_FOUND, null);
        var episode = new CloudDrive2FileEntry("Show S06E01.mkv", mapped + "/Show S06E01.mkv", 1024L, false, "id1", "h1", "s1");

        when(files.list(mapped, true)).thenThrow(notFound).thenReturn(List.of(episode));
        when(files.list(ROOT, true)).thenReturn(List.of(dir("Media", ROOT + "/Media")));
        when(files.list(ROOT + "/Media", true)).thenReturn(List.of(dir("Anime", ROOT + "/Media/Anime")));
        when(files.list(ROOT + "/Media/Anime", true)).thenReturn(List.of(dir("Show", ROOT + "/Media/Anime/Show")));
        when(files.list(ROOT + "/Media/Anime/Show", true)).thenReturn(List.of(dir("Season 6", mapped)));

        var result = inventory.list("/pikpak/Media/Anime/Show/Season 6", true);

        assertThat(result).hasSize(1);
        assertThat(result.get(0).name()).isEqualTo("Show S06E01.mkv");
        verify(files, times(2)).list(mapped, true);
        verify(files).list(ROOT + "/Media/Anime/Show", true);
    }

    @Test
    void rethrowsNotFoundWhenAncestorDirectoryIsTrulyMissing() {
        String mapped = ROOT + "/Media/Anime/Show/Season 6";
        var notFound = new CloudDrive2ClientException("not found", Status.Code.NOT_FOUND, null);

        when(files.list(mapped, true)).thenThrow(notFound);
        when(files.list(ROOT, true)).thenReturn(List.of(dir("Media", ROOT + "/Media")));
        when(files.list(ROOT + "/Media", true)).thenReturn(List.of(dir("Anime", ROOT + "/Media/Anime")));
        when(files.list(ROOT + "/Media/Anime", true)).thenReturn(List.of(dir("Show", ROOT + "/Media/Anime/Show")));
        when(files.list(ROOT + "/Media/Anime/Show", true)).thenReturn(List.of());

        assertThatThrownBy(() -> inventory.list("/pikpak/Media/Anime/Show/Season 6", true))
                .isSameAs(notFound);
        verify(files, times(1)).list(mapped, true);
    }

    @Test
    void doesNotRefreshAncestorsWhenRefreshIsFalse() {
        String mapped = ROOT + "/Media/Anime/Show/Season 6";
        var notFound = new CloudDrive2ClientException("not found", Status.Code.NOT_FOUND, null);

        when(files.list(mapped, false)).thenThrow(notFound);

        assertThatThrownBy(() -> inventory.list("/pikpak/Media/Anime/Show/Season 6", false))
                .isSameAs(notFound);
        verify(files, never()).list(ROOT, true);
    }

    private static CloudDrive2FileEntry dir(String name, String fullPath) {
        return new CloudDrive2FileEntry(name, fullPath, 0L, true, "id-" + name, null, "stamp-" + name);
    }
}
