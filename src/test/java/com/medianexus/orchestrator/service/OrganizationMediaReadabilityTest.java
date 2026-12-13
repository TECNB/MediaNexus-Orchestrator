package com.medianexus.orchestrator.service;

import com.medianexus.orchestrator.config.CloudDrive2Properties;
import com.medianexus.orchestrator.integration.onboarding.CloudDriveAccountClient;
import com.medianexus.orchestrator.service.settings.targets.IngestTargetRegistry;
import static org.mockito.Mockito.*;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.*;

class OrganizationMediaReadabilityTest {
    @TempDir Path root;
    private final CloudDriveAccountClient mounts = mock(CloudDriveAccountClient.class);
    private final CloudDrive2Properties cloud = new CloudDrive2Properties();
    private final IngestTargetRegistry targets = mock(IngestTargetRegistry.class);
    private final OrganizationMediaReadability probe = new OrganizationMediaReadability(mounts, cloud, targets);

    @Test void refreshesOnlyStaleOwnedMountAndStillRequiresExactRead() throws Exception {
        cloud.setOrganizationEnabled(true);
        Path file = root.resolve("staged.mp4");
        String source = file.toString();
        when(targets.ownsMediaSourcePath(source, cloud.getMediaSourcePathPrefix())).thenReturn(true);
        doAnswer(call -> { Files.write(file, new byte[64]); return null; })
                .when(mounts).refreshMountedDirectory(cloud, root.toString());
        probe.requireReadable(source, 64);
        probe.requireReadable(source, 64);
        verify(mounts).refreshMountedDirectory(cloud, root.toString());
        assertThatThrownBy(() -> probe.requireReadable(source, 65)).hasMessage("MEDIA_READ_NOT_READY");
        assertThatThrownBy(() -> probe.requireReadable(root.resolve("foreign").toString(), 64))
                .hasMessage("MEDIA_READ_NOT_READY");
        verify(mounts, times(2)).refreshMountedDirectory(cloud, root.toString());
    }

    @Test void requiresExactBytesAndSixteenReadableBytes() throws Exception {
        Path file = root.resolve("sample ' name.mkv");
        Files.write(file, new byte[64]);
        probe.requireReadable(file.toString(), 64);
        assertThatThrownBy(() -> probe.requireReadable(file.toString(), 65)).hasMessage("MEDIA_READ_NOT_READY");
        Files.write(file, new byte[4]);
        assertThatThrownBy(() -> probe.requireReadable(file.toString(), 4)).hasMessage("MEDIA_READ_NOT_READY");
        Files.write(file, new byte[0]);
        assertThatThrownBy(() -> probe.requireReadable(file.toString(), 64)).hasMessage("MEDIA_READ_NOT_READY");
        assertThatThrownBy(() -> probe.requireReadable(root.resolve("absent.mkv").toString(), 64)).hasMessage("MEDIA_READ_NOT_READY");
    }
}
