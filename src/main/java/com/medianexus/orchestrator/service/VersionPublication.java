package com.medianexus.orchestrator.service;

import com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan;
import java.nio.file.Path;
import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.OldVideo;
import java.util.*;
import static com.medianexus.orchestrator.service.ManualReplacement.*;

/** Frozen before the first write. Only explicitly selected videos may be removed. */
record VersionPublication(Existing original, MediaVersion.Choice choice, Map<String, Long> retained,
                          Set<String> replaced, Map<String, String> migrations, List<MediaVersion.Part> prior) {
    static VersionPublication plan(Existing old, VersionInventory inventory, String intent, MediaVersion incoming,
                                   LibraryOrganizationPlan plan) {
        if (old == null || inventory == null || !old.directory().equals(plan.targetDirectory()))
            throw new Conflict("未找到同盘同目录旧版");
        inventory.require(intent);
        var episodes = new HashSet<Integer>();
        for (var part : incoming.parts()) {
            if (part.identity() == null || part.identity().isBlank()) throw new Conflict("暂存正片身份不明，停止版本写入");
            if (!episodes.add(part.episode())) throw new Conflict("重复集号");
        }
        for (var v : inventory.versions()) {
            var prior = new HashSet<Integer>();
            v.parts().forEach(p -> prior.add(p.episode()));
            if (!prior.equals(episodes)) throw new Conflict("新旧版本集号不一致，禁止跨版本补集");
        }
        var choice = incoming.choose(inventory.versions(), intent.startsWith("add:") ? null : intent.split(":")[2]);
        var retained = new TreeMap<String, Long>(String.CASE_INSENSITIVE_ORDER);
        retained.putAll(old.files());
        var replaced = new TreeSet<String>();
        var migrations = new TreeMap<String, String>();
        for (var v : inventory.versions()) for (var part : v.parts()) {
            if (!Objects.equals(retained.get(part.path()), part.bytes())) throw new Conflict("云盘和挂载库存不一致");
            if (v.id().equals(choice.target())) {
                replaced.add(part.path());
                retained.remove(part.path());
            } else if (choice.target() == null && inventory.migrations().containsKey(part.path())) {
                String next = inventory.migrations().get(part.path());
                if (retained.putIfAbsent(next, retained.remove(part.path())) != null) throw new Conflict("旧名迁移目标被占用");
                migrations.put(part.path(), next);
            }
        }
        return new VersionPublication(old, choice, retained, replaced, migrations,
                inventory.versions().stream().flatMap(v -> v.parts().stream()).toList());
    }

    Map<String, OldVideo> oldVideos() {
        var result = new TreeMap<String, OldVideo>();
        for (var part : prior) if (replaced.contains(part.path())) {
            if (retained.containsKey(part.path()) || !Objects.equals(original.files().get(part.path()), part.bytes())
                    || part.identity() == null || part.identity().isBlank() || result.put(part.path(),
                    new OldVideo(part.identity(), part.bytes())) != null)
                throw new Conflict("指定旧版身份或范围冲突");
        }
        if (!result.keySet().equals(replaced)) throw new Conflict("指定旧版清单缺失");
        return result;
    }

    void requireIdentities(List<com.medianexus.orchestrator.integration.openlist.OpenListFileInfo> actual,
                           boolean restored, MediaVersion incoming, LibraryOrganizationPlan plan) {
        var expected = new HashMap<String, MediaVersion.Part>();
        for (var part : prior) {
            if (restored) expected.put(part.path(), part);
            else if (!replaced.contains(part.path())) expected.put(migrations.getOrDefault(part.path(), part.path()), part);
        }
        if (!restored) for (var entry : plan.publication().entries()) {
            if (!"VIDEO".equals(entry.kind())) continue;
            var part = incoming.parts().stream().filter(p -> p.path().equals(entry.sourcePath())).findFirst().orElseThrow();
            expected.put(entry.targetName(), part);
        }
        var seen = new HashSet<String>();
        for (var file : actual) {
            var part = expected.get(file.name());
            if (part == null) continue;
            if (!seen.add(file.name()) || !Objects.equals(part.bytes(), file.size()) || part.identity() == null
                    || part.identity().isBlank() || !part.identity().equals(file.identity()))
                throw new Conflict("版本文件身份已变化，停止写入");
        }
        if (!seen.equals(expected.keySet())) throw new Conflict("版本文件清单不完整，停止写入");
    }

    void requireVacant(LibraryOrganizationPlan plan) {
        var names = new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
        names.addAll(retained.keySet());
        for (var entry : plan.publication().entries()) if (entry.targetName() != null && !names.add(entry.targetName()))
            throw new Conflict("版本目标路径已被占用");
    }

    List<StrmDeliveryService.Video> videos(LibraryOrganizationPlan plan) {
        var videos = new ArrayList<StrmDeliveryService.Video>();
        for (var pointer : original.pointers()) {
            String name = Path.of(pointer.source()).getFileName().toString();
            if (replaced.contains(name)) continue;
            String current = migrations.getOrDefault(name, name);
            videos.add(new StrmDeliveryService.Video(original.directory() + "/" + current, retained.get(current), Objects.requireNonNullElse(pointer.episode(), 0), migrations.containsKey(name) ? pointer : null));
        }
        for (var entry : plan.publication().entries()) if ("VIDEO".equals(entry.kind()))
            videos.add(new StrmDeliveryService.Video(original.directory() + "/" + entry.targetName(), entry.bytes(), Objects.requireNonNullElse(entry.episode(), 0),
                    original.pointers().stream().filter(p -> Objects.equals(p.episode(), entry.episode())
                            && replaced.contains(Path.of(p.source()).getFileName().toString())).findFirst().orElse(null)));
        return videos;
    }
}
