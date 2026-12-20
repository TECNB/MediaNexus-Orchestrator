package com.medianexus.orchestrator.service;

import com.medianexus.orchestrator.dto.resources.response.ReleaseFileEvidence;
import com.medianexus.orchestrator.integration.guangya.TorrentFileTable;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/** 文件组决定内容与执行能力；与落地共用集号/非正片契约，不凭标题体积或 TMDB 精确齐集硬阻塞。 */
@Component
public class ReleaseFileAssessment {
    static final Pattern AUXILIARY_DIRECTORY = Pattern.compile("(?i)(?:^|/)(?:extras?|specials?|sps?|bonus|ncop|nced|ost|特典|花絮)(?:/|$)");
    private final MovieSeriesFileRenameService rename;
    private final ReleaseTitleTagParser tags;

    public ReleaseFileAssessment(MovieSeriesFileRenameService rename, ReleaseTitleTagParser tags) {
        this.rename = rename;
        this.tags = tags;
    }

    ReleaseFileEvidence assessManual(ReleaseTarget target, List<String> sourceTitles, TorrentFileTable table) {
        return review(target, sourceTitles, table, Map.of()).evidence();
    }

    ReleaseFileEvidence absoluteAnime(ReleaseTarget target, List<String> titles, TorrentFileTable table,
                                      Map<String, Integer> matches) {
        var files = new ManualReleaseFiles(rename, tags, target, "ANIME", target.titles().get(0));
        files.receiveSelection(true);
        files.absoluteAnime();
        for (var file : table.files()) {
            var local = matches.get(ManualReleaseFiles.fileKey(file.path(), file.sizeBytes()));
            files.expect(file.path(), Long.toString(file.sizeBytes()), local == null ? null : local.toString());
        }
        return inspect(target, titles, table, Map.of(), files).evidence();
    }

    private record Review(ReleaseFileEvidence evidence, ManualReleaseFiles inventory, ManualReleaseFiles.Result result) {}

    private Review review(ReleaseTarget target, List<String> sourceTitles, TorrentFileTable table, Map<String, Integer> matches) {
        var inventory = new ManualReleaseFiles(rename, tags, target, target.season() == null ? "MOVIE" : "TV", target.titles().get(0));
        return inspect(target, sourceTitles, table, matches, inventory);
    }

    private Review inspect(ReleaseTarget target, List<String> sourceTitles, TorrentFileTable table,
                           Map<String, Integer> matches, ManualReleaseFiles inventory) {
        matches.forEach(inventory::assign);
        var filenames = table.files().stream().map(file -> file.path().substring(file.path().lastIndexOf('/') + 1))
                .collect(Collectors.toSet());
        sourceTitles.forEach(title -> inventory.declaration(title, filenames.contains(title) ? "来源文件名" : "发布标题"));
        inventory.declaration(table.rootName(), filenames.contains(table.rootName()) ? "文件表根文件名" : "发布根目录");
        inventory.prepareEpisodes(table.files().stream().map(TorrentFileTable.Entry::path).toList());
        boolean preview = ReleaseVersion.isPreview(table.rootName()) || sourceTitles.stream().anyMatch(ReleaseVersion::isPreview);
        for (var file : table.files()) {
            inventory.add(file.path(), file.path(), file.sizeBytes());
            if (inventory.independentlyRetained(file.path())) continue;
            preview |= ReleaseVersion.isPreview(file.path());
            var quality = tags.parse(file.path()).resolutionTags();
            if (quality.isEmpty()) quality = tags.parse(table.rootName()).resolutionTags();
            if (quality.isEmpty()) quality = sourceTitles.stream().flatMap(title -> tags.parse(title).resolutionTags().stream()).toList();
            if (rename.isVideo(file.path()) && !quality.isEmpty() && quality.stream().noneMatch(target.qualities()::contains))
                inventory.conflict("目标文件声明画质不在既有允许范围内");
        }
        var result = inventory.finish();
        var videos = result.entries().stream().filter(entry -> "VIDEO".equals(entry.kind())).toList();
        String reason = result.checks().stream().filter(check -> "CONFLICT".equals(check.result()))
                .map(ManualIngestPlanner.Check::reason).findFirst().orElse(result.checks().get(0).reason());
        return new Review(new ReleaseFileEvidence("STOP".equals(result.verdict()) ? "UNSUITABLE" : "CONFIRM".equals(result.verdict())
                ? "UNVERIFIED" : "RECOMMENDABLE", reason, table.totalBytes(), videos.stream().mapToLong(entry -> entry.bytes()).sum(),
                videos.size(), preview, false), inventory, result);
    }

