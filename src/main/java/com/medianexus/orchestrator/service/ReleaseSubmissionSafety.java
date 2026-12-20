package com.medianexus.orchestrator.service;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import com.medianexus.orchestrator.dto.resources.response.ReleaseFileEvidence;
import com.medianexus.orchestrator.integration.guangya.GuangyaException;
import com.medianexus.orchestrator.integration.guangya.ResolveBudget;
import com.medianexus.orchestrator.integration.guangya.TorrentFileTable;
import com.medianexus.orchestrator.integration.pansou.PanSouMagnetIdentity;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** 电影/季度任务唯一的受理安全边界；在扣额、持久化和下载前完成只读补证与执行能力判断。 */
@Component
public class ReleaseSubmissionSafety {
    private final ReleaseFileAssessment assessment;
    private final ReleaseTitleTagParser tags = new ReleaseTitleTagParser();
    private final ReleaseFileTables fileTables;
    // 重启失效、有界保留本次运行内已知证据；换入口、去掉标题或暂时断网不能洗掉安全失败。
    private final Cache<String, String> invalidTables = CacheBuilder.newBuilder().maximumSize(2048)
            .expireAfterWrite(2, TimeUnit.HOURS).build();
    private final Cache<String, Set<String>> sourceTitles = CacheBuilder.newBuilder().maximumSize(2048)
            .expireAfterWrite(2, TimeUnit.HOURS).build();
    private final Cache<String, String> unsafeTargets = CacheBuilder.newBuilder().maximumSize(2048)
            .expireAfterWrite(2, TimeUnit.HOURS).build();

    public ReleaseSubmissionSafety(ReleaseFileTables fileTables, ReleaseFileAssessment assessment) {
        this.fileTables = fileTables;
        this.assessment = assessment;
    }
    @org.springframework.beans.factory.annotation.Autowired
    private MovieReleaseAliases movieAliases;
    @org.springframework.beans.factory.annotation.Autowired
    private SeriesReleaseAliases seriesAliases;

    public String checkMovie(Integer tmdbId, String magnet, ReleaseTarget target, ReleaseIngestMetadata metadata) {
        return check(magnet, tmdbId == null ? target : movieAliases.enrich(tmdbId, target), metadata);
    }

    public String checkSeries(Integer tmdbId, String magnet, ReleaseTarget target, ReleaseIngestMetadata metadata) {
        return check(magnet, tmdbId == null ? target : seriesAliases.enrich(tmdbId, target), metadata);
    }

    public String checkManualMovie(Integer tmdbId, String magnet, ReleaseTarget target, ReleaseIngestMetadata metadata) {
        return checkManual(magnet, tmdbId == null ? target : movieAliases.enrich(tmdbId, target), metadata);
    }

    public String checkManualSeries(Integer tmdbId, String magnet, ReleaseTarget target, ReleaseIngestMetadata metadata) {
        return checkManual(magnet, tmdbId == null ? target : seriesAliases.enrich(tmdbId, target), metadata);
    }

    String checkAnimePack(int tmdbId, String magnet, ReleaseTarget requested, AnimeSeasonPack.Verified verified) {
        var target = seriesAliases.enrich(tmdbId, requested);
        var pack = verified.pack();
        var table = verified.table();
        if (!pack.continuous() || pack.tmdb() != tmdbId || !Integer.valueOf(pack.season()).equals(target.season())
                || !table.identity().btih().equals(pack.btih()) || !magnet.equalsIgnoreCase("magnet:?xt=urn:btih:" + pack.btih())
                || target.priorEpisodes() <= 0 || target.priorEpisodes() + 1 != pack.firstEpisode()
                || !Integer.valueOf(pack.sizes().size()).equals(target.expectedEpisodes()))
            throw rejected("无法核实前季集数或本季范围，请重新搜索");
        var titles = new ArrayList<>(manualTitles(magnet, target, ReleaseIngestMetadata.manual()));
        titles.add(verified.title());
        if (titles.stream().anyMatch(title -> title.lines().count() != 1)) throw rejected("发布标题含换行");
        requireSafeTable(pack.btih(), target, table);
        var matches = new java.util.HashMap<String, Integer>();
        for (var file : table.files()) {
            var raw = AnimeSeasonPack.mainEpisode(file.path());
            if (raw != null) matches.put(ManualReleaseFiles.fileKey(file.path(), file.sizeBytes()), raw - target.priorEpisodes());
        }
        var review = assessment.absoluteAnime(target, titles, table, matches);
        if (!"RECOMMENDABLE".equals(review.status())) throw rejected(review.reason());
        return requireWholeSeason(tableRecord(titles, table, "MIKAN_ABSOLUTE", "SELECTED_SERIES", review, matches));
    }

