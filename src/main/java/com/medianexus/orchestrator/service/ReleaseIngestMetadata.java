package com.medianexus.orchestrator.service;

import java.util.List;

public record ReleaseIngestMetadata(
        String sourceType,
        String releaseTitle,
        String releaseIndexer,
        Long releaseSize,
        Integer releaseIndexerId,
        String releaseGuid,
        List<String> resolutionTags,
        List<String> dynamicRangeTags,
        boolean acceptUnverifiedRisk,
        // null 表示沿用原入口；资源选择即使没有人工指定，也提供空映射并要求完整核验。
        java.util.Map<String, Integer> episodeMatches,
        com.medianexus.orchestrator.dto.resources.request.SeriesReleaseOpenListIngestRequest.Selection selection,
        String combinationId,
        String replacementVersion
) {
    public ReleaseIngestMetadata withReplacementVersion(String version) {
        return new ReleaseIngestMetadata(sourceType, releaseTitle, releaseIndexer, releaseSize, releaseIndexerId,
                releaseGuid, resolutionTags, dynamicRangeTags, acceptUnverifiedRisk, episodeMatches, selection, combinationId, version);
    }

    public ReleaseIngestMetadata forSelection(
            com.medianexus.orchestrator.dto.resources.request.SeriesReleaseOpenListIngestRequest.Selection choice,
            String combination) {
        return new ReleaseIngestMetadata(sourceType, releaseTitle, releaseIndexer, releaseSize, releaseIndexerId,
                releaseGuid, resolutionTags, dynamicRangeTags, false, choice.files(), choice, combination, null);
    }

    public ReleaseIngestMetadata(String sourceType, String releaseTitle, String releaseIndexer, Long releaseSize,
            Integer releaseIndexerId, String releaseGuid, List<String> resolutionTags, List<String> dynamicRangeTags, boolean risk) {
        this(sourceType, releaseTitle, releaseIndexer, releaseSize, releaseIndexerId, releaseGuid,
                resolutionTags, dynamicRangeTags, risk, null, null, null, null);
    }

    public ReleaseIngestMetadata selectedRelease(java.util.Map<String, Integer> matches) {
        return new ReleaseIngestMetadata(sourceType, releaseTitle, releaseIndexer, releaseSize, releaseIndexerId,
                releaseGuid, resolutionTags, dynamicRangeTags, false, matches == null ? java.util.Map.of() : matches, null, null, null);
    }


    public ReleaseIngestMetadata(String sourceType, String releaseTitle, String releaseIndexer, Long releaseSize,
            Integer releaseIndexerId, String releaseGuid, List<String> resolutionTags, List<String> dynamicRangeTags) {
        this(sourceType, releaseTitle, releaseIndexer, releaseSize, releaseIndexerId, releaseGuid,
                resolutionTags, dynamicRangeTags, false);
    }

    /** 许可仅覆盖尚未取得的证据；已知冲突及执行不安全始终由共同受理检查拒绝。 */
    public ReleaseIngestMetadata withUnverifiedRisk(boolean accepted) {
        return new ReleaseIngestMetadata(sourceType, releaseTitle, releaseIndexer, releaseSize,
                releaseIndexerId, releaseGuid, resolutionTags, dynamicRangeTags, accepted);
    }

    public static ReleaseIngestMetadata manual() {
        return new ReleaseIngestMetadata(
                "MANUAL_MAGNET",
                null,
                null,
                null,
                null,
                null,
                List.of(),
                List.of()
        );
    }
}
