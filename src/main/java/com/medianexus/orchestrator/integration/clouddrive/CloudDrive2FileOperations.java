package com.medianexus.orchestrator.integration.clouddrive;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.*;
import java.util.List;

interface CloudDrive2FileOperations {

    List<CloudDrive2FileEntry> list(String path, boolean forceRefresh);

    void createFolder(String parentPath, String folderName);

    void rename(List<CloudDrive2RenameOperation> operations);

    default void renameStaged(List<CloudDrive2RenameOperation> operations) {
        rename(operations);
    }

    void move(List<String> sourcePaths, String targetDirectory);

    default void moveStagedBatch(List<String> sources, String destination) {
        move(sources, destination);
    }

    List<String> moveKeepingBoth(String sourcePath, String targetDirectory);

    void delete(List<String> paths);

    default void removeEmptyDirectory(Path mount, Path relative) {
        if (!mount.isAbsolute() || relative.isAbsolute() || relative.getNameCount() < 2
                || !relative.normalize().equals(relative) || relative.startsWith(".."))
            throw new IllegalArgumentException("清理路径超出暂存范围");
        try (var root = Files.newDirectoryStream(mount)) {
            if (!(root instanceof SecureDirectoryStream<Path> secure))
                throw new IllegalStateException("挂载不支持安全删除空目录");
            removeEmpty(secure, relative);
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private static void removeEmpty(SecureDirectoryStream<Path> parent, Path path) throws IOException {
        if (path.getNameCount() == 1) {
            parent.deleteDirectory(path);
            return;
        }
        try (var child = parent.newDirectoryStream(path.getName(0), LinkOption.NOFOLLOW_LINKS)) {
            removeEmpty(child, path.subpath(1, path.getNameCount()));
        }
    }
}