    ReleaseFileEvidence seriesPreview(ReleaseTarget target, List<String> titles, TorrentFileTable table) {
        var files = new ManualReleaseFiles(rename, tags, target, "TV", target.titles().get(0));
        files.previewSeries();
        var review = inspect(target, titles, table, Map.of(), files);
        boolean confirm = files.unsafeReason().isEmpty() && files.needsSeasonConfirmation();
        var entries = inventory(target, review).files().stream().map(file -> "VIDEO".equals(file.kind())
                ? new ReleaseFileEvidence.File(file.path(), file.bytes(), file.kind(), file.episode(), file.reason(),
                        ManualReleaseFiles.fileKey(file.path(), file.bytes())) : file).toList();
        var inventory = new ReleaseFileEvidence.Inventory(target.expectedEpisodes(), target.titles(), entries,
                confirm, files.identityConflict());
        var videos = entries.stream().filter(file -> file.key() != null).toList();
        var episodes = videos.stream().map(ReleaseFileEvidence.File::episode).filter(java.util.Objects::nonNull).toList();
        var unknown = entries.stream().filter(file -> "UNKNOWN".equals(file.kind()) && file.key() == null).findFirst();
        String status = "UNSUITABLE";
        String reason;
        if (table.rootName().lines().count() != 1 || table.files().stream().anyMatch(file -> file.path().lines().count() != 1))
            reason = "文件表名称无效，无法安全记录清单";
        else if (ReleaseVersion.isCamera(table.rootName()) || table.files().stream().anyMatch(file -> ReleaseVersion.isCamera(file.path())))
            reason = "文件表存在明确枪版声明";
        else if (!files.unsafeReason().isEmpty()) reason = files.unsafeReason();
        else if (inventory.expected() == null) reason = "未取得 TMDB 本季集数";
        else if (videos.isEmpty()) reason = unknown.map(ReleaseFileEvidence.File::reason).orElse("没有可入库正片");
        else if (unknown.isPresent())
            reason = unknown.get().path() + "：" + unknown.get().reason();
        else if (videos.stream().map(ReleaseFileEvidence.File::key).distinct().count() != videos.size())
            reason = "存在同名同大小视频，无法唯一定位版本";
        else if (episodes.stream().anyMatch(n -> n < 1 || n > inventory.expected())) reason = "文件集号超出目标季范围";
        else if (!files.recognized() && !files.identityConflict()) reason = "无法确认作品名称";
        else {
            status = "NEEDS_PROCESSING";
            if (files.identityConflict()) reason = review.result().checks().get(0).reason();
            else if (confirm) reason = "未标明季度，请确认目标季";
            else if (episodes.stream().distinct().count() != episodes.size()) reason = "同集多个版本，请选择每集来源";
            else if (!files.pending().isEmpty()) reason = "待匹配 " + files.pending().size() + " 个视频";
            else if (!"PASS".equals(review.result().checks().get(3).result()) || !"PASS".equals(review.result().checks().get(2).result())) {
                status = "UNSUITABLE";
                reason = review.evidence().reason();
            } else if (episodes.size() < inventory.expected()) reason = missingReason(missing(inventory));
            else {
                reason = "已齐集";
                status = "RECOMMENDABLE";
            }
        }
        var evidence = review.evidence();
        return new ReleaseFileEvidence(status, reason, table.totalBytes(), evidence.targetBytes(),
                evidence.targetFiles(), evidence.preview(), evidence.camera(), inventory);
    }

