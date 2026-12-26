package com.medianexus.orchestrator.integration.clouddrive;

import com.medianexus.orchestrator.config.CloudDrive2Properties;
import com.medianexus.orchestrator.integration.openlist.OpenListClient.OfflineDirectory;
import com.medianexus.orchestrator.integration.openlist.OpenListFileInfo;
import com.medianexus.orchestrator.integration.pikpak.PikPakPatClient;
import com.medianexus.orchestrator.integration.pikpak.PikPakPatClient.FileEntry;
import com.medianexus.orchestrator.service.settings.targets.IngestTargetRegistry;
import java.nio.file.Path;
import java.util.*;
import org.springframework.stereotype.Component;

/** 影视整理只读 CD2 清单。FileEntry 沿用删除日志的序列化格式。 */
@Component
public class MediaInventory {
    private final CloudDrive2FileOperations files;
    private final CloudDrive2Properties properties;
    private final IngestTargetRegistry targets;
    private final PikPakPatClient routes;

    MediaInventory(CloudDrive2FileOperations files, CloudDrive2Properties properties,
                   IngestTargetRegistry targets, PikPakPatClient routes) {
        this.files = files;
        this.properties = properties;
        this.targets = targets;
        this.routes = routes;
    }

    public OfflineDirectory offlineDirectory(String path) {
        if (routes.usesAdultAccount(path) || !routes.matches(path)) throw new IllegalStateException("影视盘路径未登记");
        return routes.offlineDirectory(path);
    }

    private String mapped(String path) {
        if (routes.usesAdultAccount(path) || !routes.matches(path) || !Path.of(path).normalize().toString().equals(path))
            throw new IllegalStateException("影视目录归属不明");
        return targets.organizationPaths(path, properties).fromIngest(path);
    }

    private List<CloudDrive2FileEntry> read(String parent, boolean refresh) {
        var names = new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
        var entries = files.list(parent, refresh);
        for (var file : entries) {
            String name = file.name();
            if (name.isBlank() || name.contains("/") || name.contains("\\") || name.equals(".") || name.equals("..")
                    || !names.add(name) || !file.fullPath().equals(parent + "/" + name) || !file.directory() && file.size() < 0)
                throw new IllegalStateException("CD2 目录清单不完整或路径冲突");
        }
        return entries;
    }

    /** 强刷本级仍报旧路径时，只沿已登记挂载根修复祖先视图，不创建目录也不吞真实缺失。 */
    private List<CloudDrive2FileEntry> refreshedRead(String ingestPath, String mapped) {
        try {
            return read(mapped, true);
        } catch (CloudDrive2ClientException stale) {
            String root = targets.organizationPaths(ingestPath, properties).root();
            if (stale.getStatusCode() != io.grpc.Status.Code.NOT_FOUND || !mapped.startsWith(root + "/")) {
                throw stale;
            }
            String parent = root;
            for (String segment : mapped.substring(root.length() + 1).split("/")) {
                String expected = parent + "/" + segment;
                boolean found = read(parent, true).stream()
                        .anyMatch(entry -> entry.directory() && expected.equals(entry.fullPath()));
                if (!found) {
                    throw stale;
                }
                parent = expected;
            }
            return read(mapped, true);
        }
    }

    public List<OpenListFileInfo> list(String path, boolean refresh) {
        String mapped = mapped(path);
        var entries = refresh ? refreshedRead(path, mapped) : read(mapped, false);
        return entries.stream().map(f -> new OpenListFileInfo(f.name(), f.size(), f.directory(),
                path, f.stamp(), null, null, null, f.hash())).sorted(Comparator.comparingLong(OpenListFileInfo::size).reversed()).toList();
    }

    public String directoryId(String path) {
        String folder = mapped(path);
        var parent = Path.of(folder).getParent();
        if (parent == null) throw new IllegalStateException("禁止操作挂载根");
        List<CloudDrive2FileEntry> siblings;
        try {
            siblings = read(parent.toString(), true);
        } catch (CloudDrive2ClientException missing) {
            // 新剧的上级目录也可能尚未创建。只有成功列举祖先才能确认缺失。
            if (missing.getStatusCode() != io.grpc.Status.Code.NOT_FOUND) throw missing;
            String ancestor = Path.of(path).getParent().toString();
            if (!ancestor.equals(targets.organizationPaths(path, properties).ingest()) && directoryId(ancestor) == null)
                return null;
            throw missing;
        }
        for (var file : siblings) if (folder.equalsIgnoreCase(file.fullPath())) {
            if (!file.directory() || !folder.equals(file.fullPath()) || file.stamp().isBlank())
                throw new IllegalStateException("CD2 目录身份冲突");
            return file.stamp();
        }
        return null;
    }

    public List<FileEntry> children(String path) {
        String id = directoryId(path);
        if (id == null) throw new IllegalStateException("CD2 目录暂不可见");
        return list(path, true).stream().map(f -> new FileEntry(f.identity(), f.name(), id, f.size(), f.isDir(), f.hash())).toList();
    }

    public record NativeListing(String directoryId, List<FileEntry> entries) {}

    /** 每次从原账号根逐级核实，读轮缓存不跨两次回查。 */
    public NativeListing nativeListing(String path) {
        mapped(path);
        try (var round = routes.readRound()) {
            String id = routes.directoryId(path);
            if (id == null || id.isBlank()) throw new IllegalStateException("原账号无法核实目录");
            return new NativeListing(id, List.copyOf(routes.children(path)));
        }
    }

    public void delete(List<String> paths) {
        files.delete(paths.stream().map(this::mapped).toList());
    }
}
