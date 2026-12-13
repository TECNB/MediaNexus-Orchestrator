package com.medianexus.orchestrator.service;

import java.text.Normalizer;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** 目录身份与既有画质允许范围；未知与明确冲突分离，不从集数或容量推导身份。 */
public record ReleaseTarget(List<String> titles, Integer year, Integer season, String quality, Integer expectedEpisodes, boolean uniqueSeason, int priorEpisodes, Integer firstAirYear) {
    public ReleaseTarget(List<String> titles, Integer year, Integer season, String quality, Integer expectedEpisodes,
                         boolean uniqueSeason, int priorEpisodes) {
        this(titles, year, season, quality, expectedEpisodes, uniqueSeason, priorEpisodes, year);
    }

    public ReleaseTarget(List<String> titles, Integer year, Integer season, String quality, Integer expectedEpisodes, boolean uniqueSeason) {
        this(titles, year, season, quality, expectedEpisodes, uniqueSeason, 0);
    }

    public ReleaseTarget(List<String> titles, Integer year, Integer season, String quality, Integer expectedEpisodes) {
        this(titles, year, season, quality, expectedEpisodes, false);
    }

    private static final Pattern JOINED_TITLES = Pattern.compile(
            "(?i)^(\\p{IsHan}{2,})([a-z]+(?: [a-z]+)+) s\\d{1,2}e\\d{1,3}(?: (?:双语字幕|中文字幕))?(?:[ .](?:2160p|1080p|720p|4k)(?: (?:bluray|web dl|webrip) [xh]26[45](?: [a-z0-9]+字幕组)?)?)?(?: (?:mkv|mp4|avi|ts))?$");

    private static final Pattern SEASON_START = Pattern.compile(" (?:s|season ?)\\d{1,2}(?:e\\d{1,3})?(?=[ .]|$)");

    /** 季号前紧连的英文扩展词可能属于另一部剧。只有完整目录别名能解释地区或副标题。 */
    boolean conflictingSeriesTitle(String text) {
        String normalized = comparable(text);
        var seasonStart = SEASON_START.matcher(normalized);
        if (!seasonStart.find()) return false;
        String prefix = normalized.substring(0, seasonStart.start()).replaceFirst(" (?:19|20)\\d{2}$", "");
        var aliases = titles.stream().map(ReleaseTarget::comparable).toList();
        for (String alias : aliases) {
            if (!alias.matches("[a-z]+(?: [a-z]+)+")) continue;
            int start = prefix.lastIndexOf(alias + " ");
            if (start < 0 || start > 0 && Character.isLetterOrDigit(prefix.charAt(start - 1))
                    && !aliases.contains(prefix.substring(0, start))) continue;
            String remainder = prefix.substring(start + alias.length() + 1);
            if (remainder.matches("[a-z]+(?: [a-z]+)*") && !aliases.contains(prefix.substring(start))
                    && !aliases.contains(remainder) && !remainder.matches("complete|batch|bluray|web dl|webrip|hdtv"))
                return true;
        }
        return false;
    }

    // 无季号时，不能把冒号后的独立副标题或早于首播的重制版当成缺季证据。
    boolean conflictingStandaloneTitle(String text) {
        if (!TAGS.explicitSeasonTags(text).isEmpty()) return false;
        String normalized = " " + comparable(text) + " ";
        for (String title : titles) {
            String alias = comparable(title);
            if (alias.isBlank() || !normalized.contains(" " + alias + " ")) continue;
            if (firstAirYear != null) {
                var year = Pattern.compile(" " + Pattern.quote(alias) + " ((?:19|20)\\d{2}) remastered ").matcher(normalized);
                if (year.find() && Integer.parseInt(year.group(1)) < firstAirYear) return true;
            }
            for (String part : text.split("\\s+/\\s+")) {
                int colon = part.replace('：', ':').indexOf(':');
                if (colon < 0 || !comparable(part.substring(0, colon)).equals(alias)) continue;
                String suffix = comparable(part.substring(colon + 1));
                if (!suffix.matches("(?:\\p{IsHan}{2,}|[a-z]+(?: [a-z]+)+)(?: (?:19|20)\\d{2}.*)?")
                        || suffix.matches("(?:web dl|blu ray|complete series|all seasons|dual audio)")) continue;
                if (titles.stream().map(ReleaseTarget::comparable).noneMatch(other ->
                        other.startsWith(alias + " ") && (comparable(part) + " ").startsWith(other + " ")
                                || other.equals(suffix))) return true;
            }
        }
        return false;
    }

