package com.medianexus.orchestrator.service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MountedVideoMetadataTest {
    @TempDir Path root;

    @Test void acceptsMatchingMetadataWithoutVideoReadPermission() throws Exception {
        var videos = new MountedVideoMetadata();
        Path file = Files.write(root.resolve("sample ' name.mkv"), new byte[4]);
        Files.setPosixFilePermissions(file, Set.of());
        videos.requireRegularFile(file.toString(), 4);
        assertThatThrownBy(() -> videos.requireRegularFile(file.toString(), 5))
                .isInstanceOf(MountedVideoMetadata.SizeMismatch.class).hasMessage("MEDIA_METADATA_NOT_READY");
    }

    @Test void rejectsMissingFilesLinksDirectoriesAndInvalidEvidence() throws Exception {
        var videos = new MountedVideoMetadata();
        Path file = Files.write(root.resolve("source.mkv"), new byte[4]);
        Path link = Files.createSymbolicLink(root.resolve("alias.mkv"), file);
        assertThatThrownBy(() -> videos.requireRegularFile(link.toString(), 4)).hasMessage("MEDIA_METADATA_NOT_READY");
        assertThatThrownBy(() -> videos.requireRegularFile(root.toString(), Files.size(root))).hasMessage("MEDIA_METADATA_NOT_READY");
        assertThatThrownBy(() -> videos.requireRegularFile(root.resolve("absent.mkv").toString(), 4)).hasMessage("MEDIA_METADATA_NOT_READY");
        assertThatThrownBy(() -> videos.requireRegularFile(file.toString(), 0)).hasMessage("MEDIA_READ_EVIDENCE_INVALID");
        assertThatThrownBy(() -> videos.requireRegularFile("source.mkv", 4)).hasMessage("MEDIA_READ_PATH_INVALID");
    }
}
