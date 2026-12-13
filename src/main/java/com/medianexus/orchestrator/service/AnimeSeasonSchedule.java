package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.*;

/** 只有日期的目录条目须过了当地播出日才能用于补集，今天的排期不能证明已播。 */
public record AnimeSeasonSchedule(List<Integer> expectedEpisodes, List<Integer> airedEpisodes,
                                  List<Integer> upcomingEpisodes, Map<Integer, String> dates,
                                  LocalDate nextAirDate, boolean ended, boolean fullCatalog, boolean onBreak) {

    public static AnimeSeasonSchedule from(JsonNode seasonDetails, JsonNode seriesDetails, int season, LocalDate today) {
        JsonNode series = seriesDetails == null ? MissingNode.getInstance() : seriesDetails;
        JsonNode entries = seasonDetails != null && seasonDetails.path("season_number").asInt(-1) == season
                ? seasonDetails.path("episodes") : MissingNode.getInstance();
        SortedSet<Integer> expected = new TreeSet<>();
        Map<Integer, String> dates = new HashMap<>();
        boolean valid = entries.isArray() && !entries.isEmpty();
        boolean finale = false;
        for (JsonNode entry : entries) {
            JsonNode number = entry.path("episode_number");
            if (!number.isIntegralNumber() || !number.canConvertToInt() || number.asInt() <= 0
                    || entry.path("season_number").asInt(season) != season || !expected.add(number.asInt())) {
                valid = false;
                break;
            }
            LocalDate date = airDate(entry);
            if (date != null) dates.put(number.asInt(), date.toString());
            if ("finale".equals(entry.path("episode_type").asText()) && date != null && date.isBefore(today)) finale = true;
        }
        if (!valid) {
            expected.clear();
            dates.clear();
            finale = false;
        }
        List<Integer> aired = expected.stream().filter(n -> dates.containsKey(n)
                && LocalDate.parse(dates.get(n)).isBefore(today)).toList();
        List<Integer> upcoming = expected.stream().filter(n -> dates.containsKey(n)
                && !LocalDate.parse(dates.get(n)).isBefore(today)).toList();
        JsonNode next = series.path("next_episode_to_air");
        LocalDate nextDate = next.path("season_number").asInt(-1) == season ? airDate(next) : null;
        if (nextDate == null || nextDate.isBefore(today)) {
            nextDate = upcoming.stream().map(n -> LocalDate.parse(dates.get(n))).min(LocalDate::compareTo).orElse(null);
        }
        JsonNode last = series.path("last_episode_to_air");
        int lastSeason = last.path("season_number").asInt(-1);
        String status = series.path("status").asText();
        boolean ended = nextDate == null && (finale || lastSeason > season || lastSeason == season
                && ("Ended".equals(status) || "Canceled".equals(status) || "finale".equals(last.path("episode_type").asText())));
        boolean full = valid && expected.first() == 1 && expected.last() == expected.size();
        for (JsonNode item : series.path("seasons")) {
            if (item.path("season_number").asInt(-1) == season && item.hasNonNull("episode_count"))
                full &= item.path("episode_count").asInt() == expected.size();
        }
        return new AnimeSeasonSchedule(List.copyOf(expected), aired, upcoming, Map.copyOf(dates), nextDate,
                ended, full, "On Hiatus".equalsIgnoreCase(status));
    }

    private static LocalDate airDate(JsonNode entry) {
        try { return LocalDate.parse(entry.path("air_date").asText("")); }
        catch (DateTimeParseException invalid) { return null; }
    }

    public List<Integer> missingEpisodes(List<Integer> inventory) {
        if (inventory == null) return List.of();
        int highest = inventory.isEmpty() ? 0 : inventory.get(inventory.size() - 1);
        return expectedEpisodes.stream().filter(n -> (ended || n < highest)
                && !upcomingEpisodes.contains(n) && !inventory.contains(n)).toList();
    }

    public List<Integer> possibleMissingEpisodes(List<Integer> inventory) {
        if (inventory == null || ended) return List.of();
        int highest = inventory.isEmpty() ? 0 : inventory.get(inventory.size() - 1);
        return airedEpisodes.stream().filter(n -> n > highest).toList();
    }

    public String category(boolean enabled, List<Integer> inventory) {
        if (!enabled) return "PAUSED";
        if (!ended) return "TRACKING";
        if (inventory == null || !fullCatalog) return "UNVERIFIED";
        return inventory.containsAll(expectedEpisodes) ? "COMPLETE" : "NEEDS_FILL";
    }
}
