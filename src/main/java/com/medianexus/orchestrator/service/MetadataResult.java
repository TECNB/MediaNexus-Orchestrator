package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;

public record MetadataResult(String id, String source, String name, String status, String detail, String code,
                             String created, State before, State after, String identity,
                             String version, List<String> changes, String evidence) {
    MetadataResult withVersion(String pointer) {
        String filename = pointer == null ? null : java.nio.file.Path.of(pointer).getFileName().toString();
        return new MetadataResult(id, source, name, status, detail, code, created, before, after, identity,
                filename, changes, evidence);
    }

    MetadataResult registered(String previous) {
        var updated = new ArrayList<>(changes == null ? List.<String>of() : changes);
        updated.add("后台登记 " + previous + " → 已完成");
        return new MetadataResult(id, source, name, "OK".equals(status) ? "FIXED" : status, detail, code,
                created, before, after, identity, version, List.copyOf(updated), evidence);
    }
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
        this(id, source, name, status, detail, code, null, null, null, null, null, null, null);
    }

    MetadataResult collectionIssue(String outcome, String reason) {
        if (!"OK".equals(status) && !"FIXED".equals(status)) return this;
        return new MetadataResult(id, source, name, outcome, reason, code, created, before, after, identity, version,
                changes, evidence);
    }

    MetadataResult withStatus(String value) {
        return new MetadataResult(id, source, name, value, detail, code, created, before, after, identity, version, changes, evidence);
    }

    MetadataResult observed(JsonNode initial, JsonNode current, String oldBadge, String badge, String fingerprint) {
        State previous = State.read(initial, oldBadge, source);
        State now = current == null ? new State("待核实", "待核实", "待核实") : State.read(current, badge, source);
        var changes = new ArrayList<String>();
        if (current != null) {
            if (!previous.rating().equals(now.rating())) changes.add("评分 " + previous.rating() + " → " + now.rating());
            if (!previous.cover().equals(now.cover())) changes.add("封面 " + previous.cover() + " → " + now.cover());
            if (!previous.badge().equals(now.badge())) changes.add("角标 " + previous.badge() + " → " + now.badge());
            var fields = new String[][]{{"ProviderIds", "来源登记"}, {"LockData", "资料锁定"}, {"Name", "片名"},
                    {"OriginalTitle", "原名"}, {"ProductionYear", "年份"}, {"PremiereDate", "首映日期"},
                    {"People", "演职员"}, {"Genres", "类型"}, {"Studios", "制作公司"}, {"Tags", "标签"}};
            for (var field : fields) {
                var old = initial.path(field[0]);
                var value = current.path(field[0]);
                if (value.isMissingNode() || value.equals(old)) continue;
                if (value.isValueNode()) {
                    changes.add(field[1] + " " + old.asText("未记录") + " → " + value.asText("空"));
                } else if ("ProviderIds".equals(field[0])) {
                    value.fields().forEachRemaining(entry -> {
                        var prior = old.path(entry.getKey());
                        if (!entry.getValue().equals(prior))
                            changes.add("来源登记 " + entry.getKey() + " " + prior.asText("未记录") + " → " + entry.getValue().asText());
                    });
                } else changes.add(field[1] + "已更新（" + old.size() + " → " + value.size() + " 项）");
            }
        }
        String outcome = status;
        String description = detail;
        if ("FIXED".equals(status) || "OK".equals(status)) {
            outcome = current == null ? "WAIT" : changes.isEmpty() ? "OK" : "FIXED";
            if (current == null) description = "已请求更新，未能读回同一条目，请重新核验";
            else if (changes.isEmpty() && "FIXED".equals(status)) description = "核验后媒体字段无变化";
            else if (!changes.isEmpty()) description = "已核对实际变更";
        }
        return new MetadataResult(id, source, name, outcome, description, code,
                initial.path("DateCreated").asText(null), previous, now, fingerprint, version, List.copyOf(changes),
                current == null ? "读回未确认" : "Emby 条目 " + id + " · " + source + " 核验记录");
    }

    static MetadataResult telegram(String id, String name, String status, String detail) {
        return new MetadataResult(id, "Telegram", name, status, detail, null);
    }
}
