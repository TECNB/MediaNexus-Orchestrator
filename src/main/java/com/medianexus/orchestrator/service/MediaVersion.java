package com.medianexus.orchestrator.service;

import com.medianexus.orchestrator.integration.openlist.OpenListFileInfo;
import com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.Entry;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Pattern;

import static com.medianexus.orchestrator.service.ManualReplacement.Conflict;

record MediaVersion(String id, List<Part> parts, String resolution, BigDecimal rate, String range) {
    record Part(Integer episode, String path, String identity, String hash, long bytes, Long seconds, String timing) {}
    record Choice(String action, String label, String target) {}
    record Stock(String id, String label, BigDecimal rate, List<Part> parts) {}
    private static final Pattern RATE = Pattern.compile("(?i)\\d+(?:\\.\\d+)?Mbps");
    private static final Pattern HEIGHT = Pattern.compile("(?i)(?<!\\d)(2160|1080|720|576|480|360)p\\b");
    private static final Pattern DYNAMIC = Pattern.compile("(?i)(?<![a-z0-9])(DV|HDR10\\+?|HDR|SDR)(?![a-z0-9])");

    static String identity(List<Part> parts) {
        var ids = parts.stream().sorted(Comparator.comparingInt(p -> Objects.requireNonNullElse(p.episode(), 0)))
                .map(p -> Objects.toString(p.episode(), "movie") + ":" + Objects.toString(p.identity(), p.path())).toList();
        return UUID.nameUUIDFromBytes(String.join("\n", ids).getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
    }

    static MediaVersion measure(List<Entry> entries, List<OpenListFileInfo> files, Map<Integer, Long> runtimes) {
        var metadata = new HashMap<String, OpenListFileInfo>();
        files.forEach(f -> metadata.put(f.path() + "/" + f.name(), f));
        var parts = new ArrayList<Part>();
        var heights = new HashSet<String>();
        var ranges = new HashSet<String>();
        for (Entry entry : entries) {
            if (!"VIDEO".equals(entry.kind())) continue;
            var file = metadata.get(entry.sourcePath());
            if (file == null) throw new Conflict("正片身份清单不完整");
            Long duration = runtimes.get(Objects.requireNonNullElse(entry.episode(), 0));
            if (duration != null && duration <= 0) duration = null;
            parts.add(new Part(entry.episode(), entry.sourcePath(), file.identity(), file.hash(), entry.bytes(),
                    duration, duration == null ? "UNKNOWN" : "TMDB"));
            String name = Path.of(entry.sourcePath()).getFileName().toString();
            heights.add(resolution(name));
            ranges.add(dynamicRange(name));
        }
        return new MediaVersion(identity(parts), parts, heights.size() == 1 ? heights.iterator().next() : "",
                estimate(parts), ranges.size() == 1 ? ranges.iterator().next() : "");
    }

    static BigDecimal estimate(List<Part> parts) {
        long bytes = 0, seconds = 0;
        var episodes = new HashSet<Integer>();
        for (var part : parts) {
            if (part.seconds() == null || part.seconds() <= 0 || !"TMDB".equals(part.timing())
                    || !episodes.add(part.episode())) return null;
            bytes = Math.addExact(bytes, part.bytes());
            seconds = Math.addExact(seconds, part.seconds());
        }
        return seconds == 0 ? null : BigDecimal.valueOf(bytes).multiply(BigDecimal.valueOf(8)).movePointLeft(6)
                .divide(BigDecimal.valueOf(seconds), 16, RoundingMode.HALF_UP);
    }

    static String resolution(String name) {
        return unique(HEIGHT, name).toLowerCase(Locale.ROOT);
    }

    static String dynamicRange(String name) {
        return unique(DYNAMIC, name);
    }

    private static String unique(Pattern pattern, String name) {
        var tags = pattern.matcher(name).results().map(m -> m.group().toUpperCase(Locale.ROOT)).distinct().toList();
        return tags.size() == 1 ? tags.get(0) : "";
    }

    String label(int precision) {
        return String.join(" ", resolution, rate == null ? "" : rounded(rate, precision), range).strip().replace("  ", " ");
    }

    private static String rounded(BigDecimal rate, int precision) {
        return rate.setScale(precision, RoundingMode.HALF_UP).toPlainString() + "Mbps";
    }

    private boolean same(Stock stock) {
        return !parts.isEmpty() && stock.parts().size() == parts.size() && parts.stream().allMatch(part ->
                stock.parts().stream().anyMatch(old -> Objects.equals(old.episode(), part.episode()) && old.bytes() == part.bytes()
                        && (part.identity() != null && !part.identity().isBlank() && !part.identity().startsWith("cd2:") && part.identity().equals(old.identity())
                        || part.hash() != null && part.hash().matches("(?i)[a-f0-9]{40}") && part.hash().equalsIgnoreCase(old.hash()))));
    }

    Choice choose(List<Stock> stocks, String target) {
        if (label(1).isBlank()) throw new Conflict("缺少可区分的版本信息");
        if (target != null && stocks.stream().filter(s -> target.equals(s.id())).count() != 1)
            throw new Conflict("指定版本已变化");
        for (var stock : stocks) if (same(stock)) {
            if (target != null && !target.equals(stock.id())) throw new Conflict("资源与保留版本相同");
            return new Choice("复用", stock.label(), stock.id());
        }
        for (int precision = 1; precision <= 3; precision++) {
            String candidate = label(precision);
            var hits = new ArrayList<Stock>();
            for (var stock : stocks) {
                var match = RATE.matcher(stock.label());
                String comparable = stock.label();
                if (match.find()) {
                    var value = stock.rate() == null ? new BigDecimal(match.group().replaceAll("(?i)Mbps", "")) : stock.rate();
                    comparable = match.replaceFirst(rounded(value, precision));
                }
                if (candidate.equalsIgnoreCase(comparable) || candidate.equalsIgnoreCase(stock.label())) hits.add(stock);
            }
            if (hits.isEmpty()) return new Choice(target == null ? "新增" : "指定替换", candidate, target);
            if (target != null && hits.size() == 1 && hits.get(0).id().equals(target))
                return new Choice("指定替换", candidate, target);
            if (rate == null) throw new Conflict("码率不明，无法安全区分同名版本");
            if (precision < 3 && hits.stream().allMatch(h -> h.rate() != null)) continue;
            if (hits.size() != 1 || target != null && !target.equals(hits.get(0).id()))
                throw new Conflict("版本重名或与保留版本冲突");
            var hit = hits.get(0);
            if (hit.rate() == null)
                throw new Conflict("旧版码率精度不足");
            return new Choice(target == null ? "同名自动换源" : "指定替换", hit.label(), hit.id());
        }
        throw new Conflict("版本无法区分");
    }

    static String base(String directory, Integer season, Integer episode) {
        Path folder = Path.of(directory);
        return episode == null ? folder.getFileName().toString() : folder.getParent().getFileName()
                + String.format(Locale.ROOT, " - S%02dE%02d", season, episode);
    }

    static List<Entry> name(List<Entry> entries, String directory, Integer season, String label) {
        if (label.isBlank()) return entries;
        var stems = new TreeMap<String, String>(Comparator.comparingInt(String::length).reversed().thenComparing(String::compareTo));
        for (var e : entries) if ("VIDEO".equals(e.kind())) {
            String old = e.targetName().substring(0, e.targetName().lastIndexOf('.'));
            stems.put(old, base(directory, season, e.episode()) + " - " + label);
        }
        return entries.stream().map(e -> {
            if (!Set.of("VIDEO", "SUBTITLE").contains(e.kind())) return e;
            for (var stem : stems.entrySet()) if (e.targetName().startsWith(stem.getKey() + "."))
                return new Entry(e.ordinal(), e.sourcePath(), ("SUBTITLE".equals(e.kind())
                        ? stem.getValue().substring(0, stem.getValue().lastIndexOf(" - ")) : stem.getValue())
                        + e.targetName().substring(stem.getKey().length()), e.bytes(), e.episode(), e.kind(), e.reason());
            return e;
        }).toList();
    }
}
