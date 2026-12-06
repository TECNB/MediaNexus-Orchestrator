package com.medianexus.orchestrator.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.integration.emby.EmbyClient;
import com.medianexus.orchestrator.integration.emby.SubtitleContent;
import com.medianexus.orchestrator.mapper.SubtitleUploadMapper;
import com.medianexus.orchestrator.mapper.SubtitleUploadLogMapper;
import com.medianexus.orchestrator.model.SubtitleUpload;
import com.medianexus.orchestrator.model.SubtitleUploadLog;
import com.medianexus.orchestrator.service.settings.targets.IngestTargetRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Service;

/** Verify every output, synchronize each replacement video once, then confirm this batch's content. */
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
            String reason = "Emby 尚未返回本批次路径与语言匹配的新字幕正文及时间轴";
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
                entry.setMessage(complete ? "本批次字幕已落位，Emby 已识别且返回本次字幕内容"
                        : "Emby 字幕待确认：" + reason + "；每分钟只读检查，不重复上传或刷新");
                entry.setCreatedAt(now); logs.insert(entry);
            }
        }
    }

    static boolean due(SubtitleUpload upload, LocalDateTime now) {
        return !"emby_pending".equals(upload.getStage()) || !upload.getUpdatedAt().plusSeconds(60).isAfter(now);
    }

    private record SubtitleCheck(String videoPath, Set<String> paths, String language, SubtitleContent expected, boolean replaced) {}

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
        var checks = new java.util.ArrayList<SubtitleCheck>();
        for (var file : files) {
            String name = file.finalName();
            if (name == null || name.isBlank() || Path.of(name).isAbsolute() || name.contains("\\")
                    || !name.equals(Path.of(name).getFileName().toString()) || name.lastIndexOf('.') <= 0) return false;
            Path subtitle = directory.resolve(name);
            if (!Files.isRegularFile(subtitle, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                throw new IllegalStateException("SmartStrm 字幕尚未复制到输出目录");
            if (!subtitle.toRealPath().startsWith(realRoot) || file.size() == null
                    || Files.size(subtitle) != file.size() || file.size() > 64L * 1024 * 1024)
                throw new IllegalStateException("SmartStrm 输出字幕大小或路径与本批次不符");
            byte[] content = SubtitleContent.read(subtitle);
            if (content.length != file.size()) throw new IllegalStateException("SmartStrm 输出字幕大小与本批次不符");
            var expected = SubtitleContent.fromBytes(name, content);
            if (!expected.rawSha256().equals(file.sha256()))
                throw new IllegalStateException("SmartStrm 输出字幕内容与本批次不符");
            String stem = name.substring(0, name.lastIndexOf('.'));
            int separator = stem.lastIndexOf('.');
            if (separator < 0) return false;
            String language = stem.substring(separator + 1);
            if (!Set.of("zh-CN", "zh-TW", "und").contains(language)) return false;
            String video = stem.substring(0, separator) + ".strm";
            checks.add(new SubtitleCheck(directory.resolve(video).toString(), Set.of(subtitle.toString(), sourceDirectory + "/" + name),
                    language, expected, file.replaced() == null ? Boolean.TRUE.equals(upload.getOverwriteEnabled()) : file.replaced()));
        }
        var retiredPaths = retireCrossFormatOutputs(files, directory, realRoot, sourceDirectory);
        for (String videoPath : checks.stream().map(SubtitleCheck::videoPath).distinct().toList()) {
            boolean attempted = metadataSync != null && metadataSync.verifyPriorAttempt(upload.getId(), videoPath);
            var videoChecks = checks.stream().filter(c -> c.videoPath().equals(videoPath)).toList();
            if (videoChecks.stream().anyMatch(SubtitleCheck::replaced) && !attempted) {
                if (metadataSync == null) throw new IllegalStateException("替换字幕须完成受保护单片同步；同步能力尚未就绪");
                metadataSync.synchronize(upload.getId(), videoPath);
                attempted = true;
            }
            for (var check : videoChecks) {
                if (emby.externalSubtitleContentMatches(videoPath, check.paths(), check.language(), check.expected())) continue;
                if (!attempted && metadataSync != null) {
                    metadataSync.synchronize(upload.getId(), videoPath);
                    attempted = true;
                    if (emby.externalSubtitleContentMatches(videoPath, check.paths(), check.language(), check.expected())) continue;
                }
                if (metadataSync == null) return false;
                throw new IllegalStateException("Emby 尚未返回本次字幕正文或时间轴，可能仍为同路径旧内容或格式转换待确认；仅核验，不重复同步");
            }
            for (var check : videoChecks) {
                Set<String> retired = retiredPaths.get(check.paths().stream().filter(p -> p.startsWith(directory.toString() + "/")).findFirst().orElseThrow());
                if (retired != null && !emby.externalSubtitleAbsent(videoPath, retired))
                    throw new IllegalStateException("Emby 仍保留被替换的旧格式字幕轨道，仅核验，不重复同步");
            }
        }
        if (metadataSync != null)
            for (String videoPath : checks.stream().map(SubtitleCheck::videoPath).distinct().toList())
                metadataSync.confirmReadable(upload.getId(), videoPath);
        return true;
    }

    private java.util.Map<String, Set<String>> retireCrossFormatOutputs(List<SubtitleUploadService.ManifestFile> files,
            Path directory, Path realRoot, String sourceDirectory) throws Exception {
        var retired = new java.util.LinkedHashMap<String, Set<String>>();
        var outputs = new java.util.ArrayList<Path>();
        for (var file : files) {
            String oldName = file.replacedName();
            if (oldName == null || oldName.equals(file.finalName())) continue;
            if (!Boolean.TRUE.equals(file.replaced()) || metadataSync == null || file.replacedSha256() == null
                    || !file.replacedSha256().matches("[0-9a-f]{64}") || oldName.contains("\\") || oldName.contains("/")
                    || oldName.chars().anyMatch(Character::isISOControl) || oldName.lastIndexOf('.') <= 0
                    || !Set.of("srt", "ass", "ssa", "vtt", "sup").contains(oldName.substring(oldName.lastIndexOf('.') + 1).toLowerCase(java.util.Locale.ROOT))
                    || !oldName.substring(0, oldName.lastIndexOf('.')).equalsIgnoreCase(file.finalName().substring(0, file.finalName().lastIndexOf('.')))
                    || files.stream().anyMatch(other -> other.finalName().equalsIgnoreCase(oldName)))
                throw new IllegalStateException("旧字幕替换清单无效，保留输出待确认");
            Path old = directory.resolve(oldName);
            if (Files.exists(old, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                if (!old.toRealPath().startsWith(realRoot) || !SubtitleContent.fromBytes(oldName, SubtitleContent.read(old)).rawSha256().equals(file.replacedSha256()))
                    throw new IllegalStateException("旧格式输出内容已变化，未清理");
                outputs.add(old);
            }
            retired.put(directory.resolve(file.finalName()).toString(), Set.of(old.toString(), sourceDirectory + "/" + oldName));
        }
        for (Path output : outputs) Files.deleteIfExists(output);
        return retired;
    }
}
