package com.medianexus.orchestrator.service;

import com.medianexus.orchestrator.integration.emby.EmbyClient;
import com.medianexus.orchestrator.integration.openlist.OpenListClient;
import com.medianexus.orchestrator.service.settings.targets.IngestTargetRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import org.springframework.stereotype.Service;

/** 替换前核对旧云端字幕；已有 Emby 外部轨道必须可读且内容相符。 */
@Service
public class SubtitleReplacementCheck {
    private final OpenListClient cloud;
    private final EmbyClient emby;
    private final IngestTargetRegistry targets;
    private final ObjectMapper json;

    public SubtitleReplacementCheck(OpenListClient cloud, EmbyClient emby, IngestTargetRegistry targets, ObjectMapper json) {
        this.cloud = cloud;
        this.emby = emby;
        this.targets = targets;
        this.json = json;
    }

    public String verify(String mediaType, String targetPath, String name, String expectedId, Path workDir) {
        var binding = targets.bindingForPath("MOVIE".equals(mediaType) ? "MOVIE" : "TV", targetPath)
                .orElseThrow(() -> new IllegalStateException("字幕替换目标缺少已登记播放路径，未写入"));
        Path old = null;
        try {
            String relative = targetPath.substring(binding.rootPath().length()).replaceFirst("^/", "");
            Path directory = Path.of(binding.strmRootPath()).resolve(relative).normalize();
            if (!directory.startsWith(Path.of(binding.strmRootPath()).normalize()))
                throw new IllegalStateException("字幕替换播放路径越界");
            String stem = name.substring(0, name.lastIndexOf('.'));
            int separator = stem.lastIndexOf('.');
            String language = stem.substring(separator + 1);
            String video = stem.substring(0, separator) + ".strm";
            String source = json.readTree(binding.asRequestBodyJson()).path("media_dir").asText("").replaceAll("/+$", "")
                    + targetPath.substring(binding.rootPath().length()) + "/" + name;
            old = Files.createTempFile(workDir, "prior-subtitle-", "." + name.substring(name.lastIndexOf('.') + 1));
            cloud.readSubtitle(cloud.joinPath(targetPath, name), expectedId, old);
            emby.verifyExistingSubtitleContent(directory.resolve(video).toString(), Set.of(directory.resolve(name).toString(), source), old, language);
            return com.medianexus.orchestrator.integration.emby.SubtitleContent.fromBytes(name,
                    com.medianexus.orchestrator.integration.emby.SubtitleContent.read(old)).rawSha256();
        } catch (IOException failure) {
            throw new IllegalStateException("旧字幕内容校验失败，未写入", failure);
        } finally {
            if (old != null) {
                try {
                    Files.deleteIfExists(old);
                    Files.deleteIfExists(old.resolveSibling(old.getFileName() + ".log"));
                    Files.deleteIfExists(old.resolveSibling(old.getFileName() + ".log.stderr"));
                } catch (IOException failure) { throw new IllegalStateException("旧字幕校验临时文件清理失败，未写入", failure); }
            }
        }
    }
}
