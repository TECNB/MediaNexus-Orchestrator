package com.medianexus.orchestrator.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.medianexus.orchestrator.config.EmbyProperties;
import com.medianexus.orchestrator.dto.telegram.TelegramAutomationContract.ChannelRunResponse;
import com.medianexus.orchestrator.integration.emby.EmbyClient;
import com.medianexus.orchestrator.integration.emby.EmbyCollection;
import com.medianexus.orchestrator.integration.emby.EmbyItem;
import com.medianexus.orchestrator.integration.emby.EmbyItemState;
import com.medianexus.orchestrator.integration.emby.EmbyLibrary;
import com.medianexus.orchestrator.mapper.TelegramForwardScoreMapper;
import com.medianexus.orchestrator.model.TelegramAutomationRun;
import com.medianexus.orchestrator.model.TelegramForwardScore;
import com.medianexus.orchestrator.service.TelegramForwardRanking.ScoredForward;
import java.io.IOException;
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
import org.springframework.scheduling.annotation.Scheduled;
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

    public TelegramForwardScoreSync(
            TelegramForwardScoreMapper scores,
            EmbyClient embyClient,
            EmbyProperties embyProperties,
            TelegramForwardBadge badge
    ) {
        this.scores = scores;
        this.embyClient = embyClient;
        this.embyProperties = embyProperties;
        this.badge = badge;
    }

    public void recordScheduledFollow(TelegramAutomationRun run, List<ChannelRunResponse> channels) {
        if (run == null || !"SCHEDULED".equals(run.getTriggerType()) || !"FOLLOW".equals(run.getExecutionMode())) {
            return;
        }
        ensureTable();
        LocalDate day = run.getStartedAt() == null
                ? LocalDate.now(ZONE)
                : run.getStartedAt().toLocalDate();
        for (ScoredForward scored : TelegramForwardRanking.scoreRun(channels, pathsByFileKey(run.getMediaDelivery()), day)) {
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

    public void attachPaths(JsonNode mediaDelivery) {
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
            row.setFolderName(TelegramForwardRanking.folderName(path));
            scores.updateById(row);
        }
    }

    @Scheduled(fixedDelay = 900_000, initialDelay = 120_000)
    public void recheckPending() {
        recheckScheduled();
    }

    @Scheduled(cron = "0 0 4 * * *", zone = "Asia/Shanghai")
    public void recheckDaily() {
        recheckScheduled();
    }

    public void recheckScheduled() {
        try {
            recheck();
        } catch (RuntimeException exception) {
            log.warn("Telegram 转发评分复检失败", exception);
        }
    }

    public synchronized void recheck() {
        ensureTable();
        List<TelegramForwardScore> pending = scores.selectList(new LambdaQueryWrapper<TelegramForwardScore>()
                .isNotNull(TelegramForwardScore::getMainLibraryPath)
                .and(open -> open.isNull(TelegramForwardScore::getScoreWrittenAt)
                        .or(badgeRow -> badgeRow.eq(TelegramForwardScore::getBadge, true)
                                .isNull(TelegramForwardScore::getBadgeWrittenAt))));
        if (pending.isEmpty()) {
            return;
        }
        String libraryName = StringUtils.hasText(embyProperties.getAdultOtherLibraryName())
                ? embyProperties.getAdultOtherLibraryName().trim()
                : "Adult - Other";
        EmbyLibrary library = embyClient.listLibraries().stream()
                .filter(item -> libraryName.equalsIgnoreCase(item.name()))
                .findFirst()
                .orElse(null);
        if (library == null) {
            log.warn("Telegram 转发评分复检未找到媒体库 {}", libraryName);
            return;
        }
        String ownerId = embyClient.listUsers().stream()
                .filter(user -> user.administrator() && !user.disabled())
                .map(user -> user.id())
                .findFirst()
                .orElse(null);
        if (ownerId == null) {
            log.warn("Telegram 转发评分复检未找到 Emby 管理员");
            return;
        }
        Map<String, EmbyItem> moviesByKey = new HashMap<>();
        for (EmbyItem item : embyClient.listLibraryVideoItems(library.id())) {
            String key = TelegramForwardRanking.embyKey(item.path());
            if (key != null) {
                moviesByKey.putIfAbsent(key, item);
            }
        }
        Map<String, EmbyCollection> collectionsByName = new HashMap<>();
        for (EmbyCollection collection : embyClient.listCollections(library.id())) {
            if (StringUtils.hasText(collection.name())) {
                collectionsByName.putIfAbsent(collection.name(), collection);
            }
        }
        for (TelegramForwardScore row : pending) {
            try {
                applyRow(row, moviesByKey, collectionsByName, ownerId);
            } catch (RuntimeException | IOException exception) {
                log.warn("Telegram 转发评分未写入 id={}", row.getId(), exception);
            }
        }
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

    private void applyRow(
            TelegramForwardScore row,
            Map<String, EmbyItem> moviesByKey,
            Map<String, EmbyCollection> collectionsByName,
            String ownerId
    ) throws IOException {
        EmbyItem movie = moviesByKey.get(TelegramForwardRanking.embyKey(row.getMainLibraryPath()));
        if (movie == null) {
            return;
        }
        row.setMovieId(movie.id());
        EmbyCollection boxset = row.getFolderName() == null ? null : collectionsByName.get(row.getFolderName());
        if (boxset != null) {
            row.setBoxsetId(boxset.id());
        }
        boolean expectsCollection = row.getFolderName() != null
                && row.getFileCount() != null
                && row.getFileCount() > 1;
        if (row.getScoreWrittenAt() == null) {
            writeScore(movie.id(), ownerId, row.getScore(), movie.communityRating());
            if (boxset != null) {
                writeScore(boxset.id(), ownerId, row.getScore(), null);
            }
            if (!(expectsCollection && boxset == null)) {
                row.setScoreWrittenAt(LocalDateTime.now());
            }
            scores.updateById(row);
        }
        if (!Boolean.TRUE.equals(row.getBadge()) || row.getBadgeWrittenAt() != null) {
            return;
        }
        if (expectsCollection && boxset == null) {
            return;
        }
        if (!hasPrimary(movie.id()) || (expectsCollection && !hasPrimary(boxset.id()))) {
            return;
        }
        if (boxset != null && hasPrimary(boxset.id())) {
            row.setPosterFrozen(true);
            scores.updateById(row);
        }
        boolean movieDone = stampMovie(movie.id(), row);
        boolean boxsetDone = boxset == null || !hasPrimary(boxset.id()) || stampBoxset(boxset.id(), row);
        if (movieDone && boxsetDone) {
            row.setBadgeWrittenAt(LocalDateTime.now());
        }
        scores.updateById(row);
    }

    private void writeScore(String itemId, String ownerId, double score, Double current) {
        if (current != null && Math.abs(current - score) < 0.05) {
            return;
        }
        embyClient.updateCommunityRating(itemId, ownerId, score);
    }

    private boolean stampMovie(String itemId, TelegramForwardScore row) throws IOException {
        byte[] current = embyClient.getPrimaryImage(itemId);
        if (leaveUnchanged(sha256(current), row.getBadgedSha(), row.getOriginalSha())) {
            return true;
        }
        byte[] burned = badge.apply(current);
        embyClient.uploadPrimaryImage(itemId, burned);
        row.setOriginalSha(sha256(current));
        row.setBadgedSha(sha256(burned));
        return true;
    }

    private boolean stampBoxset(String itemId, TelegramForwardScore row) throws IOException {
        byte[] current = embyClient.getPrimaryImage(itemId);
        if (leaveUnchanged(sha256(current), row.getBoxsetBadgedSha(), null)) {
            return true;
        }
        byte[] burned = badge.apply(current);
        embyClient.uploadPrimaryImage(itemId, burned);
        row.setBoxsetBadgedSha(sha256(burned));
        return true;
    }

    /** A stored badge hash that still matches is done. Anything other than the saved original is a user replacement. */
    private boolean leaveUnchanged(String currentSha, String storedBadge, String originalSha) {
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
                paths.put(key, path);
            }
        }
        return paths;
    }

    private void ensureTable() {
        if (!tableReady) {
            scores.createTableIfNotExists();
            tableReady = true;
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
