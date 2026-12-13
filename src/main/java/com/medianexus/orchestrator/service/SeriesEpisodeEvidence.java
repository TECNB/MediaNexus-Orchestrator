package com.medianexus.orchestrator.service;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** 只为解析生成候选名称，原始路径和所有身份声明仍按原文核验。 */
final class SeriesEpisodeEvidence {
    private static final Pattern MARKER = Pattern.compile("(?i)(?<![a-z0-9])(se?)(\\d{1,2})e(\\d{1,3})(?![a-z0-9])");
    private static final Pattern COMPACT_PACK = Pattern.compile("(?i)^([a-z]+(?: [a-z]+)+) - 1(\\d{2}) - [a-z][a-z '’,!]+\\.[a-z0-9]+$");
    private static final Pattern COMPACT_HDTV = Pattern.compile("(?i)^([a-z]+(?:\\.[a-z]+)*)\\.1(\\d{2})(\\.hdtv-[a-z]+\\.[a-z0-9]+)$");
    private static final Pattern SPACED = Pattern.compile("(?i)^(.+?) +S(\\d{1,2}) +(\\d{2,3})(\\.[a-z0-9]+)$");
    private static final Pattern CLOCK_TITLE = Pattern.compile("(?i)^ +- +\\d{1,2}\\.[0-5]\\d\\.[0-5]\\d(?=(?: \\((?:1080p|2160p|720p) [a-z0-9 -]+\\)(?: \\[[a-z0-9]+\\])?)?\\.[a-z0-9]+$)");
    private static final Pattern ANNIVERSARY = Pattern.compile("(?i)(?<![a-z0-9])\\d{1,3}(?:st|nd|rd|th)[ ._-]+anniversary[ ._-]+s\\d{1,2}e\\d");
    private static final Pattern MAKING_OF = Pattern.compile("(?i)(?<![a-z0-9])(?:elements|making)[ ._-]+of[ ._-]+(.+?)[ ._-]+s\\d{1,2}e\\d");
    private static final Pattern EXTRA_NUMBER = Pattern.compile(
            "(?i)(?:s\\d{1,2}[ ._-]*e|(?<![a-z])ep?|第|\\[|\\d{1,2}x)\\s*\\d{1,3}(?!\\d)");
    private static final Pattern TITLE = Pattern.compile(
            "(?i)^(?: +- +|\\.)(\\d{1,3})[ .]+\\p{L}{2,}(?:[ .]+\\p{L}+){1,16}(?= +\\(|\\.(?:bluray|web-dl|1080p|2160p|720p)\\.|\\.[a-z]+$)");
    private static final Pattern YEAR = Pattern.compile("^\\.((?:19|20)\\d{2})(?=\\.[a-zA-Z])");
    private static final Pattern COMMENTARY = Pattern.compile("(?i)评论音轨|評論音軌|导演解说|導演解說|\\bcommentary\\b");
    private static final Pattern ADDITIONAL = Pattern.compile(
            "(?i)(?:原声|原聲|原音|正片音轨)\\s*(?:[+＋&、]|和|及)\\s*(?:导演)?评论音轨"
            + "|(?:original[ ._-]+audio|main[ ._-]+audio)\\s*(?:[+&]|and|with)\\s*(?:director['’]?s?[ ._-]+)?commentary");

    static boolean supplement(String text, ReleaseTarget target) {
        var making = MAKING_OF.matcher(text);
        return ANNIVERSARY.matcher(text).find() || making.find() && target.matches(making.group(1));
    }

    private static final Pattern FEATURETTE = Pattern.compile(
            "(?i)(?:^|/)Featurettes/(?:[^/]+/)*(?:Anatomy of an Episode - S\\d{2}E\\d{2} [^/]+"
            + "|S\\d{2}E\\d{2} - [^/]+ - (?:Inside the Episode|Recap|Preview|Deleted Scene))\\.[a-z0-9]+$");

    static boolean episodeFeaturette(String path) {
        return FEATURETTE.matcher(path).find();
    }