    String cachedTiming(Integer id, Integer season) {
        if (id == null) return null;
        if (season != null) return TmdbTiming.encode(seriesAliases.runtimes(id, season));
        var seconds = movieAliases.runtimeSeconds(id);
        return seconds == null ? null : TmdbTiming.encode(java.util.Map.of(0, seconds));
    }

    void supplementTiming(Integer id, Integer season, java.util.function.Consumer<String> save) {
        if (id == null || season == null) return;
        seriesAliases.prepareRuntimes(id, season).thenAccept(seconds -> {
            if (!seconds.isEmpty()) save.accept(TmdbTiming.encode(seconds));
        });
    }

    ReleaseFileEvidence preview(String magnet, ReleaseTarget target, TorrentFileTable table) {
        try {
            // 手动选片的偏好只影响排序，允许范围与创建任务时的 ReleaseTarget 一致。
            target = new ReleaseTarget(target.titles(), target.year(), target.season(), null, target.expectedEpisodes(), target.uniqueSeason(), target.priorEpisodes(), target.firstAirYear());
            if (target.season() != null) {
                var sources = recordedTitles(magnet, ReleaseIngestMetadata.manual());
                return assessment.seriesPreview(target, sources, table);
            }
            var titles = manualTitles(magnet, target, ReleaseIngestMetadata.manual());
            requireSafeTable(table.identity().btih(), target, table);
            return assessment.selected(target, titles, table, java.util.Map.of());
        } catch (BusinessException reject) {
            if (target.season() == null)
                return new ReleaseFileEvidence("UNSUITABLE", reject.getMessage(), table.totalBytes(), null, null, false, false);
            var files = table.files().stream().map(file -> new ReleaseFileEvidence.File(file.path(),
                    file.sizeBytes(), "UNKNOWN", null, reject.getMessage(), null)).toList();
            return new ReleaseFileEvidence("UNSUITABLE", reject.getMessage(), table.totalBytes(), null, null, false, false,
                    new ReleaseFileEvidence.Inventory(target.expectedEpisodes(), target.titles(), files));
        }
    }

    private List<String> manualTitles(String magnet, ReleaseTarget target, ReleaseIngestMetadata release) {
        String hash = PanSouMagnetIdentity.fromUrl(magnet).orElseThrow(() -> rejected("磁力缺少唯一有效 BTIH")).btih();
        String unsafe = unsafeTargets.getIfPresent("manual:" + hash + ":" + target);
        if (unsafe != null) throw rejected(unsafe);
        var titles = sourceDeclarations(magnet, target, release);
        for (String title : titles) {
            if (!target.possiblyRelated(title) && !ManualReleaseFiles.isNumberOnly(title))
                throw rejected("发布标题与目标作品身份冲突");
        }
        return titles;
    }

