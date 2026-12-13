package com.medianexus.orchestrator.service;

import com.medianexus.orchestrator.integration.javdb.JavdbEdition;
import com.medianexus.orchestrator.service.ManualIngestPlanner.Check;
import com.medianexus.orchestrator.service.MovieSeriesFileRenameService.RenameResult;
import com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.Entry;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** 一次手动发布的文件判定。受理文件表与实收目录使用同一套季集、身份和取舍规则。 */
final class ManualReleaseFiles {
    record Result(List<Entry> entries, List<Check> checks, String verdict) {}
    private record File(int ordinal, String path, String name, long bytes) {
        Entry entry(String kind, String target, Integer episode, String reason) {
            return new Entry(ordinal, path, target, bytes, episode, kind, reason);
        }
    }
    private record Original(String name, String bytes) {}
    private static final Pattern CROSS = Pattern.compile("(?i)(?<![a-z0-9])(\\d{1,2})x\\d{1,3}(?![a-z0-9])");
    private static final Pattern NUMBER = Pattern.compile("(?i)^(\\d{1,3})(?:v\\d+)?(?:[._ -](?:chs|cht|zh[-_]?(?:cn|tw)|eng|en|ja|jpn|简体|繁体|简中|繁中))*\\.[a-z0-9]+$");
    private static final Pattern MULTIPLE = Pattern.compile("(?i)(?:s\\d{1,2}e|ep?|^|\\[)\\d{1,3}(?:[ ._-]*(?:e|ep)|[-~+&]\\s*(?:s\\d{1,2}e|ep?)?)\\d{1,3}(?![a-z0-9])");
    private static final Pattern PROMOTION = Pattern.compile("(?i)^(?:广告|廣告|推广|推廣|宣传|推广说明|广告说明|更多(?:无水印)?(?:高清|高品质)?资源请访问\\s*www\\.[a-z0-9-]+(?:\\.[a-z0-9-]+)+|advertisement|promo|ads?)(?:[._ -]*\\d+)?\\.(?:txt|url|html?|jpg|png)$");
    private static final Pattern GROUP_SITE = Pattern.compile("(?i)^([a-z0-9]{3,63})\\.(?:com|net|org|top|tv|cc)\\.txt$");
    private static final Pattern SAMPLE = Pattern.compile("(?i)^(?:sample|trailer|ncop|nced|pv|预告片|花絮)\\d*\\.[a-z0-9]+$");
    private static final Pattern NAMED_RELEASE = Pattern.compile("(?i)^(.+?)[ ._-]+(?:S(?:eason)?[ ._-]*\\d{1,2}(?:E\\d{1,3})?|(?:19|20)\\d{2})(?!\\d)");
    private final MovieSeriesFileRenameService rename;
    private final ReleaseTitleTagParser tags;
    private final ReleaseTarget target;
    private final String fileTitle;
    private final boolean adult;
    private final boolean series;
    private final String adultCode;
    private final Set<String> identity = new LinkedHashSet<>();
    private final Set<String> conflicts = new LinkedHashSet<>();
    private final Set<String> episodeConflicts = new LinkedHashSet<>();
    private final Map<Original, Integer> expected = new HashMap<>();
    private final Set<String> paths = new HashSet<>();
    private final Set<String> names = new HashSet<>();
    private final Map<Integer, RenameResult> videos = new HashMap<>();
    private final Set<Integer> duplicateVideos = new HashSet<>();
    private final List<File> subtitles = new ArrayList<>();
    private final List<File> sites = new ArrayList<>();
    private final List<Entry> entries = new ArrayList<>();
    private final Map<String, Integer> assignments = new HashMap<>();
    private final Map<String, String> pending = new HashMap<>();
    private static final Pattern MERGED_EPISODES = Pattern.compile(
            "(?i)(?:^|[^0-9])(?:第|ep?)?\\d{1,3}\\s*(?:[-~～至–+&]|、)\\s*(?:第|ep?)?\\d{1,3}(?!\\d)(?:集|话|話|[ ._\\[\\]】)]|$)");
    private static final Pattern SPECIAL_SEASON = Pattern.compile("(?i)(?<![a-z0-9])s(?:eason)?[ ._-]*0{1,2}(?!\\d)|第\\s*0+\\s*季");
    private static final Pattern MARKED_EPISODE = Pattern.compile("(?i)(?<![a-z0-9])s\\d{1,2}e(\\d{1,3})(?![a-z0-9])");
    private static final Pattern SERIES_PROMO = Pattern.compile(
            "(?i)^(?:[【\\[])?(?:广告|廣告|推广|推廣|宣传|广告说明|推广说明|官网推广图|站点二维码|网站二维码|更多(?:高清|无水印)?(?:剧集|影视|电影|资源)(?:打包)?下载请访问(?:官网)?|扫码关注|关注公众号|更多资源请访问|最新资源下载|本站发布页|永久发布地址|advertisement|promo|ads?)(?:[】\\]]|[ ._：:！!-])*(?:\\d+|(?:https?[:：])?www\\.[\\w.-]+)?\\.(?:txt|url|html?|jpe?g|png|webp|gif|pdf|docx?|mp4|mkv|avi|mov|ts)$");
    private boolean choosing;
    private boolean interactive;
    private boolean overrideIdentity;
    private final Set<String> identityConflicts = new LinkedHashSet<>();
    private final Set<Integer> omitted = new HashSet<>();
    private boolean seasonDeclared;
    private boolean explicitTargetSeason;
    private boolean includesSpecial;
    private final Set<String> bonusFiles = new HashSet<>();
    private static final Pattern HALF_EPISODE = Pattern.compile("^(.+?)\\s+-\\s+(\\d{1,3})\\.5(?=[ ._(\\[])");
    private int offset;
    private static final Pattern CREDIT = Pattern.compile("(?i)(?:^|[ ._\\-])NC(?:OP|ED)[ ._\\-]*[0-9]{0,2}(?=$|[ ._\\[(-])");
    private static final Pattern ABSOLUTE = Pattern.compile("^(.+?)\\s+-\\s+(\\d{1,3})(?=[ ._(\\[])");
    private static final Pattern ORDINAL_EPISODE = Pattern.compile("(?i)\\d{1,2}(?:st|nd|rd|th)[ ._-]+season[ ._]+-[ ._]+(\\d{1,3})(?=[ ._(\\[])");

