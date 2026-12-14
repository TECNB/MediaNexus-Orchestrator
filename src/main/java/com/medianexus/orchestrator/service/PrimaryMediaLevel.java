package com.medianexus.orchestrator.service;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** 只有同一层的正片已独立齐全时，才允许排除其下不竞争的媒体。 */
final class PrimaryMediaLevel {
    private static final Pattern BONUS = Pattern.compile("(?i)(?:^|/)(?:featurettes?|extras?|bonus|花絮|特典)/");
    private static final Pattern TRACK = Pattern.compile(
            "(?i)(?:^|/)(?:original[ ._-]*sound[ ._-]*track|ost)/(?:cd[ ._-]*\\d+/)?\\d{1,3}[ ._-]+[^/]+\\.(?:mp3|flac)$");
    private static final Pattern COMPETING = Pattern.compile(
            "(?i)(?<![a-z0-9])(?:s\\d+e\\d+|(?:cd|disc|disk|pt|part|season|s|ep?)[ ._-]*\\d+|\\d+x\\d+|"
            + "director.?s[ ._-]*cut|extended|theatrical|remux|[0-9]{3,4}p|[48]k)(?![a-z0-9])|第.+[季集话]|分盘|加长版|导演剪辑");
    private static final Pattern NUMBERED = Pattern.compile("(?i)^(?:\\[?\\d{1,3}\\]?)(?:[ ._-]|$)");

    private PrimaryMediaLevel() {}

    static boolean inBonusDirectory(String path) { return BONUS.matcher(path).find(); }

    static Set<String> independentFiles(List<String> paths, ReleaseTarget target, MovieSeriesFileRenameService rename) {
        if (paths.stream().noneMatch(path -> inBonusDirectory(path) || TRACK.matcher(path).find())) return Set.of();
        var videos = paths.stream().filter(rename::isVideo).toList();
        if (videos.isEmpty()) return Set.of();
        String root = parent(videos.get(0));
        for (String video : videos) {
            while (!video.startsWith(root)) root = parent(root.substring(0, root.length() - 1));
        }
        var primary = new HashSet<Integer>();
        var detached = new HashSet<String>();
        var tracks = new HashSet<String>();
        for (String path : paths) {
            if (!path.startsWith(root)) continue;
            String relative = path.substring(root.length());
            String name = relative.substring(relative.lastIndexOf('/') + 1);
            if (TRACK.matcher(relative).matches() && !target.matches(name) && !COMPETING.matcher(name).find()) {
                tracks.add(path);
                continue;
            }
            if (!rename.isVideo(name)) continue;
            if (relative.contains("/")) {
                if (BONUS.matcher(relative).lookingAt() && !competes(relative, name, target, rename)) detached.add(path);
                continue;
            }
            if (!target.matches(name) || target.conflict(name) != null) return Set.of();
            if (target.season() == null) {
                if (target.year() == null || !target.declaresYear(name) || MovieReleaseTitle.splitOrSupplement(name)
                        || MovieReleaseTitle.ambiguousPart(target, name) || !primary.add(1)) return Set.of();
            } else {
                Integer number = rename.episodeNumber(name, target.season()).orElse(null);
                if (number == null || target.expectedEpisodes() == null || number < 1
                        || number > target.expectedEpisodes() || !primary.add(number)) return Set.of();
            }
        }
        if (primary.isEmpty() || target.season() != null && primary.size() != target.expectedEpisodes()) return Set.of();
        if (tracks.size() > 1) detached.addAll(tracks);
        return Set.copyOf(detached);
    }

    private static boolean competes(String relative, String name, ReleaseTarget target, MovieSeriesFileRenameService rename) {
        if (COMPETING.matcher(relative).find() || NUMBERED.matcher(name).find()
                || ReleaseVersion.isCamera(relative) || SeriesEpisodeEvidence.unclearCommentary(name)) return true;
        String stem = ReleaseTarget.comparable(name.substring(0, name.lastIndexOf('.')));
        if (target.season() != null && rename.episodeNumber(name, target.season()).isPresent()) return true;
        for (String title : target.titles()) {
            String alias = ReleaseTarget.comparable(title);
            if (stem.equals(alias) || stem.startsWith(alias + " ") && !name.contains(" - ")) return true;
        }
        if (!target.matches(name)) return false;
        int separator = name.indexOf(" - ");
        return target.declaresYear(name) || target.conflict(name) != null
                && (separator < 0 || target.matches(name.substring(0, separator)));
    }

    private static String parent(String path) {
        return path.substring(0, path.lastIndexOf('/') + 1);
    }
}
