package com.medianexus.orchestrator.integration.clouddrive;

import java.nio.file.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.*;

class PublishedDirectoryTest {
    @Test void routesOnlyVerifiedPublishedTree(@TempDir Path tmp) throws Exception {
        var mount = Files.createDirectory(tmp.resolve("tv"));
        var info = Files.createFile(tmp.resolve("info"));
        var view = new PublishedDirectory(info,mount,"/cloud/Media/TV","tv");
        assertThat(view.list("/cloud/Media/TV")).isNull();
        String entry = "1 2 0:7 / " + mount + " ro - fuse.rclone tv ro";
        Files.writeString(info,entry);
        Files.writeString(mount.resolve("a"),"123");
        assertThat(view.list("/cloud/Media/TV")).containsExactly(
                new CloudDrive2FileEntry("a","/cloud/Media/TV/a",3,false));
        assertThat(view.list("/cloud/Media/TV2")).isNull();
        assertThat(view.list("/cloud/MediaNexus-Ingest")).isNull();
        assertThatThrownBy(() -> view.list("/cloud/Media/TV/..")).isInstanceOf(CloudDrive2ClientException.class);
        Files.writeString(info,entry.replace(" ro ", " rw "));
        assertThatThrownBy(() -> view.list("/cloud/Media/TV")).isInstanceOf(CloudDrive2ClientException.class);
    }
}
