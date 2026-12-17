package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.medianexus.orchestrator.integration.tmdb.TmdbClient;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** Catalog-owned series names shared by discovery and the final submission boundary. */
@Component
public class SeriesReleaseAliases {
    private static final Logger log = LoggerFactory.getLogger(SeriesReleaseAliases.class);
    private final TmdbClient tmdb;
    private final Cache<Integer, CatalogNames> cache = CacheBuilder.newBuilder().maximumSize(512)
            .expireAfterWrite(2, TimeUnit.HOURS).build();

    public SeriesReleaseAliases(TmdbClient tmdb) { this.tmdb = tmdb; }

    java.util.concurrent.CompletionStage<java.util.Map<Integer, Long>> prepareRuntimes(int id, int season) {
        return tmdb.prepareEpisodeSeconds(id, season);
    }

    java.util.Map<Integer, Long> runtimes(Integer id, int season) {
        return id == null ? java.util.Map.of() : tmdb.episodeSeconds(id, season);
    }

    public ReleaseTarget enrich(Integer tmdbId, ReleaseTarget target) {
        if (tmdbId == null || target.season() == null) return target;
        try {
            CatalogNames names = cache.getIfPresent(tmdbId);
            if (names == null) {
                JsonNode local = tmdb.getTvDetails(tmdbId, "zh-CN");
                JsonNode english = tmdb.getTvDetails(tmdbId, "en-US");
                if (local.path("id").asInt(-1) != tmdbId || english.path("id").asInt(-1) != tmdbId)
                    return target;
                LinkedHashSet<String> titles = new LinkedHashSet<>();
                add(titles, english.path("name").asText(""));
                for (JsonNode details : List.of(local, english)) {
                    add(titles, details.path("name").asText(""));
                    add(titles, details.path("original_name").asText(""));
                }
                try {
                    JsonNode alternatives = tmdb.getTvAlternativeTitles(tmdbId);
                    if (alternatives.path("id").asInt(-1) == tmdbId) for (JsonNode alias : alternatives.path("results")) {
                        String type = alias.path("type").asText("").toLowerCase(java.util.Locale.ROOT);
                        if (type.contains("working") || type.contains("production") || type.contains("literal")) continue;
                        if (List.of("US", "GB", "CN", "TW", "HK", "KR", "JP").contains(alias.path("iso_3166_1").asText()))
                            add(titles, alias.path("title").asText(""));
                    }
                } catch (RuntimeException failure) {
                    log.warn("Series alternative titles unavailable tmdbId={}; retaining verified basic names", tmdbId);
                }
                names = new CatalogNames(List.copyOf(titles), local, english);
                cache.put(tmdbId, names);
            }
            if (!uniqueSeason(names.local(), target.season()) || !uniqueSeason(names.english(), target.season())) return target;
            CatalogNames verified = names;
            if (target.titles().stream().noneMatch(title -> verified.titles().stream()
                    .anyMatch(alias -> ReleaseTarget.comparable(title).equals(ReleaseTarget.comparable(alias))))) return target;
            LinkedHashSet<String> titles = new LinkedHashSet<>();
            titles.add(target.titles().get(0));
            titles.addAll(names.titles());
            titles.addAll(target.titles());
            var countries = names.local().path("origin_country");
            if (countries.isArray() && countries.size() == 1 && countries.equals(names.english().path("origin_country"))) {
                String region = countries.get(0).asText();
                String original = names.local().path("original_name").asText("");
                if (region.matches("US|GB") && original.equals(names.english().path("original_name").asText(""))
                        && original.matches("[a-zA-Z]+(?: [a-zA-Z]+)+"))
                    titles.add(original + ("GB".equals(region) ? " UK" : " US"));
            }
            Integer count = null;
            for (JsonNode node : names.local().path("seasons")) {
                if (node.path("season_number").asInt(-1) == target.season()
                        && node.path("episode_count").isIntegralNumber() && node.path("episode_count").asInt() > 0)
                    count = node.path("episode_count").asInt();
            }
            return new ReleaseTarget(List.copyOf(titles), target.year(), target.season(), target.quality(), count,
                    onlyRegularSeason(names.local()) && onlyRegularSeason(names.english()) && target.season() > 0,
                    priorEpisodes(names, target.season(), count), firstAirYear(names));
        } catch (RuntimeException failure) {
            log.warn("Series release aliases unavailable tmdbId={}; retaining original identity", tmdbId);
            return target;
        }
    }

    private Integer firstAirYear(CatalogNames names) {
        String date = names.local().path("first_air_date").asText("");
        if (!date.matches("(?:19|20)\\d{2}-\\d{2}-\\d{2}") || !date.equals(names.english().path("first_air_date").asText("")))
            return null;
        return Integer.valueOf(date.substring(0, 4));
    }

    private static int priorEpisodes(CatalogNames names, int season, Integer count) {
        if (season <= 1 || season > 99 || count == null) return 0;
        int offset = 0;
        for (int number = 1; number <= season; number++) {
            int local = episodeCount(names.local(), number);
            if (local <= 0 || local != episodeCount(names.english(), number)) return 0;
            if (number < season) offset = Math.addExact(offset, local);
        }
        return offset;
    }

    private static int episodeCount(JsonNode details, int season) {
        if (!uniqueSeason(details, season)) return 0;
        for (JsonNode node : details.path("seasons")) {
            if (node.path("season_number").asInt(-1) == season && node.path("episode_count").isInt())
                return node.path("episode_count").intValue();
        }
        return 0;
    }

    private static boolean onlyRegularSeason(JsonNode details) {
        int regular = 0;
        for (JsonNode node : details.path("seasons")) {
            if (!node.path("season_number").isIntegralNumber()) return false;
            if (node.path("season_number").asInt() > 0) regular++;
        }
        return regular == 1 && details.path("number_of_seasons").asInt(1) == 1;
    }

    private static boolean uniqueSeason(JsonNode details, int season) {
        int matches = 0;
        for (JsonNode node : details.path("seasons"))
            if (node.path("season_number").isIntegralNumber() && node.path("season_number").intValue() == season) matches++;
        return matches == 1;
    }
    private static void add(LinkedHashSet<String> titles, String title) {
        if (!title.isBlank() && title.length() <= 255 && titles.size() < 16) titles.add(title.strip());
    }
    private record CatalogNames(List<String> titles, JsonNode local, JsonNode english) { }
}
