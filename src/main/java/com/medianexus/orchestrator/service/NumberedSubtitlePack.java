package com.medianexus.orchestrator.service;

import java.util.*;
import java.util.regex.Pattern;

/** WD01 一类缩写没有独立的集号证据，只接受同前缀、不重号、从 1 连续到末集的整包。 */
final class NumberedSubtitlePack {
    private static final Pattern NAME = Pattern.compile(
            "(?i)([a-z]{2,10})([0-9]{2,3})[.](?:srt|ass|ssa|vtt|sup)");
    private static final Set<String> EXTRAS = Set.of("op", "ed", "sp", "ova", "oad", "ncop", "nced",
            "pv", "trailer", "special", "bonus", "extra", "cd", "disc", "part");

    static Map<String, Integer> episodes(List<String> names) {
        if (names.size() < 2) return Map.of();
        String prefix = null;
        var episodes = new HashMap<String, Integer>();
        var seen = new HashSet<Integer>();
        for (String name : names) {
            var m = NAME.matcher(name);
            if (!m.matches()) return Map.of();
            String label = m.group(1).toLowerCase(Locale.ROOT);
            if (EXTRAS.contains(label) || prefix != null && !prefix.equals(label)) return Map.of();
            prefix = label;
            int n = Integer.parseInt(m.group(2));
            if (n < 1 || n > names.size() || !seen.add(n)) return Map.of();
            episodes.put(name, n);
        }
        return episodes;
    }
}
