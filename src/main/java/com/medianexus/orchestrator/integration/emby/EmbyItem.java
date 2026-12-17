package com.medianexus.orchestrator.integration.emby;

public record EmbyItem(
        String id,
        String name,
        String type,
        String path,
        String dateCreated,
        Double communityRating,
        String seriesId,
        String seriesName,
        Integer season
) {
    public EmbyItem(String id, String name, String type, String path, String dateCreated, Double communityRating) {
        this(id, name, type, path, dateCreated, communityRating, null, null, null);
    }
}
