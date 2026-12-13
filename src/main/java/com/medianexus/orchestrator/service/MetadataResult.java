package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;

public record MetadataResult(String id, String source, String name, String status, String detail, String code,
                             String created, State before, State after, String identity) {
    static boolean dateTitle(String name) {
        return name.isBlank() || name.matches("(?:[0-9]{4}[-./年])?[0-9]{1,2}[-./月][0-9]{1,2}日?");
    }

    public record State(String rating, String badge, String cover) {
        static State read(JsonNode item, String badge, String source) {
            var tags = item.path("ImageTags");
            List<String> missing = new ArrayList<>();
            if (!tags.hasNonNull("Primary")) missing.add("主图");
            if ("JAVDB".equals(source)) {
                if (!tags.hasNonNull("Thumb")) missing.add("缩略图");
                if (item.path("BackdropImageTags").isEmpty()) missing.add("背景图");
            }
            return new State(item.path("CommunityRating").asText("暂无"), badge,
                    missing.isEmpty() ? "齐全" : "缺" + String.join("、", missing));
        }
    }

    MetadataResult(String id, String source, String name, String status, String detail, String code) {
        this(id, source, name, status, detail, code, null, null, null, null);
    }

    MetadataResult withStatus(String value) {
        return new MetadataResult(id, source, name, value, detail, code, created, before, after, identity);
    }

    MetadataResult observed(JsonNode initial, JsonNode current, String oldBadge, String badge, String fingerprint) {
        State previous = State.read(initial, oldBadge, source);
        State now = current == null ? new State("待核实", "待核实", "待核实") : State.read(current, badge, source);
        String outcome = status.equals("OK") && !previous.equals(now) && current != null ? "FIXED" : status;
        return new MetadataResult(id, source, name, outcome, detail, code,
                initial.path("DateCreated").asText(null), previous, now, fingerprint);
    }

    static MetadataResult telegram(String id, String name, String status, String detail) {
        return new MetadataResult(id, "Telegram", name, status, detail, null);
    }
}
