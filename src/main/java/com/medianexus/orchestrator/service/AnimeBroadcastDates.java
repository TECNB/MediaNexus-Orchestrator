package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.medianexus.orchestrator.integration.bangumi.BangumiClient;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;
import org.springframework.stereotype.Component;

/** A second catalog may supply dates, never a new destination, extra episodes or a finale. */
@Component
class AnimeBroadcastDates {
    private final BangumiClient bangumi;

    AnimeBroadcastDates(BangumiClient bangumi) { this.bangumi=bangumi; }

    AnimeSeasonSchedule supplement(String original,int season,JsonNode details,JsonNode series,LocalDate today) {
        var base=AnimeSeasonSchedule.from(details,series,season,today);
        if (base.onBreak() || !base.fullCatalog() || base.dates().size()==base.expectedEpisodes().size()) return base;
        try {
            int subject=subject(bangumi.searchAnime(original),original,season);
            if (subject<=0) return base;
            var dates=verifiedDates(bangumi.regularEpisodes(subject),subject,base);
            var copy=details.deepCopy();
            for (var row:copy.path("episodes")) {
                int n=row.path("episode_number").asInt();
                if (dates.containsKey(n) && row.path("air_date").asText("").isBlank())
                    ((ObjectNode)row).put("air_date",dates.get(n).toString());
            }
            var combined=AnimeSeasonSchedule.from(copy,series,season,today);
            return new AnimeSeasonSchedule(base.expectedEpisodes(),combined.airedEpisodes(),combined.upcomingEpisodes(),
                    combined.dates(),combined.nextAirDate(),base.ended(),base.fullCatalog(),base.onBreak());
        } catch (RuntimeException unavailable) { return base; }
    }

    static int subject(JsonNode results,String original,int season) {
        String key=original.replaceAll("[\\s　]","");
        int found=0;
        for (var item:results) {
            String name=item.path("name").asText("").replaceAll("[\\s　]","");
            if (item.path("type").asInt()!=2 || !(name.equals(key+"第"+season+"期")
                    || name.equals(key+"第"+season+"季") || season==1 && name.equals(key))) continue;
            if (found!=0 || item.path("id").asInt()<=0) return -1;
            found=item.path("id").asInt();
        }
        return found;
    }

    static Map<Integer,LocalDate> verifiedDates(JsonNode rows,int subject,AnimeSeasonSchedule base) {
        var dates=new HashMap<Integer,LocalDate>();
        int matches=0;
        for (var row:rows) {
            var episode=row.path("ep");
            int n=episode.asInt();
            if (!episode.isNumber() || episode.asDouble()!=n || row.path("type").asInt(-1)!=0
                    || row.path("subject_id").asInt()!=subject || !base.expectedEpisodes().contains(n)
                    || dates.containsKey(n)) return Map.of();
            var date=LocalDate.parse(row.path("airdate").asText());
            dates.put(n,date);
            if (base.dates().containsKey(n)) {
                if (Math.abs(LocalDate.parse(base.dates().get(n)).toEpochDay()-date.toEpochDay())>1) return Map.of();
                matches++;
            }
        }
        return matches>=2 ? dates : Map.of();
    }
}