    private boolean credit(String path) {
        return interactive && series && ReleaseFileAssessment.AUXILIARY_DIRECTORY.matcher(path).find()
                && !MARKED_EPISODE.matcher(path).find()
                && CREDIT.matcher(path.substring(path.lastIndexOf('/') + 1)).find();
    }

    void prepareEpisodes(List<String> paths) {
        if (!interactive || target.expectedEpisodes() == null) return;
        if (includesSpecial) identifySpecials(paths);
        if (explicitTargetSeason && target.priorEpisodes() > 0 && recognized() && !identityConflict())
            identifyAbsoluteRange(paths);
    }

    private void identifySpecials(List<String> paths) {
        var regular = new HashSet<Integer>();
        var extras = new HashSet<String>();
        for (String path : paths) {
            String name = path.substring(path.lastIndexOf('/') + 1);
            if (!rename.isVideo(name) || credit(path)) continue;
            var extra = HALF_EPISODE.matcher(name);
            if (extra.find() && target.matches(extra.group(1)) && Integer.parseInt(extra.group(2)) > 0
                    && Integer.parseInt(extra.group(2)) <= target.expectedEpisodes()) extras.add(name);
            else {
                var parsed = episode(name);
                if (parsed == null || parsed.episodeNumber() < 1 || parsed.episodeNumber() > target.expectedEpisodes()
                        || !regular.add(parsed.episodeNumber())) return;
            }
        }
        if (regular.size() == target.expectedEpisodes()) bonusFiles.addAll(extras);
    }

    // Require a complete, unique absolute range backed by the catalog and a season declaration.
    private void identifyAbsoluteRange(List<String> paths) {
        Set<Integer> seen = new HashSet<>();
        for (String path : paths) {
            String name = path.substring(path.lastIndexOf('/') + 1);
            if (!rename.isVideo(name) || credit(path)) continue;
            var match = ABSOLUTE.matcher(name);
            if (HALF_EPISODE.matcher(name).find() || !match.find() || !target.matches(match.group(1)) || !tags.explicitSeasonTags(name).isEmpty()) return;
            int local = Integer.parseInt(match.group(2)) - target.priorEpisodes();
            if (local < 1 || local > target.expectedEpisodes() || !seen.add(local)) return;
        }
        if (seen.size() == target.expectedEpisodes()) offset = target.priorEpisodes();
    }

