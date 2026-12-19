package com.medianexus.orchestrator.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.medianexus.orchestrator.config.EmbyProperties;
import com.medianexus.orchestrator.dto.telegram.TelegramAutomationContract.ChannelRunResponse;
import com.medianexus.orchestrator.integration.emby.EmbyClient;
import com.medianexus.orchestrator.integration.emby.EmbyCollection;
import com.medianexus.orchestrator.integration.emby.EmbyItemState;
import com.medianexus.orchestrator.integration.emby.EmbyLibrary;
import com.medianexus.orchestrator.mapper.TelegramForwardScoreMapper;
import com.medianexus.orchestrator.model.TelegramAutomationRun;
import com.medianexus.orchestrator.model.TelegramForwardScore;
import com.medianexus.orchestrator.service.TelegramForwardRanking.ScoredForward;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import com.medianexus.orchestrator.mapper.TelegramForwardScoreMapper.ManualRating;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.util.Set;
import java.util.ArrayList;
import java.util.stream.Collectors;
import com.medianexus.orchestrator.config.CloudDrive2Properties;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

@Service
public class TelegramForwardScoreSync implements TelegramForwardPosterGuard {
    private static final Logger log = LoggerFactory.getLogger(TelegramForwardScoreSync.class);
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private final TelegramForwardScoreMapper scores;
    private final EmbyClient embyClient;
    private final EmbyProperties embyProperties;
    private final TelegramForwardBadge badge;
    private volatile boolean tableReady;
    private final LocalStrmDeletion pointers;
    private final CloudDrive2Properties cloud;

    public TelegramForwardScoreSync(
            TelegramForwardScoreMapper scores,
            EmbyClient embyClient,
            EmbyProperties embyProperties,
            TelegramForwardBadge badge, LocalStrmDeletion pointers, CloudDrive2Properties cloud
    ) {
        this.scores = scores;
        this.embyClient = embyClient;
        this.embyProperties = embyProperties;
        this.badge = badge;
        this.pointers = pointers;
        this.cloud = cloud;
    }

    public synchronized void recordRun(TelegramAutomationRun run, List<ChannelRunResponse> channels) {
        if (run == null || run.getExecutionMode() == null || !Set.of("FOLLOW", "BACKFILL", "BACKFILL_FORCE").contains(run.getExecutionMode())) {
            return;
        }
        ensureTable();
        LocalDate day = run.getStartedAt() == null
                ? LocalDate.now(ZONE)
                : run.getStartedAt().toLocalDate();
        for (ScoredForward scored : TelegramForwardRanking.scoreRun(channels, pathsByFileKey(run.getMediaDelivery()), day, "FOLLOW".equals(run.getExecutionMode()))) {
            if (scores.selectById(scored.id()) != null) {
                continue;
            }
            TelegramForwardScore row = new TelegramForwardScore();
            row.setId(scored.id());
            row.setRunDay(scored.day());
            row.setScore(scored.score());
            row.setBadge(scored.badge());
            row.setFileKey(scored.fileKey());
            row.setMainLibraryPath(scored.libraryPath());
            row.setFolderName(scored.folderName());
            row.setFileCount(scored.fileCount());
            row.setPosterFrozen(false);
            scores.insert(row);
        }
    }

    public synchronized void attachPaths(JsonNode mediaDelivery) {
        ensureTable();
        Map<String, String> paths = pathsByFileKey(mediaDelivery);
        if (paths.isEmpty()) {
            return;
        }
        for (TelegramForwardScore row : scores.selectList(new LambdaQueryWrapper<TelegramForwardScore>()
                .isNull(TelegramForwardScore::getMainLibraryPath))) {
            String path = paths.get(row.getFileKey());
            if (!StringUtils.hasText(path)) {
                continue;
            }
            row.setMainLibraryPath(path);
            if (row.getFileCount() > 0) row.setFolderName(TelegramForwardRanking.folderName(path));
            scores.updateById(row);
        }
    }

