package com.medianexus.orchestrator.service;

import com.medianexus.orchestrator.integration.openlist.OpenListFileInfo;
import com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan;
import com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.Entry;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/** 只根据受理证据和本次独立目录的完整清单规划，不读取正式库或执行文件操作。 */
@Component
public class ManualIngestPlanner {
    public record Input(String category, Integer tmdbId, String title, String originalTitle, Integer year,
                        Integer season, String releaseTitle, String submissionEvidence, java.util.Map<Integer, Long> seconds) {
        public Input(String category, Integer tmdbId, String title, String originalTitle, Integer year,
                     Integer season, String releaseTitle, String submissionEvidence) {
            this(category, tmdbId, title, originalTitle, year, season, releaseTitle, submissionEvidence, java.util.Map.of());
        }
        public Input {
            seconds = seconds == null ? java.util.Map.of() : java.util.Map.copyOf(seconds);
        }
    }
    public record Decision(LibraryOrganizationPlan plan, List<Check> checks, String verdict, Set<Integer> seasonExtras, boolean completeSeason) {
        public Decision(LibraryOrganizationPlan plan, List<Check> checks, String verdict, Set<Integer> seasonExtras) {
            this(plan, checks, verdict, seasonExtras, false);
        }
        public Decision(LibraryOrganizationPlan plan, List<Check> checks, String verdict) {
            this(plan, checks, verdict, Set.of());
        }
        public Decision {
            // 历史计划没有候选编号，绝不从旧 RETAIN 或说明文字反推删除权限。
            seasonExtras = seasonExtras == null ? Set.of() : Set.copyOf(seasonExtras);
        }

        public Decision forNewSeason() {
            if (seasonExtras.isEmpty() || !"PASS".equals(verdict)) return this;
            var publication = plan.publication();
            var entries = publication.entries();
            // 混有未选正片等保留项时沿用隔离流程，不能把它们随目录移入正式库。
            if (entries.stream().anyMatch(e -> !"VIDEO".equals(e.kind()) && !"SUBTITLE".equals(e.kind())
                    && !("RETAIN".equals(e.kind()) && seasonExtras.contains(e.ordinal())))) return this;
            var cleaned = entries.stream().map(e -> "RETAIN".equals(e.kind())
                    ? new Entry(e.ordinal(), e.sourcePath(), null, e.bytes(), null, "DISCARD", "整季已核实，清理明确无用附件")
                    : e).toList();
            var updated = checks.stream().map(c -> "extra".equals(c.key())
                    ? new Check(c.key(), c.label(), c.result(), "发布前清理 " + seasonExtras.size() + " 项明确附件") : c).toList();
            return new Decision(LibraryOrganizationPlan.publish(publication.stagingDirectory(),
                    plan.targetDirectory(), cleaned), updated, verdict);
        }
    }
    public record Check(String key, String label, String result, String reason) {}

    private static final Pattern TITLES = Pattern.compile("; sourceTitles=\\[(.*)](?:; file_table_source=|; preview=|$)");
    private static final Pattern ORIGINAL = Pattern.compile("original_file=(.+); bytes=(\\d+); preview=(?:true|false); camera=false(?:; assigned=(\\d{1,9}))?");
    private final MovieSeriesFileRenameService rename;
    private final ReleaseTitleTagParser tags;
    private final MovieReleaseAliases movieAliases;
    private final SeriesReleaseAliases seriesAliases;

    public ManualIngestPlanner(MovieSeriesFileRenameService rename, ReleaseTitleTagParser tags,
                               MovieReleaseAliases movieAliases, SeriesReleaseAliases seriesAliases) {
        this.rename = rename;
        this.tags = tags;
        this.movieAliases = movieAliases;
        this.seriesAliases = seriesAliases;
    }

    MediaVersion measure(Input input, List<Entry> entries, List<OpenListFileInfo> files) {
        return MediaVersion.measure(entries, files, input.seconds());
    }

