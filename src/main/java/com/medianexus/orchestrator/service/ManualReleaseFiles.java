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
    // 仅定义可以原地封存的范围，不推断内容可信，也不授予打开或清理权限。
    private static final Pattern DETACHED = Pattern.compile("(?i).+\\.(?:txt|nfo|sfv|docx?|jpe?g|png|gif|webp)$");
    private static final Pattern UNSAFE_PATH = Pattern.compile(
            "(?:^|/)(?:\\.{1,2}|\\s[^/]*|[^/]*\\s)(?:/|$)|^/|//|[\\\\:\\p{Cc}\\p{Cf}]"
            + "|(?i)\\.(?:exe|bat|cmd|msi|scr|pif|lnk|url|desktop|sh|ps1|js|vbs|hta|html?|jar|dll|apk|app|iso|zip|rar|7z|tar|gz)(?:[ .]|$)");
    private static final Pattern SAMPLE = Pattern.compile("(?i)^(?:sample|trailer|ncop|nced|pv|预告片|花絮)\\d*\\.[a-z0-9]+$");
    private static final Pattern NAMED_RELEASE = Pattern.compile("(?i)^(.+?)[ ._-]+(?:S(?:eason)?[ ._-]*\\d{1,2}(?:E\\d{1,3})?|(?:19|20)\\d{2})(?!\\d)");
    private final MovieSeriesFileRenameService rename;
    private final ReleaseTitleTagParser tags;
    private final ReleaseTarget target;
    private final String fileTitle;
    private final boolean adult;
    private final boolean series;
    private boolean extendedEdition;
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

    // 仅限用途明确的附件。普通文档、半集特典、未选正片及其字幕均不在清理范围内。
    private static final Pattern SEASON_EXTRA = Pattern.compile(
            "(?i)^(?:(?:cover|poster|banner|folder|封面|海报|宣传图|二维码|扫码关注)[ ._-]*[0-9]*\\.(?:jpe?g|png|webp|gif)"
            + "|(?:read[ _-]?me|说明|下载说明|使用说明|资源说明|网址|官网|网站|link|website|www\\.[a-z0-9.-]+)\\.(?:txt|url|nfo|docx?|pdf))$");
    private static final Pattern EXTRA_VIDEO = Pattern.compile(
            "(?i)^(?:trailer|预告片?|ncop|nced|pv)[ ._-]*[0-9]{0,2}\\.[a-z0-9]+$");
    private final Set<Integer> removable = new HashSet<>();
    private final List<Entry> entries = new ArrayList<>();
    private final Map<String, Integer> assignments = new HashMap<>();
    private final Map<String, String> pending = new HashMap<>();
    private static final Pattern MERGED_EPISODES = Pattern.compile(
            "(?i)(?:^|[^0-9])(?:第|ep?)?\\d{1,3}\\s*(?:[-~～至–+&]|、)\\s*(?:第|ep?)?\\d{1,3}(?!\\d)(?:集|话|話|[ ._\\[\\]】)]|$)");
    private static final Pattern SPECIAL_SEASON = Pattern.compile("(?i)(?<![a-z0-9])s(?:eason)?[ ._-]*0{1,2}(?!\\d)|第\\s*0+\\s*季");
    private static final Pattern MARKED_EPISODE = Pattern.compile("(?i)(?<![a-z0-9])s\\d{1,2}e(\\d{1,3})(?![a-z0-9])");
    private static final Pattern SERIES_PROMO = Pattern.compile(
            "(?i)^(?:[【\\[])?(?:广告|廣告|推广|推廣|宣传|广告说明|推广说明|官网推广图|站点二维码|网站二维码|更多(?:高清|无水印)?(?:剧集|影视|电影|资源)(?:打包)?下载请访问(?:官网)?|扫码关注|关注公众号|更多资源请访问|最新资源下载|本站发布页|永久发布地址|advertisement|promo|ads?)(?:[】\\]]|[ ._：:！!-])*(?:\\d+|(?:https?[:：])?www\\.[\\w.-]+)?\\.(?:txt|url|html?|jpe?g|png|webp|gif|pdf|docx?|mp4|mkv|avi|mov|ts)$");
    private static final Pattern SEASON_SIDECAR = Pattern.compile("(?i).+\\.(?:txt|url|jpe?g|png|gif|webp|bmp|avif)$");
    private final Map<String, String> selectedNames = new HashMap<>();
    private final Set<String> repeatedNames = new HashSet<>();
    private final Set<String> originalVideos = new HashSet<>();
    private final Set<String> warnings = new LinkedHashSet<>();
    private boolean receiving;
    private boolean wholeSeason;
    private boolean choosing;
    private boolean interactive;
    private boolean overrideIdentity;
    private final Set<String> identityConflicts = new LinkedHashSet<>();
    private boolean seasonDeclared;
    private boolean explicitTargetSeason;
    private boolean includesSpecial;
    private final Set<String> bonusFiles = new HashSet<>();
    private static final Pattern HALF_EPISODE = Pattern.compile("^(.+?)\\s+-\\s+(\\d{1,3})\\.5(?=[ ._(\\[])");
    private int offset;
    private boolean absoluteAnime;

    void absoluteAnime() {
        absoluteAnime = true;
        if (target.priorEpisodes() <= 0 || target.expectedEpisodes() == null)
            invalidTable("无法核实连续编号对应的前季集数");
    }
    private static final Pattern CREDIT = Pattern.compile("(?i)(?:^|[ ._\\-])NC(?:OP|ED)[ ._\\-]*[0-9]{0,2}(?=$|[ ._\\[(-])");
    private static final Pattern ABSOLUTE = Pattern.compile("^(.+?)\\s+-\\s+(\\d{1,3})(?=[ ._(\\[])");
    private static final Pattern ORDINAL_EPISODE = Pattern.compile("(?i)\\d{1,2}(?:st|nd|rd|th)[ ._-]+season[ ._]+-[ ._]+(\\d{1,3})(?=[ ._(\\[])");

    private boolean credit(String path) {
        return series && ReleaseFileAssessment.AUXILIARY_DIRECTORY.matcher(path).find()
                && !MARKED_EPISODE.matcher(path).find()
                && CREDIT.matcher(path.substring(path.lastIndexOf('/') + 1)).find();
    }

    private static final Pattern SAMPLE_SUFFIX = Pattern.compile("(?i)[ ._-]+(?:sample|\\(sample\\)|\\[sample\\])(?=\\.[a-z0-9]+$)");
    private final Map<String, Integer> verifiedStems = new HashMap<>();
    private Set<String> independent = Set.of();
    private String makingOfPath;
    private String samplePath;
    private Set<String> movieNames = Set.of();
    private final List<String> releaseDeclarations = new ArrayList<>();
    private Map<String, String> seasonNames = Map.of();
    private final Set<Integer> joinedEpisodes = new HashSet<>();
    private boolean conflictingYear;
    private boolean catalogEpisode;

    boolean independentlyRetained(String path) { return independent.contains(path); }

    void prepareEpisodes(List<String> paths) {
        if (!adult) independent = PrimaryMediaLevel.independentFiles(paths, target, rename);
        if (receiving) {
            var receivedNames = new HashSet<String>();
            for (String path : paths) {
                String name = path.substring(path.lastIndexOf('/') + 1);
                if (!receivedNames.add(name)) repeatedNames.add(name);
            }
        }
        if (!series && !adult) {
            var movieVideos = paths.stream().filter(rename::isVideo).toList();
            makingOfPath = MovieReleaseTitle.pairedMakingOf(target, movieVideos);
            samplePath = MovieReleaseTitle.pairedSample(target, movieVideos);
            movieNames = paths.stream().map(path -> path.substring(path.lastIndexOf('/') + 1))
                    .collect(java.util.stream.Collectors.toSet());
        }
        if (series && target.expectedEpisodes() != null && explicitTargetSeason && recognized() && !identityConflict()) {
            seasonNames = SeriesEpisodeEvidence.completeSeason(paths, target, rename);
            if (seasonNames.isEmpty()) {
                var videos = paths.stream().filter(rename::isVideo).map(path -> path.substring(path.lastIndexOf('/') + 1)).toList();
                seasonNames = SeriesEpisodeEvidence.compactFirstSeason(videos, target, releaseDeclarations);
            }
        }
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

    // 只有搜索已受理的选择才可在实收时按用户决定继续。搜索预检仍使用原规则。
    void receiveSelection(boolean wholeSeason) {
        this.wholeSeason = wholeSeason;
        selectSeries(false);
        receiving = true;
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

    private boolean malformedTable;

    void invalidTable(String reason) {
        malformedTable = true;
        conflict(reason);
    }

    private boolean hasTable;
    private boolean subtitleTableChanged;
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
    // 预览和整包提交都允许目录已核实的唯一正季。文件自身的冲突、缺集仍独立拦截。
    boolean needsSeasonConfirmation() { return series && !seasonDeclared && !target.uniqueSeason(); }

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
        if (series && ("发布标题".equals(source) || "发布根目录".equals(source) || "受理标题".equals(source)))
            releaseDeclarations.add(text);
        if (series && target.conflictingStandaloneTitle(text))
            conflict(source + "含未匹配的独立副标题或早于首播的重制年份，不能确认同一作品");
        if (series && target.conflictingSeriesTitle(text))
            conflict(source + "在目标剧名与季号之间含未匹配的扩展片名，不能确认同一作品");
        if (series && SeriesEpisodeEvidence.supplement(text, target))
            conflict(source + "声明周年特辑或幕后内容，不能作为正剧");
        if (series && target.hasDifferentAirYear(text)) conflictingYear = true;
        if (interactive && target.matchesJoinedSeriesTitles(text)) {
            var declared = MARKED_EPISODE.matcher(text);
            if (declared.find()) joinedEpisodes.add(Integer.valueOf(declared.group(1)));
        }
        if (SeriesEpisodeEvidence.unclearCommentary(text))
            conflict(source + "声明评论音轨，未确认包含正常原声");
        if (interactive && SPECIAL_SEASON.matcher(text).find()) conflict(source + "标注特别篇，不能作为正季入库");
        if (series && (source.equals("发布标题") || source.equals("发布根目录") || source.equals("受理标题"))
                && text.matches("(?i).*\\+\\s*specials?\\b.*")) includesSpecial = true;
        if (!series && MovieReleaseTitle.splitOrSupplement(text)) conflict(source + "含分盘或附加内容声明，不能确认完整正片");
        if (!series && (source.equals("发布标题") || source.equals("受理标题"))
                && MovieReleaseTitle.declaresExtendedEdition(target, text)) extendedEdition = true;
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
        if (interactive ? target.matchesSeriesRelease(text) : target.matches(text))
            identity.add(source);
        else if (interactive && (source.equals("发布标题") || source.equals("受理标题"))
                && !target.possiblyRelated(text) && !isNumberOnly(text) && !"全集".equals(text.strip())) identityConflict(source + "与目标作品不符");
        else {
            var named = NAMED_RELEASE.matcher(text);
            if (named.find() && !target.matches(named.group(1))
                    && !(("发布根目录".equals(source) || "下载目录".equals(source)) && named.group(1).equalsIgnoreCase("download"))
                    && !named.group(1).matches("(?i)(?:season|s|ep?|\\d+|video|disc|cd|part|s\\d{1,2}e\\d{1,3})"))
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

    // 旧整包没有所选文件键。用同一分类器识别原表中的非交付项，实收仍独立做路径和内容检查。
    private ManualReleaseFiles submitted;
    void prepareExpected(List<String> paths) {
        if (receiving || adult) return;
        submitted = new ManualReleaseFiles(rename, tags, target, series ? "TV" : "MOVIE", fileTitle);
        submitted.prepareEpisodes(paths);
    }

    void expect(String path, String bytes, String assigned) {
        String name = path.substring(path.lastIndexOf('/') + 1);
        if (assigned != null) {
            String key = fileKey(name, Long.parseLong(bytes));
            assign(key, Integer.parseInt(assigned));
            if (receiving) selectedNames.put(name, key);
        }
        if (receiving) {
            if (rename.isVideo(name) && !originalVideos.add(name)) repeatedNames.add(name);
            if (!rename.isSubtitle(name)) return;
        }
        hasTable = true;
        if (submitted != null && !rename.isSubtitle(name)) {
            submitted.add(path, path, Long.parseLong(bytes));
            var entry = submitted.entries.get(submitted.entries.size() - 1);
            if ("RETAIN".equals(entry.kind()) || "DISCARD".equals(entry.kind())) return;
        }
        expected.merge(new Original(name, bytes), 1, Integer::sum);
    }

    void invalid(String path, long bytes, String reason) {
        entries.add(new Entry(entries.size() + 1, path, null, bytes, null, "UNKNOWN", reason));
    }

    boolean completeSeason() {
        Integer count = target.expectedEpisodes();
        return series && count != null && count > 0 && videos.size() == count && duplicateVideos.isEmpty()
                && java.util.stream.IntStream.rangeClosed(1, count).allMatch(videos::containsKey);
    }

    Set<Integer> seasonExtras() {
        if (!completeSeason()) return Set.of();
        return Set.copyOf(removable);
    }

    void add(String path, String relative, long bytes) {
        String name = relative.substring(relative.lastIndexOf('/') + 1);
        boolean seasonAttachment = series && (interactive && SEASON_SIDECAR.matcher(name).matches() || SEASON_EXTRA.matcher(name).matches()
                || SERIES_PROMO.matcher(name).matches() || rename.isSeriesSiteAttachment(name));
        // 仅剥离明确网址附件的最后一个后缀做危险路径检查，仍拒绝双后缀和异常父目录。
        String checked = seasonAttachment && name.toLowerCase(Locale.ROOT).endsWith(".url")
                ? relative.substring(0, relative.length() - 4) : relative;
        boolean archive = absoluteAnime && name.matches("(?i).+\\[(?:fonts|subtitles)]\\.zip");
        if (archive) checked = relative.substring(0, relative.length() - 4);
        if (!adult && (UNSAFE_PATH.matcher(checked).find() || relative.endsWith("/"))) {
            invalid(path, bytes, "路径不安全或疑似伪装文件，不能隔离交付");
            return;
        }
        if (!paths.add(java.text.Normalizer.normalize(path, java.text.Normalizer.Form.NFC).toLowerCase(Locale.ROOT))) {
            invalid(path, bytes, "源路径重复");
            return;
        }
        var file = new File(entries.size() + 1, path, name, bytes);
        if (archive) {
            entries.add(file.entry("RETAIN", null, null, "字体或字幕压缩包留在暂存区，不解压"));
            return;
        }
        if (!adult && rename.isSubtitle(name)) {
            if ((receiving || hasTable) && expected.merge(new Original(name, Long.toString(bytes)), -1, Integer::sum) < 0)
                subtitleTableChanged = true;
            // 字幕只依附已识别的正片，不能为正片提供作品、年份或季度声明。
            if (bytes == 0 || PrimaryMediaLevel.inBonusDirectory(relative) || conflictsWithVideo(relative)) {
                entries.add(file.entry("RETAIN", null, null, "字幕归属不明确，留在暂存区，可后续补字幕"));
            } else {
                subtitles.add(file);
                entries.add(null);
            }
            return;
        }
        if (bytes > 0 && independent.contains(path) && !selectedNames.containsKey(name)) {
            entries.add(file.entry("RETAIN", null, null, "正片已独立齐全，原件留在暂存区"));
            return;
        }
        if (bytes > 0 && bonusFiles.contains(name) && !selectedNames.containsKey(name)) {
            entries.add(file.entry(receiving ? "RETAIN" : "DISCARD", null, null, "整季正片已齐，排除发布标题声明的半集特典"));
            return;
        }
        if (series && !selectedNames.containsKey(name) && (seasonAttachment && (!rename.isVideo(name) || !target.matches(name))
                || rename.isPromotionalVideo(name, bytes)
                || bytes > 0 && rename.isVideo(name) && (credit(relative)
                    || EXTRA_VIDEO.matcher(name).matches() && !target.matches(name)))) {
            if (!receiving) removable.add(file.ordinal());
            entries.add(file.entry(receiving ? "DISCARD" : "RETAIN", null, null,
                    interactive ? "非交付附件，发布前自动清理" : "明确的附加文件，待核对整季与库存"));
            return;
        }
        if (!adult && !rename.isVideo(name) && !rename.isSubtitle(name) && !DETACHED.matcher(name).matches()) {
            invalid(path, bytes, "文件依赖或类型未判明，不能独立隔离");
            return;
        }
        if (!receiving && (PROMOTION.matcher(name).matches() || rename.isPromotionalVideo(name, bytes)
                || rename.isVideo(name) && SAMPLE.matcher(name).matches() && !target.matches(name))) {
            entries.add(file.entry("DISCARD", null, null, "明确的推广或预告附件"));
            return;
        }
        if (!adult && bytes > 0 && DETACHED.matcher(name).matches()
                && !ReleaseFileAssessment.AUXILIARY_DIRECTORY.matcher(relative).find()) {
            entries.add(file.entry("RETAIN", null, null, "用途未判明，仅保留在任务暂存区，不交付、不删除"));
            return;
        }
        if (receiving && bytes == 0 && (rename.isVideo(name) || rename.isSubtitle(name))) {
            warnings.add("空文件未交付：" + name);
            entries.add(file.entry("RETAIN", null, null, "空文件，留在暂存区"));
            return;
        }
        if (bytes <= 0 || !rename.isVideo(name) && !rename.isSubtitle(name)) {
            invalid(path, bytes, "文件内容或用途未判明，保留原件");
            return;
        }
        if (series && rename.isVideo(name) && SeriesEpisodeEvidence.standaloneCommentary(name, target)) {
            entries.add(file.entry("RETAIN", null, null, "独立评论视频，原件留在暂存区"));
            return;
        }
        if (path.equals(makingOfPath)) {
            entries.add(file.entry("RETAIN", null, null, "同名同年制作花絮，原件留在暂存区"));
            return;
        }
        String[] segments = relative.split("/");
        for (int i = 0; i < segments.length - 1; i++) declaration(segments[i], "下载目录");
        if (series && !selectedNames.containsKey(name) && SeriesEpisodeEvidence.episodeFeaturette(relative)) {
            entries.add(file.entry("RETAIN", null, null, "分集花絮，原件留在暂存区"));
            return;
        }
        if (!adult && rename.isVideo(name) && PrimaryMediaLevel.inBonusDirectory(relative)) {
            invalid(path, bytes, "附加目录视频可能与正片竞争，不能自动选择或补集");
            return;
        }
        if (!path.equals(samplePath)) declaration(name, rename.isVideo(name) ? "视频文件名" : "字幕文件名");
        if (rename.isSubtitle(name)) {
            subtitles.add(file);
            entries.add(null); // 字幕可能排在对应视频之前，保留清单中的原编号。
            return;
        }
        if (!adult && !series) {
            if (MovieReleaseTitle.ambiguousPart(target, name)) conflict("视频末尾分片标记无法确认完整正片");
            var sample = SAMPLE_SUFFIX.matcher(name);
            if (path.equals(samplePath) || rename.isMovieSample(name) && sample.find() && movieNames.contains(sample.replaceFirst(""))) {
                entries.add(file.entry("RETAIN", null, null, "同名样片，原件留在暂存区"));
                return;
            }
        }
        if (series && !receiving) {
            var marker = MARKED_EPISODE.matcher(name);
            if (SeriesEpisodeEvidence.supplement(name, target)) {
                invalid(path, bytes, "周年特辑或幕后内容，不能计入正剧");
                return;
            }
            if (marker.find() && marker.find()) {
                invalid(path, bytes, "包含多个明确季集号");
                return;
            }
            if (tags.explicitSeasonTags(name).stream().anyMatch(tag -> !Integer.valueOf(tag.substring(1)).equals(target.season()))) {
                invalid(path, bytes, "视频文件名「" + name + "」与目标第 " + target.season() + " 季冲突");
                return;
            }
        }
        String episodeName = series ? SeriesEpisodeEvidence.separateYear(seasonNames.getOrDefault(name, name), target) : name;
        if (series && target.season() == 1 && target.expectedEpisodes() != null)
            episodeName = SeriesEpisodeEvidence.separateAirDate(episodeName, target);
        if (!episodeName.equals(name)) catalogEpisode = true;
        String featureName = extendedEdition && MovieReleaseTitle.matchesExtendedEdition(target, name)
                ? MovieReleaseTitle.withoutEdition(name) : name;
        if (receiving) {
            Integer selected = assignments.remove(fileKey(name, bytes));
            // 只有原表和实收都同名唯一时才允许忽略字节数，避免误选另一版本。
            if (!absoluteAnime && selected == null && !repeatedNames.contains(name) && selectedNames.containsKey(name)) {
                selected = assignments.remove(selectedNames.get(name));
                if (selected != null) warnings.add("第 " + selected + " 集大小变化，按实收文件交付");
            }
            if (selected == null) {
                if (absoluteAnime && AnimeSeasonPack.mainEpisode(name) != null)
                    invalidTable("实收视频不在已核实的连续编号清单内");
                if (!originalVideos.contains(name)) warnings.add("新增视频未选中：" + name);
                entries.add(file.entry("RETAIN", null, null, "未匹配到所选视频，留在暂存区"));
                return;
            }
            if (absoluteAnime) {
                var raw = AnimeSeasonPack.mainEpisode(name);
                if (raw == null || raw - target.priorEpisodes() != selected || repeatedNames.contains(name))
                    invalidTable("实收视频与连续编号映射不符");
                addVideo(file, rename.assignedVideo(name, fileTitle, target.season(), selected));
                return;
            }
            var detected = episode(episodeName);
            if (detected != null && !selected.equals(detected.episodeNumber()))
                episodeConflicts.add("文件标注第 " + detected.episodeNumber() + " 集，按选择交付第 " + selected + " 集");
            if (detected == null) {
                var marked = MARKED_EPISODE.matcher(name);
                if (marked.find() && Integer.parseInt(marked.group(1)) != selected)
                    episodeConflicts.add("文件标注 " + marked.group() + "，按选择交付第 " + selected + " 集");
            }
            addVideo(file, rename.assignedVideo(name, fileTitle, target.season(), selected));
            return;
        }
        if (!adult && ReleaseFileAssessment.AUXILIARY_DIRECTORY.matcher(relative).find()
                || (series || adult ? rename.isNonFeatureVideo(episodeName) : rename.isMovieExtra(featureName))
                || !series && !rename.isMovieFeatureVideo(name, bytes)) {
            invalid(path, bytes, "无法判明为正片，保留原视频");
            return;
        }
        RenameResult video;
        if (series) {
            if (MULTIPLE.matcher(episodeName).find() || interactive && MERGED_EPISODES.matcher(episodeName).find()) {
                invalid(path, bytes, "包含多个集号或季度不符");
                return;
            }
            video = episode(episodeName);
            if (video == null && interactive) {
                var marked = MARKED_EPISODE.matcher(name);
                if (marked.find()) video = rename.assignedVideo(name, fileTitle, target.season(), Integer.parseInt(marked.group(1)));
            }
            if (choosing) {
                Integer selected = assignments.remove(fileKey(name, bytes));
                if (selected == null) {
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
        addVideo(file, video);
    }

    private void addVideo(File file, RenameResult video) {
        if (!receiving && hasTable && expected.merge(new Original(file.name(), Long.toString(file.bytes())), -1, Integer::sum) < 0)
            conflict("实收文件名或字节数与受理文件表不符");
        if (seasonNames.containsKey(file.name()))
            verifiedStems.put(file.path().substring(0, file.path().lastIndexOf('.')), video.episodeNumber());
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

    private boolean conflictsWithVideo(String relative) {
        for (String segment : relative.split("/")) {
            if (target.conflict(segment) != null || target.conflictingSeriesTitle(segment)
                    || tags.explicitSeasonTags(segment).stream().anyMatch(tag -> !Integer.valueOf(tag.substring(1)).equals(target.season())))
                return true;
            var named = NAMED_RELEASE.matcher(segment);
            if (named.find() && !target.matches(named.group(1)) && !named.group(1).equalsIgnoreCase("Season")) return true;
        }
        return false;
    }

    private boolean movieSubtitleMatches(String name) {
        String stem = name.substring(0, name.lastIndexOf('.'));
        return target.matches(stem) || target.matches(stem.replaceFirst("(?i)(?:[ ._-](?:zh[-_]?(?:cn|tw)|chs|cht|简体|繁体|简中|繁中|[a-z]{2,3}|forced|sdh))+$", ""));
    }

    private Entry subtitle(File file) {
        String name = file.name();
        if (absoluteAnime) {
            var raw = AnimeFollowService.releaseEpisode(name);
            var video = raw == null ? null : videos.get(raw - target.priorEpisodes());
            if (video == null || duplicateVideos.contains(video.episodeNumber()))
                return file.entry("RETAIN", null, null, "字幕无法唯一对应连续编号，保留原字幕");
            return matchedSubtitle(file, video);
        }
        RenameResult detected = series ? episode(name.substring(0, name.lastIndexOf('.')) + ".mkv") : null;
        RenameResult video = videos.get(detected == null ? null : detected.episodeNumber());
        if (series && detected == null && !verifiedStems.isEmpty())
            video = videos.get(verifiedStems.get(file.path().substring(0, file.path().lastIndexOf('.'))));
        if (video == null || duplicateVideos.contains(video.episodeNumber())
                || !adult && !series && !movieSubtitleMatches(name))
            return file.entry(adult ? "UNKNOWN" : "RETAIN", null, null, "字幕无法唯一对应正片，保留原字幕");
        return matchedSubtitle(file, video);
    }

    private Entry matchedSubtitle(File file, RenameResult video) {
        String name = file.name();
        var normalized = SubtitleFilenamePlanner.automaticName(video.baseName(), name);
        String destination = normalized.orElse(name);
        String reason = normalized.isPresent() ? "与对应正片同名，保留字幕语言" : "保留原字幕名称和版本标记";
        if (adult) return keep(file, "SUBTITLE", destination, video.episodeNumber(), reason);
        if (destination.startsWith(".") && destination.indexOf('.', 1) < 0)
            return file.entry("RETAIN", null, null, "字幕目标名称无效，保留原字幕");
        return file.entry("SUBTITLE", destination, video.episodeNumber(), reason);
    }

    private void planSubtitles() {
        var counts = new HashMap<String, Integer>();
        for (File file : subtitles) {
            var entry = subtitle(file);
            entries.set(file.ordinal() - 1, entry);
            if (entry.targetName() != null) counts.merge(subtitleKey(entry), 1, Integer::sum);
        }
        if (adult) return;
        // 同名目标全部留存，不能按遍历顺序决定采用哪一条字幕。
        for (File file : subtitles) {
            var entry = entries.get(file.ordinal() - 1);
            if (entry.targetName() == null) continue;
            if (subtitleTableChanged || counts.get(subtitleKey(entry)) > 1)
                entries.set(file.ordinal() - 1, file.entry("RETAIN", null, null,
                        subtitleTableChanged ? "实收字幕清单变化，保留原字幕" : "字幕目标重名，保留全部原件"));
        }
    }

    private String subtitleKey(Entry entry) {
        return java.text.Normalizer.normalize(entry.targetName(), java.text.Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
    }

    Result finish() {
        if (absoluteAnime && (!recognized() || !completeSeason()))
            invalidTable("未确认作品身份或连续编号未完整覆盖目标季");
        if (!joinedEpisodes.isEmpty() && (joinedEpisodes.size() != 1 || !videos.keySet().equals(joinedEpisodes)))
            conflict("连写别名声明的单集与视频集号不一致");
        if (catalogEpisode && conflictingYear) conflict("季集声明中的年份与目录首播年不一致");
        if (receiving && !assignments.isEmpty())
            episodeConflicts.add("未收到所选集号 " + new java.util.TreeSet<>(assignments.values()) + "，继续交付其余正片");
        else if (!assignments.isEmpty()) conflict("指定文件已变化或集号已识别，请重新匹配");
        expected.forEach((file, count) -> {
            if (count != 0 && !adult && rename.isSubtitle(file.name())) subtitleTableChanged = true;
            else if (count != 0) conflict("受理文件表与实收清单不一致");
        });
        if (subtitleTableChanged) warnings.add("实收字幕清单变化，本次跳过字幕，可后续补充");
        planSubtitles();
        if (!adult && !receiving) {
            // 未选正片、对应字幕和特典不参与后续整季清理。
            entries.replaceAll(entry -> "DISCARD".equals(entry.kind())
                    ? new Entry(entry.ordinal(), entry.sourcePath(), null, entry.bytes(), null, "RETAIN",
                            entry.reason() + "，原件留在暂存区") : entry);
        }
        long unknown = entries.stream().filter(entry -> "UNKNOWN".equals(entry.kind())).count();
        long discarded = entries.stream().filter(entry -> "DISCARD".equals(entry.kind())).count();
        long retained = entries.stream().filter(entry -> "RETAIN".equals(entry.kind())).count();
        long keptSubtitles = entries.stream().filter(entry -> "SUBTITLE".equals(entry.kind())).count();
        boolean ambiguous = !recognized() || series && !seasonDeclared && !Integer.valueOf(1).equals(target.season());
        String identityReason = identity.isEmpty() ? "未找到明确对应目标的作品声明" : String.join("、", identity) + "与目标匹配";
        if (series && !seasonDeclared) identityReason += "，未明确标注季度";
        var reasons = new LinkedHashSet<>(conflicts);
        reasons.addAll(identityConflicts);
        String excluded = adult ? "明确无关 " + discarded + " 项" : "暂存区原地保留 " + retained + " 项，不交付、不删除";
        if (receiving) excluded = "非交付附件 " + discarded + " 项，暂存保留 " + retained + " 项";
        if (unknown > 0) {
            var first = entries.stream().filter(entry -> "UNKNOWN".equals(entry.kind())).findFirst().orElseThrow();
            excluded += "，另有 " + unknown + " 项未判明，保留原目录。首项原因：" + first.reason();
        }
        String difference = receiving && !wholeSeason ? "WARN" : "CONFLICT";
        var checks = List.of(
                new Check("identity", series ? "作品与季度" : "作品身份", malformedTable ? "CONFLICT" : !reasons.isEmpty() ? difference : ambiguous ? "WARN" : "PASS",
                        reasons.isEmpty() ? identityReason : String.join("；", reasons)),
                new Check("episodes", series ? "集号覆盖" : "正片数量", episodeConflicts.isEmpty() ? "PASS" : difference,
                        episodeConflicts.isEmpty() ? (series ? "识别到 " + videos.size() + " 个不同集号" : "识别到 " + videos.size() + " 部正片")
                                : String.join("；", episodeConflicts)),
                new Check("keep", "保留正片与字幕", videos.isEmpty() || collision ? "CONFLICT" : "PASS",
                        videos.isEmpty() ? "未找到可发布正片" : collision ? "整理后的文件名重复，不能覆盖" : videos.size() + " 个视频、" + keptSubtitles + " 份字幕"),
                new Check("extra", "交付范围", unknown > 0 ? "CONFLICT" : warnings.isEmpty() ? "PASS" : "WARN",
                        warnings.isEmpty() ? excluded : excluded + "；" + String.join("；", warnings)));
        boolean stop = checks.stream().anyMatch(check -> "CONFLICT".equals(check.result()));
        return new Result(List.copyOf(entries), checks, stop ? "STOP" : ambiguous && !receiving ? "CONFIRM" : "PASS");
    }
}
