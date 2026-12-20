package com.medianexus.orchestrator.service;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.*;

class AdultPlaybackMountTest {
    @TempDir Path temp;

    @Test void preservesLogicalPathsAcrossAllAdultLibrariesAndRejectsMountLoss() throws Exception {
        Path source = Path.of("/srv/media/CloudNAS/PikPak/Media/Adult");
        Path read = Files.createDirectory(temp.resolve("read")).toRealPath();
        Path info = temp.resolve("mountinfo");
        var mount = new AdultPlaybackMount(source, read, info);
        String valid = "22 21 0:99 / " + read + " ro,nosuid - fuse.rclone medianexus-adult-read ro\n";
        Files.writeString(info, valid);
        for (String category : java.util.List.of("JAV", "Other/电报", "Other/色花堂", "Other/12.20")) {
            Path dir = Files.createDirectories(read.resolve(category));
            mount.requireDirectory(source.resolve(category).toString());
            assertThat(mount.resolve(source.resolve(category).toString())).isEqualTo(dir);
        }
        Files.createSymbolicLink(read.resolve("escape"), temp);
        for (String path : java.util.List.of(source + "/escape", source + "/../Movies", source + "2", source + "/missing"))
            assertThatThrownBy(() -> mount.resolve(path)).hasMessage("DELIVERY_MOUNT_PENDING");
        for (String invalid : java.util.List.of("", valid.replace(" ro,", " rw,"), valid.replace("fuse.rclone", "ext4"),
                valid.replace("medianexus-adult-read", "other"), valid + valid, valid + valid.replace(read.toString(), read + "/JAV"))) {
            Files.writeString(info, invalid);
            assertThatThrownBy(mount::requireReady).hasMessage("DELIVERY_MOUNT_PENDING");
        }
    }
}
