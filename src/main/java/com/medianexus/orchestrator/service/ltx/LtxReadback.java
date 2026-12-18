package com.medianexus.orchestrator.service.ltx;

import com.medianexus.orchestrator.integration.emby.EmbyClient;
import com.medianexus.orchestrator.service.StrmDeliveryService;
import com.medianexus.orchestrator.service.ltx.LtxRunLedger.Progress;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import org.springframework.stereotype.Component;

/** 仅核对挂载元数据、STRM 和 Emby 精确路径。 */
@Component
class LtxReadback {
    private final EmbyClient emby;
    private final StrmDeliveryService delivery;

    LtxReadback(EmbyClient emby, StrmDeliveryService delivery) {
        this.emby = emby;
        this.delivery = delivery;
    }

    void metadata(Path path, long size) throws IOException {
        if (!path.isAbsolute() || size < 1 || !path.normalize().equals(path)) throw new IOException("挂载路径无效");
        var attrs = java.nio.file.Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes.class,
                java.nio.file.LinkOption.NOFOLLOW_LINKS);
        if (!attrs.isRegularFile() || attrs.size() != size) throw new IOException("挂载大小不符");
    }

    void verifyBackup(Progress p) throws IOException {
        if (p.originalBytes == null) throw new IOException("缺少原版大小，保留现场");
        metadata(Path.of(p.mountFile + ".bak-ltx"), p.originalBytes);
    }

    void verifyPublished(Progress p) throws IOException, InterruptedException {
        metadata(Path.of(p.mountFile), p.expectedBytes);
        if (p.originalBytes == null || p.originalBytes == p.expectedBytes)
            throw new IOException("无法用元数据区分新旧版本");
        var paths = delivery.verifiedStrmPaths("ADULT", LtxReplacement.parent(p.ingestFile),
                List.of(new StrmDeliveryService.Video(p.ingestFile, p.expectedBytes)));
        if (paths.size() != 1) throw new IOException("播放入口不唯一");
        var items = emby.findVideoItemsByPath(paths.get(0));
        if (items.size() != 1 || !paths.get(0).equals(items.get(0).path())) throw new IOException("Emby 精确路径未收录");
    }
}
