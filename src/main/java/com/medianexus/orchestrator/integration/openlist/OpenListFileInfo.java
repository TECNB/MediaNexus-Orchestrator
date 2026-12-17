package com.medianexus.orchestrator.integration.openlist;

public record OpenListFileInfo(
        String name,
        Long size,
        Boolean isDir,
        String path,
        String identity, Long duration, Integer width, Integer height, String hash
) {
    public OpenListFileInfo(String name, Long size, Boolean isDir, String path, String identity) {
        this(name, size, isDir, path, identity, null, null, null, null);
    }
    public OpenListFileInfo(String name, Long size, Boolean isDir, String path) {
        this(name, size, isDir, path, null);
    }
}