    void previewSeries() { interactive = true; }
    void selectSeries(boolean override) {
        interactive = choosing = true;
        overrideIdentity = override;
        seasonDeclared = true;
    }
    private void identityConflict(String reason) {
        if (!interactive) conflict(reason);
        else if (!overrideIdentity) identityConflicts.add(reason);
    }
    boolean identityConflict() { return !identityConflicts.isEmpty(); }
    boolean recognized() { return !identity.isEmpty() || overrideIdentity; }
    String unsafeReason() { return String.join("；", conflicts); }

    private boolean hasTable;
    private boolean collision;

    static String fileKey(String path, long bytes) {
        String name = path.substring(path.lastIndexOf('/') + 1);
        return java.util.UUID.nameUUIDFromBytes((name + "\0" + bytes).getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
    }

    void assign(String key, Integer episode) {
        if (episode == null || episode <= 0 || assignments.putIfAbsent(key, episode) != null)
            conflict("手动匹配集号无效或重复");
    }

    Map<String, String> pending() { return Map.copyOf(pending); }
    boolean seasonDeclared() { return seasonDeclared; }

    ManualReleaseFiles(MovieSeriesFileRenameService rename, ReleaseTitleTagParser tags, ReleaseTarget target,
                       String category, String fileTitle) {
        this.rename = rename;
        this.tags = tags;
        this.target = target;
        this.fileTitle = fileTitle;
        adult = "ADULT".equals(category);
        series = "TV".equals(category) || "ANIME".equals(category);
        if (series && target.season() == null) episodeConflicts.add("缺少目标季度");
        adultCode = adult ? JavdbEdition.parse(fileTitle).map(JavdbEdition::code).orElse(null) : null;
        if (adult && "OTHER".equalsIgnoreCase(fileTitle)) identity.add("无番号分类");
        else if (adult && adultCode == null) conflict("未能确定唯一目标番号");
    }

    static boolean isNumberOnly(String title) {
        return NUMBER.matcher(title).matches()
                || title.matches("(?i)(?:s(?:eason)?[ ._-]?\\d{1,2})?(?:e(?:p)?[ ._-]?)?\\d{1,3}(?:\\.(?:mkv|mp4|avi|ts))?");
    }

    void conflict(String reason) {
        conflicts.add(reason);
    }

    private String seasonEvidence(String text, String normalized) {
        var matches = Pattern.compile("(?i)(?:s(?:eason)?[ ._-]*[0-9]{1,3}|第[ 一二三四五六七八九十百0-9]+季|[0-9]{1,2}x[0-9]{1,3})").matcher(text);
        while (matches.find()) {
            String token = matches.group();
            if (tags.explicitSeasonTags(token).contains(normalized) || token.equalsIgnoreCase(normalized))
                return "「" + token + "」";
        }
        return "（识别为 " + normalized + "）";
    }

    void declaration(String text, String source) {
        if (text == null || text.isBlank()) return;
        if (adult) {
            if (adultCode != null) JavdbEdition.parse(text).ifPresent(edition -> {
                if (adultCode.equals(edition.code())) identity.add(source);
                else conflict(source + "番号与目标不符");
            });
            return;
        }
        if (interactive && SPECIAL_SEASON.matcher(text).find()) conflict(source + "标注特别篇，不能作为正季入库");
        if (series && (source.equals("发布标题") || source.equals("发布根目录") || source.equals("受理标题"))
                && text.matches("(?i).*\\+\\s*specials?\\b.*")) includesSpecial = true;
        if (ReleaseVersion.isCamera(text)) conflict(source + "含明确枪版声明");
        String reason = target.conflict(text);
        if (reason != null) identityConflict(source + "中" + reason);
        for (String season : tags.explicitSeasonTags(text)) {
            if (!series) conflict(source + "明确为季度内容，与目标电影冲突");
            else if (!Integer.valueOf(season.substring(1)).equals(target.season()))
                identityConflict(source + seasonEvidence(text, season) + "标注第 " + Integer.parseInt(season.substring(1)) + " 季，与目标第 " + target.season() + " 季冲突");
            else explicitTargetSeason = seasonDeclared = true;
        }
        if (series) {
            var cross = CROSS.matcher(text);
            while (cross.find()) {
                if (!Integer.valueOf(cross.group(1)).equals(target.season())) identityConflict(source + "「" + cross.group() + "」与目标第 " + target.season() + " 季冲突");
                else seasonDeclared = true;
            }
        }
        if (interactive && (source.equals("发布标题") || source.equals("受理标题"))
                && !target.matchesSeriesRelease(text) && !tags.explicitSeasonTags(text).isEmpty()
                && indexerVariant(text)) return;
        if (interactive ? target.matchesSeriesRelease(text) : target.matches(text)) identity.add(source);
        else if (interactive && (source.equals("发布标题") || source.equals("受理标题"))
                && !target.possiblyRelated(text) && !isNumberOnly(text) && !"全集".equals(text.strip())) identityConflict(source + "与目标作品不符");
        else {
            var named = NAMED_RELEASE.matcher(text);
            if (named.find() && !target.matches(named.group(1)) && !named.group(1).matches("(?i)(?:season|s|ep?|\\d+|video|disc|cd|part|s\\d{1,2}e\\d{1,3})"))
                identityConflict(source + "标注的作品名称与目标不符");
        }
    }

    // These variants do not establish identity. The original title, root or filenames must match independently.
    private boolean indexerVariant(String text) {
        if (text.matches("^[0-9]{1,3}[A-Za-z].*") && target.matchesSeriesRelease(text.replaceFirst("^[0-9]+", "")))
            return true;
        var named = NAMED_RELEASE.matcher(text);
        if (!named.find()) return false;
        String declared = ReleaseTarget.comparable(named.group(1));
        if (!declared.matches("[a-z]+(?: [a-z]+){3,}")) return false;
        return target.titles().stream().map(ReleaseTarget::comparable)
                .anyMatch(alias -> !alias.equals(declared) && alias.replaceFirst(" (?:a|an|the) ", " ").equals(declared));
    }

    void expect(String path, String bytes) {
        hasTable = true;
        expected.merge(new Original(path.substring(path.lastIndexOf('/') + 1), bytes), 1, Integer::sum);
    }

    void invalid(String path, long bytes, String reason) {
        entries.add(new Entry(entries.size() + 1, path, null, bytes, null, "UNKNOWN", reason));
    }

    void add(String path, String relative, long bytes) {
        String name = relative.substring(relative.lastIndexOf('/') + 1);
        if (!paths.add(path.toLowerCase(Locale.ROOT))) {
            invalid(path, bytes, "源路径重复");
            return;
        }
        if (hasTable && expected.merge(new Original(name, Long.toString(bytes)), -1, Integer::sum) < 0)
            conflict("实收文件名或字节数与受理文件表不符");
        var file = new File(entries.size() + 1, path, name, bytes);
        if (bytes > 0 && bonusFiles.contains(name)) {
            entries.add(file.entry("DISCARD", null, null, "整季正片已齐，排除发布标题声明的半集特典"));
            return;
        }
        if (bytes > 0 && rename.isVideo(name) && credit(relative)) {
            entries.add(file.entry("DISCARD", null, null, "附加目录中的无字幕片头或片尾"));
            return;
        }
        if (interactive && (SERIES_PROMO.matcher(name).matches() || rename.isSeriesSiteAttachment(name))
                || PROMOTION.matcher(name).matches() || rename.isPromotionalVideo(name, bytes)
                || rename.isVideo(name) && SAMPLE.matcher(name).matches() && !target.matches(name)) {
            entries.add(file.entry("DISCARD", null, null, "明确的推广或预告附件"));
            return;
        }
        if (bytes > 0 && bytes <= 64 * 1024 && relative.contains("/") && GROUP_SITE.matcher(name).matches()) {
            sites.add(file);
        }
        if (bytes <= 0 || !rename.isVideo(name) && !rename.isSubtitle(name)) {
            invalid(path, bytes, "文件内容或用途未判明，保留原件");
            return;
        }
        String[] segments = relative.split("/");
        for (int i = 0; i < segments.length - 1; i++) declaration(segments[i], "下载目录");
        declaration(name, rename.isVideo(name) ? "视频文件名" : "字幕文件名");
        if (rename.isSubtitle(name)) {
            subtitles.add(file);
            entries.add(null); // 字幕可能排在对应视频之前，保留清单中的原编号。
            return;
        }
        if (series && ReleaseFileAssessment.AUXILIARY_DIRECTORY.matcher(relative).find()
                || rename.isNonFeatureVideo(name) || !series && !rename.isMovieFeatureVideo(name, bytes)) {
            invalid(path, bytes, "无法判明为正片，保留原视频");
            return;
        }
        RenameResult video;
        if (series) {
            if (MULTIPLE.matcher(name).find() || interactive && MERGED_EPISODES.matcher(name).find()) {
                invalid(path, bytes, "包含多个集号或季度不符");
                return;
            }
            video = episode(name);
            if (video == null && interactive) {
                var marked = MARKED_EPISODE.matcher(name);
                if (marked.find()) video = rename.assignedVideo(name, fileTitle, target.season(), Integer.parseInt(marked.group(1)));
            }
            if (choosing) {
                Integer selected = assignments.remove(fileKey(name, bytes));
                if (selected == null) {
                    if (video != null) omitted.add(video.episodeNumber());
                    entries.add(file.entry("DISCARD", null, null, "本次未选择的视频"));
                    return;
                }
                if (video != null && !selected.equals(video.episodeNumber()))
                    conflict("已识别集号不能改为其他集");
                video = rename.assignedVideo(name, fileTitle, target.season(), selected);
            }
            if (video == null && target.season() != null) {
                String key = fileKey(name, bytes);
                Integer chosen = assignments.remove(key);
                if (chosen != null) video = rename.assignedVideo(name, fileTitle, target.season(), chosen);
                else pending.put(path, key);
            }
            if (video == null) {
                episodeConflicts.add("视频集号无法唯一确定");
                invalid(path, bytes, "无法唯一对应本季集号");
                return;
            }
        } else if (adult || target.year() == null) {
            String base = rename.seriesFolderName(adult && "OTHER".equalsIgnoreCase(fileTitle)
                    ? name.substring(0, name.lastIndexOf('.')) : fileTitle);
            if (adult && JavdbEdition.isLtx(name) && !JavdbEdition.isLtx(base)) base += "-LTX";
            if (!adult && !rename.qualityFull(name).isBlank()) base += " " + rename.qualityFull(name);
            video = new RenameResult(null, null, base, base + name.substring(name.lastIndexOf('.')));
        } else {
            video = rename.movieVideo(name, fileTitle, target.year());
        }
        if (videos.putIfAbsent(video.episodeNumber(), video) != null) {
            duplicateVideos.add(video.episodeNumber());
            episodeConflicts.add(series ? "第 " + video.episodeNumber() + " 集有多个版本" : "存在多个候选正片，不能自动择优");
        }
        entries.add(keep(file, "VIDEO", video.fileName(), video.episodeNumber(), series ? "按目标季和集号命名" : "正片候选"));
    }

    private RenameResult episode(String name) {
        if (target.season() == null || MULTIPLE.matcher(name).find()) return null;
        var absolute = ABSOLUTE.matcher(name);
        if (offset > 0 && absolute.find() && Integer.parseInt(absolute.group(2)) > offset)
            return rename.assignedVideo(name, fileTitle, target.season(), Integer.parseInt(absolute.group(2)) - offset);
        var ordinal = ORDINAL_EPISODE.matcher(name);
        if (interactive && ordinal.find() && Integer.parseInt(ordinal.group(1)) > 0)
            return rename.assignedVideo(name, fileTitle, target.season(), Integer.parseInt(ordinal.group(1)));
        var number = NUMBER.matcher(name);
        if (number.matches()) name = "E" + number.group(1) + name.substring(name.lastIndexOf('.'));
        for (String alias : target.titles()) {
            var result = rename.seriesVideo(name, fileTitle, target.season(), alias);
            if (result.isPresent()) return result.get();
        }
        return null;
    }

    private Entry keep(File file, String kind, String targetName, Integer episode, String reason) {
        if (targetName.isBlank() || targetName.startsWith(".") && targetName.indexOf('.', 1) < 0)
            return file.entry("UNKNOWN", null, episode, "无法形成有效的目标文件名");
        if (!names.add(targetName.toLowerCase(Locale.ROOT))) collision = true;
        return file.entry(kind, targetName, episode, reason);
    }

    private Entry subtitle(File file) {
        String name = file.name();
        RenameResult detected = series ? episode(name.substring(0, name.lastIndexOf('.')) + ".mkv") : null;
        RenameResult video = videos.get(detected == null ? null : detected.episodeNumber());
        if (video == null && detected != null && omitted.contains(detected.episodeNumber()))
            return file.entry("DISCARD", null, null, "对应视频本次未选择");
        if (video == null || duplicateVideos.contains(video.episodeNumber()))
            return file.entry("UNKNOWN", null, null, "字幕无法唯一对应正片");
        var normalized = SubtitleFilenamePlanner.automaticName(video.baseName(), name);
        return keep(file, "SUBTITLE", normalized.orElse(name), video.episodeNumber(),
                normalized.isPresent() ? "与对应正片同名，保留字幕语言" : "保留原字幕名称和版本标记");
    }

    // 仅认定同目录正片和发布目录都标注了该发布组的小型站点附件。
    private boolean groupSite(File file) {
        String parent = file.path().substring(0, file.path().lastIndexOf('/'));
        String suffix = "-" + file.name().substring(0, file.name().indexOf('.')).toLowerCase(Locale.ROOT);
        if (!parent.toLowerCase(Locale.ROOT).endsWith(suffix)) return false;
        boolean matched = false;
        for (var entry : entries) {
            if (!"VIDEO".equals(entry.kind())) continue;
            String video = entry.sourcePath();
            if (!video.startsWith(parent + "/") || video.lastIndexOf('/') != parent.length()) continue;
            if (!video.substring(0, video.lastIndexOf('.')).toLowerCase(Locale.ROOT).endsWith(suffix)) return false;
            matched = true;
        }
        return matched;
    }

    Result finish() {
        if (!assignments.isEmpty()) conflict("指定文件已变化或集号已识别，请重新匹配");
        for (File file : subtitles) entries.set(file.ordinal() - 1, subtitle(file));
        for (var file : sites) {
            if (groupSite(file)) entries.set(file.ordinal() - 1,
                    file.entry("DISCARD", null, null, "与目录及正片发布组一致的站点推广文本"));
        }
        if (expected.values().stream().anyMatch(count -> count != 0)) conflict("受理文件表与实收清单不一致");
        long unknown = entries.stream().filter(entry -> "UNKNOWN".equals(entry.kind())).count();
        long discarded = entries.stream().filter(entry -> "DISCARD".equals(entry.kind())).count();
        long keptSubtitles = entries.stream().filter(entry -> "SUBTITLE".equals(entry.kind())).count();
        boolean ambiguous = !recognized() || series && !seasonDeclared && !Integer.valueOf(1).equals(target.season());
        String identityReason = identity.isEmpty() ? "未找到明确对应目标的作品声明" : String.join("、", identity) + "与目标匹配";
        if (series && !seasonDeclared) identityReason += "，未明确标注季度";
        var reasons = new LinkedHashSet<>(conflicts);
        reasons.addAll(identityConflicts);
        var checks = List.of(
                new Check("identity", series ? "作品与季度" : "作品身份", !reasons.isEmpty() ? "CONFLICT" : ambiguous ? "WARN" : "PASS",
                        reasons.isEmpty() ? identityReason : String.join("；", reasons)),
                new Check("episodes", series ? "集号覆盖" : "正片数量", episodeConflicts.isEmpty() ? "PASS" : "CONFLICT",
                        episodeConflicts.isEmpty() ? (series ? "识别到 " + videos.size() + " 个不同集号" : "识别到 " + videos.size() + " 部正片")
                                : String.join("；", episodeConflicts)),
                new Check("keep", "保留正片与字幕", videos.isEmpty() || collision ? "CONFLICT" : "PASS",
                        videos.isEmpty() ? "未找到可发布正片" : collision ? "整理后的文件名重复，不能覆盖" : videos.size() + " 个视频、" + keptSubtitles + " 份字幕"),
                new Check("extra", "无关文件", unknown > 0 ? "CONFLICT" : "PASS",
                        "明确无关 " + discarded + " 项" + (unknown > 0 ? "，另有 " + unknown + " 项未判明，保留原目录" : "")));
        boolean stop = checks.stream().anyMatch(check -> "CONFLICT".equals(check.result()));
        return new Result(List.copyOf(entries), checks, stop ? "STOP" : ambiguous ? "CONFIRM" : "PASS");
    }
}
