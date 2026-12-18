package com.medianexus.orchestrator.service.ltx;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.medianexus.orchestrator.integration.emby.*;
import com.medianexus.orchestrator.service.StrmDeliveryService;
import java.nio.file.*;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LtxReadbackTest {
    @Test void rejectsWrongVersionAndUnreadableBackupEvenWhenIndexExists(@TempDir Path root) throws Exception {
        var emby = mock(EmbyClient.class);
        var delivery = mock(StrmDeliveryService.class);
        var check = new LtxReadback(emby, delivery);
        var p = new LtxRunLedger.Progress();
        Path target = root.resolve("show.mp4");
        p.mountFile = target.toString();
        p.ingestFile = "/adult/show.mp4";
        p.expectedBytes = 1024;
        p.originalBytes = 1030L;
        Files.write(target, new byte[1024]);
        check.metadata(target, p.expectedBytes);
        when(delivery.verifiedStrmPaths(any(), any(), any())).thenReturn(List.of("/show.strm"));
        when(emby.findVideoItemsByPath("/show.strm")).thenReturn(List.of(new EmbyItem("1", "", "", "/show.strm", "", null)));
        p.originalBytes = 1024L;
        assertThatThrownBy(() -> check.verifyPublished(p)).hasMessageContaining("区分");
        p.originalBytes = 1030L;
        check.verifyPublished(p);
        assertThatThrownBy(() -> check.verifyBackup(p)).isInstanceOf(java.io.IOException.class);
    }
}
