package com.medianexus.orchestrator.service;

import java.util.regex.Pattern;

/** 仅对字幕文件名补充集号证据，保留原名用于语言判断和展示。 */
final class SubtitleEpisodeName {
    static final Pattern SEASON = Pattern.compile("(?i)(?<![a-z0-9])S(\\d{1,2})(?=E|[^a-z0-9]|$)|第([一二三四五六七八九十0-9]+)[季期]");
    private static final Pattern DASH = Pattern.compile(
            "(?<![a-zA-Z0-9.-])(\\d{1,2})-(\\d{2,3})(?=$|[\\s._\\])])");
    private static final Pattern RANGE = Pattern.compile("^(?:\\.\\d|\\s*[-~至–—]\\s*\\d)");
    private static final Pattern OTHER_EPISODE = Pattern.compile(
            "(?i)(?:S\\d{1,2}E|(?<![a-z0-9])(?:EP?|#)|第\\s*(?=\\d+\\s*[集话話])|[【\\[]|(?<!\\d)\\d{1,2}x)\\s*\\d{1,3}(?!\\d)");
    private static final Pattern NUMBER_WITH_LANGUAGE = Pattern.compile(
            "(?i)^(\\d{1,3})(?:[._ -](?:th|ja|en))?[._ -]zh[-_](?:hans|hant|cn|tw)(\\.[^.]+)$");

    static String normalize(String name, int season) {
        var numeric = NUMBER_WITH_LANGUAGE.matcher(name);
        if (numeric.matches()) return numeric.replaceFirst("$1$2");

        // 2-18 也可能是范围。只有文件名另含同季标记且集号唯一才按 S02E18 解读。
        var dash = DASH.matcher(name);
        if (!dash.find()) return name;
        var seasons = SEASON.matcher(name);
        if (!seasons.find()) return name;
        do {
            String value = seasons.group(1) == null ? seasons.group(2) : seasons.group(1);
            if (value.length() > 3 || seasonNumber(value) != season) return "";
        } while (seasons.find());
        if (!dash.group(1).equals(Integer.toString(season)) || Integer.parseInt(dash.group(2)) == 0
                || RANGE.matcher(name.substring(dash.end())).find() || OTHER_EPISODE.matcher(name).find()
                || dash.find()) return "";
        return dash.replaceFirst(" S$1E$2");
    }

    static int seasonNumber(String s) {
        if (s.matches("[0-9]+")) return Integer.parseInt(s);
        if (s.length() == 1) return "〇一二三四五六七八九十".indexOf(s);
        int split = s.indexOf('十');
        if (split < 0 || split > 1 || s.length() > split + 2) return -1;
        return (split == 0 ? 1 : seasonNumber(s.substring(0, split))) * 10
                + (s.endsWith("十") ? 0 : seasonNumber(s.substring(split + 1)));
    }
}
