package com.medianexus.orchestrator.integration.tmdb;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.config.TmdbProperties;
import com.medianexus.orchestrator.integration.tmdb.TmdbClientException.Reason;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

@Component
public class TmdbClient {

    private final TmdbProperties properties;
    private final ObjectMapper objectMapper;
    private volatile Transport transport;
    private final com.google.common.cache.Cache<Integer, Long> movieSeconds =
            com.google.common.cache.CacheBuilder.newBuilder().maximumSize(512)
                    .expireAfterWrite(2, java.util.concurrent.TimeUnit.HOURS).build();

    public Long movieSeconds(int movie) { return movieSeconds.getIfPresent(movie); }

    private record SeasonKey(int series, int season) {}
    private final com.google.common.cache.Cache<SeasonKey, java.util.Map<Integer, Long>> runtimes =
            com.google.common.cache.CacheBuilder.newBuilder().maximumSize(512)
                    .expireAfterWrite(2, java.util.concurrent.TimeUnit.HOURS).build();
    private final java.util.concurrent.ConcurrentMap<SeasonKey, java.util.concurrent.CompletableFuture<java.util.Map<Integer, Long>>>
            pending = new java.util.concurrent.ConcurrentHashMap<>();

    public java.util.Map<Integer, Long> episodeSeconds(int series, int season) {
        return runtimes.asMap().getOrDefault(new SeasonKey(series, season), java.util.Map.of());
    }

    public java.util.concurrent.CompletionStage<java.util.Map<Integer, Long>> prepareEpisodeSeconds(int series, int season) {
        var key = new SeasonKey(series, season);
        var cached = runtimes.getIfPresent(key);
        if (cached != null) return java.util.concurrent.CompletableFuture.completedFuture(cached);
        var lookup = pending.computeIfAbsent(key, ignored -> java.util.concurrent.CompletableFuture.supplyAsync(() -> {
            if (runtimes.getIfPresent(key) == null) getTvSeasonDetails(series, season, "zh-CN");
            return episodeSeconds(series, season);
        }));
        return lookup.whenComplete((result, failure) -> pending.remove(key, lookup));
    }

