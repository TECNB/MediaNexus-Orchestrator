package com.medianexus.orchestrator.service;

import com.medianexus.orchestrator.integration.openlist.OpenListFileInfo;
import java.nio.file.Path;
import java.util.*;
import static com.medianexus.orchestrator.service.ManualReplacement.*;

record VersionInventory(String revision, List<MediaVersion.Stock> versions, Map<String, String> migrations) {
    static VersionInventory read(String id, String directory, Integer season, List<Pointer> pointers,
                                 List<OpenListFileInfo> files, Map<String, Long> sizes, Map<Integer, Long> secondsByEpisode) {
        var byName = new TreeMap<String, OpenListFileInfo>(String.CASE_INSENSITIVE_ORDER);
        for (var f : files) if (byName.put(f.name(), f) != null) throw new Conflict("库存重名");
        record Group(String stored, String resolution, String range) {}
        var groups = new LinkedHashMap<Group, List<MediaVersion.Part>>();
        var migrations = new TreeMap<String, String>();
        var fileIds = new HashSet<String>();
        for (var pointer : pointers) {
            String name = Path.of(pointer.source()).getFileName().toString();
            var file = byName.get(name);
            Long bytes = sizes.get(name);
            if (file == null || bytes == null || bytes <= 0 || !name.equals(file.name()) || Boolean.TRUE.equals(file.isDir())
                    || file.identity() == null || file.identity().isBlank() || !fileIds.add(file.identity()))
                throw new Conflict("原版文件尚未核实");
            String base = MediaVersion.base(directory, season, pointer.episode());
            int dot = name.lastIndexOf('.');
            String stem = name.substring(0, dot);
            if (season != null && (pointer.episode() == null || SeasonDelivery.number(name, season) != pointer.episode()))
                throw new Conflict("旧版文件集号与收录不一致");
            Group group = stem.startsWith(base + " - ")
                    ? new Group(stem.substring(base.length() + 3), "", "")
                    : new Group(null, MediaVersion.resolution(stem), MediaVersion.dynamicRange(stem));
            var parts = groups.computeIfAbsent(group, ignored -> new ArrayList<>());
            if (group.stored() != null && group.stored().isBlank()
                    || parts.stream().anyMatch(p -> Objects.equals(pointer.episode(), p.episode()))
                    || pointer.end() != null && !pointer.end().equals(pointer.episode())) throw new Conflict("版本或集号归属不唯一");
            Long duration = secondsByEpisode.get(Objects.requireNonNullElse(pointer.episode(), 0));
            if (duration != null && duration <= 0) duration = null;
            parts.add(new MediaVersion.Part(pointer.episode(), name, file.identity(), file.hash(), bytes,
                    duration, duration == null ? "UNKNOWN" : "TMDB"));
        }
        if (season != null && groups.values().stream()
                .map(parts -> parts.stream().map(MediaVersion.Part::episode).collect(java.util.stream.Collectors.toSet()))
                .distinct().count() > 1)
            throw new Conflict("各版本集号不完整");
        var stocks = new ArrayList<MediaVersion.Stock>();
        for (var group : groups.entrySet()) {
            var parts = group.getValue();
            String key = MediaVersion.identity(parts);
            var rate = MediaVersion.estimate(parts);
            var tags = group.getKey();
            String label = tags.stored();
            if (label == null) {
                label = new MediaVersion(key, parts, tags.resolution(), rate, tags.range()).label(1);
                if (label.isBlank()) throw new Conflict("旧版缺少可靠标签，暂停迁移");
                for (var part : parts) migrations.put(part.path(), MediaVersion.base(directory, season, part.episode())
                        + " - " + label + part.path().substring(part.path().lastIndexOf('.')));
            }
            for (var stock : stocks)
                if (stock.label().equalsIgnoreCase(label) || stock.id().equals(key))
                    throw new Conflict("同一版本对应多组文件，暂停迁移");
            stocks.add(new MediaVersion.Stock(key, label, rate, parts));
        }
        var identities = new TreeMap<String, String>();
        byName.forEach((name, file) -> identities.put(name, file.identity()));
        return new VersionInventory(version(id + identities + new TreeMap<>(sizes), directory, pointers), stocks, migrations);
    }

    void require(String intent) {
        if (intent == null || !(intent.equals("add:" + revision) || versions.stream().anyMatch(
                v -> intent.equals("replace:" + revision + ":" + v.id())))) throw new Conflict("库存已变化，请刷新后重新选择版本");
    }
}