    ReleaseFileEvidence selectedSeries(ReleaseTarget target, List<String> titles, TorrentFileTable table,
            com.medianexus.orchestrator.dto.resources.request.SeriesReleaseOpenListIngestRequest.Selection choice) {
        return selectedSeries(target, titles, table, choice, seriesPreview(target, titles, table));
    }

    ReleaseFileEvidence selectedSeries(ReleaseTarget target, List<String> titles, TorrentFileTable table,
            com.medianexus.orchestrator.dto.resources.request.SeriesReleaseOpenListIngestRequest.Selection choice,
            ReleaseFileEvidence preview) {
        var inventory = preview.inventory();
        if ("UNSUITABLE".equals(preview.status())) return preview;
        if (choice.overrideIdentity() && !inventory.identityConflict())
            return new ReleaseFileEvidence("UNSUITABLE", "冲突信息已更新，请重新核对", null, null, null, false, false);
        if (inventory.identityConflict() && !choice.overrideIdentity()
                || inventory.confirmSeason() && !choice.confirmSeason() && !choice.overrideIdentity())
            return new ReleaseFileEvidence("UNSUITABLE", preview.reason(), null, null, null, false, false);
        var files = new ManualReleaseFiles(rename, tags, target, "TV", target.titles().get(0));
        files.selectSeries(choice.overrideIdentity());
        var allowed = inventory.files().stream().map(ReleaseFileEvidence.File::key)
                .filter(java.util.Objects::nonNull).collect(Collectors.toSet());
        if (choice.files() == null || choice.files().isEmpty() || !allowed.containsAll(choice.files().keySet())
                || choice.files().values().stream().anyMatch(n -> n == null || n <= 0 || n > inventory.expected()))
            return new ReleaseFileEvidence("UNSUITABLE", "文件或集号已变化，请重新选择", null, null, null, false, false);
        return inspect(target, titles, table, choice.files(), files).evidence();
    }

    ReleaseFileEvidence selected(ReleaseTarget target, List<String> titles, TorrentFileTable table, Map<String, Integer> matches) {
        var review = review(target, titles, table, matches);
        var inventory = inventory(target, review);
        var pending = review.inventory().pending();
        var evidence = review.evidence();
        String reason = rejection(target, review, inventory);
        String status = reason == null ? "RECOMMENDABLE" : "UNSUITABLE";
        if (reason == null) reason = target.season() == null ? "正片已核验" : "已齐集";
        if (!pending.isEmpty() && target.expectedEpisodes() != null
                && pending.values().stream().distinct().count() == pending.size()) {
            // 仅在补齐未知集号后其余检查均通过时允许匹配。试排结果不返回、不持久化。
            var missing = missing(inventory);
            if (missing.size() == pending.size()) {
                var trial = new java.util.HashMap<>(matches);
                var numbers = missing.iterator();
                pending.values().forEach(key -> trial.put(key, numbers.next()));
                var checked = review(target, titles, table, trial);
                String remaining = rejection(target, checked, inventory(target, checked));
                if (remaining == null) {
                    status = "NEEDS_PROCESSING";
                    reason = "待核对 " + pending.size() + " 个";
                } else reason = remaining;
            }
        }
        return new ReleaseFileEvidence(status, reason, evidence.totalBytes(), evidence.targetBytes(),
                evidence.targetFiles(), evidence.preview(), evidence.camera(), inventory);
    }

    private ReleaseFileEvidence.Inventory inventory(ReleaseTarget target, Review review) {
        var pending = review.inventory().pending();
        var files = review.result().entries().stream().map(entry -> new ReleaseFileEvidence.File(entry.sourcePath(),
                entry.bytes(), entry.kind(), entry.episode(), entry.reason(), pending.get(entry.sourcePath()))).toList();
        return new ReleaseFileEvidence.Inventory(target.expectedEpisodes(), target.titles(), files);
    }

    private List<Integer> missing(ReleaseFileEvidence.Inventory inventory) {
        var found = inventory.files().stream().filter(file -> "VIDEO".equals(file.kind()))
                .map(ReleaseFileEvidence.File::episode).collect(Collectors.toSet());
        return IntStream.rangeClosed(1, inventory.expected()).filter(n -> !found.contains(n)).boxed().toList();
    }