    public TmdbClient(TmdbProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    public JsonNode searchTv(String query, String language) {
        return searchTv(query, language, properties.snapshot());
    }

    /** 目录操作传入已捕获的配置，后续请求不重新读取设置。 */
    public JsonNode searchTv(String query, String language, TmdbProperties snapshot) {
        JsonNode payload = get(snapshot,
                "/search/tv",
                "query=" + encode(query)
                        + "&language=" + encode(language)
                        + "&include_adult=false",
                "tv search"
        );
        JsonNode results = payload.path("results");
        if (!results.isArray()) {
            throw new TmdbClientException(Reason.INVALID_RESPONSE, "TMDB tv search response results is not an array");
        }
        return results;
    }

    public JsonNode searchMovies(String query, String language) {
        return searchMovies(query, language, properties.snapshot());
    }

    /** 目录操作传入已捕获的配置，后续请求不重新读取设置。 */
    public JsonNode searchMovies(String query, String language, TmdbProperties snapshot) {
        JsonNode payload = get(snapshot,
                "/search/movie",
                "query=" + encode(query)
                        + "&language=" + encode(language)
                        + "&include_adult=false",
                "movie search"
        );
        JsonNode results = payload.path("results");
        if (!results.isArray()) {
            throw new TmdbClientException(Reason.INVALID_RESPONSE, "TMDB movie search response results is not an array");
        }
        return results;
    }

    /** Automatic identification needs the whole search result, not just the first page. */
    public JsonNode searchWishlistTitles(String query) {
        JsonNode payload = get("/search/multi",
                "query=" + encode(query) + "&language=zh-CN&include_adult=false", "wishlist title search");
        JsonNode results = payload.path("results");
        int pages = payload.path("total_pages").asInt(-1);
        if (!results.isArray() || pages < 0) {
            throw new TmdbClientException(Reason.INVALID_RESPONSE, "TMDB wishlist search response is incomplete");
        }
        return pages <= 1 ? results : objectMapper.createArrayNode();
    }

    public JsonNode searchWeComTitles(String query) {
        JsonNode payload = get("/search/multi", "query=" + encode(query) + "&language=zh-CN&include_adult=false", "wecom title search");
        if (!payload.path("results").isArray() || !payload.path("total_pages").isIntegralNumber()) {
            throw new TmdbClientException(Reason.INVALID_RESPONSE, "TMDB title search response is incomplete");
        }
        return payload;
    }

    /** 公共榜单按类型查完整有限分页；预算不足不返回部分结果冒充唯一匹配。 */
    public JsonNode searchChartTitles(String query, String mediaType) {
        return searchChartTitles(query, mediaType, null);
    }

    /** 豆瓣已知电影年份用于收窄召回，返回内容仍由调用方验证年份和唯一身份。 */
    public JsonNode searchChartTitles(String query, String mediaType, Integer year) {
        String route = switch (mediaType) {
            case "MOVIE" -> "/search/movie";
            case "SERIES" -> "/search/tv";
            default -> throw new IllegalArgumentException("不支持的目录类型");
        };
        var all = objectMapper.createArrayNode();
        var ids = new java.util.HashSet<Integer>();
        Integer totalPages = null;
        Integer totalResults = null;
        for (int page = 1; page <= 5; page++) {
            JsonNode payload = get(route, "query=" + encode(query)
                    + "&language=zh-CN&include_adult=false" + (year == null ? "" : "&year=" + year) + "&page=" + page, "chart title search");
            JsonNode results = payload.path("results");
            int pages = payload.path("total_pages").asInt(-1);
            int total = payload.path("total_results").asInt(-1);
            if (!results.isArray() || payload.path("page").asInt(-1) != page || pages < 0 || pages > 5
                    || total < 0 || (totalPages != null && totalPages != pages)
                    || (totalResults != null && totalResults != total)) {
                throw new TmdbClientException(Reason.INVALID_RESPONSE, "TMDB 分类型目录未查全或超出查询预算");
            }
            totalPages = pages;
            totalResults = total;
            for (JsonNode result : results) {
                if (!result.path("id").isIntegralNumber() || result.path("id").asInt() <= 0
                        || !ids.add(result.path("id").asInt())) {
                    throw new TmdbClientException(Reason.INVALID_RESPONSE, "TMDB 目录身份或分页重复");
                }
                all.add(result);
            }
            if (page >= pages) {
                if (all.size() != total) throw new TmdbClientException(Reason.INVALID_RESPONSE, "TMDB 目录分页条数不完整");
                return all;
            }
        }
        throw new TmdbClientException(Reason.INVALID_RESPONSE, "TMDB 目录查询预算耗尽");
    }

    public JsonNode getMovieDetails(int movieId, String language) {
        var details = get("/movie/" + movieId, "language=" + encode(language), "movie details");
        if (details.path("id").asInt(-1) == movieId && details.path("runtime").isInt()
                && details.path("runtime").asInt() > 0)
            movieSeconds.put(movieId, details.path("runtime").asInt() * 60L);
        return details;
    }

    public JsonNode getMovieAlternativeTitles(int movieId) {
        return get("/movie/" + movieId + "/alternative_titles", "", "movie alternative titles");
    }


    /** 发行类型用于区分院线与已发生的数字、实体或电视发行。 */
    public JsonNode getMovieReleaseDates(int movieId) {
        return get("/movie/" + movieId + "/release_dates", "", "movie release dates");
    }

    public JsonNode getTvDetails(int seriesId, String language) {
        return getTvDetails(seriesId, language, properties.snapshot());
    }

    public JsonNode getTvDetails(int seriesId, String language, TmdbProperties snapshot) {
        return get(snapshot, "/tv/" + seriesId, "language=" + encode(language), "tv details");
    }

    public JsonNode getTvAlternativeTitles(int seriesId) {
        return get("/tv/" + seriesId + "/alternative_titles", "", "tv alternative titles");
    }

    public JsonNode getTvSeasonDetails(int seriesId, int seasonNumber, String language) {
        return getTvSeasonDetails(seriesId, seasonNumber, language, properties.snapshot());
    }

    public JsonNode getTvSeasonDetails(int seriesId, int seasonNumber, String language, TmdbProperties snapshot) {
        var details = get(snapshot,
                "/tv/" + seriesId + "/season/" + seasonNumber,
                "language=" + encode(language),
                "tv season details"
        );
        if (details.path("season_number").asInt(-1) == seasonNumber && details.path("episodes").isArray()) {
            var seconds = new java.util.HashMap<Integer, Long>();
            var seen = new java.util.HashSet<Integer>();
            for (var episode : details.path("episodes")) {
                int n = episode.path("episode_number").asInt(-1);
                int minutes = episode.path("runtime").asInt(0);
                if (!episode.path("episode_number").isInt() || n < 1 || !seen.add(n)
                        || episode.path("season_number").asInt(seasonNumber) != seasonNumber) {
                    runtimes.invalidate(new SeasonKey(seriesId, seasonNumber));
                    return details;
                }
                if (episode.path("runtime").isInt() && minutes > 0) seconds.put(n, minutes * 60L);
            }
            runtimes.put(new SeasonKey(seriesId, seasonNumber), java.util.Map.copyOf(seconds));
        }
        return details;
    }

    /** 不设置语言筛选，保留其他语种及无语言图片作为封面候选。 */
    public JsonNode getMovieImages(int movieId) {
        return getMovieImages(movieId, properties.snapshot());
    }

    public JsonNode getMovieImages(int movieId, TmdbProperties snapshot) {
        return get(snapshot, "/movie/" + movieId + "/images", "", "movie images");
    }

    public JsonNode getTvImages(int seriesId) {
        return getTvImages(seriesId, properties.snapshot());
    }

    public JsonNode getTvImages(int seriesId, TmdbProperties snapshot) {
        return get(snapshot, "/tv/" + seriesId + "/images", "", "tv images");
    }

    private JsonNode get(String path, String query, String operation) {
        return get(properties.snapshot(), path, query, operation);
    }

    private JsonNode get(TmdbProperties snapshot, String path, String query, String operation) {
        validateConfiguration(snapshot);
        HttpRequest request = HttpRequest.newBuilder(buildUri(snapshot, path, query))
                .timeout(snapshot.getTimeout())
                .header("Authorization", "Bearer " + apiToken(snapshot))
                .header("Accept", "application/json")
                .GET()
                .build();

        try {
            HttpResponse<String> response = transport(snapshot.getTimeout()).send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new TmdbClientException(Reason.UPSTREAM, "TMDB returned non-success status for " + operation);
            }
            return objectMapper.readTree(response.body());
        } catch (IOException exception) {
            throw new TmdbClientException(Reason.UPSTREAM, "TMDB request failed for " + operation, exception);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new TmdbClientException(Reason.UPSTREAM, "TMDB request interrupted for " + operation, exception);
        }
    }

