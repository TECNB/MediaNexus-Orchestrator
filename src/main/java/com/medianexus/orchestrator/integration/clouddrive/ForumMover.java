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
            var hit=files.list(parent,false).stream().filter(e->e.name().equals(name)).findFirst();
            if (hit.isEmpty()) {
                refreshed = true;
                hit=files.list(parent,true).stream().filter(e->e.name().equals(name)).findFirst();
            }
            if (hit.isEmpty()) { pace(refreshed); files.createFolder(parent,name); return; }
            if (!hit.get().directory()) throw new IllegalStateException();
            parent+="/"+name;
        }
        String name=to.getFileName().toString();
        if (files.list(parent,false).stream().anyMatch(e->e.name().equalsIgnoreCase(name))) return;
        String dir=base+from.getParent().toString();
        String original=from.getFileName().toString();
        var listing=files.list(dir,false);
        if (listing.stream().noneMatch(e->e.name().equals(original) && e.size()==bytes && !e.directory())) {
            refreshed = true;
            listing=files.list(dir,true);
            if (listing.stream().noneMatch(e->e.name().equals(original) && e.size()==bytes && !e.directory())) return;
        }
        pace(refreshed);
        if (original.equals(name)) files.move(List.of(dir+"/"+name),parent);
        else {
            if (listing.stream().anyMatch(e->e.name().equalsIgnoreCase(name))) throw new IllegalStateException();
            files.rename(List.of(new CloudDrive2RenameOperation(dir+"/"+original,name)));
        }
    }

    private static void pace(boolean refreshed) {
        if (!refreshed) return;
        try { Thread.sleep(500L); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
    }
}
