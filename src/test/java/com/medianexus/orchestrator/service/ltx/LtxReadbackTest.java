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
        p.downloadDigest = check.sample(target, p.expectedBytes);
        when(delivery.verifiedStrmPaths(any(), any(), any())).thenReturn(List.of("/show.strm"));
        when(emby.findVideoItemsByPath("/show.strm")).thenReturn(List.of(new EmbyItem("1", "", "", "/show.strm", "", null)));
        byte[] stale = new byte[1024];
        stale[0] = 1;
        when(emby.playbackPrefix("1", 1024)).thenReturn(stale, new byte[1024]);
        assertThatThrownBy(() -> check.verifyPublished(p)).hasMessageContaining("版本不符");
        check.verifyPublished(p);
        assertThatThrownBy(() -> check.verifyBackup(p)).hasMessageContaining("暂不可读");
    }
}