    /** 手动任务先下载到独立目录，发布仍需按实收清单重新核验。 */
    private String checkManual(String magnet, ReleaseTarget target, ReleaseIngestMetadata metadata) {
        String hash = PanSouMagnetIdentity.fromUrl(magnet).orElseThrow(() -> rejected("磁力缺少唯一有效 BTIH")).btih();
        var release = metadata == null ? ReleaseIngestMetadata.manual() : metadata;
        boolean whole = target.season() != null && release.selection() == null
                && release.episodeMatches() != null && release.episodeMatches().isEmpty();
        if (release.selection() != null || whole) {
            var sources = recordedTitles(magnet, release);
            if (sources.stream().anyMatch(name -> name.lines().count() != 1))
                throw rejected("发布标题含换行，无法安全记录清单");
            var selected = resolveSubmission(hash, magnet, release, sources);
            if (selected.table() == null) throw rejected("未取得文件清单，无法核实所选文件");
            var choice = release.selection();
            var preview = assessment.seriesPreview(target, sources, selected.table());
            if (whole) {
                if (!"RECOMMENDABLE".equals(preview.status())) throw rejected(preview.reason());
                var matches = preview.inventory().files().stream().filter(f -> "VIDEO".equals(f.kind()))
                        .collect(java.util.stream.Collectors.toMap(ReleaseFileEvidence.File::key, ReleaseFileEvidence.File::episode));
                choice = new com.medianexus.orchestrator.dto.resources.request.SeriesReleaseOpenListIngestRequest.Selection(
                        matches, false, false);
            }
            var evidence = assessment.selectedSeries(target, sources, selected.table(), choice, preview);
            if (!"RECOMMENDABLE".equals(evidence.status())) throw rejected(evidence.reason());
            return recordSelection(release, tableRecord(sources, selected.table(), selected.source(),
                    choice.overrideIdentity() ? "SELECTED_ADMIN" : "SELECTED_SERIES", whole ? preview : evidence, choice.files()));
        }
        var submission = resolveSubmission(hash, magnet, release, manualTitles(magnet, target, release));
        if (submission.table() == null) {
            if (release.episodeMatches() != null) throw rejected("未取得文件清单，无法确认入库内容");
            requireLegacyExecution(submission.hash(), target);
            if (submission.titles().stream().noneMatch(target::matches)) return unknownRecord(submission);
            return "MANUAL; 发布标题与目标匹配，下载后核验实际文件; sourceTitles=" + submission.titles()
                    + "; preview=" + submission.titles().stream().anyMatch(ReleaseVersion::isPreview);
        }
        requireSafeTable(submission.hash(), target, submission.table());
        if (release.episodeMatches() != null) {
            var evidence = assessment.selected(target, submission.titles(), submission.table(), release.episodeMatches());
            if (!"RECOMMENDABLE".equals(evidence.status())) throw rejected(evidence.reason());
            return recordSelection(release, tableRecord(submission.titles(), submission.table(), submission.source(),
                    "MANUAL", evidence, release.episodeMatches()));
        }
        var evidence = assessment.assessManual(target, submission.titles(), submission.table());
        if ("UNSUITABLE".equals(evidence.status())) {
            unsafeTargets.put("manual:" + submission.hash() + ":" + target, evidence.reason());
            throw rejected(evidence.reason());
        }
        return tableRecord(submission.titles(), submission.table(), submission.source(), "MANUAL", evidence);
    }

    // 仅从受理系统生成的固定表头读取，标题、文件名和核验原因均不能授予替换意图。
    private static final java.util.regex.Pattern REPLACEMENT = java.util.regex.Pattern.compile(
            "^(?:MANUAL|SELECTED_SERIES); replacementVersion=((?:add:[a-f0-9]{64}|replace:[a-f0-9]{64}:[a-f0-9-]{36})); reason=");

    private static String recordSelection(ReleaseIngestMetadata release, String record) {
        String version = release.replacementVersion();
        if (version == null || !version.matches("(?:add:[a-f0-9]{64}|replace:[a-f0-9]{64}:[a-f0-9-]{36})") || release.combinationId() != null
                || record.startsWith("SELECTED_ADMIN;")) return record;
        return record.replaceFirst(";", "; replacementVersion=" + version + ";");
    }

    static String replacementVersion(String record) {
        if (record == null) return null;
        var match = REPLACEMENT.matcher(record);
        return match.find() ? match.group(1) : null;
    }

    static String submissionMessage(String record, boolean movie) {
        if (replacementVersion(record) == null) return "提交前安全检查通过";
        return replacementVersion(record).startsWith("add:") ? "下载后按实际标签新增，同名自动换源" : "下载后仅替换指定版本";
    }

