package com.medianexus.orchestrator.service;

import com.medianexus.orchestrator.config.CloudDrive2Properties;
import com.medianexus.orchestrator.integration.emby.EmbyClient;
import com.medianexus.orchestrator.integration.emby.EmbyItem;
import com.medianexus.orchestrator.mapper.SehuatangScoreMapper;
import com.medianexus.orchestrator.mapper.SehuatangScoreMapper.Member;
import com.medianexus.orchestrator.mapper.SehuatangScoreMapper.Score;
import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

@Service
final class SehuatangCollections {
    private final EmbyClient emby;
    private final LocalStrmDeletion pointers;
    private final SehuatangScoreMapper scores;
    private final EmbyCollectionPosterService posters;
    private final TelegramForwardBadge badge;
    private final Path mediaRoot;
    private final Path libraryRoot;

    SehuatangCollections(EmbyClient emby, LocalStrmDeletion pointers, SehuatangScoreMapper scores,
                          EmbyCollectionPosterService posters, TelegramForwardBadge badge, CloudDrive2Properties cloud) {
        this.emby = emby;
        this.pointers = pointers;
        this.scores = scores;
        this.posters = posters;
        this.badge = badge;
        mediaRoot = Path.of(cloud.getMediaSourcePathPrefix(), "Media/Adult/Other/色花堂");
        libraryRoot = Path.of(cloud.getStrmPathPrefix(), "Adult/Sehuatang");
    }

    record Post(Score score, List<Member> members) {
        String title(String source) {
            return members.stream().filter(m -> source.equals(m.sourcePath())).findFirst().orElseThrow().title();
        }
    }

    Post lookup(String source) {
        Path folder = Path.of(source).getParent();
        if (!folder.startsWith(mediaRoot) || mediaRoot.relativize(folder).getNameCount() != 2) return null;
        var score = scores.find(folder.toString());
        if (score == null || !folder.toString().equals(score.sourcePath())) return null;
        LocalDate.parse(folder.getParent().getFileName().toString());
        var members = scores.members(score.tid());
        if (members.stream().noneMatch(m -> source.equals(m.sourcePath()))) return null;
        for (var member : members) {
            var path = Path.of(member.sourcePath());
            if (member.tid() != score.tid() || !path.getParent().equals(folder)
                    || !path.normalize().toString().equals(member.sourcePath())
                    || !VideoFileExtensions.isVideo(member.sourcePath()) || member.title().isBlank())
                throw new IllegalStateException("合集登记与目录不符");
        }
        return new Post(score, members);
    }

    // A webhook can contain only the last child. Resolve siblings from the approved manifest only.
    boolean sync(Post post, String library, String owner) throws IOException {
        if (post.members().size() < 2) return false;
        var ids = new LinkedHashSet<String>();
        for (var member : post.members()) {
            var relative = mediaRoot.relativize(Path.of(member.sourcePath())).toString();
            String path = libraryRoot.resolve(relative.substring(0, relative.lastIndexOf('.')) + ".strm").toString();
            var matches = emby.findLibraryVideoItemsByPath(library, path);
            if (matches.size() != 1 || !path.equals(matches.get(0).path())
                    || !member.sourcePath().equals(pointers.resolveOwnedMediaSourcePath(path))
                    || !member.sourcePath().equals(pointers.resolveMediaSourcePath(path))) return false;
            String id = matches.get(0).id();
            if (!ids.add(id) || !emby.hasPrimaryImage(id)) return false;
        }
        var score = post.score();
        var name = scores.postTitle(score.tid());
        if (name == null || name.isBlank()) return false;
        var candidates = emby.listCollections(library).stream().filter(c -> name.equals(c.name())).toList();
        if (candidates.size() > 1) throw new IllegalStateException("同名合集不唯一");
        String id;
        if (candidates.isEmpty()) {
            id = emby.createCollection(name, List.copyOf(ids), library);
        } else {
            id = candidates.get(0).id();
            Set<String> current = memberIds(id);
            if (current.isEmpty() || !ids.containsAll(current)) throw new IllegalStateException("同名合集成员冲突");
            if (!emby.collectionEditable(id, owner)) return false;
            var missing = ids.stream().filter(item -> !current.contains(item)).toList();
            if (!missing.isEmpty()) emby.addItemsToCollection(id, missing);
        }
        if (emby.listCollections(library).stream().noneMatch(c -> id.equals(c.id()) && name.equals(c.name()))
                || !ids.equals(memberIds(id)) || !emby.collectionEditable(id, owner)) return false;
        emby.fillRating(id, owner, null, score.rating());
        return updatePoster(id, score);
    }

    private Set<String> memberIds(String id) {
        return emby.listCollectionVideoItems(id).stream().map(EmbyItem::id).collect(Collectors.toSet());
    }

    private boolean updatePoster(String id, Score score) throws IOException {
        String current = emby.hasPrimaryImage(id) ? TelegramForwardScoreSync.sha256(emby.getPrimaryImage(id)) : null;
        if (current != null && score.badgedSha() != null && !current.equals(score.badgedSha())
                && !current.equals(score.originalSha())) return true; // Preserve a manually replaced poster.
        byte[] image = posters.renderCollection(id);
        if (score.featured()) image = badge.featured(image);
        else if (score.dailyBest()) image = badge.apply(image);
        String next = TelegramForwardScoreSync.sha256(image);
        if (next.equals(current) && next.equals(score.badgedSha())) return true;
        if (!next.equals(score.badgedSha())
                && scores.claimPoster(score.tid(), score.sourcePath(), score.badgedSha(), current, next) != 1)
            throw new IllegalStateException("合集封面登记已变化");
        if (!next.equals(current)) emby.uploadPrimaryImage(id, image);
        return next.equals(TelegramForwardScoreSync.sha256(emby.getPrimaryImage(id)));
    }
}