    private String libraryId() {
        String name = StringUtils.hasText(embyProperties.getAdultOtherLibraryName())
                ? embyProperties.getAdultOtherLibraryName().trim() : "Adult - Other";
        List<EmbyLibrary> libraries = embyClient.listLibraries().stream()
                .filter(l -> AdminMediaLibraryScope.telegramName(name, l.name())).toList();
        if (libraries.size() != 1) throw new IllegalStateException("电报媒体库不唯一");
        return libraries.get(0).id();
    }

    private String ownerId() {
        return embyClient.listUsers().stream().filter(u -> u.administrator() && !u.disabled())
                .findFirst().orElseThrow().id();
    }

    private String identity(String id, String path, String pointer) {
        return sha256((id + "\n" + path + "\n" + pointer).getBytes(StandardCharsets.UTF_8));
    }

    synchronized MetadataResult rate(MetadataResult selected, double score) {
        ensureTable();
        String library = libraryId();
        String id = selected.id();
        var items = embyClient.metadataInventory(library, Set.of(id));
        var stale = new BusinessException(ErrorCode.CONFLICT, "影片或评分已变化，请重新核验");
        if (items.size() != 1) throw stale;
        var item = items.get(0);
        String path = item.path("Path").asText();
        String pointer = pointers.resolveOwnedMediaSourcePath(path);
        String hash = identity(id, path, pointer);
        if (!hash.equals(selected.identity()) || !matches(pointer, path, List.of())
                || item.hasNonNull("CommunityRating") || item.path("LockData").asBoolean()
                || scores.manualRatings().stream().anyMatch(r -> hash.equals(r.identityHash()))
                || scores.selectList(new LambdaQueryWrapper<TelegramForwardScore>()
                    .isNotNull(TelegramForwardScore::getMainLibraryPath)).stream()
                    .anyMatch(r -> matches(pointer, path, List.of(r)))) throw stale;
        String owner = ownerId();
        if (!pointer.equals(pointers.resolveOwnedMediaSourcePath(path))) throw stale;
        scores.saveManualRating(hash, score);
        if (!embyClient.fillRating(id, owner, path, score)) throw stale;
        var current = ((com.fasterxml.jackson.databind.node.ObjectNode)item).deepCopy().put("CommunityRating", score);
        boolean cover = item.path("ImageTags").hasNonNull("Primary");
        return MetadataResult.telegram(id, selected.name(), cover ? "FIXED" : "WAIT",
                        cover ? "已保存人工评分，不参与冠军评选" : "已保存人工评分，封面仍需核验")
                .observed(item, current, "不适用", "不适用", hash).withVersion(pointer);
    }

    List<MetadataResult> inspect(Set<String> ids) {
        return inspect(ids, (index, total) -> {});
    }

