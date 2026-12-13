package com.medianexus.orchestrator.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import org.springframework.stereotype.Component;

/** 入库只核对挂载属性，打开视频会触发云盘下载。 */
@Component
public class MountedVideoMetadata {
    static final class SizeMismatch extends IllegalStateException {
        SizeMismatch() { super("MEDIA_METADATA_NOT_READY"); }
    }

    public void requireRegularFile(String source, long expectedBytes) {
        if (source == null || expectedBytes <= 0) throw new IllegalStateException("MEDIA_READ_EVIDENCE_INVALID");
        Path path = Path.of(source);
        if (!path.isAbsolute() || !path.equals(path.normalize())) throw new IllegalStateException("MEDIA_READ_PATH_INVALID");
        try {
            var attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attributes.isRegularFile() && attributes.size() != expectedBytes) throw new SizeMismatch();
            if (!attributes.isRegularFile())
                throw new IllegalStateException("MEDIA_METADATA_NOT_READY");
        } catch (IOException unavailable) {
            throw new IllegalStateException("MEDIA_METADATA_NOT_READY", unavailable);
        }
    }
}