    private static final Pattern AIR_DATE = Pattern.compile(
            "(?i)^((?:\\[[a-z0-9]+\\] )?(.+?)[.]E\\d{2})[.](\\d{6})(?=[.]HDTV[.])");

    private static final Pattern COMMENTARY_VIDEO = Pattern.compile(
            "(?i)^(?:\\[[a-z0-9]+\\] )?(.+?) 코멘터리[.]\\d{6}[.]HDTV[.]x26[45][.]AAC[.](?:1080p|720p)-[a-z]+[.]mkv$");

    static boolean standaloneCommentary(String name, ReleaseTarget target) {
        var match = COMMENTARY_VIDEO.matcher(name);
        return match.matches() && target.titles().stream().map(ReleaseTarget::comparable)
                .anyMatch(ReleaseTarget.comparable(match.group(1))::equals);
    }

    static String separateAirDate(String name, ReleaseTarget target) {
        var date = AIR_DATE.matcher(name);
        if (target.firstAirYear() == null || !date.find()
                || target.titles().stream().map(ReleaseTarget::comparable).noneMatch(ReleaseTarget.comparable(date.group(2))::equals)
                || EXTRA_NUMBER.matcher(name.substring(date.end())).find()) return name;
        try {
            var aired = java.time.LocalDate.parse("20" + date.group(3), java.time.format.DateTimeFormatter.BASIC_ISO_DATE);
            if (aired.getYear() == target.firstAirYear()) return date.group(1) + " " + name.substring(date.start(3));
        } catch (java.time.DateTimeException invalidDate) {
            return name;
        }
        return name;
    }

    static boolean requiresCatalog(String path) {
        String name = path.substring(path.lastIndexOf('/') + 1);
        var marker = MARKER.matcher(name);
        if (!marker.find()) return SPACED.matcher(name).matches() || AIR_DATE.matcher(name).find()
                || COMPACT_PACK.matcher(name).matches();
        String suffix = name.substring(marker.end());
        return marker.group(1).length() == 2 || YEAR.matcher(suffix).find() || TITLE.matcher(suffix).find()
                || CLOCK_TITLE.matcher(suffix).find();
    }

    static boolean unclearCommentary(String text) {
        return COMMENTARY.matcher(ADDITIONAL.matcher(text).replaceAll(" ")).find();
    }

    // 只解释第一季，避免把长剧的绝对集号当成季内编号。单集还要有独立发布声明。
    static Map<String, String> compactFirstSeason(List<String> videos, ReleaseTarget target, List<String> declarations) {
        if (target.season() != 1 || target.expectedEpisodes() >= 100 || videos.isEmpty()) return Map.of();
        var aliases = target.titles().stream().map(ReleaseTarget::comparable).toList();
        if (videos.size() == 1) {
            String name = videos.get(0);
            var single = COMPACT_HDTV.matcher(name);
            if (!single.matches() || !aliases.contains(ReleaseTarget.comparable(single.group(1)))) return Map.of();
            int episode = Integer.parseInt(single.group(2));
            if (episode < 1 || episode > target.expectedEpisodes()) return Map.of();
            String marker = "S01E" + single.group(2);
            boolean verified = false;
            for (String title : declarations) {
                var declared = MARKER.matcher(title);
                if (!declared.find()) continue;
                if (!declared.group().equalsIgnoreCase(marker) || !aliases.contains(ReleaseTarget.comparable(title.substring(0, declared.start())))
                        || !title.substring(declared.end()).matches("(?i)[ .]HDTV[ .]x26[45]-[a-z]+(?:\\[[a-z]+\\])?(?:\\.torrent)?")) return Map.of();
                verified = true;
            }
            return verified ? Map.of(name, single.group(1) + "." + marker + single.group(3)) : Map.of();
        }
        if (videos.size() != target.expectedEpisodes() || declarations.stream().anyMatch(title -> MARKER.matcher(title).find()))
            return Map.of();
        boolean declaredPack = declarations.stream().map(ReleaseTarget::comparable)
                .anyMatch(title -> aliases.stream().anyMatch(alias -> (title + " ").startsWith(alias + " season 1 s01 ")));
        if (!declaredPack) return Map.of();
        var replacements = new HashMap<String, String>();
        var seen = new HashSet<Integer>();
        for (String name : videos) {
            var pack = COMPACT_PACK.matcher(name);
            if (!pack.matches() || !aliases.contains(ReleaseTarget.comparable(pack.group(1)))) return Map.of();
            int episode = Integer.parseInt(pack.group(2));
            if (episode < 1 || episode > videos.size() || !seen.add(episode)) return Map.of();
            replacements.put(name, pack.group(1) + " S01E" + pack.group(2) + name.substring(name.lastIndexOf('.')));
        }
        return replacements;
    }

