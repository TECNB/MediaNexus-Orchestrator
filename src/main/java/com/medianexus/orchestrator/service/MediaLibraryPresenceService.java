package com.medianexus.orchestrator.service;

import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import com.medianexus.orchestrator.dto.resources.response.MediaLibraryPresenceResponse;
import com.medianexus.orchestrator.integration.emby.EmbyCatalogItem;
import com.medianexus.orchestrator.integration.emby.EmbyClient;
import com.medianexus.orchestrator.integration.emby.EmbyClientException;
import com.medianexus.orchestrator.config.EmbyProperties;
import com.medianexus.orchestrator.mapper.MediaLibraryPresenceTaskMapper;
import java.util.List;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

@Service
public class MediaLibraryPresenceService {

    private static final Logger log = LoggerFactory.getLogger(MediaLibraryPresenceService.class);

    private final EmbyClient embyClient;
    private final AnimeMagnetSearchService animeMagnetSearchService;
    private final AuthService authService;
    private final MediaLibraryDeletionWorkflow deletionWorkflow;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private MediaLibraryPresenceTaskMapper taskMapper;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private EmbyProperties embyProperties;

    public MediaLibraryPresenceService(
            EmbyClient embyClient,
            AnimeMagnetSearchService animeMagnetSearchService,
            AuthService authService,
            MediaLibraryDeletionWorkflow deletionWorkflow
    ) {
        this.embyClient = embyClient;
        this.animeMagnetSearchService = animeMagnetSearchService;
        this.authService = authService;
        this.deletionWorkflow = deletionWorkflow;
    }

    @org.springframework.beans.factory.annotation.Autowired
    private ManualReplacement replacement;


    public MediaLibraryPresenceResponse checkManual(String mediaType, Integer tmdbId, String bgmId,
                                                     Integer seasonNumber, String category) {
        var user = authService.requireCurrentUser();
        boolean movie = "movie".equals(normalizeMediaType(mediaType));
        if (movie ? !"MOVIE".equals(category) : !java.util.Set.of("TV", "ANIME").contains(category))
            throw new BusinessException(ErrorCode.BAD_REQUEST, "下载类别与媒体类型不一致");
        Integer season = movie ? null : validateSeasonNumber(seasonNumber);
        Integer id = resolveTmdbId(tmdbId, bgmId);
        if (id == null) return new MediaLibraryPresenceResponse(false, false, null, null, season);
        try {
            if ("ADMIN".equalsIgnoreCase(user.getRole())) {
                var stock = replacement.inventory(category, id, season, null);
                if (stock == null) return new MediaLibraryPresenceResponse(true, false, id, null, season,
                        false, null, null, java.util.List.of(), activeTask(category, id, season), null);
                return new MediaLibraryPresenceResponse(true, true, id, null, season, true,
                        null, stock.revision(), stock.versions().stream().map(v -> new MediaLibraryPresenceResponse.Version(
                        v.id(), v.label(), v.parts().stream().map(p -> p.path()).filter(stock.migrations()::containsKey)
                        .map(name -> name + " → " + stock.migrations().get(name)).toList())).toList(),
                        activeTask(category, id, season), null);
            }
            String version = replacement.previewVersion(category, id, season);
            return new MediaLibraryPresenceResponse(true, version != null, id, null, season, !movie || version == null,
                    null, null, java.util.List.of(), activeTask(category, id, season), null);
        } catch (ManualReplacement.Conflict conflict) {
            return new MediaLibraryPresenceResponse(false, false, id, null, season, false, conflict.getMessage());
        } catch (EmbyClientException | IllegalStateException unavailable) {
            return new MediaLibraryPresenceResponse(false, false, id, null, season, false, "暂时无法核实旧版与目标盘，请稍后重试");
        }
    }

