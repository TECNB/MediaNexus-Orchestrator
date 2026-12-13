package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.medianexus.orchestrator.dto.telegram.TelegramAutomationContract.ChannelRunResponse;
import java.text.Normalizer;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Freeze one run at a time. Only FOLLOW resources compete for the badge. */
final class TelegramForwardRanking {
    private static final double[][] ANCHORS = {
            {1.00, 7.0}, {1.26, 8.0}, {1.84, 9.2}, {3.50, 10.0}
    };
    private static final String LIBRARY_MARKER = "/电报/";

    record ScoredForward(
            String id,
            LocalDate day,
            double score,
            boolean badge,
            String fileKey,
            String libraryPath,
            String folderName,
            int fileCount
    ) {
    }

    private TelegramForwardRanking() {
    }

    static double score(double ratio) {
        if (ratio >= ANCHORS[ANCHORS.length - 1][0]) {
            return 10.0;
        }
        for (int index = 0; index < ANCHORS.length - 1; index++) {
            double leftRatio = ANCHORS[index][0];
            double leftScore = ANCHORS[index][1];
            double rightRatio = ANCHORS[index + 1][0];
            double rightScore = ANCHORS[index + 1][1];
            if (ratio > rightRatio) {
                continue;
            }
            if (ratio <= leftRatio) {
                return leftScore;
            }
            double weight = (Math.log(ratio) - Math.log(leftRatio)) / (Math.log(rightRatio) - Math.log(leftRatio));
            return Math.round((leftScore + weight * (rightScore - leftScore)) * 10.0) / 10.0;
        }
        return 10.0;
    }

    static List<ScoredForward> scoreRun(List<ChannelRunResponse> channels, Map<String, String> pathsByFileKey, LocalDate day) {
        return scoreRun(channels, pathsByFileKey, day, true);
    }

    static List<ScoredForward> scoreRun(List<ChannelRunResponse> channels, Map<String, String> pathsByFileKey,
                                         LocalDate day, boolean follow) {
        List<ScoredForward> companions = new ArrayList<>();
        List<Pending> pending = new ArrayList<>();
        for (ChannelRunResponse channel : channels) {
            JsonNode worker = channel.workerResponse();
            if (worker == null || (follow && worker.has("nextBackfillBeforeMessageId"))) {
                continue;
            }
            for (JsonNode resource : worker.path("selectedResources")) {
                Pending row = pending(channel.sourceId(), resource, pathsByFileKey, day);
                if (row != null) {
                    pending.add(row);
                    for (JsonNode file : resource.path("mediaFiles")) {
                        if (!file.path("messageId").canConvertToLong()) continue;
                        String key = channel.sourceId() + ":" + file.path("messageId").asLong();
                        if (!key.equals(row.fileKey())) {
                            companions.add(new ScoredForward("part:" + key, day, score(row.ratio()), false,
                                    key, pathsByFileKey.get(key), null, 0));
                        }
                    }
                }
            }
        }
        Pending winner = pending.stream()
                .max(Comparator.comparingDouble(Pending::ratio).thenComparingDouble(Pending::rate).thenComparing(Pending::id))
                .filter(row -> row.ratio >= 1.84)
                .orElse(null);
        List<ScoredForward> scored = new ArrayList<>();
        for (Pending row : pending) {
            scored.add(new ScoredForward(
                    row.id, day, score(row.ratio), follow && winner != null && winner.id.equals(row.id),
                    row.fileKey, row.libraryPath, row.folderName, row.fileCount
            ));
        }
        scored.addAll(companions);
        return scored;
    }

    static String embyKey(String path) {
        String rest = libraryRest(path);
        if (rest == null) {
            return null;
        }
        String stripped = rest.replaceFirst("(?i)\\.[a-z0-9]{2,5}$", "");
        return Normalizer.normalize(stripped, Normalizer.Form.NFKC)
                .replaceAll("\\s+", " ")
                .trim()
                .toLowerCase(Locale.ROOT);
    }

    static String folderName(String libraryPath) {
        String rest = libraryRest(libraryPath);
        if (rest == null) {
            return null;
        }
        int slash = rest.indexOf('/');
        return slash < 0 ? null : rest.substring(0, slash);
    }

    private static Pending pending(long sourceId, JsonNode resource, Map<String, String> pathsByFileKey, LocalDate day) {
        if (!"FORWARDED".equals(resource.path("status").asText()) || !resource.path("forwardRate").isNumber()
                || !resource.path("threshold").isNumber()) {
            return null;
        }
        double rate = resource.path("forwardRate").asDouble();
        double threshold = resource.path("threshold").asDouble();
        if (threshold <= 0 || rate / threshold < 1.0 || !resource.path("resourceId").isTextual()) {
            return null;
        }
        JsonNode main = null;
        int fileCount = 0;
        for (JsonNode file : resource.path("mediaFiles")) {
            fileCount++;
            if (main == null || file.path("size").asLong() > main.path("size").asLong()) {
                main = file;
            }
        }
        if (main == null || !main.path("messageId").canConvertToLong()) {
            return null;
        }
        // 新 Worker 明确标记主视频，旧记录仍按已转发文件大小确定。冲突时不把评分写给另一版本。
        if (resource.has("mainMediaMessageId") && (!resource.path("mainMediaMessageId").isIntegralNumber()
                || resource.path("mainMediaMessageId").asLong() != main.path("messageId").asLong())) return null;
        String fileKey = sourceId + ":" + main.path("messageId").asLong();
        String libraryPath = pathsByFileKey.get(fileKey);
        return new Pending(
                sourceId + ":" + resource.path("resourceId").asText(),
                day,
                rate / threshold,
                rate,
                fileKey,
                libraryPath,
                folderName(libraryPath),
                fileCount
        );
    }

    private static String libraryRest(String path) {
        if (path == null) {
            return null;
        }
        String normalized = path.replace('\\', '/');
        int marker = normalized.indexOf(LIBRARY_MARKER);
        if (marker < 0) {
            return null;
        }
        String rest = normalized.substring(marker + LIBRARY_MARKER.length());
        return rest.isBlank() ? null : rest;
    }

    private record Pending(
            String id,
            LocalDate day,
            double ratio,
            double rate,
            String fileKey,
            String libraryPath,
            String folderName,
            int fileCount
    ) {
    }
}
