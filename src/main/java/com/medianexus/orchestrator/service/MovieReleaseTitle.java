package com.medianexus.orchestrator.service;

import java.util.List;
import java.util.regex.Pattern;

/** 电影文件名变体只允许省略标点或定冠词，保留分部、数字和副标题。 */
final class MovieReleaseTitle {
    private static final Pattern POSSESSIVE = Pattern.compile("(?i)(?<=\\p{IsLatin})['’](?=s\\b)");
    private static final Pattern EXTENDED = Pattern.compile("(?i)(?<![a-z0-9])special[ ._-]+extended[ ._-]+edition(?![a-z0-9])");
    private static final Pattern PART_SUFFIX = Pattern.compile("(?i)\\(part[ ._-]*(\\d{1,3})\\)\\.[a-z0-9]+$");
    private static final Pattern SPLIT_OR_EXTRA = Pattern.compile(
            "(?i)(?<![a-z0-9])(?:cd|disc|disk|pt)[ ._-]*\\d+(?![a-z0-9])|(?:part)[ ._-]*\\d+[ ._-]*(?:of|/)[ ._-]*\\d+|making[ ._-]+of|featurette|documentary|behind[ ._-]+the[ ._-]+scenes|花絮|纪录片");

    private MovieReleaseTitle() {}

    static String pairedSample(ReleaseTarget target, List<String> videos) {
        if (videos.size() != 2 || target.year() == null) return null;
        for (String main : videos) {
            int start = main.lastIndexOf('/') + 1;
            String name = main.substring(start);
            if (!target.matches(name) || !target.declaresYear(name) || splitOrSupplement(name) || ambiguousPart(target, name)) continue;
            String sample = videos.get(0).equals(main) ? videos.get(1) : videos.get(0);
            String folder = main.substring(0, start) + "Sample/";
            if (!sample.regionMatches(true, 0, folder, 0, folder.length())) continue;
            String candidate = sample.substring(folder.length());
            if (candidate.equalsIgnoreCase("sample-" + name)
                    || candidate.equalsIgnoreCase(name.substring(0, name.lastIndexOf('.')) + ".sample" + name.substring(name.lastIndexOf('.'))))
                return sample;
        }
        return null;
    }

    static String pairedMakingOf(ReleaseTarget target, List<String> videos) {
        if (target.year() == null || videos.size() != 2) return null;
        for (String extra : videos) {
            var match = Pattern.compile("(?i)^(.*?)(?:Featurettes/)Making of (.+)\\.[a-z0-9]+$").matcher(extra);
            if (!match.matches() || !match.group(1).isEmpty() && !match.group(1).endsWith("/")) continue;
            String main = videos.get(0).equals(extra) ? videos.get(1) : videos.get(0);
            if (!main.startsWith(match.group(1))) continue;
            String name = main.substring(match.group(1).length());
            if (name.contains("/") || !name.startsWith(match.group(2) + " ") || splitOrSupplement(name)) continue;
            if (!name.substring(match.group(2).length()).matches("(?i) \\((?:720p|1080p|2160p) (?:bluray|web-dl) [xh]26[45](?: 10bit)? [a-z]+\\)\\.[a-z0-9]+")) continue;
            String identity = ReleaseTarget.comparable(match.group(2));
            if (target.titles().stream().anyMatch(title -> identity.equals(ReleaseTarget.comparable(title) + " " + target.year())))
                return extra;
        }
        return null;
    }

    static boolean ambiguousPart(ReleaseTarget target, String name) {
        var part = PART_SUFFIX.matcher(name);
        if (!part.find()) return false;
        String suffix = " part " + part.group(1);
        return target.titles().stream().map(ReleaseTarget::comparable)
                .noneMatch(title -> title.endsWith(suffix) && ReleaseTarget.comparable(name).startsWith(title + " "));
    }

    static boolean splitOrSupplement(String text) {
        return SPLIT_OR_EXTRA.matcher(text).find();
    }

    static boolean matchesPossessive(ReleaseTarget target, String normalized) {
        if (target.year() == null || !normalized.contains(target.year().toString())) return false;
        for (String title : target.titles()) {
            var apostrophe = POSSESSIVE.matcher(title);
            if (!apostrophe.find()) continue;
            String alias = ReleaseTarget.comparable(apostrophe.replaceAll(""));
            if (alias.contains(" ") && normalized.matches(Pattern.quote(alias + " " + target.year()) + "(?:[ .].*)?")) return true;
        }
        return false;
    }

    static boolean declaresExtendedEdition(ReleaseTarget target, String title) {
        return EXTENDED.matcher(title).find() && target.declaresYear(title) && target.matches(title);
    }

    static boolean matchesExtendedEdition(ReleaseTarget target, String name) {
        var edition = EXTENDED.matcher(name);
        if (!edition.find() || splitOrSupplement(name)) return false;
        String declared = ReleaseTarget.comparable(name.substring(0, edition.start()));
        if (!declared.matches("[a-z]+(?: [a-z]+){3,}")) return false;
        return target.titles().stream().anyMatch(title -> declared.equals(ReleaseTarget.comparable(title))
                || declared.equals(ReleaseTarget.comparable(title.replaceAll("(?i)(^|[:：]\\s*)the ", "$1"))));
    }

    static String withoutEdition(String name) {
        return EXTENDED.matcher(name).replaceFirst(" ");
    }
}
