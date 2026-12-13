package com.medianexus.orchestrator.service.ltx;

import com.medianexus.orchestrator.integration.emby.EmbyClient;
import com.medianexus.orchestrator.service.StrmDeliveryService;
import com.medianexus.orchestrator.service.ltx.LtxRunLedger.Progress;
import java.io.IOException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

/** 以下载时的字节数和首段摘要验版。挂载可能阻塞，读取放在有超时的子进程内。 */
@Component
class LtxReadback {
    private final EmbyClient emby;
    private final StrmDeliveryService delivery;

    LtxReadback(EmbyClient emby, StrmDeliveryService delivery) {
        this.emby = emby;
        this.delivery = delivery;
    }

    String sample(Path path, long size) throws IOException, InterruptedException {
        if (!path.isAbsolute() || size < 1 || !path.normalize().equals(path)) throw new IOException("短读证据无效");
        Process read = new ProcessBuilder("sh", "-c",
                "s=$(stat -c %s -- \"$1\" 2>/dev/null || stat -f %z \"$1\") && [ \"$s\" = \"$2\" ] && exec head -c 1024 -- \"$1\"",
                "sh", path.toString(), Long.toString(size)).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            if (!read.waitFor(15, TimeUnit.SECONDS)) throw new IOException("挂载短读超时");
            byte[] bytes = read.getInputStream().readNBytes(1024);
            if (read.exitValue() != 0 || bytes.length != Math.min(1024, size)) throw new IOException("挂载暂不可读或大小不符");
            return digest(bytes);
        } finally {
            if (read.isAlive()) {
                read.descendants().forEach(ProcessHandle::destroyForcibly);
                read.destroyForcibly();
            }
        }
    }

    void verifyBackup(Progress p) throws IOException, InterruptedException {
        if (p.originalBytes == null) throw new IOException("缺少原版大小，保留现场");
        String observed = sample(Path.of(p.mountFile + ".bak-ltx"), p.originalBytes);
        if (p.originalDigest != null && !p.originalDigest.equals(observed)) throw new IOException("备份与原版首段不符");
    }

    void verifyPublished(Progress p) throws IOException, InterruptedException {
        String observed = sample(Path.of(p.mountFile), p.expectedBytes);
        if (p.downloadDigest == null && (p.originalBytes == null || p.originalBytes == p.expectedBytes))
            throw new IOException("旧任务缺少区分新旧版本的证据");
        if (p.downloadDigest != null && !p.downloadDigest.equals(observed))
            throw new IOException("目标首段与下载版本不符");
        var paths = delivery.verifiedStrmPaths("ADULT", LtxReplacement.parent(p.ingestFile),
                List.of(new StrmDeliveryService.Video(p.ingestFile, p.expectedBytes)));
        if (paths.size() != 1) throw new IOException("播放入口不唯一");
        var items = emby.findVideoItemsByPath(paths.get(0));
        if (items.size() != 1 || !paths.get(0).equals(items.get(0).path())) throw new IOException("Emby 精确路径未收录");
        if (!observed.equals(digest(emby.playbackPrefix(items.get(0).id(), p.expectedBytes))))
            throw new IOException("播放入口与目标版本不符");
    }

    private static String digest(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
