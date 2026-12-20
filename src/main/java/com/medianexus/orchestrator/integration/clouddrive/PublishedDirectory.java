package com.medianexus.orchestrator.integration.clouddrive;

import com.medianexus.orchestrator.service.settings.targets.IngestTargetRegistry.OrganizationPaths;
import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;

/** Only name/size observations. CD2 remains the authority for identities and writes. */
final class PublishedDirectory {
    private static final Map<String,String> ROOTS = Map.of(
            "/srv/media/CloudNAS/PikPak-Media-B-Play", "TV",
            "/srv/media/CloudNAS/PikPak", "Adult");
    private final Path info;
    private final Path mount;
    private final String cloud;
    private final String device;

    static PublishedDirectory forAccount(OrganizationPaths paths) {
        String scope = ROOTS.get(paths.media());
        if (scope == null) return null;
        return new PublishedDirectory(Path.of("/proc/self/mountinfo"), Path.of(paths.media(),"Media",scope),
                paths.root()+"/Media/"+scope, "medianexus-read-"+scope);
    }

    PublishedDirectory(Path info, Path mount, String cloud, String device) {
        this.info = info;
        this.mount = mount;
        this.cloud = cloud;
        this.device = device;
    }

    List<CloudDrive2FileEntry> list(String path) {
        if (!path.equals(cloud) && !path.startsWith(cloud+"/")) return null;
        try {
            if (!attached()) return null;
            Path dir = mount;
            if (!path.equals(cloud)) {
                for (String part : path.substring(cloud.length()+1).split("/",-1)) {
                    if (part.isBlank() || part.equals(".") || part.equals("..") || part.contains("\\"))
                        throw new IOException("invalid path");
                    dir = dir.resolve(part);
                    if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) throw new IOException("directory unavailable");
                }
            }
            List<CloudDrive2FileEntry> result = new ArrayList<>();
            try (var items = Files.newDirectoryStream(dir)) {
                for (Path file : items) {
                    var attrs = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    if (!attrs.isDirectory() && !attrs.isRegularFile()) throw new IOException("unexpected file");
                    String name = file.getFileName().toString();
                    result.add(new CloudDrive2FileEntry(name, path+"/"+name, attrs.size(), attrs.isDirectory()));
                }
            }
            if (!attached()) throw new IOException("mount changed");
            return result;
        } catch (IOException | DirectoryIteratorException e) {
            throw new CloudDrive2ClientException("rclone 正式目录未确认", io.grpc.Status.Code.UNAVAILABLE, e);
        }
    }

    private boolean attached() throws IOException {
        boolean found = false;
        for (String line : Files.readAllLines(info)) {
            String[] f = line.split(" ");
            if (f.length < 10 || !Path.of(f[4]).startsWith(mount)) continue;
            int separator = List.of(f).indexOf("-");
            if (found || !mount.toString().equals(f[4]) || !"/".equals(f[3]) || separator < 6
                    || separator+3 >= f.length || !"fuse.rclone".equals(f[separator+1])
                    || !device.equals(f[separator+2]) || !List.of(f[5].split(",")).contains("ro"))
                throw new IOException("unexpected mount");
            found = true;
        }
        return found;
    }
}
