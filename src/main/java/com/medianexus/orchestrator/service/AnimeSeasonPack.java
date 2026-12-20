package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.medianexus.orchestrator.integration.guangya.TorrentFileTable;
import com.medianexus.orchestrator.integration.prowlarr.TorrentMetadata;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;
import java.util.regex.Pattern;

/** 只核对公开种子目录，合集发布时间不能代替字幕组逐集发布日。 */
public record AnimeSeasonPack(@JsonProperty("candidate_ref") String ref, @JsonProperty("tmdb_id") int tmdb,
                              int season, String btih, List<Long> sizes, @JsonProperty("median_bytes") long median,
                              @JsonProperty("estimated_mbps") BigDecimal rate, boolean continuous,
                              @JsonProperty("first_episode") int firstEpisode) {
    private static final Pattern TORRENT = Pattern.compile(
            "https://(?:mikanani\\.me|mikanime\\.tv)/Download/[0-9]{8}/([a-fA-F0-9]{40})\\.torrent");
    private static final Pattern VIDEO = Pattern.compile("(?i)\\.(mkv|mp4|avi|m4v|ts|m2ts|webm)$");
    private static final Pattern EXTRA = Pattern.compile("(?i)(?:^|[\\W_])(?:sample|trailer|ncop|nced|ova|sp)\\d*(?:$|[\\W_])|特典|特别篇");
    private static final ReleaseTitleTagParser TAGS = new ReleaseTitleTagParser();

    record Verified(AnimeSeasonPack pack, TorrentFileTable table, String title) {}

    static Integer mainEpisode(String path) {
        if (!VIDEO.matcher(path).find() || EXTRA.matcher(path).find()) return null;
        return AnimeFollowService.releaseEpisode(path.substring(path.lastIndexOf('/') + 1));
    }

    static boolean supported(String url) { return url != null && TORRENT.matcher(url).matches(); }

    static TorrentFileTable fetch(HttpClient client, String url) {
        var match = TORRENT.matcher(url);
        if (!match.matches()) return null;
        try {
            var request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(7)).GET().build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (var body = response.body()) {
                if (response.statusCode() != 200) return null;
                return TorrentMetadata.parse(body.readNBytes(TorrentMetadata.MAX_BYTES + 1), match.group(1));
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return null;
        } catch (java.io.IOException | RuntimeException unavailable) {
            return null;
        }
    }

    static AnimeSeasonPack verify(TorrentFileTable table, String ref, int tmdb, int season, int count, int prior,
                                  int offset, String dpi) {
        if (table == null || count < 2 || tmdb <= 0) return null;
        var byEpisode = new TreeMap<Integer, Long>();
        var expectedSeason = List.of(String.format(Locale.ROOT, "S%02d", season));
        var resolution = TAGS.parse(dpi).resolutionTags();
        for (var file : table.files()) {
            if (!VIDEO.matcher(file.path()).find() || EXTRA.matcher(file.path()).find()) continue;
            String name = file.path().substring(file.path().lastIndexOf('/') + 1);
            var seasons = TAGS.explicitSeasonTags(AnimeFollowService.normalizeSeasonSeparator(file.path()));
            var heights = TAGS.parse(name).resolutionTags();
            if (!seasons.isEmpty() && !seasons.equals(expectedSeason)
                    || !heights.isEmpty() && !heights.equals(resolution)) return null;
            Integer raw = mainEpisode(file.path());
            if (raw == null || raw <= 0 || file.sizeBytes() <= 0 || byEpisode.put(raw, file.sizeBytes()) != null)
                return null;
        }
        if (byEpisode.size() != count || byEpisode.lastKey() - byEpisode.firstKey() != count - 1) return null;
        int shift = byEpisode.firstKey() - 1;
        if (shift != 0 && shift != prior || offset != 0 && offset != -shift) return null;
        var sizes = List.copyOf(byEpisode.values());
        var sorted = sizes.stream().sorted().toList();
        long median = (sorted.get((count - 1) / 2) + sorted.get(count / 2)) / 2;
        return new AnimeSeasonPack(ref, tmdb, season, table.identity().btih(), sizes, median,
                BigDecimal.valueOf(median).divide(BigDecimal.valueOf(180_000_000), 2, RoundingMode.HALF_UP), shift != 0, byEpisode.firstKey());
    }
}
