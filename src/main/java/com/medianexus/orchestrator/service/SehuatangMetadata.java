package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.medianexus.orchestrator.config.CloudDrive2Properties;
import com.medianexus.orchestrator.integration.emby.EmbyClient;
import com.medianexus.orchestrator.mapper.SehuatangScoreMapper;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.BiConsumer;
import org.springframework.stereotype.Service;

@Service
public class SehuatangMetadata {
    private final EmbyClient emby;
    private final LocalStrmDeletion pointers;
    private final SehuatangScoreMapper scores;
    private final TelegramForwardBadge badge;
    private final SehuatangCollections collections;
    private final Path mediaRoot;
    private final Path libraryRoot;

    public SehuatangMetadata(EmbyClient emby, LocalStrmDeletion pointers, SehuatangScoreMapper scores,
                             TelegramForwardBadge badge, CloudDrive2Properties cloud,
                             SehuatangCollections collections) {
        this.collections = collections;
        this.emby = emby;
        this.pointers = pointers;
        this.scores = scores;
        this.badge = badge;
        mediaRoot = Path.of(cloud.getMediaSourcePathPrefix(), "Media/Adult/Other/色花堂");
        libraryRoot = Path.of(cloud.getStrmPathPrefix(), "Adult/Sehuatang");
    }

    synchronized List<MetadataResult> inspect(Set<String> ids, BiConsumer<Integer, Integer> progress) {
        var libraries = emby.listLibraries().stream()
                .filter(l -> AdminMediaLibraryScope.ADULT_SEHUATANG.matchesName(l.name())).toList();
        if (libraries.isEmpty()) return List.of();
        if (libraries.size() != 1 || !libraries.get(0).locations().equals(List.of(libraryRoot.toString())))
            throw new IllegalStateException("色花堂库入口不唯一或路径已变化");
        scores.createTable();
        scores.createPosts();
        scores.createDailyBest();
        scores.createMembers();
        String library = libraries.get(0).id();
        var movies = emby.metadataInventory(library, ids);
        if (movies.isEmpty()) return List.of();
        String owner = emby.listUsers().stream().filter(u -> u.administrator() && !u.disabled())
                .findFirst().orElseThrow().id();
        List<MetadataResult> results = new ArrayList<>();
        var pending = new java.util.LinkedHashMap<SehuatangCollections.Post, List<Integer>>();
        for (var movie : movies) {
            progress.accept(results.size(), movies.size());
            String id = movie.path("Id").asText();
            String name = movie.path("Name").asText();
            try {
                var source = checkedSource(movie.path("Path").asText());
                var post = collections.lookup(source);
                results.add(complete(movie, library, owner, id, name, source, post));
                if (post != null) pending.computeIfAbsent(post, key -> new ArrayList<>()).add(results.size() - 1);
            } catch (RuntimeException | IOException unavailable) {
                results.add(new MetadataResult(id, "Sehuatang", name, "SYSTEM", "请核对影片路径、标题、评分与封面状态", null)
                        .observed(movie, null, "待核实", "待核实", null));
            }
        }
        pending.forEach((post, indexes) -> {
            try {
                if (!collections.sync(post, library, owner))
                    indexes.forEach(i -> results.set(i, results.get(i).collectionIssue("WAIT", "等待合集成员、封面或解除锁定")));
            } catch (RuntimeException | IOException failed) {
                indexes.forEach(i -> results.set(i, results.get(i).collectionIssue("SYSTEM", "请核对同名合集、成员归属及拼接封面")));
            }
        });
        return results;
    }

    private String checkedSource(String path) {
        String source = pointers.resolveOwnedMediaSourcePath(path);
        if (!matches(path, source) || !source.equals(pointers.resolveMediaSourcePath(path)))
            throw new IllegalStateException("播放入口与源文件不符");
        return source;
    }

