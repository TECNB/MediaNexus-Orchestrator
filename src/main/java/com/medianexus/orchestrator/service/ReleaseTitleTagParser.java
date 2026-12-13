package com.medianexus.orchestrator.service;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

@Service
public class ReleaseTitleTagParser {

    private static final Pattern RESOLUTION_PATTERN = Pattern.compile(
            "(?i)(?<![a-z0-9])(?:web|hd|bd)?(?<resolution>2160p|4k|uhd|1080p|1080i|fhd|720p"
                    + "|(?:3840|4096)\\s*[x×*]\\s*2160p?|(?:1920|1440|2048)\\s*[x×*]\\s*1080p?"
                    + "|(?:1280|960)\\s*[x×*]\\s*720p?)(?![a-z0-9])"
    );
    private static final List<DynamicRangePattern> DYNAMIC_RANGE_PATTERNS = List.of(
            new DynamicRangePattern(
                    "dolby_vision",
                    Pattern.compile("(?i)(?<![a-z0-9])(?:dolby[ ._-]?vision|dolbyvision|dovi|dv)(?![a-z0-9])")
            ),
            new DynamicRangePattern("hdr10_plus", Pattern.compile("(?i)(?<![a-z0-9])HDR10\\+(?![a-z0-9])")),
            new DynamicRangePattern("hdr10", Pattern.compile("(?i)(?<![a-z0-9])HDR10(?![a-z0-9+])")),
            new DynamicRangePattern("hdr", Pattern.compile("(?i)(?<![a-z0-9])HDR(?![a-z0-9])")),
            new DynamicRangePattern("hlg", Pattern.compile("(?i)(?<![a-z0-9])HLG(?![a-z0-9])")),
            new DynamicRangePattern("sdr", Pattern.compile("(?i)(?<![a-z0-9])SDR(?![a-z0-9])"))
    );
    private static final Pattern SEASON_RANGE_PATTERN = Pattern.compile(
            "(?i)(?<![a-z0-9])S(?:EASON)?[ ._-]*(?<start>\\d{1,2})[ ._-]*(?:-|~|–|—|TO)[ ._-]*"
                    + "S?(?:EASON)?[ ._-]*(?<end>\\d{1,2})(?!\\d)"
    );
    private static final Pattern SEASON_NUMBER_PATTERN = Pattern.compile(
            "(?i)(?<![a-z0-9])S(?:EASON)?[ ._-]*(?<season>\\d{1,2})(?!\\d)"
    );
    private static final Pattern ORDINAL_SEASON_PATTERN = Pattern.compile(
            "(?i)(?<!\\d)(?<season>\\d{1,2})(?:ST|ND|RD|TH)[ ._-]*SEASON(?![a-z0-9])"
    );
    private static final Pattern CJK_SEASON_NUMBER_PATTERN = Pattern.compile(
            "第\\s*(?<season>\\d{1,2})\\s*[季期]"
    );
    private static final Pattern CJK_SEASON_TEXT_PATTERN = Pattern.compile(
            "第\\s*(?<season>[一二三四五六七八九十两]+)\\s*[季期]"
    );
    private static final Pattern ALIAS_CONTINUATION_NUMBER_PATTERN = Pattern.compile(
            "(?<!\\d)(?<season>[2-9]|[1-9]\\d)\\s*$"
    );
    private static final Pattern FIRST_SEASON_PACK_PATTERN = Pattern.compile(
            "(?ix)(?:"
                    + "[\\[【(]\\s*(?:E|EP)?0?1\\s*(?:-|~|–|—|TO)\\s*(?:E|EP)?\\d{2,3}[^\\]】)]*[\\]】)]"
                    + "|(?<![a-z0-9])(?:E|EP)0?1\\s*(?:-|~|–|—|TO)\\s*(?:E|EP)?\\d{2,3}(?![a-z0-9])"
                    + "|(?<!\\d)(?<!\\d{4}[-./])0?1\\s*(?:-|~|–|—|TO)\\s*\\d{2,3}(?!\\d)(?![-/]\\d)"
                    + "|(?<!\\d)0?1\\s*(?:-|~|–|—)\\s*\\d{2,3}\\s*(?:TV)?\\s*(?:全集|合集|集|話|话|END|FIN)"
                    + "|全\\s*\\d{1,3}\\s*[集話话]"
                    + "|\\d{1,3}\\s*[集話话]\\s*(?:全|完)"
                    + "|全集|合集|完结|完結"
                    + "|(?<![a-z0-9])COMPLETE(?:[ ._-]*SERIES)?(?![a-z0-9])"
                    + "|(?<![a-z0-9])FIN(?:ISHED)?(?![a-z0-9])"
                    + ")"
    );

    public ReleaseTitleTags parse(String title) {
        String value = title == null ? "" : title;
        return new ReleaseTitleTags(
                parseResolutionTags(value),
                parseDynamicRangeTags(value),
                parseSeasonTags(value)
        );
    }

    private List<String> parseResolutionTags(String title) {
        Set<String> tags = new LinkedHashSet<>();
        Matcher matcher = RESOLUTION_PATTERN.matcher(Normalizer.normalize(title, Normalizer.Form.NFKC));
        while (matcher.find()) {
            tags.add(normalizeResolution(matcher.group("resolution")));
        }
        return new ArrayList<>(tags);
    }

