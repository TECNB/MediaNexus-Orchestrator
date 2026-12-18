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
        if (failRead) throw new CloudDrive2ClientException("unavailable", Status.Code.UNAVAILABLE, null);
        if (STAGE.equals(path)) onStageRead.run();
        assertThat(tree).containsEntry(path, -1L);
        return tree.entrySet().stream().filter(e -> parentPath(e.getKey()).equals(path))
                .map(e -> new CloudDrive2FileEntry(fileName(e.getKey()), e.getKey(), e.getValue(),
                        e.getValue() == -1L, (e.getKey().equals(swapped) ? "new:" : "id:") + e.getKey())).toList();
    }

    @Override public void move(List<String> sources, String directory) {
        moves.add(List.copyOf(sources));
        assertThat(directory).isEqualTo(TARGET);
        if (loseMove) throw new CloudDrive2ClientException("lost", Status.Code.INTERNAL, null);
        for (String source : sources.stream().limit(10).toList()) {
            String dest = join(directory, fileName(source));
            assertThat(tree).containsKey(source).doesNotContainKey(dest);
            tree.put(dest, tree.remove(source));
        }
        if (sources.size() > 10) throw new CloudDrive2ClientException("partial", Status.Code.INTERNAL, null);
    }

    @Override public void delete(List<String> paths) {
        assertThat(paths).containsExactly(STAGE);
        deletes++;
        if (loseDelete) throw new CloudDrive2ClientException("lost", Status.Code.DEADLINE_EXCEEDED, null);
        tree.keySet().removeIf(p -> p.equals(STAGE) || p.startsWith(STAGE + "/"));
    }

    @Override public void createFolder(String parent, String folder) { throw new AssertionError(); }
    @Override public void rename(List<CloudDrive2RenameOperation> operations) { throw new AssertionError(); }
    @Override public List<String> moveKeepingBoth(String source, String target) { throw new AssertionError(); }
}