    // 非标准季标记和疑似范围只有在全季逐集互证时才可消歧。
    static Map<String, String> completeSeason(List<String> paths, ReleaseTarget target, MovieSeriesFileRenameService rename) {
        var seen = new HashSet<Integer>();
        var replacements = new HashMap<String, String>();
        String edition = null;
        int alternative = 0;
        int spacedCount = 0;
        for (String path : paths) {
            String name = path.substring(path.lastIndexOf('/') + 1);
            if (!rename.isVideo(name)) continue;
            var spaced = SPACED.matcher(name);
            if (spaced.matches()) {
                if (target.titles().stream().map(ReleaseTarget::comparable).noneMatch(ReleaseTarget.comparable(spaced.group(1))::equals))
                    return Map.of();
                name = spaced.group(1) + " S" + spaced.group(2) + "E" + spaced.group(3) + spaced.group(4);
                replacements.put(spaced.group(), name);
                spacedCount++;
            }
            var marker = MARKER.matcher(name);
            if (!marker.find() || !Integer.valueOf(marker.group(2)).equals(target.season())) return Map.of();
            int number = Integer.parseInt(marker.group(3));
            if (number < 1 || number > target.expectedEpisodes() || !seen.add(number)) return Map.of();
            String prefix = name.substring(0, marker.start());
            String suffix = name.substring(marker.end());
            if (EXTRA_NUMBER.matcher(suffix).find() || EXTRA_NUMBER.matcher(prefix).find()) return Map.of();
            if (marker.group(1).length() == 2) {
                if (!target.matches(prefix) || !suffix.matches("(?i)\\.(?:2160p|1080p|720p|4k)\\..+")) return Map.of();
                if (edition != null && !edition.equals(prefix + suffix)) return Map.of();
                edition = prefix + suffix;
                alternative++;
                replacements.put(name, prefix + "S" + marker.group(2) + "E" + marker.group(3) + suffix);
            } else {
                if (CLOCK_TITLE.matcher(suffix).find() && target.matches(prefix))
                    replacements.put(name, name.substring(0, marker.end()) + CLOCK_TITLE.matcher(suffix).replaceFirst(""));
                var title = TITLE.matcher(suffix);
                if (title.find() && Integer.parseInt(title.group(1)) > target.expectedEpisodes()
                        && target.matches(prefix)) {
                    replacements.put(name, name.substring(0, marker.end()) + " " + suffix.substring(title.start(1)));
                }
            }
        }
        if (seen.size() != target.expectedEpisodes() || spacedCount > 0 && spacedCount != seen.size()
                || alternative > 0 && alternative != seen.size()) return Map.of();
        return replacements;
    }

    static String separateYear(String name, ReleaseTarget target) {
        var marker = MARKER.matcher(name);
        if (!marker.find() || marker.group(1).length() != 1
                || !Integer.valueOf(marker.group(2)).equals(target.season())) return name;
        String suffix = name.substring(marker.end());
        var year = YEAR.matcher(suffix);
        if (!year.find() || !Integer.valueOf(year.group(1)).equals(target.firstAirYear())
                || EXTRA_NUMBER.matcher(suffix).find()) return name;
        return name.substring(0, marker.end()) + " " + suffix.substring(1);
    }
}