    synchronized List<MetadataResult> inspect(Set<String> ids, java.util.function.BiConsumer<Integer,Integer> progress) {
        ensureTable();
        String library = libraryId();
        String owner = ownerId();
        var manual = scores.manualRatings().stream().collect(Collectors.toMap(ManualRating::identityHash, ManualRating::rating));
        var videos = embyClient.metadataInventory(library, ids).stream()
                .filter(item -> TelegramForwardRanking.embyKey(item.path("Path").asText()) != null).toList();
        if (videos.isEmpty()) return List.of();
        var counts = videos.stream().collect(Collectors.groupingBy(
                i -> TelegramForwardRanking.embyKey(i.path("Path").asText()), Collectors.counting()));
        var byPath = scores.selectList(new LambdaQueryWrapper<TelegramForwardScore>()
                .isNotNull(TelegramForwardScore::getMainLibraryPath)).stream()
                .filter(r -> TelegramForwardRanking.embyKey(r.getMainLibraryPath()) != null)
                .collect(Collectors.groupingBy(r -> TelegramForwardRanking.embyKey(r.getMainLibraryPath())));
        var collections = embyClient.listCollections(library).stream().filter(c -> StringUtils.hasText(c.name()))
                .collect(Collectors.groupingBy(EmbyCollection::name));
        List<MetadataResult> report = new ArrayList<>();
        for (var video : videos) {
            String id = video.path("Id").asText();
            if (ids != null && !ids.contains(id)) continue;
            progress.accept(report.size(), videos.size());
            String path = video.path("Path").asText();
            String title = video.path("Name").asText("");
            if (MetadataResult.dateTitle(title))
                title = java.nio.file.Path.of(path).getFileName().toString().replaceFirst("[.]strm$", "");
            String key = TelegramForwardRanking.embyKey(path);
            String mark = "未核实";
            try {
                String pointer = pointers.resolveOwnedMediaSourcePath(path);
                String original = path;
                var rows = byPath.getOrDefault(key, List.of());
                if (path.endsWith(".mp4.strm") && pointer != null && pointer.endsWith(".mp4")
                        && (pointer.substring(0, pointer.length()-4) + ".mov").equals(
                                pointers.resolveOwnedMediaSourcePath(TelegramPlaybackSplit.original(path)))) {
                    original = TelegramPlaybackSplit.original(path);
                    rows = byPath.getOrDefault(TelegramForwardRanking.embyKey(original), List.of());
                    if (rows.size() != 1) throw new IllegalStateException("独立入口缺少唯一登记");
                }
                if (counts.get(key) != 1 || rows.size() > 1 || !matches(pointer, original, List.of())) {
                    report.add(MetadataResult.telegram(id, title, "SYSTEM", "播放入口与源文件无法唯一对应，需核对文件归属")
                            .observed(video, video, mark, mark, null));
                    continue;
                }
                if (!matches(pointer, original, rows)) {
                    var split = TelegramPlaybackSplit.separate(path, pointer, rows.get(0).getMainLibraryPath(),
                            pointers, embyClient, library);
                    if (split != null) {
                        report.add(MetadataResult.telegram(id, title, split.status(), split.reason())
                                .observed(video, video, mark, mark, null));
                        continue;
                    }
                    rows = List.of();
                }
                String hash = identity(id, path, pointer);
                Double personal = manual.get(hash);
                boolean champion = personal == null && !rows.isEmpty() && Boolean.TRUE.equals(rows.get(0).getBadge());
                var now = ((com.fasterxml.jackson.databind.node.ObjectNode)video).deepCopy();
                boolean missingPoster = !video.path("ImageTags").hasNonNull("Primary");
                boolean refreshFailed = false;
                if (missingPoster) {
                    try {
                        embyClient.refreshMissingImage(id);
                        if (hasPrimary(id)) now.withObject("/ImageTags").put("Primary", "verified");
                    } catch (RuntimeException unavailable) { refreshFailed = true; }
                }
                boolean ready = now.path("ImageTags").hasNonNull("Primary");
                mark = champion ? missingPoster ? "暂无" : posterBadge(id, rows.get(0)) : "不适用";
                MetadataResult outcome;
                if (!pointer.equals(pointers.resolveOwnedMediaSourcePath(path))) throw new IllegalStateException("播放文件已变化");
                if (personal != null || rows.isEmpty()) {
                    if (personal != null && embyClient.fillRating(id, owner, path, personal)) now.put("CommunityRating", personal);
                    boolean empty = !now.hasNonNull("CommunityRating");
                    outcome = MetadataResult.telegram(id, title, empty ? "MISSING" : "OK",
                            empty ? "缺少转发记录，可手动填写评分" : personal != null ? "保留人工评分，不参与冠军评选" : "保留已有评分");
                } else {
                    var row = rows.get(0);
                    if (ready) outcome = applyRow(row, id, title, path, collections, owner, now);
                    else {
                        if (embyClient.fillRating(id, owner, path, row.getScore())) now.put("CommunityRating", row.getScore());
                        outcome = MetadataResult.telegram(id, title, "WAIT", "已请求抽取封面，评分已核验");
                    }
                    // 仅以同 ID、同路径的读回确认评分，不能用计划评分补造结果。
                }
                if (!now.hasNonNull("CommunityRating") && (personal != null || !rows.isEmpty())) {
                    var fresh = embyClient.metadataInventory(library, Set.of(id));
                    if (fresh.size() == 1 && id.equals(fresh.get(0).path("Id").asText()) && path.equals(fresh.get(0).path("Path").asText())) {
                        now = ((com.fasterxml.jackson.databind.node.ObjectNode)fresh.get(0)).deepCopy();
                        ready = now.path("ImageTags").hasNonNull("Primary");
                    }
                }
                if (!ready) {
                    String cover = refreshFailed ? "封面生成请求失败，请重新核验" : "等待媒体库生成封面";
                    if (outcome.status().equals("MISSING"))
                        outcome = MetadataResult.telegram(id, title, "MISSING", cover + "。缺少转发记录，可手动填写评分");
                    else outcome = MetadataResult.telegram(id, title, refreshFailed ? "SYSTEM" : "WAIT", "评分已核验，" + cover);
                }
                String after = champion && ready ? posterBadge(id, rows.get(0)) : mark;
                if (!refreshFailed && !now.hasNonNull("CommunityRating") && (personal != null || !rows.isEmpty()))
                    outcome = MetadataResult.telegram(id, title, "WAIT", "评分尚未读回，等待重新核验");
                report.add(outcome.observed(video, now, mark, after, hash).withVersion(pointer));
            } catch (RuntimeException | IOException error) {
                log.warn("电报资料核验失败 item={} type={}", id, error.getClass().getSimpleName());
                report.add(MetadataResult.telegram(id, title, "SYSTEM", "未能确认封面或评分，重新核验会保留已有资料")
                        .observed(video, null, mark, "待核实", null));
            }
        }
        return report;
    }

