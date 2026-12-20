package com.medianexus.orchestrator.service;

import com.medianexus.orchestrator.config.CloudDrive2Properties;
import com.medianexus.orchestrator.config.SmartStrmProperties;
import jakarta.annotation.PostConstruct;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** 隔离部署中只转换 Java 的验收读取。SmartSTRM、Emby 和 STRM 内容继续使用原路径。 */
@Component
@ConditionalOnProperty(name = "medianexus.adult.playback.enabled", havingValue = "true")
final class AdultPlaybackMount {
    private final Path media;
    private final Path mount;
    private final Path mountInfo;

    @Autowired
    AdultPlaybackMount(CloudDrive2Properties cloud, SmartStrmProperties smart) {
        this(Path.of(cloud.getMediaSourcePathPrefix(), "Media", "Adult"),
                Path.of("/run/medianexus/adult-read"), Path.of("/proc/self/mountinfo"));
        if (!smart.isEnabled() || !cloud.isOrganizationEnabled() || !cloud.isAdultOrganizationEnabled())
            throw new IllegalStateException("ADULT_PLAYBACK_REQUIRES_SMARTSTRM_AND_CD2");
    }

    AdultPlaybackMount(Path media, Path mount, Path mountInfo) {
        this.media = media;
        this.mount = mount;
        this.mountInfo = mountInfo;
    }

    @PostConstruct
    void requireReady() {
        try {
            int found = 0;
            for (String line : Files.readAllLines(mountInfo)) {
                String[] fields = line.split(" ");
                if (fields.length < 10) throw unavailable();
                Path point = Path.of(fields[4].replace("\\040", " "));
                if (!point.startsWith(mount)) continue;
                int separator = List.of(fields).indexOf("-");
                if (!point.equals(mount) || !fields[3].equals("/") || separator < 6 || separator + 3 >= fields.length
                        || !fields[separator + 1].equals("fuse.rclone") || !fields[separator + 2].equals("medianexus-adult-read")
                        || !List.of(fields[5].split(",")).contains("ro")) throw unavailable();
                found++;
            }
            if (found != 1 || !Files.isDirectory(mount, LinkOption.NOFOLLOW_LINKS)) throw unavailable();
        } catch (IOException failure) {
            throw unavailable();
        }
    }

    Path resolve(String source) {
        Path logical = Path.of(source);
        if (!logical.isAbsolute() || !logical.normalize().equals(logical) || !logical.startsWith(media))
            throw unavailable();
        Path mapped = mount.resolve(media.relativize(logical));
        try {
            if (!mapped.toRealPath().equals(mapped)) throw unavailable();
            return mapped;
        } catch (IOException failure) {
            throw unavailable();
        }
    }

    void requireDirectory(String source) {
        requireReady();
        if (!Files.isDirectory(resolve(source), LinkOption.NOFOLLOW_LINKS)) throw unavailable();
    }

    private static IllegalStateException unavailable() {
        return new IllegalStateException("DELIVERY_MOUNT_PENDING");
    }
}