    boolean matchesJoinedSeriesTitles(String text) {
        if (season == null) return false;
        var match = JOINED_TITLES.matcher(comparable(text));
        if (!match.find()) return false;
        var aliases = titles.stream().map(ReleaseTarget::comparable).toList();
        return aliases.contains(match.group(1)) && aliases.contains(match.group(2));
    }

    public boolean matchesSeriesRelease(String text) {
        if (matchesJoinedSeriesTitles(text)) return true;
        if (matches(text)) return true;
        if (season == null || text == null) return false;
        return matches(text.replaceAll("(?i)(?:第\\s*)?(?:ep?)?\\d{1,3}\\s*[-~～至–]\\s*(?:ep?)?\\d{1,3}(?!\\d)集?|全集", " "));
    }
    public ReleaseTarget(List<String> titles, Integer year, Integer season, String quality) {
        this(titles, year, season, quality, null);
    }

    private static final Pattern YEAR = Pattern.compile("(?<!\\d)(?:18|19|20)\\d{2}(?!\\d)");
    private static final Pattern DIMENSIONS = Pattern.compile("(?i)(?<![a-z0-9])\\d{3,4}\\s*[x×*]\\s*\\d{3,4}p?(?![a-z0-9])");
    private static final ReleaseTitleTagParser TAGS = new ReleaseTitleTagParser();
    private static final Pattern MOVIE = Pattern.compile("(?i)(?<![a-z])(?:movie|film)(?![a-z])|剧场版|劇場版|电影版|電影版");

    public List<String> qualities() {
        if (quality == null) return List.of("1080p", "2160p", "720p");
        if ("720p".equals(quality)) return List.of("720p", "1080p", "2160p");
        if ("2160p".equals(quality)) return List.of("2160p", "1080p");
        return List.of("1080p", "2160p");
    }

    public String conflict(String text) {
        String remainder = yearText(text);
        if (season != null && MOVIE.matcher(remainder).find()) return "明确电影/剧场版声明，与目标剧集身份冲突";
        if (year != null) {
            var years = YEAR.matcher(remainder).results().map(match -> match.group()).distinct().toList();
            if (!years.isEmpty() && !years.equals(List.of(year.toString()))) return "发行年份与目标作品冲突";
        }
        return null;
    }
    boolean hasDifferentAirYear(String text) {
        return firstAirYear != null && YEAR.matcher(yearText(text)).results()
                .anyMatch(match -> !match.group().equals(firstAirYear.toString()));
    }

    public boolean declaresYear(String text) {
        return year != null && YEAR.matcher(yearText(text)).results().anyMatch(match -> match.group().equals(year.toString()));
    }
    private String yearText(String text) {
        String remainder = comparable(DIMENSIONS.matcher(Normalizer.normalize(text == null ? "" : text, Normalizer.Form.NFKC)).replaceAll(" "));
        for (String alias : titles) remainder = remainder.replace(comparable(alias), " ");
        return remainder;
    }