    void requireVersion(String category, int tmdb, Integer season, String destination, String intent) {
        authService.requireAdminUser();
        try {
            var inventory = replacement.inventory(category, tmdb, season, destination);
            if (inventory == null) throw new ManualReplacement.Conflict("原版已变化，请刷新库存");
            inventory.require(intent);
        } catch (IllegalStateException conflict) {
            throw new BusinessException(ErrorCode.CONFLICT, "版本库存无法核实，请刷新后重新选择", HttpStatus.CONFLICT);
        }
    }

    void requireManualDestination(String category, int tmdbId, Integer season, String savePath) {
        try {
            replacement.existingAt(category, tmdbId, season, savePath);
        } catch (ManualReplacement.Conflict conflict) {
            throw new BusinessException(ErrorCode.CONFLICT, conflict.getMessage(), HttpStatus.CONFLICT);
        } catch (EmbyClientException | IllegalStateException unavailable) {
            throw new BusinessException(ErrorCode.CONFLICT, "暂时无法核实旧版与目标盘，请稍后重试", HttpStatus.CONFLICT);
        }
    }

    public MediaLibraryPresenceResponse check(
            String mediaType,
            Integer tmdbId,
            String bgmId,
            Integer seasonNumber
    ) {
        authService.requireCurrentUser();
        String normalizedMediaType = normalizeMediaType(mediaType);
        Integer resolvedTmdbId = resolveTmdbId(tmdbId, bgmId);
        if (resolvedTmdbId == null) {
            return new MediaLibraryPresenceResponse(false, false, null, null, seasonNumber);
        }

        try {
            if ("movie".equals(normalizedMediaType)) {
                List<EmbyCatalogItem> movies = embyClient.findMoviesByTmdbId(resolvedTmdbId);
                EmbyCatalogItem match = movies.stream()
                        .filter(movie -> !deletionWorkflow.reingestAllowed(movie.id()))
                        .findFirst()
                        .orElse(null);
                return new MediaLibraryPresenceResponse(
                        true,
                        match != null,
                        resolvedTmdbId,
                        match == null ? null : match.name(),
                        null,
                        false,
                        null,
                        null,
                        java.util.List.of(),
                        activeMovieTask(resolvedTmdbId),
                        match == null ? null : embyUrl(match.id())
                );
            }

            int selectedSeason = validateSeasonNumber(seasonNumber);
            for (EmbyCatalogItem series : embyClient.findSeriesByTmdbId(resolvedTmdbId)) {
                if (deletionWorkflow.reingestAllowed(series.id())) {
                    continue;
                }
                EmbyCatalogItem matchedSeason = embyClient.listSeriesSeasons(series.id()).stream()
                        .filter(season -> Integer.valueOf(selectedSeason).equals(season.indexNumber())
                                && !deletionWorkflow.reingestAllowed(season.id()))
                        .findFirst().orElse(null);
                if (matchedSeason != null) {
                    return new MediaLibraryPresenceResponse(
                            true,
                            true,
                            resolvedTmdbId,
                            series.name(),
                            selectedSeason,
                            false,
                            null,
                            null,
                            java.util.List.of(),
                            activeSeriesTask(resolvedTmdbId, selectedSeason),
                            embyUrl(matchedSeason.id())
                    );
                }
            }
            return new MediaLibraryPresenceResponse(true, false, resolvedTmdbId, null, selectedSeason,
                    false, null, null, java.util.List.of(), activeSeriesTask(resolvedTmdbId, selectedSeason), null);
        } catch (EmbyClientException exception) {
            log.warn(
                    "Emby media presence check unavailable mediaType={} tmdbId={} seasonNumber={} reason={}",
                    normalizedMediaType,
                    resolvedTmdbId,
                    seasonNumber,
                    exception.getMessage()
            );
            return new MediaLibraryPresenceResponse(false, false, resolvedTmdbId, null, seasonNumber);
        }
    }

