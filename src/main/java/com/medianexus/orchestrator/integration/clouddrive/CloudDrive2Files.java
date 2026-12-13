package com.medianexus.orchestrator.integration.clouddrive;

import java.util.List;
import org.springframework.stereotype.Component;

/** String-level CD2 file ops. The gRPC records stay package-private. */
@Component
public class CloudDrive2Files {

    private final CloudDrive2FileOperations client;

    public static CloudDrive2Files staged(com.medianexus.orchestrator.integration.pikpak.PikPakPatClient pat) {
        return new CloudDrive2Files(new PikPakStagedFiles(pat));
    }

    private CloudDrive2Files(CloudDrive2FileOperations client) {
        this.client = client;
    }

    @org.springframework.beans.factory.annotation.Autowired

    public CloudDrive2Files(CloudDrive2GrpcClient client) {
        this.client = client;
    }

    public List<Listed> list(String path, boolean forceRefresh) {
        return client.list(path, forceRefresh).stream()
                .map(file -> new Listed(file.name(), file.fullPath(), file.size(), file.directory()))
                .toList();
    }

    public void rename(String path, String newName) {
        client.rename(List.of(new CloudDrive2RenameOperation(path, newName)));
    }

    public void move(String path, String targetDirectory) {
        client.move(List.of(path), targetDirectory);
    }

    public void delete(List<String> paths) {
        client.delete(paths);
    }

    public record Listed(String name, String fullPath, long size, boolean directory) {
    }
}
