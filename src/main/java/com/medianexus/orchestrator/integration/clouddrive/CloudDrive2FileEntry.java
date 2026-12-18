package com.medianexus.orchestrator.integration.clouddrive;

record CloudDrive2FileEntry(String name, String fullPath, long size, boolean directory, String id, String hash, String stamp) {
    CloudDrive2FileEntry(String name, String fullPath, long size, boolean directory, String id) {
        this(name, fullPath, size, directory, id, null, id);
    }
    CloudDrive2FileEntry(String name, String fullPath, long size, boolean directory) {
        this(name, fullPath, size, directory, "");
    }
}
