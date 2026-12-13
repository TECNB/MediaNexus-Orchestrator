package com.medianexus.orchestrator.integration.clouddrive;

import static com.medianexus.orchestrator.integration.clouddrive.CloudDrive2Publication.blocked;
import static com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.*;

import com.medianexus.orchestrator.integration.pikpak.PikPakPatClient;
import java.util.List;

/** PAT 操作始终使用账号绑定的入库路径。播放挂载和 DAV 别名都不能作为写入依据。 */
final class PikPakStagedFiles implements CloudDrive2FileOperations {
    static final String PROVIDER = "PIKPAK_STAGED";
    private final PikPakPatClient pat;

    PikPakStagedFiles(PikPakPatClient pat) { this.pat = pat; }

    String root(String path) { return pat.accountRoot(path); }

    @Override public void requireWritersQuiet() {
        // PAT 没有 CD2 全局写队列。仅检查本次操作涉及的对象，避免阻塞同盘其他下载。
    }

    @Override public List<CloudDrive2FileEntry> list(String path, boolean refresh) {
        try (var round = pat.readRound()) {
            return pat.children(path).stream().map(entry -> new CloudDrive2FileEntry(
                    entry.name(), join(path, entry.name()), entry.completed() ? entry.bytes() : -1,
                    entry.directory(), entry.id())).toList();
        }
    }

    @Override public void createFolder(String parent, String name) {
        pat.ensureDirectoryReady(join(parent, name), parent);
    }

    private PikPakPatClient.FileEntry source(String path) {
        var file = pat.fileAtPath(path);
        if (file == null || !file.completed()) throw blocked("PAT 源对象不存在或未完成");
        if (file.directory()) pat.requireWritersQuiet(path);
        return file;
    }

    private void requireVacant(String path, String id) {
        var existing = pat.fileAtPath(path);
        if (existing != null && !existing.id().equals(id)) throw blocked("PAT 目标已被占用");
    }

    @Override public void rename(List<CloudDrive2RenameOperation> operations) {
        for (var operation : operations) {
            String path = operation.sourcePath();
            try (var round = pat.readRound()) {
                var file = source(path);
                requireVacant(join(parentPath(path), operation.targetName()), file.id());
                pat.rename(path, file.id(), operation.targetName());
            }
        }
    }

    @Override public void move(List<String> sources, String target) {
        for (String path : sources) {
            if (!pat.sameAccount(path, target)) throw blocked("PAT 禁止跨盘移动");
            try (var round = pat.readRound()) {
                var file = source(path);
                String parent = pat.directoryId(target);
                if (parent == null || parent.isBlank()) throw blocked("PAT 移动目标目录不存在或为盘根");
                requireVacant(join(target, fileName(path)), file.id());
                pat.move(path, file.id(), parent);
            }
        }
    }

    @Override public List<String> moveKeepingBoth(String source, String target) {
        throw blocked("暂存发布禁止自动生成副本");
    }

    @Override public void delete(List<String> paths) {
        for (String path : paths) {
            CloudDrive2Publication.requirePath(path);
            String root = root(path);
            if (!path.startsWith(root + "/MediaNexus-Ingest/") && !path.startsWith(root + "/MediaNexus-Backup/"))
                throw blocked("禁止清理暂存和备份区以外的对象");
            pat.trashById(path, source(path).id());
        }
    }
}