    /** 比较端已发现的来源声明与受理共享；去掉 dn/发布标题不能抹掉同 hash 的冲突。 */
    public void rememberSourceTitles(String magnet, List<String> titles) {
        String hash = PanSouMagnetIdentity.fromUrl(magnet).orElseThrow(() -> rejected("磁力缺少唯一有效 BTIH")).btih();
        for (String title : titles) rememberTitles(hash, magnet, title);
    }

    /** 比较端遇到 INVALID_RESPONSE 时记录安全失败；网络/认证失败不得写成非法文件表。 */
    public void rememberInvalidFileTable(String magnet) {
        String hash = PanSouMagnetIdentity.fromUrl(magnet).orElseThrow(() -> rejected("磁力缺少唯一有效 BTIH")).btih();
        invalidTables.put(hash, "文件表安全校验失败，禁止提交；需重新核实上游响应");
    }


    /** 返回写入既有任务日志的文件名及版本声明；光鸭路径不是 PikPak 文件 ID。 */
    public String check(String magnet, ReleaseTarget target, ReleaseIngestMetadata metadata) {
        String hash = PanSouMagnetIdentity.fromUrl(magnet).orElseThrow(() -> rejected("磁力缺少唯一有效 BTIH")).btih();
        requireLegacyExecution(hash, target);
        var release = metadata == null ? ReleaseIngestMetadata.manual() : metadata;
        var submission = resolveSubmission(hash, magnet, release, checkedSourceTitles(magnet, target, release));
        if (release.episodeMatches() != null) {
            if (!release.episodeMatches().isEmpty()) throw rejected("当前整理模式不支持手动匹配");
            if (submission.table() == null) throw rejected("未取得文件清单，无法确认入库内容");
            var evidence = assessment.selected(target, submission.titles(), submission.table(), release.episodeMatches());
            if (!"RECOMMENDABLE".equals(evidence.status())) throw rejected(evidence.reason());
        }
        if (submission.table() == null) return unknownRecord(submission);
        return assessTable(submission.hash(), target, submission.titles(), submission.table(), submission.source(), submission.release());
    }

    private record Submission(String hash, ReleaseIngestMetadata release, List<String> titles, TorrentFileTable table,
                              String source, String unknownReason) {}

    /** 旧执行器无法映射的集号，只有取得当前文件表后才可用手动规则重判。 */
    private void requireLegacyExecution(String hash, ReleaseTarget target) {
        String unsafe = unsafeTargets.getIfPresent("legacy:" + hash + ":" + target);
        if (unsafe != null) throw rejected(unsafe);
    }

    private Submission resolveSubmission(String hash, String magnet, ReleaseIngestMetadata release, List<String> titles) {
        TorrentFileTable table = null;
        String tableSource = "光鸭文件表";
        String unknownReason = "未取得可信文件表";
        try {
            var resolved = fileTables.resolve(magnet, ResolveBudget.start());
            table = resolved.table(); tableSource = resolved.source();
        } catch (GuangyaException failure) {
            if (failure.reason() == GuangyaException.Reason.INVALID_RESPONSE) {
                invalidTables.put(hash, failure.getMessage());
                throw rejected(failure.getMessage());
            }
            unknownReason = failure.getMessage();
        }
        return new Submission(hash, release, titles, table, tableSource, unknownReason);
    }

    private String unknownRecord(Submission submission) {
        return acceptUnknown(submission.release(), submission.unknownReason()) + "; sourceTitles=" + submission.titles()
                + "; preview=" + submission.titles().stream().anyMatch(ReleaseVersion::isPreview);
    }

