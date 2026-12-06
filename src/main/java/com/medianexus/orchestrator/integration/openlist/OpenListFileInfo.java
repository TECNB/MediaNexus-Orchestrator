package com.medianexus.orchestrator.integration.openlist;

public record OpenListFileInfo(
        String name,
        Long size,
        Boolean isDir,
        String path,
        String identity
) {
    public OpenListFileInfo(String name, Long size, Boolean isDir, String path) {
        this(name, size, isDir, path, null);
    }
}