    public Decision plan(String stagingDirectory, String targetDirectory, List<OpenListFileInfo> files, Input input) {
        ReleaseTarget target = ReleaseTarget.of(input.title(), input.originalTitle(), null, input.year(), input.season(), null);
        if (input.tmdbId() != null) {
            target = switch (input.category()) {
                case "MOVIE" -> movieAliases.enrich(input.tmdbId(), target);
                case "TV", "ANIME" -> seriesAliases.enrich(input.tmdbId(), target);
                default -> target;
            };
        }
        String fileTitle = !"TV".equals(input.category()) && !"MOVIE".equals(input.category())
                || input.originalTitle() == null || input.originalTitle().isBlank()
                ? target.titles().get(0) : input.originalTitle().strip();
        var inventory = new ManualReleaseFiles(rename, tags, target, input.category(), fileTitle);
        if (input.season() != null && input.submissionEvidence() != null
                && (input.submissionEvidence().startsWith("SELECTED_SERIES;")
                    || input.submissionEvidence().startsWith("WHOLE_SERIES;")
                    || input.submissionEvidence().startsWith("SELECTED_ADMIN;"))) {
            inventory.receiveSelection(ReleaseSubmissionSafety.requiresIsolation(input.submissionEvidence()));
            if ("ANIME".equals(input.category()) && input.submissionEvidence().startsWith("WHOLE_SERIES;")
                    && input.submissionEvidence().lines().findFirst().orElse("").endsWith("; file_table_source=MIKAN_ABSOLUTE"))
                inventory.absoluteAnime();
        }
        inventory.declaration(input.releaseTitle(), "发布标题");
        if (input.submissionEvidence() != null) readSubmission(inventory, input.submissionEvidence());
        String root = LibraryOrganizationPlan.normalizePath(stagingDirectory);
        inventory.prepareEpisodes(files.stream().map(file -> file.path() + "/" + file.name()).toList());
        for (var file : files.stream().sorted(Comparator.comparing(OpenListFileInfo::path)
                .thenComparing(OpenListFileInfo::name)).toList()) {
            String path = file.path() + "/" + file.name();
            if (!path.startsWith(root + "/") || file.name().contains("/") || path.contains("\\")
                    || path.contains("//") || path.contains("/../") || path.contains("/./")
                    || file.name().isBlank() || file.name().equals(".") || file.name().equals("..")
                    || !Boolean.FALSE.equals(file.isDir()) || file.size() == null || file.size() < 0) {
                inventory.invalid(path, file.size() == null ? -1 : file.size(), "文件路径、类型或字节数无效");
                continue;
            }
            inventory.add(path, path.substring(root.length() + 1), file.size());
        }
        if (input.season() != null && ReleaseSubmissionSafety.replacementVersion(input.submissionEvidence()) != null
                && !inventory.completeSeason())
            inventory.invalidTable("多版本操作需要完整且唯一的整季集号，已保留暂存文件");
        if (input.season() != null && ReleaseSubmissionSafety.requiresIsolation(input.submissionEvidence())
                && !inventory.completeSeason())
            inventory.invalidTable("自动整季实收未覆盖完整集号，已保留暂存文件");
        var result = inventory.finish();
        return new Decision(LibraryOrganizationPlan.publish(root, targetDirectory, result.entries()),
                result.checks(), result.verdict(), inventory.seasonExtras(), inventory.completeSeason());
    }

    static boolean assignedOriginal(String evidence, String file, long bytes, int episode) {
        return evidence.lines().skip(1).map(ORIGINAL::matcher).filter(java.util.regex.Matcher::matches)
                .filter(match -> file.equals(LibraryOrganizationPlan.fileName(match.group(1)))
                        && Long.toString(bytes).equals(match.group(2)) && Integer.toString(episode).equals(match.group(3)))
                .count() == 1;
    }

    private void readSubmission(ManualReleaseFiles inventory, String evidence) {
        var lines = evidence.lines().iterator();
        if (!lines.hasNext()) return;
        String header = lines.next();
        var titles = TITLES.matcher(header);
        if (titles.find()) {
            int root = header.indexOf("; root=");
            if (root >= 0 && root + 7 < titles.start()) inventory.declaration(header.substring(root + 7, titles.start()), "发布根目录");
            for (String title : titles.group(1).split(", ")) inventory.declaration(title, "受理标题");
        }
        if (!header.contains("; file_table_source=")) return;
        if (!lines.hasNext()) inventory.invalidTable("受理文件表缺失");
        var originals = new java.util.ArrayList<java.util.regex.Matcher>();
        while (lines.hasNext()) {
            var original = ORIGINAL.matcher(lines.next());
            if (!original.matches()) {
                inventory.invalidTable("受理文件表不完整或含枪版声明");
                return;
            }
            originals.add(original);
        }
        inventory.prepareExpected(originals.stream().map(m -> m.group(1)).toList());
        for (var original : originals) {
            inventory.expect(original.group(1), original.group(2), original.group(3));
        }
    }
}