    public boolean matches(String text) {
        String normalized = comparable(text);
        if (season == null && MovieReleaseTitle.matchesPossessive(this, normalized)) return true;
        var groups = Pattern.compile("^(?:\\s*\\[[^\\]]+\\]\\s*)+").matcher(text == null ? "" : text);
        String groupPrefix = groups.find() ? comparable(groups.group()) : "";
        return titles.stream().map(ReleaseTarget::comparable).filter(alias -> !alias.isBlank()).anyMatch(alias -> {
            String suffix = alias.matches(".*[\\u3400-\\u9fff]$")
                    ? "(?=$|[^\\p{L}\\p{N}]|第|尝鲜|抢先|搶先|(?:18|19|20)\\d{2}(?!\\d)|\\d{1,3}(?:\\s|$))" : "(?![\\p{L}\\p{N}])";
            String titlePattern = Pattern.quote(alias).replaceAll("(?<=\\p{IsHan})\\s*(?=\\p{IsHan})",
                    java.util.regex.Matcher.quoteReplacement("\\E\\s*\\Q"));
            var match = Pattern.compile("(?<![\\p{L}\\p{N}!])" + titlePattern + suffix).matcher(normalized);
            while (match.find()) {
                String rest = normalized.substring(match.end()).stripLeading();
                if (rest.startsWith("!")) continue;
                if (rest.matches("^\\d{1,3}(?:\\s|$).*") && !rest.matches("^0?1\\s+\\d{1,3}(?:\\s|$).*")) continue;
                String prefix = normalized.substring(0, match.start()).strip();
                if (prefix.equals(groupPrefix)) prefix = "";
                if (season == null && alias.matches(".*\\p{IsCyrillic}.*")
                        && (!declaresYear(text) || !shortAliasRelease(prefix, rest))) continue;
                if ((alias.matches("[\\p{IsLatin}]{1,10}") || season == null && alias.matches("\\p{IsHan}{1,3}") && !declaresYear(text))
                        && !shortAliasRelease(prefix, rest)) continue;
                return true;
            }
            return false;
        });
    }

    public boolean possiblyRelated(String text) {
        String normalized = comparable(text);
        // 抓取污染只产生补证机会，不改写标题或建立身份；真实文件根名仍须准确命中。
        return matches(text) || titles.stream().map(ReleaseTarget::comparable).filter(alias -> alias.length() >= 8 && !alias.matches("[\\p{IsLatin}]{1,10}"))
                .anyMatch(normalized::contains);
    }

    /** 单词短别名须占据标题位置并紧接发行声明，不能把更长片名或正文中的单词当身份。 */
    private boolean shortAliasRelease(String prefix, String suffix) {
        for (String title : titles) {
            String alias = comparable(title);
            if (!alias.isBlank()) {
                prefix = prefix.replace(alias, " ");
                if (suffix.equals(alias)) suffix = "";
                else if (suffix.startsWith(alias + " ")) suffix = suffix.substring(alias.length()).stripLeading();
            }
        }
        if (!prefix.isBlank()) return false;
        if (suffix.isBlank() || YEAR.matcher(suffix).lookingAt()) return true;
        if (season != null && suffix.matches("^0?1\\s+\\d{1,3}(?:\\s|$).*")) return true;
        String first = suffix.split("\\s+", 2)[0];
        return !TAGS.parse(first).resolutionTags().isEmpty()
                || suffix.matches("^(?:s(?:eason)?\\s*\\d{1,2}(?:e\\d{1,3})?|第\\s*\\d+[季期集]|complete|batch|全集|合集|完结|完結|web(?:\\s+dl|rip)?|blu\\s*ray|b[dr]rip|hdtv|hevc|[hx]26[45]|mkv|mp4|avi|mov|m4v|ts)(?:\\s|$).*");
    }

    public static ReleaseTarget of(String title, String originalTitle, String alias, Integer year, Integer season, String quality) {
        LinkedHashSet<String> titles = new LinkedHashSet<>();
        for (String name : new String[]{title, originalTitle, alias}) if (name != null && !name.isBlank()) titles.add(name.trim());
        if (titles.isEmpty()) throw new IllegalArgumentException("目标标题不能为空");
        if (quality != null && !List.of("720p", "1080p", "2160p").contains(quality)) throw new IllegalArgumentException("不支持的分辨率标签");
        return new ReleaseTarget(List.copyOf(titles), year, season, quality);
    }

    static String comparable(String text) {
        String normalized = Normalizer.normalize(text == null ? "" : text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        normalized = Normalizer.normalize(normalized, Normalizer.Form.NFD).replaceAll("([\\p{IsLatin}])\\p{M}+", "$1");
        return Normalizer.normalize(normalized, Normalizer.Form.NFC)
                .replaceAll("(?<![0-9])\\.|\\.(?![0-9])", " ")
                .replaceAll("[^\\p{L}\\p{M}\\p{N}!.]+", " ").replaceAll("\\s+", " ").trim();
    }
}
