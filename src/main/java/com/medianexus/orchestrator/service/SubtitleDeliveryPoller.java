package com.medianexus.orchestrator.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.integration.emby.EmbyClient;
import com.medianexus.orchestrator.mapper.SubtitleUploadMapper;
import com.medianexus.orchestrator.mapper.SubtitleUploadLogMapper;
import com.medianexus.orchestrator.model.SubtitleUpload;
import com.medianexus.orchestrator.model.SubtitleUploadLog;
import com.medianexus.orchestrator.service.settings.targets.IngestTargetRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Service;

/** Verify output, directly register external tracks once, then confirm Emby readability. */
@Service
public class SubtitleDeliveryPoller {
    private final SubtitleUploadMapper uploads;
    private final SubtitleUploadLogMapper logs;
    private final IngestTargetRegistry targets;
    private final EmbyClient emby;
    private final ObjectMapper json;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private SubtitleMetadataSync metadataSync;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "subtitle-delivery-check"); t.setDaemon(true); return t;
    });

    public SubtitleDeliveryPoller(SubtitleUploadMapper uploads, SubtitleUploadLogMapper logs,
            IngestTargetRegistry targets, EmbyClient emby, ObjectMapper json) {
        this.uploads = uploads; this.logs = logs; this.targets = targets; this.emby = emby; this.json = json;
    }

    @PostConstruct void start() {
        worker.scheduleWithFixedDelay(() -> {
            try { poll(LocalDateTime.now()); }
            catch (RuntimeException unavailable) {
                org.slf4j.LoggerFactory.getLogger(getClass()).warn("Subtitle acceptance unavailable; no writes replayed");
            }
        }, 5, 5, TimeUnit.SECONDS);
    }
    @PreDestroy void stop() { worker.shutdownNow(); }

    synchronized void poll(LocalDateTime now) {
        var waiting = uploads.selectList(new LambdaQueryWrapper<SubtitleUpload>()
                .eq(SubtitleUpload::getStatus, "WAITING_FOR_AS")
                .and(q -> q.eq(SubtitleUpload::getStage, "waiting_for_emby")
                        .or(p -> p.eq(SubtitleUpload::getStage, "emby_pending")
                                .le(SubtitleUpload::getUpdatedAt, now.minusSeconds(60))))
                .orderByAsc(SubtitleUpload::getUpdatedAt).last("LIMIT 20"));
        for (var upload : waiting) {
            if (upload.getUpdatedAt() == null || !due(upload, now)) continue;
            boolean complete = false;
            String reason = "Emby 尚未列出本批次路径与语言匹配且可读的外部字幕";
            try {
                complete = verify(upload);
                if (!complete && emby.isLibraryScanRunning())
                    reason = "字幕已落位；Emby 媒体库扫描正在运行，位置刷新已受理，等待队列执行";
            }
            catch (IllegalStateException unavailable) { reason = unavailable.getMessage(); }
            catch (Exception unavailable) { reason = "字幕核验读取失败，结果未确认；不会重复上传或刷新"; }
            boolean elapsed = !upload.getUpdatedAt().plusSeconds(60).isAfter(now);
            if (!complete && !elapsed) continue;
            String stage = complete ? "completed" : "emby_pending";
            int changed = uploads.update(new LambdaUpdateWrapper<SubtitleUpload>()
                    .eq(SubtitleUpload::getId, upload.getId())
                    .eq(SubtitleUpload::getStatus, "WAITING_FOR_AS")
                    .eq(SubtitleUpload::getStage, upload.getStage())
                    .eq(SubtitleUpload::getUpdatedAt, upload.getUpdatedAt())
                    .set(SubtitleUpload::getStatus, complete ? "SUCCEEDED" : "WAITING_FOR_AS")
                    .set(SubtitleUpload::getStage, stage)
                    .set(SubtitleUpload::getUpdatedAt, now)
                    .set(SubtitleUpload::getFinishedAt, complete ? now : null)
                    .set(SubtitleUpload::getErrorMessage, complete ? null : reason));
            if (changed == 1 && (complete || !"emby_pending".equals(upload.getStage())
                    || !java.util.Objects.equals(reason, upload.getErrorMessage()))) {
                SubtitleUploadLog entry = new SubtitleUploadLog();
                entry.setUploadId(upload.getId()); entry.setLevel("INFO"); entry.setStage(stage);
                entry.setMessage(complete ? "本批次字幕已落位，Emby 外部字幕已识别且可读"
                        : "Emby 字幕待确认：" + reason + "；每分钟只读检查，不重复上传或刷新");
                entry.setCreatedAt(now); logs.insert(entry);
            }
        }
    }

    static boolean due(SubtitleUpload upload, LocalDateTime now) {
        return !"emby_pending".equals(upload.getStage()) || !upload.getUpdatedAt().plusSeconds(60).isAfter(now);
    }

    private boolean verify(SubtitleUpload upload) throws Exception {
        String category = "MOVIE".equals(upload.getMediaType()) ? "MOVIE" : "TV";
        var binding = targets.bindingForPath(category, upload.getTargetPath())
                .orElseThrow(() -> new IllegalStateException("目标缺少已登记的播放路径绑定"));
        Path root = Path.of(binding.strmRootPath()).toAbsolutePath().normalize();
        if (!Files.isDirectory(root)) throw new IllegalStateException("SmartStrm 输出根目录不可读");
        Path realRoot = root.toRealPath();
        String relative = upload.getTargetPath().substring(binding.rootPath().length()).replaceFirst("^/", "");
        Path directory = root.resolve(relative).normalize();
        if (!directory.startsWith(root) || !Files.isDirectory(directory) || !directory.toRealPath().startsWith(realRoot))
            throw new IllegalStateException("SmartStrm 尚未生成对应输出目录");
        List<SubtitleUploadService.ManifestFile> files = json.readValue(upload.getFileManifest(), new TypeReference<>() {});
        if (files.isEmpty() || files.size() > 200) return false;
        var request = json.readTree(binding.asRequestBodyJson());
        String sourceDirectory = request.path("media_dir").asText("").replaceAll("/+$", "")
                + upload.getTargetPath().substring(binding.rootPath().length());
        var checks = new java.util.ArrayList<String[]>();
        for (var file : files) {
            String name = file.finalName();
            if (name == null || !name.equals(Path.of(name).getFileName().toString())) return false;
            Path subtitle = directory.resolve(name);
            if (!Files.isRegularFile(subtitle)) throw new IllegalStateException("SmartStrm 字幕尚未复制到输出目录");
            if (!subtitle.toRealPath().startsWith(realRoot) || file.size() == null
                    || Files.size(subtitle) != file.size() || file.size() > 64L * 1024 * 1024)
                throw new IllegalStateException("SmartStrm 输出字幕大小或路径与本批次不符");
            var digest = MessageDigest.getInstance("SHA-256");
            try (var in = Files.newInputStream(subtitle)) {
                byte[] buffer = new byte[65536];
                for (int n; (n = in.read(buffer)) != -1;) digest.update(buffer, 0, n);
            }
            if (!HexFormat.of().formatHex(digest.digest()).equals(file.sha256()))
                throw new IllegalStateException("SmartStrm 输出字幕内容与本批次不符");
            String stem = name.substring(0, name.lastIndexOf('.'));
            int separator = stem.lastIndexOf('.');
            if (separator < 0) return false;
            String language = stem.substring(separator + 1);
            if (!Set.of("zh-CN", "zh-TW", "und").contains(language)) return false;
            String video = stem.substring(0, separator) + ".strm";
            checks.add(new String[] { directory.resolve(video).toString(), subtitle.toString(), sourceDirectory + "/" + name, language });
        }
        var synchronizedVideos = new java.util.HashSet<String>();
        for (String[] check : checks) {
            String videoPath = check[0], language = check[3];
            Set<String> paths = Set.of(check[1], check[2]);
            if (metadataSync != null) metadataSync.verifyPriorAttempt(upload.getId(), videoPath);
            if (!emby.externalSubtitleReadable(videoPath, paths, language)) {
                if (metadataSync == null) return false;
                if (synchronizedVideos.add(videoPath)) metadataSync.synchronize(upload.getId(), videoPath);
                if (!emby.externalSubtitleReadable(videoPath, paths, language))
                    throw new IllegalStateException("单片媒体信息同步已受理，字幕可读性尚未确认；不重复同步");
            }
        }
        if (metadataSync != null)
            for (String videoPath : checks.stream().map(c -> c[0]).distinct().toList())
                metadataSync.confirmReadable(upload.getId(), videoPath);
        return true;
    }
}