    private URI buildUri(TmdbProperties snapshot, String path, String query) {
        String suffix = StringUtils.hasText(query) ? "?" + query : "";
        return URI.create(baseUrl(snapshot) + path + suffix);
    }

    private String baseUrl(TmdbProperties snapshot) {
        String baseUrl = cleanConfigValue(snapshot.getBaseUrl()).replaceAll("/+$", "");
        if (!StringUtils.hasText(baseUrl)) {
            throw new TmdbClientException(Reason.CONFIGURATION, "TMDB base URL is not configured");
        }
        return baseUrl;
    }

    private String apiToken(TmdbProperties snapshot) {
        String token = cleanConfigValue(snapshot.getApiToken());
        if (token.regionMatches(true, 0, "Bearer ", 0, "Bearer ".length())) {
            token = token.substring("Bearer ".length()).trim();
        }
        if (!StringUtils.hasText(token)) {
            throw new TmdbClientException(Reason.CONFIGURATION, "TMDB API token is not configured");
        }
        return token;
    }

    private void validateConfiguration(TmdbProperties snapshot) {
        baseUrl(snapshot);
        apiToken(snapshot);
    }

    private String encode(String value) {
        return URLEncoder.encode(cleanConfigValue(value), StandardCharsets.UTF_8);
    }

    /** 只替换后续调用的连接；已发出的请求继续持有旧客户端。 */
    private HttpClient transport(Duration timeout) {
        Transport current = transport;
        if (current == null || !current.timeout().equals(timeout)) {
            current = new Transport(timeout, HttpClient.newBuilder().connectTimeout(timeout).build());
            transport = current;
        }
        return current.client();
    }

    private record Transport(Duration timeout, HttpClient client) {}

    private String cleanConfigValue(String value) {
        if (value == null) {
            return "";
        }
        String cleaned = value.trim();
        if (cleaned.length() >= 2
                && ((cleaned.startsWith("'") && cleaned.endsWith("'"))
                || (cleaned.startsWith("\"") && cleaned.endsWith("\"")))) {
            cleaned = cleaned.substring(1, cleaned.length() - 1).trim();
        }
        return cleaned;
    }
}
