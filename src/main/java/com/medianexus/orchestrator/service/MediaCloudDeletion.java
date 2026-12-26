package com.medianexus.orchestrator.service;

import com.medianexus.orchestrator.integration.clouddrive.MediaInventory;
import com.medianexus.orchestrator.integration.clouddrive.CloudDrive2ClientException;
import com.medianexus.orchestrator.integration.pikpak.PikPakPatClient.FileEntry;
import com.medianexus.orchestrator.service.settings.targets.IngestTargetRegistry;
import com.medianexus.orchestrator.service.settings.targets.IngestTargetRegistry.MediaFile;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.springframework.stereotype.Service;

/** 与季度库存读取相同的原生目录。仅回收已核实的正片或独占电影目录，不按同名路径重试。 */
@Service
class MediaCloudDeletion {
    record Target(MediaFile file, String account, String rootId, String movieFolderId, FileEntry entry) {}
    record Manifest(List<Target> targets, boolean sent, List<FileEntry> retained) {
        Manifest(List<Target> targets, boolean sent) { this(targets, sent, null); }
    }

    private final IngestTargetRegistry registry;
    private final MediaInventory cloud;
    private final OfflineIngestScheduler scheduler;
    private final AnimeEpisodeRenameService names;

    MediaCloudDeletion(IngestTargetRegistry registry, MediaInventory cloud,
                       OfflineIngestScheduler scheduler, AnimeEpisodeRenameService names) {
        this.registry = registry;
        this.cloud = cloud;
        this.scheduler = scheduler;
        this.names = names;
    }

    List<MediaFile> resolve(AdminMediaLibraryScope scope, List<String> sources, List<String> links) {
        return resolve(scope, sources, links, null);
    }

    List<MediaFile> resolve(AdminMediaLibraryScope scope, List<String> sources, List<String> links,
                            java.util.function.Function<String, String> seasonPointer) {
        String category = switch (scope) {
            case TV, VARIETY -> "TV";
            case ANIME -> "ANIME";
            case MOVIES -> "MOVIE";
            default -> throw new IllegalArgumentException("不支持的媒体库");
        };
        if (sources.isEmpty()) throw new IllegalStateException("没有可核实的媒体源，已保留播放入口");
        var files = sources.stream().map(source -> registry.mediaFile(category, source, scope == AdminMediaLibraryScope.TV && seasonPointer != null)).toList();
        Set<String> expectedLinks = new HashSet<>();
        for (int i = 0; i < files.size(); i++) {
            var file = files.get(i);
            Path root = Path.of(file.strmRoot());
            Path relative = Path.of(file.root()).relativize(Path.of(file.path()));
            String name = relative.getFileName().toString();
            if (relative.getNameCount() < 2 || !names.isVideo(name)
                    || !file.root().equals(files.get(0).root())
                    || name.lastIndexOf('.') <= 0)
                throw new IllegalStateException("正片路径不匹配");
            String link = root.resolve(relative.getParent()).resolve(name.substring(0, name.lastIndexOf('.')) + ".strm").toString();
            if (!expectedLinks.add(link) || file.migratedTv() && (seasonPointer == null || !links.contains(link)
                    || !sources.get(i).equals(seasonPointer.apply(link))))
                throw new IllegalStateException("正片与媒体库入口不匹配，未执行删除");
        }
        if (!expectedLinks.equals(new HashSet<>(links.stream().filter(link -> link.endsWith(".strm")).toList())))
            throw new IllegalStateException("云端文件与播放入口清单不一致，未执行删除");
        return files;
    }

    List<Target> inspect(List<MediaFile> files) {
        return inspect(files, null);
    }

    Manifest manifest(List<MediaFile> files) {
        if (!files.get(0).migratedTv()) return new Manifest(inspect(files), false);
        String parent = Path.of(files.get(0).path()).getParent().toString();
        var retained = cloud.children(parent).stream().filter(f -> f.directory() && "Subs".equals(f.name())).toList();
        var targets = inspect(files, retained);
        if (targets.stream().anyMatch(t -> t.entry() == null))
            throw new IllegalStateException("迁移盘正片不完整，未执行删除");
        return new Manifest(targets, false, retained);
    }

    Manifest versionManifest(List<MediaFile> files, java.util.Map<String, String> expected) {
        String dir = Path.of(files.get(0).path()).getParent().toString();
        var selected = files.stream().map(f -> Path.of(f.path()).getFileName().toString()).toList();
        var retained = cloud.children(dir).stream().filter(f -> !selected.contains(f.name())).toList();
        var targets = inspect(files, retained);
        if (targets.stream().anyMatch(t -> t.entry() == null || !t.entry().id().equals(expected.get(t.entry().name())))
                || retained.stream().noneMatch(f -> !f.directory() && names.isVideo(f.name()) && f.completed()))
            throw new IllegalStateException("没有核实可保留的旁版或删除目标已变化");
        return new Manifest(targets, false, retained);
    }

