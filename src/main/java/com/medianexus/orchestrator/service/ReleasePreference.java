package com.medianexus.orchestrator.service;

import com.medianexus.orchestrator.dto.resources.response.ProwlarrReleaseItemResponse;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** 标题只表明字幕声明。体积只计算已核验的目标正片，不计样片和附件。 */
final class ReleasePreference {
    private static final Pattern CHINESE = Pattern.compile("(?i)中文字幕|中字|简繁|简体|繁体|简中|繁中|(?<![a-z0-9_])(?:chs|cht|zh-cn)(?![a-z0-9_])");
    private static final Pattern BILINGUAL = Pattern.compile("(?i)中英双语|中英雙語|中英字幕|中英双字|中英雙字|(?<![a-z])(?:(?:chs|cht)[ ._+/&-]+eng|eng[ ._+/&-]+(?:chs|cht))(?![a-z])");
    private static final Pattern CODEC = Pattern.compile("(?i)(?:[hx][ .-]?26[45]|hevc|av1)");
    private static final Pattern ENGLISH = Pattern.compile("英文字幕|英字");

    private static final long PREFERRED_MOVIE_BYTES = 20_000_000_000L;

    private ReleasePreference() {}

    static boolean preferredMovieSize(ProwlarrReleaseItemResponse item) {
        Long bytes = item.evidence().targetBytes();
        return bytes != null && bytes > 0 && bytes <= PREFERRED_MOVIE_BYTES;
    }

    static Comparator<ProwlarrReleaseItemResponse> ranking(ReleaseTarget target) {
        return target.season() == null ? MOVIE : SERIES;
    }

    static int subtitles(String title) {
        if (BILINGUAL.matcher(title).find()) return 2;
        if (!CHINESE.matcher(title).find()) return 0;
        return ENGLISH.matcher(title).find() ? 2 : 1;
    }

    private static double average(ProwlarrReleaseItemResponse item) {
        var evidence = item.evidence();
        return evidence == null || evidence.targetBytes() == null || evidence.targetFiles() == null || evidence.targetFiles() <= 0
                ? 0 : (double) evidence.targetBytes() / evidence.targetFiles();
    }

    private static int sizeBand(ProwlarrReleaseItemResponse item) {
        double bytes = average(item);
        if (bytes >= 800_000_000 && bytes <= 1_300_000_000) return 0;
        return bytes >= 600_000_000 && bytes <= 1_800_000_000 ? 1 : 2;
    }

    static boolean ideal(ProwlarrReleaseItemResponse item) {
        return !item.evidence().preview() && sizeBand(item) == 0 && subtitles(item.title()) > 0;
    }

    // 相同偏好保留原有画质、动态范围等排序。网页只更改推荐指针。
    private static final Comparator<ProwlarrReleaseItemResponse> BASE = Comparator
            .comparing((ProwlarrReleaseItemResponse item) -> item.evidence().preview())
            .thenComparing(item -> item.seeders() != null && item.seeders() <= 0);

    private static final Comparator<ProwlarrReleaseItemResponse> MOVIE = BASE
            .thenComparing(item -> !preferredMovieSize(item));

    private static final Comparator<ProwlarrReleaseItemResponse> SERIES = BASE
            .thenComparing(item -> subtitles(item.title()) == 0)
            .thenComparingInt(ReleasePreference::sizeBand)
            .thenComparingInt(item -> -subtitles(item.title()))
            .thenComparingDouble(item -> average(item) == 0 ? Double.MAX_VALUE : Math.abs(average(item) - 1_000_000_000));

    static String summary(ProwlarrReleaseItemResponse item, boolean series) {
        var evidence = item.evidence();
        Long total = evidence != null && evidence.totalBytes() != null ? evidence.totalBytes() : item.size();
        Integer count = evidence == null ? null : evidence.targetFiles();
        StringBuilder text = new StringBuilder();
        if (series) {
            text.append("正片集数：").append(count == null ? "未知" : count + " 集")
                    .append(" · 平均每集：").append(size(average(item))).append('\n');
        }
        text.append("总容量：").append(size(total)).append(" · 正片：").append(size(evidence == null ? null : evidence.targetBytes()));
        if (evidence != null && evidence.packageFiles() != null) text.append(" · ").append(evidence.packageFiles()).append(" 个文件");
        List<String> resolutions = item.resolutionTags();
        text.append("\n画质：").append(resolutions == null || resolutions.isEmpty() ? "未知" : String.join("/", resolutions))
                .append(" · ").append(switch (subtitles(item.title())) {
                    case 2 -> "标注中英双语字幕";
                    case 1 -> "标注中文字幕";
                    default -> "未标注中文字幕";
                });
        var codec = CODEC.matcher(item.title());
        if (codec.find()) text.append(" · ").append(codec.group().toUpperCase(Locale.ROOT));
        text.append("\n来源：").append(item.indexerId() == null ? "PanSou" : "Prowlarr");
        if (item.indexer() != null) text.append(" · ").append(label(item.indexer(), 48));
        return text.append('\n').append(label(item.title(), 180)).toString();
    }

    private static String label(String value, int max) {
        String clean = value.replaceAll("[\\p{Cntrl}]", " ").replaceAll("(?i)(?:https?://|magnet:)[^\\s]+", "…");
        return clean.codePointCount(0, clean.length()) > max ? clean.substring(0, clean.offsetByCodePoints(0, max)) + "…" : clean;
    }

    private static String size(Number bytes) {
        return bytes == null || bytes.doubleValue() <= 0 ? "未知" : String.format(Locale.ROOT, "%.2f GiB", bytes.doubleValue() / (1L << 30));
    }
}