    private String missingReason(List<Integer> missing) {
        return missing.size() > 4 ? "缺 " + missing.size() + " 集"
                : "缺第 " + missing.stream().map(String::valueOf).collect(Collectors.joining("、")) + " 集";
    }

    private String rejection(ReleaseTarget target, Review review, ReleaseFileEvidence.Inventory inventory) {
        var identity = review.result().checks().get(0);
        if ("CONFLICT".equals(identity.result())) return identity.reason();
        if (review.inventory().needsSeasonConfirmation()) return "未标明季度，无法确认目标季";
        if (!"PASS".equals(identity.result())) return "无法确认作品名称";
        if (target.season() != null) {
            if (inventory.expected() == null) return "未取得 TMDB 本季集数";
            if (inventory.files().stream().anyMatch(file -> file.episode() != null && file.episode() > inventory.expected()))
                return "文件集号超出目标季范围";
            int pending = review.inventory().pending().size();
            if (pending > 0) return pending + " 个视频未识别集号，无法确认齐集";
            if ("PASS".equals(review.result().verdict())) {
                var missing = missing(inventory);
                if (!missing.isEmpty()) return missingReason(missing);
            }
        }
        return "PASS".equals(review.result().verdict()) ? null : review.evidence().reason();
    }

    boolean hasSeasonContent(TorrentFileTable table) {
        return table.files().stream().anyMatch(file -> !rename.isSubtitle(file.path())
                && !tags.explicitSeasonTags(file.path()).isEmpty());
    }

