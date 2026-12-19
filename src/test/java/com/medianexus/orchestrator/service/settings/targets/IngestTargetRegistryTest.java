package com.medianexus.orchestrator.service.settings.targets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.integration.onboarding.CloudDriveAccountClient;
import com.medianexus.orchestrator.integration.clouddrive.proto.MountOption;
import org.springframework.test.util.ReflectionTestUtils;
import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.mapper.SystemSettingMapper;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class IngestTargetRegistryTest {

    private final ObjectMapper json = new ObjectMapper();
    private final SystemSettingMapper mapper = mock(SystemSettingMapper.class);
    private final IngestTargetRegistry registry = new IngestTargetRegistry(mapper, json);

    @Test
    void resolvesWritableMountAliasWithoutChangingSavedPaths() throws Exception {
        var mounts = mock(CloudDriveAccountClient.class);
        ReflectionTestUtils.setField(registry, "mounts", mounts);
        var cloud = new com.medianexus.orchestrator.config.CloudDrive2Properties();
        var original = state("new");
        var target = new IngestTargetState.Target("new", "新盘", "/new", "/play", "/mnt/play", true,
                List.of(binding("/new", "/mnt/play")));
        store(new IngestTargetState(1, 1, true, List.of(original.targets().get(0), target), original.categoryDefaults()));
        var mapping = MountOption.newBuilder().setMountPoint("/mnt/play").setSourceDir("/WebDAV(B)");
        when(mounts.readMountTemplate(cloud, "/mnt/play")).thenReturn(mapping.build());
        String proof = registry.organizationNamespaceProof();
        var paths = registry.organizationPaths("/new/MediaNexus-Ingest/task", cloud);
        assertThat(paths.root()).isEqualTo("/WebDAV(B)");
        assertThat(paths.fromIngest("/new/MediaNexus-Ingest/task")).isEqualTo("/WebDAV(B)/MediaNexus-Ingest/task");
        assertThat(paths.fromMedia("/mnt/play/Media/Movie/A")).isEqualTo(paths.fromIngest("/new/Media/Movie/A"));
        assertThat(paths.fromIngest("/new/MediaNexus-Backup/task")).isEqualTo("/WebDAV(B)/MediaNexus-Backup/task");
        assertThatThrownBy(() -> paths.fromMedia("/mnt/play-other/A")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> paths.fromIngest("/old/A")).isInstanceOf(BusinessException.class);
        assertThat(registry.toCloudDrivePath("/new/A", null, null)).isEqualTo("/play/A");
        assertThat(registry.organizationNamespaceProof()).isEqualTo(proof);
        when(mounts.readMountTemplate(cloud, "/mnt/play")).thenReturn(mapping.setReadOnly(true).build(),
                mapping.setReadOnly(false).setSourceDir("/OldCloud").build());
        assertThatThrownBy(() -> registry.organizationPaths("/new/A", cloud)).hasMessageContaining("只读");
        assertThatThrownBy(() -> registry.organizationPaths("/new/A", cloud)).hasMessageContaining("冲突");
    }

    @Test
    void unadoptedRegistryUsesOnlyExplicitLegacyMappings() {
        assertThat(registry.creationRoot("MOVIE", "/legacy/Movie")).isEqualTo("/legacy/Movie");
        assertThat(registry.creationAnimeTemplate("/legacy/Anime/{title}")).isEqualTo("/legacy/Anime/{title}");
        assertThat(registry.rootForExistingPath("MOVIE", "/legacy/Movie/A", "/legacy/Movie"))
                .isEqualTo("/legacy/Movie");
        assertThat(registry.bindingForPath("MOVIE", "/legacy/Movie/A")).isEmpty();
        assertThat(registry.toCloudDrivePath("/legacy/Movie/A", "/legacy", "/OldCloud"))
                .isEqualTo("/OldCloud/Movie/A");
        assertThat(registry.cloudDriveRootForIngestPath("/legacy/Movie/A", "/legacy", "/OldCloud"))
                .isEqualTo("/OldCloud");
        assertThat(registry.ownsMediaSourcePath("/source2/A", "/source")).isFalse();
        assertThatThrownBy(() -> registry.toCloudDrivePath("/legacy2/A", "/legacy", "/OldCloud"))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void defaultChangeKeepsStoppedOriginalTargetsAndTheirBindings() throws Exception {
        store(state("old"));
        assertThat(registry.creationRoot("MOVIE", "/ignored")).isEqualTo("/old/Media/Movie");
        IngestTargetRegistry.CategoryBinding before = registry.bindingForPath("MOVIE", "/old/Media/Movie/中文 空格")
                .orElseThrow();
        IngestTargetState switched = state("new");
        IngestTargetState.Target old = switched.targets().get(0);
        IngestTargetState.Target stopped = new IngestTargetState.Target(old.id(), old.displayName(),
                old.ingestPrefix(), old.cloudDrivePrefix(), old.mediaSourcePrefix(), false, old.bindings());
        store(new IngestTargetState(1, 2, true, List.of(stopped, switched.targets().get(1)), Map.of("MOVIE", "new")));

        assertThat(registry.creationRoot("MOVIE", "/ignored")).isEqualTo("/new/Media/Movie");
        assertThat(registry.bindingForPath("MOVIE", "/old/Media/Movie/中文 空格").orElseThrow()).isEqualTo(before);
        assertThat(before.targetName()).isEqualTo("原主号");
        assertThat(registry.rootsForExistingMedia("MOVIE", "/ignored"))
                .containsExactly("/new/Media/Movie", "/old/Media/Movie");
        assertThat(registry.rootForExistingPath("MOVIE", "/old/Media/Movie/中文 空格", "/new/Media/Movie"))
                .isEqualTo("/old/Media/Movie");
    }

    @Test
    void managedPathsUseTheirOwnCloudRootAndRejectUnknownOrWrongCategory() throws Exception {
        store(state("new"));
        assertThat(registry.toCloudDrivePath("/new/Media/Movie/A", "/old", "/OldCloud"))
                .isEqualTo("/NewCloud/Media/Movie/A");
        assertThat(registry.cloudDriveRootForIngestPath("/new/Media/Movie/A", "/old", "/OldCloud"))
                .isEqualTo("/NewCloud");
        assertThat(registry.toCloudDriveMediaPath("/mount/new/Media/Movie/A", "/mount/old", "/OldCloud"))
                .isEqualTo("/NewCloud/Media/Movie/A");
        assertThat(registry.ownsMediaSourcePath("/mount/new/Media/Movie/A", "/ignored")).isTrue();
        assertThat(registry.ownsMediaSourcePath("/mount/new2/A", "/mount/new2")).isFalse();
        assertThatThrownBy(() -> registry.bindingForPath("MOVIE", "/new2/Media/Movie/A"))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> registry.rootForExistingPath("TV", "/new/Media/Movie/A", "/new/Media/Movie"))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> registry.toCloudDriveMediaPath("/mount/new", "/ignored", "/ignored"))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> registry.toCloudDrivePath("/new/../old/A", "/ignored", "/ignored"))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void corruptOrOverlappingStateNeverFallsBackAndSecretBearingFormsAreRejected() throws Exception {
        when(mapper.selectSettingValue(IngestTargetRegistry.SETTING_KEY)).thenReturn("{}");
        assertThatThrownBy(() -> registry.creationRoot("MOVIE", "/legacy"))
                .isInstanceOf(BusinessException.class);
        IngestTargetState valid = state("old");
        IngestTargetState.Target old = valid.targets().get(0);
        IngestTargetState.Target overlapping = new IngestTargetState.Target("overlap", "重叠",
                "/old/child", "/AnotherCloud", "/anotherMount", true, List.of(binding("/old/child", "/anotherMount")));
        store(new IngestTargetState(1, 1, true, List.of(old, overlapping), Map.of("MOVIE", "old")));
        assertThatThrownBy(() -> registry.creationRoot("MOVIE", "/legacy"))
                .isInstanceOf(BusinessException.class);

        String form = old.bindings().get(0).asRequestBodyJson();
        String unsafeForm = form.substring(0, form.length() - 1) + ",\"cloud_url\":\"sensitive-value\"}";
        IngestTargetState.Binding unsafe = new IngestTargetState.Binding("MOVIE", "/old/Media/Movie", null,
                "real-uuid-old", unsafeForm, "/strm/old/Movie", "library-movie");
        store(new IngestTargetState(1, 1, true, List.of(new IngestTargetState.Target("old", "原主号", "/old",
                "/OldCloud", "/mount/old", true, List.of(unsafe))), Map.of("MOVIE", "old")));
        assertThatThrownBy(() -> registry.bindingForPath("MOVIE", "/old/Media/Movie/A"))
                .isInstanceOf(BusinessException.class).hasMessageNotContaining("sensitive-value");
    }

    @Test
    void categoryPathOwnershipIsExactAndFailsClosedOnUnknownTargets() throws Exception {
        store(state("new"));
        assertThat(registry.ownsCategoryPath("MOVIE", "/new/Media/Movie/Show")).isTrue();
        assertThat(registry.ownsCategoryPath("TV", "/new/Media/Movie/Show")).isFalse();
        assertThatThrownBy(() -> registry.ownsCategoryPath("ANIME", "/unknown/Media/Anime/Show"))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void adultJavUsesItsOwnLibraryEvenWhenOtherIsFirst() throws Exception {
        var fixture = new com.medianexus.orchestrator.support.IngestTargetFixtures();
        fixture.useDefault("old");
        var state = fixture.registry.readState();
        var original = state.targets().get(0);
        var bindings = original.bindings().stream().map(b -> !b.category().equals("ADULT") ? b :
                new IngestTargetState.Binding(b.category(), b.rootPath(), b.animePathTemplate(), b.asUuid(),
                        b.asRequestBodyJson(), b.strmRootPath(), "other", List.of(
                        new IngestTargetState.LibraryBinding("other", "Other"), new IngestTargetState.LibraryBinding("jav", "JAV"),
                        new IngestTargetState.LibraryBinding("forum", "Sehuatang"))))
                .toList();
        var target = new IngestTargetState.Target(original.id(), original.displayName(), original.ingestPrefix(),
                original.cloudDrivePrefix(), original.mediaSourcePrefix(), true, bindings);
        store(new IngestTargetState(1, 2, true, List.of(target, state.targets().get(1)), state.categoryDefaults()));
        assertThat(registry.bindingForPath("ADULT", "/old/Adult/Other/色花堂/2026-11-29").orElseThrow().embyLibraryId()).isEqualTo("forum");
        assertThat(registry.bindingForPath("ADULT", "/old/Adult/Other/电报").orElseThrow().embyLibraryId()).isEqualTo("other");
        assertThat(registry.requireAdultJavLibrary("/old/Adult/JAV/12.11")).isEqualTo("jav");
        assertThatThrownBy(() -> registry.requireAdultJavLibrary("/old/Adult/Other/12.11")).isInstanceOf(BusinessException.class);
    }

    @Test
    void namespaceProofIsCanonicalAndAcceptsOnlyExactFullStateLegacyPermutations() throws Exception {

        var fixture = new com.medianexus.orchestrator.support.IngestTargetFixtures();
        fixture.useDefault("old");
        var state = fixture.registry.readState();
        store(state);
        var full = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(json.writeValueAsString(state));
        String canonical = registry.organizationNamespaceProof();
        var sortedDefaults = json.createObjectNode();
        for (String key : List.of("ADULT", "ANIME", "MOVIE", "TV")) sortedDefaults.set(key, full.path("categoryDefaults").get(key));
        var sorted = full.deepCopy(); sorted.set("categoryDefaults", sortedDefaults);
        assertThat(canonical).isEqualTo(hash(json.writeValueAsString(sorted)));
        var legacyProofs = new java.util.HashSet<String>();
        checkLegacyOrders(full, new java.util.ArrayList<>(List.of("ANIME", "ADULT", "TV", "MOVIE")), 0, canonical, legacyProofs);
        assertThat(legacyProofs).hasSize(24);
        assertThat(registry.matchesOrganizationNamespaceProof(null)).isFalse();
        assertThat(registry.matchesOrganizationNamespaceProof("0".repeat(64))).isFalse();

        var changedDefault = full.deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode) changedDefault.path("categoryDefaults")).put("ANIME", "new");
        var changedTarget = full.deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode) changedTarget.path("targets").get(0)).put("displayName", "changed");
        var changedVersion = full.deepCopy().put("version", state.version() + 1);
        var reorderedTargets = full.deepCopy();
        reorderedTargets.set("targets", json.createArrayNode().add(full.path("targets").get(1)).add(full.path("targets").get(0)));
        var changedBinding = full.deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode) changedBinding.path("targets").get(0).path("bindings").get(0))
                .put("embyLibraryId", "changed-library").set("embyLibraries", json.createArrayNode()
                        .add(json.createObjectNode().put("libraryId", "changed-library").put("relativePath", "")));
        for (var changed : List.of(changedDefault, changedTarget, changedVersion, reorderedTargets, changedBinding)) {
            when(mapper.selectSettingValue(IngestTargetRegistry.SETTING_KEY)).thenReturn(changed.toString());
            assertThat(registry.matchesOrganizationNamespaceProof(canonical)).isFalse();
            for (String legacy : legacyProofs) assertThat(registry.matchesOrganizationNamespaceProof(legacy)).isFalse();
        }
    }

    private void checkLegacyOrders(com.fasterxml.jackson.databind.node.ObjectNode full, List<String> keys, int index,
            String canonical, java.util.Set<String> proofs) throws Exception {
        if (index == keys.size()) {
            var ordered = json.createObjectNode();
            for (String key : keys) ordered.set(key, full.path("categoryDefaults").get(key));
            var candidate = full.deepCopy(); candidate.set("categoryDefaults", ordered);
            String legacy = hash(json.writeValueAsString(candidate));
            proofs.add(legacy);
            when(mapper.selectSettingValue(IngestTargetRegistry.SETTING_KEY)).thenReturn(candidate.toString());
            assertThat(registry.organizationNamespaceProof()).isEqualTo(canonical);
            assertThat(registry.matchesOrganizationNamespaceProof(legacy)).isTrue();
            assertThat(registry.matchesOrganizationNamespaceProof(canonical)).isTrue();
            return;
        }
        for (int next = index; next < keys.size(); next++) {
            java.util.Collections.swap(keys, index, next);
            checkLegacyOrders(full, keys, index + 1, canonical, proofs);
            java.util.Collections.swap(keys, index, next);
        }
    }

    private String hash(String value) throws Exception {
        return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    private void store(IngestTargetState state) throws Exception {
        when(mapper.selectSettingValue(IngestTargetRegistry.SETTING_KEY)).thenReturn(json.writeValueAsString(state));
    }

    private IngestTargetState state(String defaultTarget) throws Exception {
        return new IngestTargetState(1, 1, true, List.of(
                new IngestTargetState.Target("old", "原主号", "/old", "/OldCloud", "/mount/old", true,
                        List.of(binding("/old", "/mount/old"))),
                new IngestTargetState.Target("new", "新盘", "/new", "/NewCloud", "/mount/new", true,
                        List.of(binding("/new", "/mount/new")))), Map.of("MOVIE", defaultTarget));
    }

    private IngestTargetState.Binding binding(String prefix, String source) throws Exception {
        String body = """
                {"task_name":"Movie","media_dir":"%s/Media/Movie","symlink_creator":true,
                 "metadata_copyer":true,"num_threads":"4","symlink_dir_checker":false,
                 "symlink_checker":false,"metadata_checker":false,"symlink_size":"0",
                 "symlink_ext":".strm","metadata_ext":".nfo"}
                """.formatted(source).trim();
        return new IngestTargetState.Binding("MOVIE", prefix + "/Media/Movie", null, "real-uuid-" + prefix.substring(1),
                body, "/strm" + prefix + "/Movie", "library-movie");
    }
}
