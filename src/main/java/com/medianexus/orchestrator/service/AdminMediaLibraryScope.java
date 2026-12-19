package com.medianexus.orchestrator.service;

import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import java.util.Arrays;
import java.util.Locale;
import org.springframework.util.StringUtils;

public enum AdminMediaLibraryScope {
    MOVIES("movies", "Movies", "Movie"),
    TV("tv", "TV", "Series"),
    VARIETY("variety", "综艺", "Series"),
    ANIME("anime", "Anime", "Series"),
    ADULT_SEHUATANG("adult-sehuatang", "Adult-Sehuatang", "Movie"),
    ADULT_OTHER("adult-other", "Adult-Telegram", "Movie"),
    ADULT_JAV("adult-jav", "Adult-JAV", "Movie");

    private final String requestValue;
    private final String embyName;
    private final String itemType;

    AdminMediaLibraryScope(String requestValue, String embyName, String itemType) {
        this.requestValue = requestValue;
        this.embyName = embyName;
        this.itemType = itemType;
    }

    public String requestValue() {
        return requestValue;
    }

    public String embyName() {
        return embyName;
    }

    public String itemType() {
        return itemType;
    }

    public String listingItemType() {
        return this == ADULT_OTHER ? "BoxSet" : itemType;
    }

    public boolean adult() {
        return this == ADULT_OTHER || this == ADULT_JAV || this == ADULT_SEHUATANG;
    }

    public boolean matchesName(String name) {
        return embyName.equalsIgnoreCase(name) || this == ADULT_OTHER && "Adult - Other".equalsIgnoreCase(name);
    }

    public static boolean telegramName(String configured, String name) {
        return ADULT_OTHER.matchesName(configured) ? ADULT_OTHER.matchesName(name) : configured.equalsIgnoreCase(name);
    }

    public boolean ownsPath(String value) {
        if (this != ADULT_OTHER && this != ADULT_SEHUATANG) return true;
        if (value == null || value.contains("\\")) return false;
        var path = java.nio.file.Path.of(value);
        if (!path.isAbsolute() || !path.normalize().toString().equals(value)) return false;
        int start = value.indexOf("/Adult/");
        if (start < 0) return false;
        String relative = value.substring(start + "/Adult/".length());
        if (this == ADULT_OTHER) return relative.startsWith("Other/电报/");
        return relative.startsWith("Other/色花堂/") || relative.startsWith("Sehuatang/");
    }

    public boolean episodic() {
        return "Series".equals(itemType);
    }

    public static AdminMediaLibraryScope fromRequest(String library) {
        String normalized = StringUtils.hasText(library)
                ? library.trim().toLowerCase(Locale.ROOT)
                : "";
        return Arrays.stream(values())
                .filter(candidate -> candidate.requestValue.equals(normalized))
                .findFirst()
                .orElseThrow(() -> new BusinessException(
                        ErrorCode.BAD_REQUEST,
                        "媒体库只能是 movies、tv、variety、anime、adult-other、adult-sehuatang 或 adult-jav"
                ));
    }
}