    private String posterBadge(String id, TelegramForwardScore row) {
        if (row.getBadgedSha() == null) return "暂无";
        String hash = sha256(embyClient.getPrimaryImage(id));
        if (hash.equals(row.getBadgedSha())) return "冠军";
        return hash.equals(row.getOriginalSha()) ? "暂无" : "自选封面";
    }

    private boolean matches(String pointer, String path, List<TelegramForwardScore> rows) {
        String marker = "/Adult/Other/电报/";
        if (pointer == null || !pointer.contains(marker) || !path.contains("/电报/")
                || !TelegramForwardRanking.embyKey(path).equals(TelegramForwardRanking.embyKey(pointer))) return false;
        if (!java.nio.file.Path.of(pointer).normalize().equals(java.nio.file.Path.of(pointer))) return false;
        if (!pointer.startsWith(cloud.getMediaSourcePathPrefix() + "/")) return false;
        String relative = pointer.substring(pointer.indexOf("/电报/"));
        int dot = relative.lastIndexOf('.');
        if (dot <= relative.lastIndexOf('/') || !VideoFileExtensions.isVideo(relative)
                || !path.substring(path.indexOf("/电报/")).equals(relative.substring(0, dot) + ".strm")) return false;
        if (rows.isEmpty()) return true;
        String saved = rows.get(0).getMainLibraryPath();
        return saved != null && saved.contains(marker) && pointer.substring(pointer.indexOf(marker)).equals(saved.substring(saved.indexOf(marker)));
    }

    @Override
    public boolean isFrozen(String collectionId) {
        if (!StringUtils.hasText(collectionId)) {
            return false;
        }
        try {
            ensureTable();
        } catch (RuntimeException exception) {
            log.warn("Telegram 转发封面接冻查询失败", exception);
            return false;
        }
        Long frozen = scores.selectCount(new LambdaQueryWrapper<TelegramForwardScore>()
                .eq(TelegramForwardScore::getBoxsetId, collectionId)
                .eq(TelegramForwardScore::getPosterFrozen, true));
        return frozen != null && frozen > 0;
    }

