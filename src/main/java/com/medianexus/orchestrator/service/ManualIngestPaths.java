package com.medianexus.orchestrator.service;

import com.medianexus.orchestrator.config.PikPakPatProperties;
import com.medianexus.orchestrator.integration.pikpak.PikPakPatClient;
import com.medianexus.orchestrator.service.settings.targets.IngestTargetRegistry;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import static com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.normalizePath;

@Component
public class ManualIngestPaths {
    static final String EXCLUDE_RESUMABLE = "NOT (temp_path LIKE CONCAT('%/MediaNexus-Ingest/', id) AND "
            + "(status IN ('PENDING','ORGANIZING') OR (status='DOWNLOADING' AND COALESCE(openlist_task_id,'')<>'')))";
    private static final String INGEST = "/MediaNexus-Ingest/";
    private final boolean enabled;
    private final PikPakPatProperties properties;
    private final PikPakPatClient pat;
    private final IngestTargetRegistry targets;

    public ManualIngestPaths(@Value("${medianexus.manual-ingest.enabled:false}") boolean enabled,
            PikPakPatProperties properties, PikPakPatClient pat, IngestTargetRegistry targets) {
        this.enabled = enabled;
        this.properties = properties;
        this.pat = pat;
        this.targets = targets;
    }

    public boolean enabled() { return enabled; }

    /** Recognize saved jobs even if admission is disabled or the account mapping has changed. */
    public boolean staged(String taskId, String tempPath) {
        return tempPath != null && taskId != null && tempPath.endsWith(INGEST + taskId);
    }

    public String media(String taskId, String category, String targetDirectory) {
        if (!Set.of("MOVIE", "TV", "ANIME").contains(category)) throw new IllegalArgumentException("媒体类别不匹配");
        return stagingRoot(category, targetDirectory) + uuid(taskId);
    }

    public String adult(String taskId, int index, String targetDirectory) {
        if (index < 0) throw new IllegalArgumentException("无效的批次序号");
        return stagingRoot("ADULT", targetDirectory) + uuid(taskId) + "-" + index;
    }

    private String stagingRoot(String category, String directory) {
        boolean adult = "ADULT".equals(category);
        String prefix = normalizePath(adult ? properties.getAdultPrefix() : properties.getMediaBPrefix());
        String target = normalizePath(directory);
        String root = prefix + INGEST;
        if (prefix.equals("/") || !target.startsWith(prefix + "/") || target.startsWith(root)
                || !java.nio.file.Path.of(target).normalize().toString().equals(target)
                || !pat.matches(target) || !pat.matches(root) || pat.usesAdultAccount(target) != adult
                || pat.usesAdultAccount(root) != adult || !targets.ownsCategoryPath(category, target)
                || !pat.offlineDirectory(target).account().equals(pat.offlineDirectory(root).account())) {
            throw new IllegalStateException("暂存目录与媒体库的类别或 PAT 账号不匹配");
        }
        return root;
    }

    private static String uuid(String value) {
        if (!UUID.fromString(value).toString().equals(value)) throw new IllegalArgumentException("任务标识无效");
        return value;
    }
}