    private void requireSafeTable(String hash, ReleaseTarget target, TorrentFileTable table) {
        String targetKey = hash + ":" + target;
        if (ReleaseVersion.isCamera(table.rootName()) || table.files().stream().anyMatch(file -> ReleaseVersion.isCamera(file.path()))) {
            invalidTables.put(hash, "文件表存在明确枪版声明");
            throw rejected("文件表存在明确枪版声明");
        }
        if (target.season() == null && (!tags.explicitSeasonTags(table.rootName()).isEmpty()
                || assessment.hasSeasonContent(table))) {
            unsafeTargets.put(targetKey, "文件表明确为季度内容，与目标电影身份冲突");
            throw rejected("文件表明确为季度内容，与目标电影身份冲突");
        }
        if (target.season() != null) {
            Set<String> seasons = new LinkedHashSet<>(tags.explicitSeasonTags(table.rootName()));
            if (!seasons.isEmpty() && !seasons.contains("S%02d".formatted(target.season()))) {
                unsafeTargets.put(targetKey, "文件表季编号与目标季冲突");
                throw rejected("文件表季编号与目标季冲突");
            }
            if (seasons.size() > 1) {
                unsafeTargets.put(targetKey, "跨季文件表需要处理；现有整包整理不能安全执行");
                throw rejected("跨季文件表需要处理；现有整包整理不能安全执行");
            }
        }
    }

    static String requireWholeSeason(String record) {
        if (record.startsWith("SELECTED_SERIES; reason="))
            return "WHOLE_SERIES;" + record.substring("SELECTED_SERIES;".length());
        return record.startsWith("MANUAL;") ? "ISOLATED;" + record.substring("MANUAL;".length()) : record;
    }

    static boolean requiresIsolation(String record) {
        return record != null && (record.startsWith("ISOLATED;") || record.startsWith("WHOLE_SERIES;"));
    }

    static void requireDirectDelivery(String record) {
        if (requiresIsolation(record)) throw rejected("当前任务没有独立暂存区，不能隔离附件或复核季集映射");
    }

    private String assessTable(String hash, ReleaseTarget target, List<String> titles, TorrentFileTable table,
                               String tableSource, ReleaseIngestMetadata release) {
        requireSafeTable(hash, target, table);
        var reviewed = assessment.assess(target, titles, table);
        var evidence = reviewed.evidence();
        if ("UNSUITABLE".equals(evidence.status()) || "NEEDS_PROCESSING".equals(evidence.status())) {
            String scope = "NEEDS_PROCESSING".equals(evidence.status()) ? "legacy:" : "";
            unsafeTargets.put(scope + hash + ":" + target, evidence.reason());
            throw rejected(evidence.reason());
        }
        if ("UNVERIFIED".equals(evidence.status())) {
            var inventory = assessment.selected(target, titles, table, java.util.Map.of()).inventory();
            if (inventory.files().stream().anyMatch(file -> "UNKNOWN".equals(file.kind()) || "RETAIN".equals(file.kind())))
                throw rejected("未核实正片或附件范围，不能直接交付");
        }
        String permission = "UNVERIFIED".equals(evidence.status()) ? acceptUnknown(release, evidence.reason()) : evidence.status();
        if (reviewed.isolationRequired()) permission = "ISOLATED";
        return tableRecord(titles, table, tableSource, permission, evidence);
    }

    private String tableRecord(List<String> titles, TorrentFileTable table, String tableSource, String permission,
                               ReleaseFileEvidence evidence) {
        return tableRecord(titles, table, tableSource, permission, evidence, java.util.Map.of());
    }

    private String tableRecord(List<String> titles, TorrentFileTable table, String tableSource, String permission,
                               ReleaseFileEvidence evidence, java.util.Map<String, Integer> matches) {
        // Legacy evidence separates titles with comma-space. Keep embedded commas inside their title.
        if ("SELECTED_SERIES".equals(permission))
            titles = titles.stream().map(title -> title.replace(", ", "， ")).toList();
        StringBuilder record = new StringBuilder(permission).append("; reason=").append(evidence.reason())
                .append("; preview=").append(evidence.preview()).append("; camera=").append(evidence.camera())
                .append("; root=").append(table.rootName()).append("; sourceTitles=").append(titles);
        record.append("; file_table_source=").append(tableSource);
        for (var file : table.files()) {
            record.append("\noriginal_file=").append(file.path()).append("; bytes=")
                    .append(file.sizeBytes()).append("; preview=").append(ReleaseVersion.isPreview(file.path()))
                    .append("; camera=").append(ReleaseVersion.isCamera(file.path()));
            Integer assigned = matches.get(ManualReleaseFiles.fileKey(file.path(), file.sizeBytes()));
            if (assigned != null) record.append("; assigned=").append(assigned);
        }
        return record.toString();
    }

