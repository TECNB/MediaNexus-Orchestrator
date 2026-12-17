package com.medianexus.orchestrator.service;

import com.medianexus.orchestrator.integration.emby.EmbyClient;
import com.medianexus.orchestrator.integration.emby.EmbyClientException;
import com.medianexus.orchestrator.service.ManualReplacement.Pointer;
import java.util.*;
import java.util.stream.Collectors;

/** 单版删除保留同集旁版。冻结每个受影响条目的源路径及源 ID，重试只读同一份证据。 */
record VersionRemoval(List<Item> items, Season season) {
    VersionRemoval(List<Item> items) { this(items, null); }

    record Retained(Pointer pointer, String path, String sourceId) {}

    record Season(String id, int number, Map<String, Retained> retained) {
        boolean matches(EmbyClient client) {
            var rows = client.replacementEpisodes(id, number);
            if (rows.isEmpty() || rows.size() != retained.size()) return false;
            for (var row : rows) {
                var kept = retained.get(row.id());
                if (kept == null || !row.sources().equals(List.of(kept.path()))) return false;
                var pointer = kept.pointer();
                if (!pointer.episode().equals(row.index()) || !Objects.equals(pointer.end(), row.end())
                        || !pointer.path().equals(row.path())
                        || !Map.of(kept.path(), kept.sourceId()).equals(sources(client, row.id()))) return false;
            }
            return true;
        }
    }

    // 后台分行时删除的是整条 Episode。保留行必须逐个核实，不能用用户视图的合并 ID 推断。
    static VersionRemoval capture(EmbyClient client, String id, Integer number,
                                  List<Pointer> all, List<Pointer> selected) {
        if (number == null || all.stream().map(Pointer::id).distinct().count() != all.size())
            return capture(client, all, selected);
        var items = new ArrayList<Item>();
        var kept = new HashMap<String, Retained>();
        for (var pointer : all) {
            var before = sources(client, pointer.id());
            String path = before.containsKey(pointer.path()) ? pointer.path() : pointer.source();
            if (!before.keySet().equals(Set.of(path))) throw new IllegalStateException("分版播放源已变化");
            if (selected.contains(pointer)) items.add(new Item(pointer.id(), path, before));
            else kept.put(pointer.id(), new Retained(pointer, path, before.get(path)));
        }
        if (items.isEmpty() || items.size() != selected.size() || selected.stream().anyMatch(target ->
                kept.values().stream().noneMatch(p -> p.pointer().episode().equals(target.episode()))))
            throw new IllegalStateException("缺少可核实的同集旁版");
        return new VersionRemoval(items, new Season(id, number, kept));
    }

    record Item(String id, String removed, Map<String, String> before) {}

    static VersionRemoval capture(EmbyClient client, List<Pointer> all,
                                  List<Pointer> selected) {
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
            if (season != null)
                return !items.isEmpty() && season.matches(client)
                        && items.stream().noneMatch(item -> client.itemExists(item.id()));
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
