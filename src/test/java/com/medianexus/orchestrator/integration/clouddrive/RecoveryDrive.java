package com.medianexus.orchestrator.integration.clouddrive;

import static com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.*;
import static org.assertj.core.api.Assertions.assertThat;

import com.medianexus.orchestrator.config.CloudDrive2Properties;
import com.medianexus.orchestrator.integration.openlist.OpenListClient;
import com.medianexus.orchestrator.support.IngestTargetFixtures;
import io.grpc.Status;
import java.time.Duration;
import java.util.*;
import org.springframework.test.util.ReflectionTestUtils;

/** 仅模拟 CD2 元数据与 RPC，计划执行、清单校验和断点均走生产代码。 */
public final class RecoveryDrive implements CloudDrive2FileOperations {
    public static final String STAGE = "/Cloud/MediaNexus-Ingest/task";
    public static final String TARGET = "/Cloud/TV/Show/Season 1";
    public final Map<String, Long> tree = new LinkedHashMap<>();
    public final List<List<String>> moves = new ArrayList<>();
    public int deletes;
    public boolean loseDelete;
    public boolean loseMove;
    public boolean loseReceipt;
    public boolean partial;
    public int zeroProgressInternalCount;
    public boolean disconnect;
    public boolean staleFormal;
    public String sourceHash;
    public String targetHash;
    public final List<String> postMoveReads = new ArrayList<>();
    public boolean delayedMove;
    public boolean lateFile;
    public boolean failRead;
    public String swapped;
    public Runnable onStageRead = () -> {};

    public RecoveryDrive() {
        for (String path : List.of("/Cloud", parentPath(STAGE), STAGE, STAGE + "/Pack", "/Cloud/TV", parentPath(TARGET), TARGET))
            tree.put(path, -1L);
    }

    public CloudDrive2LibraryOrganizer organizer(OpenListClient client) {
        var config = new CloudDrive2Properties();
        config.setCloudDrivePathPrefix("/Cloud");
        config.setVisibilityPollInterval(Duration.ofMillis(1));
        var organizer = new CloudDrive2LibraryOrganizer(this, config, IngestTargetFixtures.legacy());
        ReflectionTestUtils.setField(organizer, "openList", client);
        return organizer;
    }

    @Override public List<CloudDrive2FileEntry> list(String path, boolean force) {
        if (!moves.isEmpty()) postMoveReads.add((force ? "F " : "N ") + path);
        if (force && staleFormal && path.equals(TARGET) && !moves.isEmpty()) return List.of();
        if (failRead) throw new CloudDrive2ClientException("unavailable", Status.Code.UNAVAILABLE, null);
        if (STAGE.equals(path)) onStageRead.run();
        assertThat(tree).containsEntry(path, -1L);
        return tree.entrySet().stream().filter(e -> parentPath(e.getKey()).equals(path))
                .map(e -> new CloudDrive2FileEntry(fileName(e.getKey()), e.getKey(), e.getValue(),
                        e.getValue() == -1L, "id:" + e.getKey(), path.equals(TARGET) ? targetHash : sourceHash,
                        (e.getKey().equals(swapped) ? "new:" : "id:") + e.getKey())).toList();
    }

    @Override public void move(List<String> sources, String directory) {
        moves.add(List.copyOf(sources));
        assertThat(directory).isEqualTo(TARGET);
        if (delayedMove) return;
        if (loseMove) throw new CloudDrive2ClientException("lost", Status.Code.INTERNAL, null);
        assertThat(sources).hasSizeLessThanOrEqualTo(10);
        if (moves.size() <= zeroProgressInternalCount) {
            var failure = CloudDrive2MoveFailure.recordFailure(Status.INTERNAL.asRuntimeException(), "", sources.size(), System.nanoTime());
            if (!disconnect) failure.serverResponded();
            throw failure;
        }
        boolean firstPartial = partial && moves.size() == 1;
        for (String source : sources.stream().limit(firstPartial ? 6 : 10).toList()) {
            String dest = join(directory, fileName(source));
            assertThat(tree).containsKey(source).doesNotContainKey(dest);
            tree.put(dest, tree.remove(source));
        }
        if (firstPartial) {
            var failure = CloudDrive2MoveFailure.recordFailure(Status.INTERNAL.asRuntimeException(), "", sources.size(), System.nanoTime());
            if (!disconnect) failure.serverResponded();
            throw failure;
        }
        if (loseReceipt) throw new CloudDrive2ClientException("partial", Status.Code.INTERNAL, null);
    }

    @Override public void delete(List<String> paths) { throw new AssertionError("禁止递归删除"); }

    @Override public void removeEmptyDirectory(java.nio.file.Path mount, java.nio.file.Path relative) {
        String path = "/Cloud/" + relative;
        if (lateFile) tree.put(STAGE + "/Pack/late.mkv", 1L);
        if (tree.keySet().stream().anyMatch(p -> p.startsWith(path + "/")))
            throw new IllegalStateException("nonempty");
        if (path.equals(STAGE)) {
            deletes++;
            if (loseDelete) throw new CloudDrive2ClientException("lost", Status.Code.DEADLINE_EXCEEDED, null);
        }
        assertThat(tree.remove(path)).isEqualTo(-1L);
    }

    @Override public void createFolder(String parent, String folder) { throw new AssertionError(); }
    @Override public void rename(List<CloudDrive2RenameOperation> operations) { throw new AssertionError(); }
    @Override public List<String> moveKeepingBoth(String source, String target) { throw new AssertionError(); }
}