    private List<String> checkedSourceTitles(String magnet, ReleaseTarget target, ReleaseIngestMetadata release) {
        var titles = sourceDeclarations(magnet, target, release);
        for (String title : titles) {
            if (!target.possiblyRelated(title)) throw rejected("发布标题与目标作品身份冲突");
        }
        return titles;
    }

    private List<String> recordedTitles(String magnet, ReleaseIngestMetadata release) {
        String hash = PanSouMagnetIdentity.fromUrl(magnet).orElseThrow(() -> rejected("磁力缺少唯一有效 BTIH")).btih();
        String invalid = invalidTables.getIfPresent(hash);
        if (invalid != null) throw rejected(invalid);
        for (String source : fileTables.sourceMagnets(magnet)) rememberTitles(hash, source, null);
        rememberSourceTitles(magnet, fileTables.sourceTitles(magnet));
        return rememberTitles(hash, magnet, release.releaseTitle());
    }

    private List<String> sourceDeclarations(String magnet, ReleaseTarget target, ReleaseIngestMetadata release) {
        String hash = PanSouMagnetIdentity.fromUrl(magnet).orElseThrow(() -> rejected("磁力缺少唯一有效 BTIH")).btih();
        String unsafe = unsafeTargets.getIfPresent(hash + ":" + target);
        if (unsafe != null) throw rejected(unsafe);
        List<String> titles = recordedTitles(magnet, release);
        for (String title : titles) {
            String conflict = target.conflict(title);
            if (conflict != null) throw rejected(conflict);
            if (ReleaseVersion.isCamera(title)) throw rejected("发布存在明确枪版声明");
            var seasons = tags.explicitSeasonTags(title);
            if (target.season() == null && !seasons.isEmpty()) throw rejected("发布明确为季度内容，与目标电影身份冲突");
            if (target.season() != null && !seasons.isEmpty() && !seasons.contains("S%02d".formatted(target.season())))
                throw rejected("发布季编号与目标季冲突");
            if (target.season() != null && new LinkedHashSet<>(seasons).size() > 1) throw rejected("跨季发布需要处理；现有整包整理不能安全执行");
        }
        return titles;
    }

    /** Only the server-owned original task's submission_safety record is eligible; no user risk acknowledgement. */
    public String checkMovieOrganizationRecovery(Integer tmdbId, String magnet, String storedHash, ReleaseTarget target,
            ReleaseIngestMetadata metadata, String originalSubmissionEvidence) {
        return checkOrganizationRecovery(magnet, storedHash, tmdbId == null ? target : movieAliases.enrich(tmdbId, target),
                metadata, originalSubmissionEvidence);
    }

    public String checkSeriesOrganizationRecovery(Integer tmdbId, String magnet, String storedHash, ReleaseTarget target,
            ReleaseIngestMetadata metadata, String originalSubmissionEvidence) {
        return checkOrganizationRecovery(magnet, storedHash, tmdbId == null ? target : seriesAliases.enrich(tmdbId, target),
                metadata, originalSubmissionEvidence);
    }

