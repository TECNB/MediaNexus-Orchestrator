package com.medianexus.orchestrator.config;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;

/** Machine credential only. Destinations and owners come from the durable server registry. */
@Component
public class AutoBangumiBridgeConfig {
    private final byte[] keyDigest;
    private final boolean enabled;
    public AutoBangumiBridgeConfig(@Value("${BRIDGE_TOKEN:}") String token) {
        enabled = token != null && !token.isBlank();
        keyDigest = digest(token == null ? "" : token);
    }
    public void authenticate(String supplied) {
        boolean matches = MessageDigest.isEqual(keyDigest, digest(supplied == null ? "" : supplied));
        if (!enabled || supplied == null || !matches)
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Bridge authentication required");
    }
    private static byte[] digest(String value) {
        try { return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    public record Binding(String instanceId, String ruleId, String title, String originalTitle,
                          Integer tmdbId, Integer season, Integer episodeOffset, Long userId) {}
}
