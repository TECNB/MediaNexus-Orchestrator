package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import com.medianexus.orchestrator.integration.emby.EmbyClient;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;
import java.util.List;
import org.springframework.stereotype.Service;

@Service
public class AnimeSeasonInventory {
    private final EmbyClient emby;

    public AnimeSeasonInventory(EmbyClient emby) {
        this.emby = emby;
    }

    /** 每次读取实时库存；失败不沿用上次核查的提交资格。 */
    public Snapshot check(int tmdbId, int season) {
        if (tmdbId <= 0 || season <= 0) return Snapshot.unknown("UNBOUND");
        try {
            return new Snapshot("VERIFIED", emby.seasonInventory(tmdbId, season), OffsetDateTime.now().toString());
        } catch (EmbyClient.AmbiguousInventory ambiguous) {
            return Snapshot.unknown("AMBIGUOUS");
        } catch (RuntimeException unavailable) {
            return Snapshot.unknown("UNAVAILABLE");
        }
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @Schema(description = "Emby 季度库存快照")
    public record Snapshot(
            @Schema(description = "VERIFIED、UNBOUND、UNAVAILABLE 或 AMBIGUOUS") String status,
            @Schema(description = "已收录的正片集号，未核实时为 null", nullable = true) List<Integer> episodes,
            @Schema(description = "带时区的核查时间，未发起查询时为 null", nullable = true) String checkedAt) {
        static Snapshot unknown(String status) {
            return new Snapshot(status, null, "UNBOUND".equals(status) ? null : OffsetDateTime.now().toString());
        }
    }
}