    private String checkOrganizationRecovery(String magnet, String storedHash, ReleaseTarget target,
            ReleaseIngestMetadata metadata, String originalSubmissionEvidence) {
        var identity = PanSouMagnetIdentity.fromUrl(magnet).orElseThrow(() -> rejected("RECOVERY_HASH_INVALID"));
        if (storedHash == null || !identity.btih().equalsIgnoreCase(storedHash)) throw rejected("RECOVERY_TASK_HASH_MISMATCH");
        requireLegacyExecution(identity.btih(), target);
        if (originalSubmissionEvidence != null) {
            originalSubmissionTable(identity, originalSubmissionEvidence);
            var originalTitles = java.util.regex.Pattern.compile("; sourceTitles=\\[(.*)]; file_table_source=")
                    .matcher(originalSubmissionEvidence.lines().findFirst().orElse(""));
            if (!originalTitles.find()) throw rejected("RECOVERY_ORIGINAL_TABLE_MALFORMED");
            if (!originalTitles.group(1).isBlank())
                rememberSourceTitles(magnet, List.of(originalTitles.group(1).split(", ", -1)));
        }
        List<String> titles = checkedSourceTitles(magnet, target, metadata);
        TorrentFileTable table;
        String source;
        try {
            var live = fileTables.resolve(magnet, ResolveBudget.start());
            table = live.table(); source = live.source();
        } catch (GuangyaException failure) {
            if (failure.reason() == GuangyaException.Reason.INVALID_RESPONSE) invalidTables.put(identity.btih(), "RECOVERY_LIVE_INVALID_RESPONSE");
            if (!Set.of(GuangyaException.Reason.NOT_CONFIGURED, GuangyaException.Reason.UNAVAILABLE,
                    GuangyaException.Reason.AUTHENTICATION, GuangyaException.Reason.ACCOUNT_BLOCKED,
                    GuangyaException.Reason.BUDGET_EXHAUSTED).contains(failure.reason()))
                throw rejected("RECOVERY_LIVE_" + failure.reason());
            table = originalSubmissionTable(identity, originalSubmissionEvidence);
            var declarations = java.util.regex.Pattern.compile("; sourceTitles=\\[(.*)]; file_table_source=")
                    .matcher(originalSubmissionEvidence.lines().findFirst().orElse(""));
            if (!declarations.find()) throw rejected("RECOVERY_ORIGINAL_TABLE_MALFORMED");
            if (!declarations.group(1).isBlank()) rememberSourceTitles(magnet, List.of(declarations.group(1).split(", ", -1)));
            titles = checkedSourceTitles(magnet, target, metadata);
            source = "原任务持久文件表；live=" + failure.reason();
        }
        String record = assessTable(identity.btih(), target, titles, table, source, ReleaseIngestMetadata.manual());
        requireDirectDelivery(record);
        return record;
    }

    private TorrentFileTable originalSubmissionTable(PanSouMagnetIdentity identity, String record) {
        if (record == null || record.length() > 2000000 || !record.startsWith("RECOMMENDABLE; "))
            throw rejected("RECOVERY_ORIGINAL_TABLE_UNTRUSTED");
        String[] lines = record.split("\\R", -1);
        var header = java.util.regex.Pattern.compile("^RECOMMENDABLE; reason=.+; preview=(?:true|false); camera=false; root=(.+); sourceTitles=\\[.*]; file_table_source=.+$").matcher(lines[0]);
        if (!header.matches()) throw rejected("RECOVERY_ORIGINAL_TABLE_MALFORMED");
        String root = header.group(1);
        if (root.isBlank() || root.contains(";") || root.contains("\\") || root.startsWith("/")
                || java.util.Arrays.stream(root.split("/", -1)).anyMatch(p -> p.isBlank() || p.equals(".") || p.equals("..")))
            throw rejected("RECOVERY_ORIGINAL_ROOT_INVALID");
        List<TorrentFileTable.Entry> entries = new ArrayList<>();
        Set<String> paths = new java.util.HashSet<>();
        long total = 0;
        var pattern = java.util.regex.Pattern.compile("^original_file=(.+); bytes=(\\d+); preview=(?:true|false); camera=false$");
        try {
            for (int index = 1; index < lines.length; index++) {
                var file = pattern.matcher(lines[index]);
                if (!file.matches()) throw rejected("RECOVERY_ORIGINAL_TABLE_MALFORMED");
                String path = file.group(1);
                if (path.startsWith("/") || path.contains("\\") || path.contains(";")
                        || java.util.Arrays.stream(path.split("/", -1)).anyMatch(p -> p.isBlank() || p.equals(".") || p.equals(".."))
                        || !paths.add(path.toLowerCase(java.util.Locale.ROOT))) throw rejected("RECOVERY_ORIGINAL_PATH_INVALID");
                long bytes = Long.parseLong(file.group(2));
                if (bytes <= 0) throw rejected("RECOVERY_ORIGINAL_BYTES_INVALID");
                total = Math.addExact(total, bytes);
                entries.add(new TorrentFileTable.Entry(path, bytes));
            }
        } catch (NumberFormatException | ArithmeticException invalid) { throw rejected("RECOVERY_ORIGINAL_BYTES_INVALID"); }
        if (entries.isEmpty() || entries.size() > 10000) throw rejected("RECOVERY_ORIGINAL_TABLE_INCOMPLETE");
        return new TorrentFileTable(identity, root, entries, total);
    }