    private List<Target> inspect(List<MediaFile> files, List<FileEntry> retained) {
        var first = files.get(0);
        String rootId = cloud.directoryId(first.root());
        if (rootId == null) throw new IllegalStateException("未找到已登记的云端媒体库根目录");
        var folders = new java.util.HashMap<String, String>();
        var contents = new java.util.HashMap<String, FileEntry>();
        var ids = new HashSet<String>();
        var found = new ArrayList<Target>();
        for (var file : files) {
            String parent = Path.of(file.path()).getParent().toString();
            var identity = cloud.offlineDirectory(parent);
            if (!folders.containsKey(parent)) {
                if (scheduler.occupant(identity) != null) throw new IllegalStateException("目标目录有在途或隔离任务，已停止删除");
                String folder = cloud.directoryId(parent);
                folders.put(parent, folder);
                if (folder != null) for (var child : cloud.children(parent)) {
                    if (!folder.equals(child.parentId()) || contents.put(parent + "/" + child.name(), child) != null)
                        throw new IllegalStateException("目录身份变化或重名");
                }
            }
            var entry = contents.remove(file.path());
            if (entry != null && (entry.directory() || !entry.completed() || entry.id() == null || entry.id().isBlank()
                    || entry.bytes() <= 0 || !ids.add(entry.id())))
                throw new IllegalStateException("云端文件身份冲突或未完成，已停止删除");
            String movieFolder = retained == null && "MOVIE".equals(file.category()) ? folders.get(parent) : null;
            if (movieFolder != null && entry == null) throw new IllegalStateException("电影目录与正片身份不一致，未清理入口");
            found.add(new Target(file, identity.account(), rootId, movieFolder, entry));
        }
        if (retained != null && folders.size() != 1) throw new IllegalStateException("版本跨目录");
        if (retained == null ? !contents.isEmpty() : !new HashSet<>(retained).equals(new HashSet<>(contents.values())))
            throw new IllegalStateException("正式目录另有清单外文件或保留版本已变化");
        return List.copyOf(found);
    }

    // 电影发布要求作品目录不存在。仅在独占清单已逐项核实后回收该目录，季目录允许留空。
    private static String recycleId(Target target) {
        if (target.movieFolderId() != null) return target.movieFolderId();
        return target.entry() == null ? null : target.entry().id();
    }

    void remove(List<MediaFile> files, Manifest manifest, Runnable markSent) {
        var expected = manifest.targets();
        List<Target> current;
        try {
            current = inspect(files, manifest.retained());
        } catch (CloudDrive2ClientException failure) {
            if (!manifest.sent() || !files.get(0).migratedTv() || manifest.retained() == null
                    || failure.getStatusCode() != io.grpc.Status.Code.INTERNAL
                    || !String.valueOf(failure.getMessage()).contains("list response code not 207")) throw failure;
            verifyNativeAbsence(files, manifest);
            return;
        }
        var ids = expected.stream().map(MediaCloudDeletion::recycleId).filter(Objects::nonNull).distinct().toList();
        if (!manifest.sent()) {
            if (!expected.equals(current)) throw new IllegalStateException("云端文件已变化，请重新确认删除范围");
            if (!ids.isEmpty()) {
                markSent.run();
                if (!expected.equals(inspect(files, manifest.retained())))
                    throw new IllegalStateException("删除登记后清单已变化，未发送删除");
                var paths = expected.stream().filter(t -> recycleId(t) != null).map(t -> t.movieFolderId() == null
                        ? t.file().path() : Path.of(t.file().path()).getParent().toString()).distinct().toList();
                try { cloud.delete(paths); }
                catch (RuntimeException unknown) { /* 请求结果未知，只读回查，不重放。 */ }
                current = inspect(files, manifest.retained());
            }
        }
        var absent = expected.stream().map(t -> new Target(t.file(), t.account(), t.rootId(), null, null)).toList();
        if (!absent.equals(current)) throw new IllegalStateException("云端仍有正片或目录身份已变化，未清理播放入口");
        if (!absent.equals(inspect(files, manifest.retained())))
            throw new IllegalStateException("删除结果不稳定，保留播放入口");
    }

    // 只续验已登记发送的迁移季。原生 ID 与 WebDAV 印记不能互换，必须独立查两轮。
    private void verifyNativeAbsence(List<MediaFile> files, Manifest manifest) {
        var targets = manifest.targets();
        String parent = Path.of(files.get(0).path()).getParent().toString();
        var identity = cloud.offlineDirectory(parent);
        String rootId = cloud.directoryId(files.get(0).root());
        if (rootId == null || !files.equals(targets.stream().map(Target::file).toList())
                || targets.stream().anyMatch(t -> t.entry() == null || !rootId.equals(t.rootId())
                        || !identity.account().equals(t.account()) || !Path.of(t.file().path()).getParent().toString().equals(parent))
                || manifest.retained().size() > 1
                || manifest.retained().stream().anyMatch(f -> !f.directory() || !"Subs".equals(f.name())))
            throw new IllegalStateException("迁移盘回收范围变化，已保留播放入口");
        var first = cloud.nativeListing(parent);
        if (first.entries().size() != manifest.retained().size()
                || first.entries().stream().anyMatch(f -> !f.completed() || !f.directory() || !"Subs".equals(f.name()))
                || !first.equals(cloud.nativeListing(parent)) || scheduler.occupant(identity) != null)
            throw new IllegalStateException("原账号仍有文件或两次目录核验不一致，已保留播放入口");
    }
}