    private MetadataResult applyRow(TelegramForwardScore row, String id, String title, String path,
                                    Map<String, List<EmbyCollection>> collections, String owner,
                                    com.fasterxml.jackson.databind.node.ObjectNode now) throws IOException {
        row.setMovieId(id);
        boolean changed = embyClient.fillRating(id, owner, path, row.getScore());
        if (changed) now.put("CommunityRating", row.getScore());
        boolean champion = Boolean.TRUE.equals(row.getBadge());
        boolean needsBox = row.getFolderName() != null && row.getFileCount() > 1;
        if (champion) changed |= stampMovie(id, row);
        if (needsBox) {
            var boxes = collections.getOrDefault(row.getFolderName(), List.of());
            if (boxes.size() != 1 || embyClient.listCollectionVideoItems(boxes.get(0).id()).stream()
                    .noneMatch(member -> id.equals(member.id()))) {
                scores.updateById(row);
                return MetadataResult.telegram(id, title, "WAIT", "主片已处理，等待核实合集成员");
            }
            String boxId = boxes.get(0).id();
            row.setBoxsetId(boxId);
            if (!hasPrimary(boxId)) {
                scores.updateById(row);
                return MetadataResult.telegram(id, title, "WAIT", "主片已处理，等待合集封面");
            }
            changed |= embyClient.fillRating(boxId, owner, null, row.getScore());
            if (champion) {
                row.setPosterFrozen(true);
                changed |= stampBoxset(boxId, row);
            }
        }
        if (row.getScoreWrittenAt() == null || changed) row.setScoreWrittenAt(LocalDateTime.now());
        if (champion && (row.getBadgeWrittenAt() == null || changed)) row.setBadgeWrittenAt(LocalDateTime.now());
        scores.updateById(row);
        return MetadataResult.telegram(id, title, changed ? "FIXED" : "OK",
                (changed ? "已补齐并读回" : "保留已有资料") + (champion ? " · 冠军封面已检查" : ""));
    }

    private boolean stampMovie(String itemId, TelegramForwardScore row) throws IOException {
        byte[] current = embyClient.getPrimaryImage(itemId);
        if (leaveUnchanged(sha256(current), row.getBadgedSha(), row.getOriginalSha())) {
            return false;
        }
        byte[] burned = badge.apply(current);
        row.setOriginalSha(sha256(current));
        row.setBadgedSha(sha256(burned));
        scores.updateById(row);
        embyClient.uploadPrimaryImage(itemId, burned);
        if (!sha256(burned).equals(sha256(embyClient.getPrimaryImage(itemId))))
            throw new IOException("角标读回失败");
        return true;
    }

    private boolean stampBoxset(String itemId, TelegramForwardScore row) throws IOException {
        byte[] current = embyClient.getPrimaryImage(itemId);
        String original = scores.collectionOriginal(row.getId(), itemId);
        if (leaveUnchanged(sha256(current), row.getBoxsetBadgedSha(), original)) {
            return false;
        }
        byte[] burned = badge.apply(current);
        scores.saveCollectionOriginal(row.getId(), itemId, sha256(current));
        row.setBoxsetBadgedSha(sha256(burned));
        scores.updateById(row);
        embyClient.uploadPrimaryImage(itemId, burned);
        if (!sha256(burned).equals(sha256(embyClient.getPrimaryImage(itemId))))
            throw new IOException("角标读回失败");
        return true;
    }

    /** A stored badge hash that still matches is done. Anything other than the saved original is a user replacement. */
    static boolean leaveUnchanged(String currentSha, String storedBadge, String originalSha) {
        if (storedBadge == null) {
            return false;
        }
        if (storedBadge.equals(currentSha)) {
            return true;
        }
        return originalSha == null || !originalSha.equals(currentSha);
    }

    private boolean hasPrimary(String itemId) {
        return embyClient.listItemStates(List.of(itemId)).stream().anyMatch(EmbyItemState::hasPrimaryImage);
    }

    private Map<String, String> pathsByFileKey(JsonNode mediaDelivery) {
        Map<String, String> paths = new HashMap<>();
        if (mediaDelivery == null) {
            return paths;
        }
        for (JsonNode file : mediaDelivery.path("files")) {
            String key = file.path("key").asText("");
            String path = file.path("libraryPath").asText("");
            if (StringUtils.hasText(key) && StringUtils.hasText(path)) {
                paths.merge(key, path, (a,b) -> a.equals(b) ? a : "");
            }
        }
        return paths;
    }

    private void ensureTable() {
        if (!tableReady) {
            scores.createTableIfNotExists();
            scores.createCollectionOriginals();
            scores.createManualRatings();
            tableReady = true;
        }
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