    /** BGM 以 Emby 实际状态为准，不使用普通入库的删除中放行规则。 */
    AutomationPresence checkForAutomation(BgmWishlistTaskGateway.Target target) {
        try (var timing = IngestStageTiming.start("library_presence", "Emby automation identity check", null)) {
            var matches = deletionWorkflow.findBgmTargets(target);
            timing.finish("SUCCEEDED", "tmdb=" + target.tmdbId() + ";season=" + target.seasonNumber()
                    + ";matches=" + matches.size() + ";not three-end acceptance");
            return new AutomationPresence(true, !matches.isEmpty(), matches.size() == 1);
        } catch (EmbyClientException exception) {
            log.warn("BGM 在库检查不可用 tmdbId={} seasonNumber={} reason={}",
                    target.tmdbId(), target.seasonNumber(), exception.getMessage());
            return new AutomationPresence(false, false, false);
        }
    }

    record AutomationPresence(boolean checkAvailable, boolean exists, boolean unique) {}

    public void requireMovieAbsent(Integer tmdbId) {
        rejectExisting(check("movie", tmdbId, null, null));
    }

    public void requireSeriesSeasonAbsent(Integer tmdbId, Integer seasonNumber) {
        rejectExisting(check("series", tmdbId, null, seasonNumber));
    }

    public void requireAnimeSeasonAbsent(Integer tmdbId, String bgmId, Integer seasonNumber) {
        rejectExisting(check("series", tmdbId, bgmId, seasonNumber));
    }

    private void rejectExisting(MediaLibraryPresenceResponse presence) {
        if (!presence.exists()) {
            return;
        }

        String title = StringUtils.hasText(presence.matchedTitle())
                ? "《" + presence.matchedTitle().trim() + "》"
                : "该媒体";
        String target = presence.seasonNumber() == null
                ? title
                : title + "第 " + presence.seasonNumber() + " 季";
        throw new BusinessException(
                ErrorCode.CONFLICT,
                "Emby 媒体库中已存在" + target + "，禁止重复入库",
                HttpStatus.CONFLICT
        );
    }

    private String normalizeMediaType(String mediaType) {
        String normalized = StringUtils.hasText(mediaType)
                ? mediaType.trim().toLowerCase(Locale.ROOT)
                : "";
        if (!"movie".equals(normalized) && !"series".equals(normalized)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "媒体类型只能是 movie 或 series");
        }
        return normalized;
    }

    private Integer resolveTmdbId(Integer tmdbId, String bgmId) {
        if (tmdbId != null) {
            if (tmdbId <= 0) {
                throw new BusinessException(ErrorCode.BAD_REQUEST, "TMDB id 必须大于 0");
            }
            return tmdbId;
        }
        return StringUtils.hasText(bgmId)
                ? animeMagnetSearchService.resolveTmdbId(bgmId.trim())
                : null;
    }

    private String activeMovieTask(Integer tmdbId) {
        try {
            return taskMapper == null ? null : taskMapper.findActiveMovieTask(tmdbId);
        } catch (RuntimeException unavailable) {
            log.debug("active movie task lookup unavailable tmdbId={}", tmdbId, unavailable);
            return null;
        }
    }

    private String activeTask(String category, Integer tmdbId, Integer season) {
        return "MOVIE".equals(category) ? activeMovieTask(tmdbId) : activeSeriesTask(tmdbId, season);
    }

    private String activeSeriesTask(Integer tmdbId, Integer season) {
        try {
            return taskMapper == null ? null : taskMapper.findActiveSeriesTask(tmdbId, season);
        } catch (RuntimeException unavailable) {
            log.debug("active series task lookup unavailable tmdbId={} season={}", tmdbId, season, unavailable);
            return null;
        }
    }

    private String embyUrl(String itemId) {
        if (embyProperties == null || !StringUtils.hasText(itemId)
                || !StringUtils.hasText(embyProperties.getBaseUrl())) return null;
        String base = embyProperties.getBaseUrl().trim().replaceAll("/+$", "");
        return base + "/web/index.html#!/item?id=" + java.net.URLEncoder.encode(itemId, java.nio.charset.StandardCharsets.UTF_8);
    }

    private int validateSeasonNumber(Integer seasonNumber) {
        if (seasonNumber == null || seasonNumber < 1) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "季数无效");
        }
        return seasonNumber;
    }
}