    private String normalizeResolution(String value) {
        String normalized = value.toLowerCase(Locale.ROOT).replaceAll("\\s+", "")
                .replace('×', 'x').replace('*', 'x').replaceAll("(x\\d+)p$", "$1");
        return switch (normalized) {
            case "4k", "uhd", "2160p", "3840x2160", "4096x2160" -> "2160p";
            case "1080i", "fhd", "1080p", "1920x1080", "1440x1080", "2048x1080" -> "1080p";
            default -> "720p";
        };
    }

    private List<String> parseDynamicRangeTags(String title) {
        Set<String> tags = new LinkedHashSet<>();
        for (DynamicRangePattern candidate : DYNAMIC_RANGE_PATTERNS) {
            if (candidate.pattern().matcher(title).find()) {
                tags.add(candidate.label());
            }
        }
        return new ArrayList<>(tags);
    }

    public List<String> explicitSeasonTags(String title) {
        Set<Integer> seasons = new TreeSet<>();
        // In "2nd Season - 03", Season belongs to the ordinal, not to episode 03.
        String withoutOrdinals = ORDINAL_SEASON_PATTERN.matcher(title).replaceAll(" ");
        Matcher rangeMatcher = SEASON_RANGE_PATTERN.matcher(withoutOrdinals);
        while (rangeMatcher.find()) {
            int start = Integer.parseInt(rangeMatcher.group("start"));
            int end = Integer.parseInt(rangeMatcher.group("end"));
            if (start >= 1 && end >= start) {
                for (int season = start; season <= end; season++) {
                    seasons.add(season);
                }
            }
        }

        addSeasonMatches(seasons, SEASON_NUMBER_PATTERN.matcher(withoutOrdinals));
        addSeasonMatches(seasons, ORDINAL_SEASON_PATTERN.matcher(title));
        addSeasonMatches(seasons, CJK_SEASON_NUMBER_PATTERN.matcher(title));
        addCjkSeasonMatches(seasons, CJK_SEASON_TEXT_PATTERN.matcher(title));
        return seasons.stream().map(this::seasonTag).toList();
    }

    private List<String> parseSeasonTags(String title) {
        Set<Integer> seasons = new TreeSet<>();
        for (String tag : explicitSeasonTags(title)) seasons.add(Integer.parseInt(tag.substring(1)));
        if (seasons.isEmpty()) {
            addRepeatedAliasContinuationSeasonMatches(seasons, title);
        }
        if (seasons.isEmpty() && FIRST_SEASON_PACK_PATTERN.matcher(title).find()) {
            seasons.add(1);
        }
        return seasons.stream().map(this::seasonTag).toList();
    }

    private void addSeasonMatches(Set<Integer> seasons, Matcher matcher) {
        while (matcher.find()) {
            int season = Integer.parseInt(matcher.group("season"));
            if (season >= 1) {
                seasons.add(season);
            }
        }
    }

    private void addCjkSeasonMatches(Set<Integer> seasons, Matcher matcher) {
        while (matcher.find()) {
            int season = parseCjkNumber(matcher.group("season"));
            if (season >= 1) {
                seasons.add(season);
            }
        }
    }

    private void addRepeatedAliasContinuationSeasonMatches(Set<Integer> seasons, String title) {
        if (!FIRST_SEASON_PACK_PATTERN.matcher(title).find()) {
            return;
        }
        String[] aliases = title.split("\\s+/\\s+");
        if (aliases.length < 2) {
            return;
        }

        Map<Integer, Integer> continuationCounts = new HashMap<>();
        for (String alias : aliases) {
            Matcher matcher = ALIAS_CONTINUATION_NUMBER_PATTERN.matcher(alias.trim());
            if (matcher.find()) {
                int season = Integer.parseInt(matcher.group("season"));
                continuationCounts.merge(season, 1, Integer::sum);
            }
        }
        continuationCounts.forEach((season, count) -> {
            if (count >= 2) {
                seasons.add(season);
            }
        });
    }

    static int parseCjkNumber(String value) {
        int tenIndex = value.indexOf('十');
        if (tenIndex < 0) {
            return cjkDigit(value.charAt(0));
        }
        int tens = tenIndex == 0 ? 1 : cjkDigit(value.charAt(0));
        int ones = tenIndex == value.length() - 1 ? 0 : cjkDigit(value.charAt(tenIndex + 1));
        return tens * 10 + ones;
    }

    private static int cjkDigit(char value) {
        return switch (value) {
            case '一' -> 1;
            case '二', '两' -> 2;
            case '三' -> 3;
            case '四' -> 4;
            case '五' -> 5;
            case '六' -> 6;
            case '七' -> 7;
            case '八' -> 8;
            case '九' -> 9;
            default -> 0;
        };
    }

    private String seasonTag(int season) {
        return "S" + String.format(Locale.ROOT, "%02d", season);
    }

    public record ReleaseTitleTags(
            List<String> resolutionTags,
            List<String> dynamicRangeTags,
            List<String> seasonTags
    ) {
    }

    private record DynamicRangePattern(String label, Pattern pattern) {
    }
}