    /** Curated business rejection only; never expose upstream messages, URLs, magnet parameters or credentials. */
    public static String organizationRejectionReason(RuntimeException failure) {
        String category = failure instanceof GuangyaException upstream ? "SOURCE_" + upstream.reason()
                : failure instanceof BusinessException ? "SAFETY_REJECTED" : "OBSERVATION_UNAVAILABLE";
        String message = failure instanceof BusinessException ? failure.getMessage() : "请核对目标映射、文件对应和上游可见性";
        if (message == null) message = "无安全原因描述";
        message = message.replaceAll("(?i)(?:https?://|magnet:)[^\\s，；]*", "[redacted]")
                .replaceAll("(?i)(?:token|authorization|cookie|password|sign|secret|fileid|userid|xt|dn)\\s*[=:]\\s*[^，；\\r\\n]*", "[redacted]")
                .replaceAll("[\\r\\n\\t]", " ");
        return category + ": " + message.substring(0, Math.min(240, message.length()));
    }

    private String acceptUnknown(ReleaseIngestMetadata release, String reason) {
        if (!release.acceptUnverifiedRisk()) throw rejected("未核验：" + reason + "；须显式 accept_unverified_risk=true，后台自动任务不得接受该风险");
        return "UNVERIFIED; 用户显式接受未核验风险; reason=" + reason;
    }

    private synchronized List<String> rememberTitles(String hash, String magnet, String releaseTitle) {
        Set<String> remembered = sourceTitles.getIfPresent(hash);
        LinkedHashSet<String> titles = new LinkedHashSet<>(remembered == null ? Set.of() : remembered);
        if (releaseTitle != null && !releaseTitle.isBlank()) titles.add(releaseTitle);
        try {
            for (String parameter : URI.create(magnet).getRawSchemeSpecificPart().substring(1).split("&")) {
                String[] pair = parameter.split("=", 2);
                if (pair.length == 2 && "dn".equalsIgnoreCase(pair[0])) {
                    String name = URLDecoder.decode(pair[1], StandardCharsets.UTF_8);
                    if (!name.isBlank()) titles.add(name);
                }
            }
        } catch (IllegalArgumentException failure) { throw rejected("磁力显示名称编码无效"); }
        // 同 hash 保留全部冲突声明而非最后一次提交的标题；过量证据拒绝，不截断丢失冲突。
        if (titles.size() > 64 || titles.stream().anyMatch(title -> title.length() > 4096)) {
            invalidTables.put(hash, "磁力来源声明超出安全上限");
            throw rejected("磁力来源声明超出安全上限");
        }
        sourceTitles.put(hash, Set.copyOf(titles));
        return new ArrayList<>(titles);
    }

    static final class Rejected extends BusinessException {
        private final String notice;

        Rejected(String reason) {
            super(ErrorCode.BAD_REQUEST, "提交安全检查拒绝：" + reason, HttpStatus.BAD_REQUEST);
            // 核验详情可能包含上游路径和文件名，微信只转述可公开的原因。
            notice = switch (String.valueOf(reason)) {
                case "未标明季度，无法确认目标季", "未取得 TMDB 本季集数", "未取得文件清单，无法确认入库内容",
                     "文件表季编号与目标季冲突", "发布季编号与目标季冲突", "无法确认作品名称" -> reason;
                default -> "资源未通过提交前核验，请在网页核对作品和文件清单";
            };
        }

        String notice() { return notice; }
    }

    private static BusinessException rejected(String reason) {
        return new Rejected(reason);
    }
}
