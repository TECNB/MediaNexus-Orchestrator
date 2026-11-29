package com.medianexus.orchestrator.service.ltx;

import com.medianexus.orchestrator.integration.javdb.JavdbEdition;
import com.medianexus.orchestrator.integration.javdb.JavdbMagnet;
import com.medianexus.orchestrator.integration.openlist.Ed2kFileLink;
import java.util.List;
import java.util.Optional;

/** Pure rules for the in-place LTX swap. Magnets are never selected. */
public final class LtxReplacement {

    public static final int MIN_DAYS = 1;
    public static final int MAX_DAYS = 365;
    public static final int DEFAULT_DAILY_DAYS = 7;
    public static final int DEFAULT_WEEKLY_DAYS = 30;

    private LtxReplacement() {
    }

    public record Settings(boolean enabled, int dailyDays, int weeklyDays) {
    }

    public record Choice(String url, Ed2kFileLink link) {
    }

    public static Settings settings(boolean enabled, int dailyDays, int weeklyDays) {
        if (dailyDays < MIN_DAYS || dailyDays > MAX_DAYS || weeklyDays < MIN_DAYS || weeklyDays > MAX_DAYS
                || weeklyDays < dailyDays) {
            throw new IllegalArgumentException("回看天数需在 1 到 365 之间，且每周不小于每日");
        }
        return new Settings(enabled, dailyDays, weeklyDays);
    }

    /** Largest single-file LTX ED2K. A magnet is rejected even when its name contains LTX. */
    public static Optional<Choice> choose(List<JavdbMagnet> magnets) {
        Choice best = null;
        if (magnets == null) {
            return Optional.empty();
        }
        for (JavdbMagnet magnet : magnets) {
            String url = magnet == null ? null : magnet.magnet();
            if (url == null || !url.regionMatches(true, 0, "ed2k://", 0, 7)) {
                continue;
            }
            var parsed = Ed2kFileLink.parse(url);
            if (parsed.isEmpty() || !JavdbEdition.isLtx(parsed.get().filename())) {
                continue;
            }
            if (best == null || parsed.get().sizeBytes() > best.link.sizeBytes()) {
                best = new Choice(url, parsed.get());
            }
        }
        return Optional.ofNullable(best);
    }

    public static boolean alreadyLtx(String path) {
        return JavdbEdition.isLtx(path);
    }

    /** Replace a configured prefix. Returns null when the path is not inside that prefix. */
    public static String mapPrefix(String path, String from, String to) {
        if (path == null || from == null || to == null || from.isBlank() || to.isBlank()) {
            return null;
        }
        String normalized = stripTrailingSlash(path);
        String source = stripTrailingSlash(from);
        String target = stripTrailingSlash(to);
        if (normalized.equals(source)) {
            return target;
        }
        if (!normalized.startsWith(source + "/")) {
            return null;
        }
        return target + normalized.substring(source.length());
    }

    public static String parent(String path) {
        int slash = path == null ? -1 : path.lastIndexOf('/');
        return slash <= 0 ? null : path.substring(0, slash);
    }

    public static String fileName(String path) {
        int slash = path == null ? -1 : path.lastIndexOf('/');
        return slash < 0 || slash == path.length() - 1 ? null : path.substring(slash + 1);
    }

    private static String stripTrailingSlash(String path) {
        String value = path.trim();
        while (value.length() > 1 && value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        return value;
    }
}