    public Assessment assess(ReleaseTarget target, List<String> sourceTitles, TorrentFileTable table) {
        var shared = review(target, sourceTitles, table, Map.of());
        for (String title : sourceTitles) {
            String conflict = target.conflict(title);
            if (conflict != null) return assessment("UNSUITABLE", conflict + "；保留来源冲突证据", table, null, null, false, false, List.of());
            List<String> declared = tags.explicitSeasonTags(title);
            if (target.season() != null && !declared.isEmpty() && !declared.contains("S%02d".formatted(target.season())))
                return assessment("UNSUITABLE", "发布季编号与目标季冲突", table, null, null, false, false, List.of());
        }
        String rootConflict = target.conflict(table.rootName());
        if (rootConflict != null) return assessment("UNSUITABLE", rootConflict, table, null, null, false, false, List.of());
        if (target.season() == null && (sourceTitles.stream().anyMatch(title -> !tags.explicitSeasonTags(title).isEmpty())
                || !tags.explicitSeasonTags(table.rootName()).isEmpty()
                || hasSeasonContent(table))) {
            return assessment("UNSUITABLE", "来源或文件表明确为季度内容，与目标电影身份冲突", table, null, null, false, false, List.of());
        }
        var mappedEpisodes = shared.result().entries().stream()
                .filter(entry -> entry.episode() != null && "VIDEO".equals(entry.kind()))
                .collect(Collectors.toMap(entry -> entry.sourcePath(), entry -> entry.episode(), (a, b) -> a));
        if (target.season() != null && (target.matchesJoinedSeriesTitles(table.rootName())
                || sourceTitles.stream().anyMatch(target::matchesJoinedSeriesTitles)
                || table.files().stream().anyMatch(file -> target.matchesJoinedSeriesTitles(
                        file.path().substring(file.path().lastIndexOf('/') + 1)))))
            return assessment("NEEDS_PROCESSING", "连写别名对应单集，请按分集选择入库", table, null, null, false, false, List.of());
        var retained = shared.result().entries().stream().filter(entry -> "RETAIN".equals(entry.kind()))
                .map(entry -> entry.sourcePath()).collect(Collectors.toSet());
        boolean identity = target.matches(table.rootName());
        Set<Integer> rootSeasons = seasons(table.rootName());
        List<TorrentFileTable.Entry> main = new ArrayList<>();
        Set<Integer> episodes = new HashSet<>();
        Set<String> resolutions = new LinkedHashSet<>();
        boolean relativeNumbering = false;
        boolean requiresEpisodePlan = false;
        boolean unknown = false;
        boolean otherSeason = false;
        boolean duplicate = false;
        boolean preview = false;
        boolean camera = false;
        boolean unallowed = false;
        boolean missingQuality = false;
        for (var file : table.files()) {
            String name = file.path().substring(file.path().lastIndexOf('/') + 1);
            if (!rename.isVideo(name) || file.sizeBytes() == 0 || rename.isPromotionalVideo(name, file.sizeBytes())) continue;
            if (retained.contains(file.path())) {
                if (target.season() != null && target.expectedEpisodes() == null && !isAuxiliaryVideo(file.path()))
                    unknown = true;
                continue;
            }
            if (target.season() == null && !rename.isMovieFeatureVideo(name, file.sizeBytes())) continue;
            String relative = file.path().startsWith(table.rootName() + "/") ? file.path().substring(table.rootName().length() + 1) : file.path();
            if (target.season() == null) {
                boolean extended = MovieReleaseTitle.matchesExtendedEdition(target, name)
                        && sourceTitles.stream().anyMatch(title -> MovieReleaseTitle.declaresExtendedEdition(target, title));
                if (AUXILIARY_DIRECTORY.matcher(relative).find()
                        || rename.isMovieExtra(extended ? MovieReleaseTitle.withoutEdition(name) : name)) continue;
                identity |= extended;
            } else if (isAuxiliaryVideo(relative) && !mappedEpisodes.containsKey(file.path())) continue;
            if (target.conflict(name) != null) return assessment("UNSUITABLE", "包内正片存在明确作品/年份冲突", table, null, null, false, false, List.of());
            identity |= target.matches(name);
            Set<Integer> localSeasons = seasons(relative);
            Set<Integer> fileSeasons = localSeasons.isEmpty() ? rootSeasons : localSeasons;
            if (target.season() != null) {
                if (!fileSeasons.isEmpty() && !fileSeasons.contains(target.season())) { otherSeason = true; continue; }
                if (fileSeasons.size() > 1 || fileSeasons.isEmpty() && target.season() != 1) { unknown = true; continue; }
                var planned = rename.seriesVideo(name, target.titles().get(0), target.season(),
                        target.titles().size() > 1 ? target.titles().get(1) : target.titles().get(0));
                Integer episode = mappedEpisodes.get(file.path());
                if (episode == null || episode < 1 || target.expectedEpisodes() != null && episode > target.expectedEpisodes()) {
                    unknown = true;
                    continue;
                }
                // 旧自动整理无法执行的映射必须走暂存复核，实收清单重算相同的季集证据。
                if (planned.isEmpty() || !episode.equals(planned.get().episodeNumber())) {
                    if (!SeriesEpisodeEvidence.requiresCatalog(name)) {
                        unknown = true;
                        continue;
                    }
                    requiresEpisodePlan = true;
                }
                if (!episodes.add(episode)) duplicate = true;
                relativeNumbering |= episode == 1
                        || Pattern.compile("(?i)(?:s\\d{1,2}e|\\d{1,2}x)\\d").matcher(name).find();
            }
            main.add(file);
            preview |= ReleaseVersion.isPreview(name);
            camera |= ReleaseVersion.isCamera(name);
            List<String> quality = tags.parse(name).resolutionTags();
            if (quality.isEmpty()) quality = tags.parse(table.rootName()).resolutionTags();
            if (quality.isEmpty()) quality = sourceTitles.stream().flatMap(title -> tags.parse(title).resolutionTags().stream()).distinct().toList();
            if (quality.isEmpty()) missingQuality = true;
            else if (quality.stream().noneMatch(target.qualities()::contains)) unallowed = true;
            resolutions.addAll(quality);
        }
        if (!identity) return assessment("UNVERIFIED", "文件表尚不能确认作品身份", table, null, null, false, false, List.of());
        if (target.season() != null && target.season() > 1 && !main.isEmpty() && !relativeNumbering) unknown = true;
        preview |= sourceTitles.stream().anyMatch(ReleaseVersion::isPreview) || ReleaseVersion.isPreview(table.rootName());
        camera |= sourceTitles.stream().anyMatch(ReleaseVersion::isCamera) || ReleaseVersion.isCamera(table.rootName());
        if (camera) return assessment("UNSUITABLE", "目标正片存在明确枪版声明", table, null, null, preview, true, List.copyOf(resolutions));
        if (main.isEmpty()) return assessment(unknown ? "NEEDS_PROCESSING" : "UNSUITABLE",
                unknown ? "包含作品内容，但编号/季度尚需映射，当前整理不能执行" : "文件表未发现本次目标正片", table, null, null, preview, false, List.copyOf(resolutions));
        long bytes = main.stream().mapToLong(TorrentFileTable.Entry::sizeBytes).sum();
        if (unallowed) return assessment("UNSUITABLE", "目标文件声明画质不在既有允许范围内", table, bytes, main.size(), preview, false, List.copyOf(resolutions));
        if (target.season() != null && target.expectedEpisodes() != null && episodes.size() != target.expectedEpisodes())
            return assessment("NEEDS_PROCESSING", "目标季正片未齐，不能自动整季入库", table, bytes, main.size(), preview, false, List.copyOf(resolutions));
        if (unknown || duplicate || otherSeason || target.season() == null && main.size() != 1) {
            return assessment("NEEDS_PROCESSING", "包含目标，但有未知视频、跨季或重复版本；现有整包整理不能安全执行", table, bytes, main.size(), preview, false, List.copyOf(resolutions));
        }
        if ("STOP".equals(shared.result().verdict()))
            return assessment("NEEDS_PROCESSING", shared.evidence().reason(), table, bytes, main.size(), preview, false, List.copyOf(resolutions));
        if (missingQuality) return assessment("UNVERIFIED", "目标范围已识别，画质声明尚未取得", table, bytes, main.size(), preview, false, List.copyOf(resolutions));
        if (target.season() == null && target.year() != null && !target.declaresYear(table.rootName())
                && sourceTitles.stream().noneMatch(target::declaresYear)
                && main.stream().noneMatch(file -> target.declaresYear(file.path()))) {
            return assessment("UNVERIFIED", "目标文件已识别，发行年份待核对", table, bytes, main.size(), preview, false, List.copyOf(resolutions));
        }
        var accepted = assessment("RECOMMENDABLE", "文件表目标范围可由现有整理执行；画质/版本/字幕为名称声明，非媒体检测"
                + (preview ? "；含允许的尝鲜/抢先版本" : ""), table, bytes, main.size(), preview, false, List.copyOf(resolutions));
        return new Assessment(accepted.evidence(), accepted.resolutions(),
                requiresEpisodePlan || shared.result().entries().stream().anyMatch(entry -> "RETAIN".equals(entry.kind())));
    }

    /** 共享正片边界，全集覆盖核验不能把花絮、特典或 sample 当作正片。 */
    public boolean isAuxiliaryVideo(String relativePath) {
        String name = relativePath.substring(relativePath.lastIndexOf('/') + 1);
        return AUXILIARY_DIRECTORY.matcher(relativePath).find() || rename.isNonFeatureVideo(name);
    }

    private Assessment assessment(String status, String reason, TorrentFileTable table, Long bytes, Integer files,
            boolean preview, boolean camera, List<String> resolutions) {
        return new Assessment(new ReleaseFileEvidence(status, reason, table.totalBytes(), bytes, files, preview, camera), resolutions);
    }

    private Set<Integer> seasons(String text) {
        Set<Integer> result = new LinkedHashSet<>();
        for (String tag : tags.explicitSeasonTags(text)) result.add(Integer.parseInt(tag.substring(1)));
        return result;
    }

    public record Assessment(ReleaseFileEvidence evidence, List<String> resolutions, boolean isolationRequired) {
        public Assessment(ReleaseFileEvidence evidence, List<String> resolutions) {
            this(evidence, resolutions, false);
        }
    }
}
