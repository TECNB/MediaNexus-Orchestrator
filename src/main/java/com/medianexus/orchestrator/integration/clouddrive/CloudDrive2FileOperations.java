package com.medianexus.orchestrator.integration.clouddrive;

import java.util.List;

interface CloudDrive2FileOperations {

    void requireWritersQuiet();

    List<CloudDrive2FileEntry> list(String path, boolean forceRefresh);

    void createFolder(String parentPath, String folderName);

    void rename(List<CloudDrive2RenameOperation> operations);

    default void renameStaged(List<CloudDrive2RenameOperation> operations) {
        rename(operations);
    }

    void move(List<String> sourcePaths, String targetDirectory);

    List<String> moveKeepingBoth(String sourcePath, String targetDirectory);

    void delete(List<String> paths);
}
