package com.medianexus.orchestrator.integration.clouddrive;

import com.medianexus.orchestrator.config.CloudDrive2Properties;
import java.nio.file.Path;
import java.util.List;
import org.springframework.stereotype.Component;

@Component
public class ForumMover {
    private final CloudDrive2FileOperations files;
    private final CloudDrive2Properties cloud;
    public ForumMover(CloudDrive2FileOperations files, CloudDrive2Properties cloud) {
        this.files=files;
        this.cloud=cloud;
    }

    /** Invalidate only the exact publication directory after PAT confirmed the move. */
    public void refreshDirectory(String directory) {
        Path root = Path.of("/Media/Adult/Other/色花堂");
        Path path = Path.of(directory);
        if (!path.normalize().equals(path) || !path.startsWith(root) || path.equals(root)
                || root.relativize(path).getNameCount() > 2) throw new IllegalArgumentException();
        java.time.LocalDate.parse(root.relativize(path).getName(0).toString());
        files.list(cloud.getCloudDrivePathPrefix() + path, true);
    }

    // Reconcile one mutation per pass. A destination is accepted only after PAT identity verification.
    public void advance(String source,String destination,long bytes) {
        Path from=Path.of(source), to=Path.of(destination);
        Path base=Path.of(cloud.getCloudDrivePathPrefix());
        Path root=Path.of("/Media/Adult/Other/色花堂");
        if (!from.normalize().equals(from) || !to.normalize().equals(to)
                || !from.startsWith("/MediaNexus-Forum95") || !to.startsWith(root)) throw new IllegalArgumentException();
        boolean refreshed = false;
        String parent=base+root.toString();
        for (Path segment:root.relativize(to.getParent())) {
            String name=segment.toString();
            var hit=listWithAncestorRepair(parent,false,base.toString()).stream().filter(e->e.name().equals(name)).findFirst();
            if (hit.isEmpty()) {
                refreshed = true;
                hit=listWithAncestorRepair(parent,true,base.toString()).stream().filter(e->e.name().equals(name)).findFirst();
            }
            if (hit.isEmpty()) { pace(refreshed); files.createFolder(parent,name); return; }
            if (!hit.get().directory()) throw new IllegalStateException();
            parent+="/"+name;
        }
        String name=to.getFileName().toString();
        if (listWithAncestorRepair(parent,false,base.toString()).stream().anyMatch(e->e.name().equalsIgnoreCase(name))) return;
        String dir=base+from.getParent().toString();
        String original=from.getFileName().toString();
        var listing=listWithAncestorRepair(dir,false,base.toString());
        if (listing.stream().noneMatch(e->e.name().equals(original) && e.size()==bytes && !e.directory())) {
            refreshed = true;
            listing=listWithAncestorRepair(dir,true,base.toString());
            if (listing.stream().noneMatch(e->e.name().equals(original) && e.size()==bytes && !e.directory())) return;
        }
        pace(refreshed);
        if (original.equals(name)) files.move(List.of(dir+"/"+name),parent);
        else {
            if (listing.stream().anyMatch(e->e.name().equalsIgnoreCase(name))) throw new IllegalStateException();
            files.rename(List.of(new CloudDrive2RenameOperation(dir+"/"+original,name)));
        }
    }

    /** Matches CloudDrive2Publication.refreshedList: repairs stale CD2 ancestor dir_cache from mount root down. */
    private List<CloudDrive2FileEntry> listWithAncestorRepair(String mapped, boolean force, String root) {
        try {
            return files.list(mapped, force);
        } catch (CloudDrive2ClientException stale) {
            if (!isStalePath(stale) || !mapped.startsWith(root + "/")) throw stale;
            String current = root;
            for (String part : mapped.substring(root.length() + 1).split("/")) {
                var children = files.list(current, true);
                boolean found = children.stream().anyMatch(e -> e.directory() && e.name().equals(part));
                if (!found) throw stale;
                current = current + "/" + part;
            }
            return files.list(mapped, true);
        }
    }

    private static boolean isStalePath(CloudDrive2ClientException failure) {
        var code = failure.getStatusCode();
        return code == io.grpc.Status.Code.INTERNAL
                || code == io.grpc.Status.Code.NOT_FOUND
                || code == io.grpc.Status.Code.UNKNOWN;
    }

    private static void pace(boolean refreshed) {
        if (!refreshed) return;
        try { Thread.sleep(500L); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
    }
}