    private MetadataResult complete(JsonNode movie, String library, String owner, String id, String name,
                                    String source, SehuatangCollections.Post post) throws IOException {
        String path = movie.path("Path").asText();
        var row = post == null ? scores.find(source) : post.score();
        if (row == null || (post == null && !source.equals(row.sourcePath())))
            return new MetadataResult(id, "Sehuatang", name, "MISSING", "未登记帖子评分", null)
                    .observed(movie, movie, "待核实", "待核实", null);
        String before = post == null ? mark(id, movie, row) : "不适用";
        if (!movie.path("ImageTags").hasNonNull("Primary")) emby.refreshMissingImage(id);
        emby.fillRating(id, owner, path, row.rating());
        if (post == null && (row.featured() || row.dailyBest()) && emby.hasPrimaryImage(id) && !movie.path("LockData").asBoolean()) {
            if (!source.equals(pointers.resolveMediaSourcePath(path))) throw new IllegalStateException("源文件已变化");
            stamp(id, row);
        }
        String title = post == null ? scores.postTitle(row.tid()) : post.title(source);
        boolean generated = generatedTitle(name, path);
        if (generated && title != null && !title.isBlank() && !title.equals(name)) {
            if (!source.equals(pointers.resolveMediaSourcePath(path))) throw new IllegalStateException("源文件已变化");
            emby.fillPostTitle(id, owner, path, name, title);
        }
        var read = emby.metadataInventory(library, Set.of(id));
        if (read.size() != 1 || !path.equals(read.get(0).path("Path").asText())) throw new IllegalStateException("读回不匹配");
        var current = read.get(0);
        String after = post == null ? mark(id, current, scores.find(source)) : "不适用";
        boolean ready = current.hasNonNull("CommunityRating") && current.path("ImageTags").hasNonNull("Primary")
                && !"暂无".equals(after);
        String actual = current.path("Name").asText();
        if ((generated || generatedTitle(actual, path)) && !actual.equals(title)) {
            String reason = title == null || title.isBlank() ? "未登记原帖标题" : "标题仍未更新，请检查标题锁定状态";
            return new MetadataResult(id, "Sehuatang", actual, "MISSING", reason, null)
                    .observed(movie, current, before, after, null);
        }
        return new MetadataResult(id, "Sehuatang", actual, ready ? "OK" : "WAIT",
                ready ? "已核对标题、评分与封面" : "等待补全评分、封面或角标", null)
                .observed(movie, current, before, after, null);
    }

    static boolean generatedTitle(String name, String path) {
        String file = Path.of(path).getFileName().toString();
        return MetadataResult.dateTitle(name) || file.equals(name + ".strm");
    }

    private boolean matches(String path, String source) {
        if (source == null || !VideoFileExtensions.isVideo(source)) return false;
        Path file = Path.of(source);
        if (!file.startsWith(mediaRoot) || !file.normalize().toString().equals(source)) return false;
        String relative = mediaRoot.relativize(file).toString();
        return libraryRoot.resolve(relative.substring(0, relative.lastIndexOf('.')) + ".strm").toString().equals(path);
    }

    private String mark(String id, JsonNode movie, SehuatangScoreMapper.Score row) {
        if (!row.featured() && !row.dailyBest()) return "不适用";
        if (row.badgedSha() == null || !movie.path("ImageTags").hasNonNull("Primary")) return "暂无";
        String hash = TelegramForwardScoreSync.sha256(emby.getPrimaryImage(id));
        if (hash.equals(row.badgedSha())) return row.featured() ? "热门精选" : "当日最佳";
        return hash.equals(row.originalSha()) ? "暂无" : "自选封面";
    }

    private void stamp(String id, SehuatangScoreMapper.Score row) throws IOException {
        byte[] current = emby.getPrimaryImage(id);
        String original = TelegramForwardScoreSync.sha256(current);
        if (TelegramForwardScoreSync.leaveUnchanged(original, row.badgedSha(), row.originalSha())) return;
        byte[] result = row.featured() ? badge.featured(current) : badge.apply(current);
        String expected = TelegramForwardScoreSync.sha256(result);
        if (row.badgedSha() == null && scores.claim(row.tid(), row.sourcePath(), original, expected) != 1)
            throw new IllegalStateException("评分登记已变化");
        if (row.badgedSha() != null && !expected.equals(row.badgedSha())) throw new IllegalStateException("角标已变更");
        emby.uploadPrimaryImage(id, result);
        if (!expected.equals(TelegramForwardScoreSync.sha256(emby.getPrimaryImage(id))))
            throw new IOException("角标读回失败");
    }
}
