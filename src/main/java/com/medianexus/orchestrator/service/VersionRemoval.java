package com.medianexus.orchestrator.service;

import com.medianexus.orchestrator.integration.emby.EmbyClient;
import com.medianexus.orchestrator.integration.emby.EmbyClientException;
import java.util.*;
import java.util.stream.Collectors;

/** 单版删除保留条目。冻结每个受影响条目的源路径及源 ID，重试只读同一份证据。 */
record VersionRemoval(List<Item> items) {
    record Item(String id, String removed, Map<String, String> before) {}

    static VersionRemoval capture(EmbyClient client, List<ManualReplacement.Pointer> all,
                                  List<ManualReplacement.Pointer> selected) {
        var items = new ArrayList<Item>();
        for (var target : selected) {
            var sources = sources(client, target.id());
            var siblings = all.stream().filter(p -> p.id().equals(target.id())).toList();
            var expected = siblings.stream().map(p -> sources.containsKey(p.path()) ? p.path() : p.source())
                    .collect(Collectors.toSet());
            if (sources.size() < 2 || !expected.equals(sources.keySet()) || expected.size() != siblings.size()
                    || items.stream().anyMatch(i -> i.id().equals(target.id())))
                throw new IllegalStateException("删除前播放源不唯一或已变化");
            items.add(new Item(target.id(), sources.containsKey(target.path()) ? target.path() : target.source(), sources));
        }
        if (items.isEmpty()) throw new IllegalStateException("缺少待删除播放源");
        return new VersionRemoval(items);
    }

    private static Map<String, String> sources(EmbyClient client, String id) {
        var result = new HashMap<String, String>();
        var item = client.subtitleMovie(null, id);
        if (item == null || !id.equals(item.path("Id").asText("")) || !item.path("MediaSources").isArray())
            return Map.of();
        for (var source : item.path("MediaSources")) {
            String path = source.path("Path").asText(""), key = source.path("Id").asText("");
            if (path.isBlank() || key.isBlank() || result.containsValue(key) || result.put(path, key) != null)
                return Map.of();
        }
        return result;
    }

    boolean confirmed(EmbyClient client) {
        try {
            for (var item : items) {
                var kept = new HashMap<>(item.before());
                if (kept.remove(item.removed()) == null || kept.isEmpty() || !kept.equals(sources(client, item.id())))
                    return false;
            }
            return !items.isEmpty();
        } catch (EmbyClientException pending) {
            return false;
        }
    }
}
