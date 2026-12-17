package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;

/** 任务只存 TMDB 秒数。电影用 0，整季按集号索引。 */
final class TmdbTiming {
    private static final ObjectMapper JSON = new ObjectMapper();

    static String encode(Map<Integer, Long> seconds) {
        if (seconds == null || seconds.isEmpty()) return null;
        try { return JSON.writeValueAsString(seconds); }
        catch (JsonProcessingException invalid) { return null; }
    }

    static Map<Integer, Long> decode(String value) {
        if (value == null) return Map.of();
        try {
            Map<Integer, Long> seconds = JSON.readValue(value, new TypeReference<>() {});
            return seconds == null ? Map.of() : seconds;
        } catch (JsonProcessingException invalid) { return Map.of(); }
    }
}
